package com.example.auth

/** Counts Unicode code points without trimming, normalizing or truncating credentials. */
internal object PasswordInputPolicy {
    fun acceptsNew(password: String): Boolean = password.codePointCount(0, password.length) in 8..16

    fun acceptsCurrent(password: String): Boolean = password.codePointCount(0, password.length) in 1..16
}
