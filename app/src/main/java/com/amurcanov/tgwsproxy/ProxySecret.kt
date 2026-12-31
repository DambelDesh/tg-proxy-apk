package com.amurcanov.tgwsproxy

internal object ProxySecret {
    fun isValid(value: String): Boolean =
        value.length == 32 && value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    fun generate(): String =
        ByteArray(16).apply { java.security.SecureRandom().nextBytes(this) }
            .joinToString("") { "%02x".format(it) }

    fun matchesNative(raw: String, prefixed: String): Boolean =
        isValid(raw) && ((prefixed.startsWith("dd") && prefixed.length == 34) ||
            (prefixed.startsWith("ee") && prefixed.length >= 34)) &&
            prefixed.substring(2, 34).equals(raw, ignoreCase = true)
}
