package com.example.auth

internal object MobilePhoneNumber {
    private val displayPattern = Regex("""[+]7 9[0-9]{2} [0-9]{3} [0-9]{2} [0-9]{2}""")
    private val compactPattern = Regex("""[+]79[0-9]{9}""")

    fun parse(phone: String): String? =
        phone.takeIf(displayPattern::matches)?.replace(" ", "")

    // Preserve the unique E.164 identity used by existing credentials and phone rate limits.
    fun display(stored: String): String =
        if (compactPattern.matches(stored)) {
            "${stored.take(2)} ${stored.substring(2, 5)} ${stored.substring(5, 8)} ${stored.substring(8, 10)} ${stored.substring(10)}"
        } else {
            stored
        }
}
