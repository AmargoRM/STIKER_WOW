package space.pitchstone.tether

/**
 * Shared logcat tag + PII redaction helpers so phone numbers, JIDs, and linking codes
 * are never written in cleartext to Android logcat.
 */
internal object WaLog {
    @Volatile
    var tag: String = "WhatsApp"

    /** Masks a phone number or JID down to its last 2 digits (e.g. `***10`). */
    fun maskId(raw: String?): String {
        if (raw.isNullOrBlank()) return "<none>"
        val user = raw.substringBefore('@').substringBefore(':')
        val tail = if (user.length >= 2) user.takeLast(2) else ""
        return "***$tail"
    }
}
