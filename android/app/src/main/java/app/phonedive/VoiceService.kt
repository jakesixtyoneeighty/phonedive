package app.phonedive

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Keeps microphone and optional projection status visible while a session runs outside the app. */
class VoiceService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    private val main = Handler(Looper.getMainLooper())
    // Android posts the initial foreground notification asynchronously. Reconcile a state
    // change that raced that post, even if the session then stays in Listening for minutes.
    private val reconcile = Runnable {
        val svc = AgentService.instance
        if (current === this && svc?.sessionOn == true) updateStatus(svc.displayState())
    }

    override fun onDestroy() {
        main.removeCallbacks(reconcile)
        if (current === this) {
            sessionEnded()
            AgentService.instance?.onMicrophoneUnavailable()
        }
        super.onDestroy()
    }

    private fun notification(state: AgentState): Notification {
        val res = Strings.of(this, Prefs(this))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val end = PendingIntent.getService(this, 1, Intent(this, VoiceService::class.java).setAction(ACTION_END), PendingIntent.FLAG_IMMUTABLE)
        val status = when (state) {
            AgentState.WAKE -> R.string.overlay_mode_wake
            AgentState.IDLE -> R.string.mojo_off
            else -> state.labelRes
        }
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_mojo_status)
            .setColor(MojoPalette.SIGNAL)
            .setContentTitle(res.getString(R.string.notif_listening_title))
            .setContentText(res.getString(status))
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, res.getString(R.string.notif_action_end), end).build())
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setShowWhen(false)
            .apply {
                if (android.os.Build.VERSION.SDK_INT >= 31) {
                    setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                }
            }
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val svc = AgentService.instance
        if (intent?.action == ACTION_END) svc?.endSession("notification")
        val requested = intent?.getLongExtra(EXTRA_SESSION, -1L) ?: -1L
        if (svc == null || !SessionRules.ownsMediaStart(svc.sessionOn, svc.sessionId, requested)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val res = Strings.of(this, svc.prefs)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, res.getString(R.string.notif_channel_session),
            NotificationManager.IMPORTANCE_LOW))
        val projection = intent?.getBooleanExtra(EXTRA_WITH_PROJECTION, false) == true
        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val micType = if (mic) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        val projectionType = if (projection) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
        val notice = notification(svc.displayState())
        fun enter(types: Int): Boolean {
            if (types == 0) return false
            return try {
                startForeground(NOTIFICATION_ID, notice, types)
                true
            } catch (error: RuntimeException) {
                L.w(AgentService.TAG, "Foreground session unavailable ($types, ${error.javaClass.simpleName})")
                false
            }
        }
        current = this
        val started = enter(micType or projectionType)
        projectionFgsReady.value = started && projection
        microphoneReady = mic && (started || (projection && enter(micType)))
        if (microphoneReady) svc.armWakeIfEnabled() else svc.onMicrophoneUnavailable()
        main.removeCallbacks(reconcile)
        if (started || microphoneReady) main.postDelayed(reconcile, 500L) else stopSelf(startId)
        return START_NOT_STICKY
    }

    companion object {
        const val CHANNEL = "session"
        const val ACTION_END = "app.phonedive.END"
        const val EXTRA_WITH_PROJECTION = "with_projection"
        const val EXTRA_SESSION = "session_id"
        private const val NOTIFICATION_ID = 1
        private var current: VoiceService? = null
        @Volatile var microphoneReady = false
            private set
        val projectionFgsReady = MutableStateFlow(false)

        /** Invalidate grants on the main thread before another session can reuse this process. */
        internal fun sessionEnded() {
            current = null
            microphoneReady = false
            projectionFgsReady.value = false
        }

        /** Called on state transitions only. No command, target, transcript or sound level leaves the UI. */
        fun updateStatus(state: AgentState) {
            val service = current ?: return
            if (AgentService.instance?.sessionOn != true || (!microphoneReady && !projectionFgsReady.value)) return
            if (android.os.Build.VERSION.SDK_INT >= 33 &&
                service.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
            service.getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, service.notification(state))
        }

        suspend fun awaitProjectionReady(timeoutMs: Long = 2_500L): Boolean {
            if (projectionFgsReady.value) return true
            return withTimeoutOrNull(timeoutMs) { projectionFgsReady.first { it } } == true
        }
    }
}
