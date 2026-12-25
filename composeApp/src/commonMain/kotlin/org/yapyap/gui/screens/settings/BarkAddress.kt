package org.yapyap.gui.screens.settings

/**
 * What the Bark app shows its user (docs/modules/mobile/push-notifications.md §2.2): the [server] that notifies their
 * iPhone, with its port if it has one, and the [key] that addresses the phone there. The key lets its holder notify the
 * phone, so it is never printed.
 */
data class BarkAddress(val server: String, val key: String) {
    /**
     * The endpoint that shows [title] and [body] for any request posted to it. The fixed id has each notification
     * replace the last, and a tap opens YapYap by its URL scheme.
     */
    fun endpoint(title: String, body: String): String {
        val parameters = listOf(
            "title" to title,
            "body" to body,
            "id" to NOTIFICATION_ID,
            "group" to title,
            "isArchive" to "0",
            "url" to APP_URL,
        )
        return "https://$server/$key?" + parameters.joinToString("&") { (name, value) -> "$name=${percentEncoded(value)}" }
    }

    override fun toString(): String = "BarkAddress(server=$server)"

    companion object {
        private const val NOTIFICATION_ID = "yapyap"

        /** Opens YapYap and says nothing more; `iosApp/Info.plist` registers the scheme. */
        private const val APP_URL = "yapyap://open"

        private const val SCHEME = "https://"
        private val SERVER = Regex("[A-Za-z0-9.-]+(:[0-9]{1,5})?")
        private val KEY = Regex("[A-Za-z0-9_-]+")

        /**
         * The address in [text] as Bark copies it, `https://server/KEY/` with or without an example text after the key,
         * or null when it isn't one. A missing scheme is taken for https, the only one that works.
         */
        fun parse(text: String): BarkAddress? {
            val trimmed = text.trim()
            val address = if (trimmed.startsWith(SCHEME, ignoreCase = true)) trimmed.drop(SCHEME.length) else trimmed
            val server = address.substringBefore('/')
            val key = address.substringAfter('/', "").takeWhile { it != '/' && it != '?' && it != '#' }
            return if (SERVER.matches(server) && KEY.matches(key)) BarkAddress(server, key) else null
        }

        /** [text] for a query value: every byte but the unreserved characters of RFC 3986 as `%XX`. */
        private fun percentEncoded(text: String): String = buildString {
            for (byte in text.encodeToByteArray()) {
                val char = (byte.toInt() and 0xFF).toChar()
                if (char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char in "-._~") {
                    append(char)
                } else {
                    append('%').append((byte.toInt() and 0xFF).toString(16).uppercase().padStart(2, '0'))
                }
            }
        }
    }
}
