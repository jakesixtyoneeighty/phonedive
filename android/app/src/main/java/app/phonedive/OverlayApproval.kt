package app.phonedive

/** Main-thread binding between one visible approval and the request that owns it. */
internal class OverlayApproval {
    private class Pending(val owner: Any, val decide: (Boolean) -> Unit)
    private var pending: Pending? = null

    fun show(owner: Any, decide: (Boolean) -> Unit) {
        pending = Pending(owner, decide)
    }

    /** A delayed timeout must not dismiss a later request. Teardown can omit the owner. */
    fun dismiss(owner: Any? = null): Boolean {
        val current = pending ?: return false
        if (owner != null && owner !== current.owner) return false
        pending = null
        return true
    }

    fun answer(owner: Any, approved: Boolean) {
        val current = pending ?: return
        if (dismiss(owner)) current.decide(approved)
    }
}
