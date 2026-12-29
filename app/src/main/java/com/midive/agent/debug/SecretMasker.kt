package com.midive.agent.debug

object SecretMasker {

    private val KNOWN_KEY_PATTERNS = listOf(
        Regex("""AIza[0-9A-Za-z_\-]{20,}"""),
        Regex("""sk-[0-9A-Za-z_\-]{16,}"""),
        Regex("""gsk_[0-9A-Za-z_\-]{16,}"""),
        Regex("""xai-[0-9A-Za-z_\-]{16,}""")
    )

    private val BEARER_PATTERN = Regex(
        """(?i)(Bearer\s+)[0-9A-Za-z_\-\.]{10,}"""
    )

    private val HEADER_PATTERN = Regex(
        """(?i)\b(x-goog-api-key|x-api-key|authorization)(\s*[:=]\s*["']?)([^\s"',}\]]+)"""
    )

    private val JSON_SECRET_PATTERN = Regex(
        """(?i)("(?:api_?key|apiKey|password|passwd|pwd|otp|pin|secret|access_?token|auth_?token|refresh_?token|token)"\s*:\s*")([^"]*)(")"""
    )

    private val KV_SECRET_PATTERN = Regex(
        """(?i)\b(api_?key|apiKey|password|passwd|pwd|otp|pin|secret|access_?token|auth_?token|refresh_?token|token)(\s*[:=]\s*)([^\s&"',}\]]+)"""
    )

    fun mask(input: String, knownSecrets: Collection<String> = emptyList()): String {
        if (input.isEmpty()) return input
        var out = input

        // Exact replacement first, longest secrets first so shorter substrings do not leave fragments.
        val cleanedSecrets = knownSecrets
            .asSequence()
            .map { it.trim() }
            .filter { it.length >= 6 }
            .distinct()
            .sortedByDescending { it.length }
            .toList()

        for (secret in cleanedSecrets) {
            if (out.contains(secret)) {
                out = out.replace(secret, REDACTED)
            }
        }

        out = BEARER_PATTERN.replace(out) { m -> "${m.groupValues[1]}$REDACTED" }
        out = HEADER_PATTERN.replace(out) { m -> "${m.groupValues[1]}${m.groupValues[2]}$REDACTED" }
        out = JSON_SECRET_PATTERN.replace(out) { m ->
            if (m.groupValues[2] == REDACTED || m.groupValues[2] == PASSWORD_MASK || m.groupValues[2].isEmpty()) {
                m.value
            } else {
                "${m.groupValues[1]}$REDACTED${m.groupValues[3]}"
            }
        }
        out = KV_SECRET_PATTERN.replace(out) { m ->
            val value = m.groupValues[3]
            if (value == REDACTED || value == PASSWORD_MASK || value.startsWith("[")) {
                m.value
            } else {
                "${m.groupValues[1]}${m.groupValues[2]}$REDACTED"
            }
        }
        for (pattern in KNOWN_KEY_PATTERNS) {
            out = pattern.replace(out, REDACTED)
        }
        return out
    }

    fun maskActionText(text: String, isPassword: Boolean, knownSecrets: Collection<String> = emptyList()): String {
        if (isPassword) return PASSWORD_MASK
        return mask(text, knownSecrets)
    }

    const val REDACTED = "[REDACTED]"
    const val PASSWORD_MASK = "[PASSWORD]"
}
