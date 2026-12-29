package app.phonedive

/** This local fork must never offer an upstream binary as an in-place Hey Mojo update. */
object Updates {
    const val UPSTREAM = "https://github.com/tamtom/phonedive"

    fun versionIn(location: String?): String? = location?.let { Regex("/releases/tag/v(\\d+(?:\\.\\d+)*)$").find(it)?.groupValues?.get(1) }

    fun isNewer(latest: String?, current: String): Boolean {
        val a = latest?.split('.')?.map { it.toIntOrNull() ?: return false } ?: return false
        val b = current.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(a.size, b.size)) {
            val diff = a.getOrElse(i) { 0 } - b.getOrElse(i) { 0 }
            if (diff != 0) return diff > 0
        }
        return false
    }
}
