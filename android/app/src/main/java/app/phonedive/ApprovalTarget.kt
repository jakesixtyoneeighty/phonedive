package app.phonedive

import org.json.JSONObject

/** The protocol's short summary can omit the action after a title and a prompt. */
internal data class SkydiveApproval(val question: String, val target: String) {
    companion object {
        private val controls = Regex("[\\p{Cc}\u202a-\u202e\u2066-\u2069]+")

        fun from(body: JSONObject): SkydiveApproval? {
            fun field(name: String) = (body.opt(name) as? String).orEmpty().replace(controls, " ").trim()
            val action = field("action")
            val target = listOf(field("target"), field("recipient"))
                .filter { it.isNotBlank() }.distinct().joinToString(" · ")
            val prompt = SkydiveConfirmRequest.parse(body).text.replace(controls, " ")
            val question = if (action.isBlank() || prompt.startsWith(action)) prompt else "$action\n$prompt"
            if (question.length + target.length > 4096) return null // Never approve a clipped target.
            return SkydiveApproval(question, target)
        }
    }
}

/**
 * An approval belongs to the action the user just saw. In particular, a Send button can keep
 * the same id and label after the recipient or draft changes. Compare the surrounding content
 * as well as the button, without copying private field contents to the UI or logs.
 */
internal fun Observation.matchesApproval(cmd: Cmd, fresh: Observation): Boolean {
    if (pkg.isBlank() || windowId < 0 || pkg != fresh.pkg || app != fresh.app ||
        windowId != fresh.windowId || windowSerial != fresh.windowSerial ||
        width != fresh.width || height != fresh.height || keyboard != fresh.keyboard ||
        sensitiveSystemDialog != fresh.sensitiveSystemDialog || splitPanes != fresh.splitPanes ||
        elements.size != fresh.elements.size
    ) return false
    for (id in listOfNotNull(cmd.ref, cmd.ref2)) {
        val target = fresh.element(id) ?: return false
        if ("disabled" in target.flags) return false
    }
    return elements.indices.all { index ->
        val a = elements[index]
        val b = fresh.elements[index]
        a.id == b.id && a.viewId == b.viewId && a.role == b.role && a.bounds == b.bounds &&
            a.label == b.label && a.value == b.value && a.flags == b.flags &&
            a.editable == b.editable && a.password == b.password
    }
}

internal fun AgentService.stillMatchesApproval(
    cmd: Cmd,
    original: Observation,
    approvedRisk: String? = Safety.risk(cmd, original, this),
): Boolean {
    if (!sessionOn || approvedRisk == null || !isDeviceInteractiveAndUnlocked()) return false
    return try {
        val fresh = screen.tree(forceFresh = true)
        original.matchesApproval(cmd, fresh) &&
            Safety.risk(cmd, fresh, this) == approvedRisk &&
            screen.activeWindowId() == fresh.windowId &&
            windowSerial == fresh.windowSerial && contentSerial == fresh.contentSerial && sessionOn
    } catch (_: RuntimeException) {
        false // The old window or node can disappear while the owner is deciding.
    }
}
