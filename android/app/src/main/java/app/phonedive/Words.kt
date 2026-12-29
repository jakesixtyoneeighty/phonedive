package app.phonedive

/** Text helpers for English and Jordanian Arabic speech. */
object Words {
    private val tashkeel = Regex("[\\u064B-\\u065F\\u0670\\u0640]")
    private val punctuation = Regex("[\\p{Punct}،؟؛«»“”…]")

    /** Lowercase, no punctuation, one space, and one spelling for each Arabic letter form. */
    fun norm(text: String): String = text.lowercase()
        .replace(tashkeel, "")
        .replace('أ', 'ا').replace('إ', 'ا').replace('آ', 'ا').replace('ٱ', 'ا')
        .replace('ى', 'ي').replace('ة', 'ه').replace('ؤ', 'و').replace('ئ', 'ي')
        .replace(punctuation, " ")
        .split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")

    fun hasArabic(text: String) = text.any { it in '\u0600'..'\u06FF' }

    private val stop = setOf("stop", "stop stop", "stop it", "cancel", "وقف", "اوقف", "بس", "خلص", "خلاص",
        "الغي", "وقف وقف", "استنى", "ستوب")
    /** The whole utterance is a stop command. "بس افتح" (but open) is not. */
    fun isStop(text: String) = norm(text) in stop

    private val yes = setOf("yes", "yeah", "yep", "yup", "ok", "okay", "sure", "do it", "go", "go ahead", "confirm",
        "approve", "install", "send", "send it", "اه", "ايوه", "ايوا", "نعم", "اكيد", "تمام", "ماشي", "يلا", "موافق",
        "ابعث", "ابعت", "ارسل", "اوكي", "طبعا", "ثبت", "ثبتها", "نزل", "نزلها")
    private val no = setOf("no", "nope", "don't", "dont", "cancel", "stop", "abort", "skip", "nevermind", "never mind",
        "لا", "لاء", "بلاش", "الغي", "الغاء", "كنسل", "الغيها", "كنسلها", "وقف", "اترك", "اتركها")

    /** true, false, or null when the reply is neither (e.g. a new question or instruction). */
    fun yesNo(text: String): Boolean? {
        val t = norm(text)
        if (t.isEmpty()) return null
        val words = t.split(' ')
        // Negative / cancel wins if present anywhere ("cancel no", "لا لا كنسل على الموضوع").
        if (t in no || no.any { t.startsWith("$it ") } || words.any { it in no }) return false
        if (t in yes || yes.any { t.startsWith("$it ") } || words.any { it in yes }) return true
        return null
    }

    private val strictYes = setOf(
        "yes", "yeah", "yep", "ok", "okay", "sure", "confirm", "go ahead", "do it",
        "yes please", "send", "send it", "delete", "delete it", "proceed",
        "نعم", "اه", "ايوه", "ايوا", "اكيد", "تمام", "ماشي", "موافق", "اوكي", "يلا",
        "نعم نعم", "اه اه", "ابعث", "ابعت", "ابعثها", "ابعتها", "ارسل", "ارسلها",
        "احذف", "احذفها", "امسح", "امسحها", "حذف", "ارسال", "كمل"
    )

    // A positive prefix is not enough. "Yes, but wait" and "send another message" are new instructions.
    private val explicitActions = setOf("do it", "go ahead", "send", "send it", "delete", "delete it",
        "confirm", "proceed", "ابعث", "ابعت", "ابعثها", "ابعتها", "ارسل", "ارسلها", "احذف", "احذفها", "امسح", "امسحها", "كمل")
    private val affirmative = setOf("yes", "yeah", "yep", "okay", "ok", "sure", "نعم", "اه", "ايوه", "ايوا", "اكيد", "تمام", "ماشي", "موافق", "اوكي", "يلا")

    /** Accept only a complete, explicit confirmation. Negative words take precedence in both languages. */
    fun strictSpokenConfirm(text: String): Boolean? {
        val t = norm(text)
        if (t.isEmpty()) return null
        if (yesNo(t) == false || " don t " in " $t " || " not " in " $t " || " don’t " in " $t ") return false
        if (t in strictYes) return true
        if (t.substringBefore(' ') in affirmative && t.substringAfter(' ', "") in explicitActions) return true
        return null
    }

    private val resume = setOf("continue", "go on", "resume", "كمل", "كملي", "كمل كمل", "يلا كمل")
    fun isResume(text: String) = norm(text) in resume
}
