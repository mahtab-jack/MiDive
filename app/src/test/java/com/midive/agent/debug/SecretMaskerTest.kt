package com.midive.agent.debug

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecretMaskerTest {

    @Test
    fun masksKnownSecretsLongestFirst() {
        val raw = "key=my_super_secret_key_123456 short=my_super_secret"
        val masked = SecretMasker.mask(raw, listOf("my_super_secret", "my_super_secret_key_123456"))
        assertFalse(masked.contains("my_super_secret"))
        assertEquals("key=[REDACTED] short=[REDACTED]", masked)
    }

    @Test
    fun masksCommonApiKeyPrefixesAndHeaders() {
        val geminiKey = "AIzaSyD1234567890abcdefghijklmnopqrstuvwx"
        val groqKey = "gsk_1234567890abcdefghijklmnopqrstuvwxyz"
        val openAiKey = "sk-proj-1234567890abcdefghijklmnop"
        val input = "Authorization: Bearer $openAiKey x-goog-api-key: $geminiKey g=$groqKey"

        val masked = SecretMasker.mask(input)
        assertFalse(masked.contains(geminiKey))
        assertFalse(masked.contains(groqKey))
        assertFalse(masked.contains(openAiKey))
        assertTrue(masked.contains("[REDACTED]"))
    }

    @Test
    fun masksJsonAndKeyValuePasswordsAndOtps() {
        val json = """{"action":"type_text","password":"hunter2","otp":"482910","apiKey":"secretValue123"}"""
        val maskedJson = SecretMasker.mask(json)
        assertFalse(maskedJson.contains("hunter2"))
        assertFalse(maskedJson.contains("482910"))
        assertFalse(maskedJson.contains("secretValue123"))

        val kv = "login?pin=9988&password=MyRealPassword1"
        val maskedKv = SecretMasker.mask(kv)
        assertFalse(maskedKv.contains("9988"))
        assertFalse(maskedKv.contains("MyRealPassword1"))
    }

    @Test
    fun masksPasswordActionTextCompletely() {
        assertEquals("[PASSWORD]", SecretMasker.maskActionText("TopSecret99!", isPassword = true))
        assertEquals("hello world", SecretMasker.maskActionText("hello world", isPassword = false))
    }

    @Test
    fun ignoresShortKnownSecretsToAvoidCorruptingNormalWords() {
        val masked = SecretMasker.mask("open app settings", listOf("app", "open"))
        assertEquals("open app settings", masked)
    }
}
