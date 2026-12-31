package com.amurcanov.tgwsproxy

import org.junit.Assert.*
import org.junit.Test

class ProxySecretTest {
    private val key = "0123456789abcdef0123456789ABCDEF"

    @Test fun validatesExactlySixteenBytes() {
        assertTrue(ProxySecret.isValid(key))
        assertFalse(ProxySecret.isValid(""))
        assertFalse(ProxySecret.isValid("dd$key"))
        assertFalse(ProxySecret.isValid("0123456789abcdef0123456789abcdeg"))
        assertFalse(ProxySecret.isValid("０".repeat(32)))
    }

    @Test fun verifiesTheNativeConnectionSecret() {
        assertTrue(ProxySecret.matchesNative(key, "dd$key"))
        assertTrue(ProxySecret.matchesNative(key, "dd" + key.lowercase()))
        assertFalse(ProxySecret.matchesNative(key, "dd" + "0".repeat(32)))
        assertFalse(ProxySecret.matchesNative(key, "dd"))
        assertFalse(ProxySecret.matchesNative(key, "dd" + key + "00"))
    }

    @Test fun generatesValidKeys() {
        assertTrue(ProxySecret.isValid(ProxySecret.generate()))
    }
}
