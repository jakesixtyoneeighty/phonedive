package app.phonedive

/** Action and destination for the UI. Never repeat a typed value, clipboard payload or field contents. */
internal object ActionLabel {
    fun target(cmd: Cmd, obs: Observation): String {
        val destination = visibleTarget(cmd, obs)
        val app = obs.app.ifBlank { obs.pkg }
        return listOfNotNull(app.takeIf { it.isNotBlank() }, destination).distinct().joinToString(" · ")
    }

    private fun visibleTarget(cmd: Cmd, obs: Observation): String? {
        val element = cmd.ref?.let { obs.element(it) }
            ?: if (cmd.verb in setOf("tap", "long", "double") && cmd.nums.size >= 2) {
                obs.at(obs.pxX(cmd.nums[0]), obs.pxY(cmd.nums[1]))
            } else null
        return when {
            element?.password == true -> null
            element != null -> element.label.ifBlank { element.role }
            cmd.verb in setOf("type", "type_enter", "replace") -> cmd.word
            cmd.verb in setOf("call", "sms", "mail", "whatsapp", "open", "tap", "double", "long", "settings", "default") -> cmd.text
            else -> null
        }?.takeIf { it.isNotBlank() }
    }

    fun step(svc: AgentService, cmd: Cmd, obs: Observation): String? {
        val res = Strings.of(svc, svc.prefs)
        val what = visibleTarget(cmd, obs)
        val verb = when (cmd.verb) {
            "tap", "double" -> res.getString(R.string.step_tap)
            "long" -> res.getString(R.string.step_hold)
            "drag" -> res.getString(R.string.step_drag)
            "type", "type_enter" -> res.getString(R.string.step_type)
            "replace" -> res.getString(R.string.step_replace)
            "search", "appsearch" -> res.getString(R.string.step_search)
            "scroll", "scroll_until" -> res.getString(R.string.step_scroll)
            "wait_for" -> res.getString(R.string.step_wait)
            "swipe" -> res.getString(R.string.step_swipe)
            "stroke", "circle" -> res.getString(R.string.step_draw)
            "open", "settings", "default" -> res.getString(R.string.step_open)
            "maps", "navigate" -> res.getString(R.string.step_maps)
            "yt" -> res.getString(R.string.step_youtube)
            "playstore" -> res.getString(R.string.step_store)
            "whatsapp" -> res.getString(R.string.step_whatsapp)
            "sms" -> res.getString(R.string.step_sms)
            "mail" -> res.getString(R.string.step_email)
            "call" -> res.getString(R.string.step_call)
            "volume" -> res.getString(R.string.step_volume)
            "set_clip" -> res.getString(R.string.step_copy)
            "hide_keyboard" -> return res.getString(R.string.step_hide_keyboard)
            "timer" -> res.getString(R.string.step_timer)
            "alarm" -> res.getString(R.string.step_alarm)
            "back" -> return res.getString(R.string.step_back)
            "enter" -> return res.getString(R.string.step_enter)
            "home" -> return res.getString(R.string.step_home)
            "recents" -> return res.getString(R.string.step_recents)
            "screenshot" -> return res.getString(R.string.step_screenshot)
            "device_info" -> return res.getString(R.string.step_device_info)
            "look" -> return res.getString(R.string.step_read_screen)
            else -> return null
        }
        return what?.let { res.getString(R.string.step_with_target_fmt, verb, it.take(64)) } ?: verb
    }
}
