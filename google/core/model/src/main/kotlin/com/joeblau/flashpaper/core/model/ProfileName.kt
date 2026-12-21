package com.joeblau.flashpaper.core.model

import java.util.Locale

/**
 * Validated Flashpaper display name guaranteed to satisfy [ProfileName.usable],
 * [Constants.MAX_CLOUD_NAME_LENGTH], and Firestore `validDisplayName`.
 */
@JvmInline
value class DisplayName private constructor(val value: String) {
    override fun toString(): String = value

    companion object {
        fun parse(raw: String?): DisplayName? =
            ProfileName.usable(raw)?.let(::DisplayName)
    }
}

/**
 * Single canonical display-name validator shared across `:feature:auth` and `:core:cloud`,
 * mirroring Apple's `ProfileName` (`CKContainer+User.swift`) and Firestore `validDisplayName`.
 */
object ProfileName {
    const val PLACEHOLDER: String = "Flashpaper User"
    const val MAX_LENGTH: Int = Constants.MAX_CLOUD_NAME_LENGTH

    private val DISALLOWED_DEFAULTS: Set<String> = setOf(
        PLACEHOLDER.lowercase(Locale.US),
        "iphone",
        "ipad",
        "android",
    )

    /**
     * Trims leading/trailing whitespace & newlines and rejects blank, oversized (> 120 chars),
     * or default placeholder names using locale-independent [Locale.US] case folding while
     * preserving Unicode and emoji.
     */
    fun usable(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed.length > MAX_LENGTH) return null
        if (trimmed.lowercase(Locale.US) in DISALLOWED_DEFAULTS) return null
        return trimmed
    }

    /**
     * Returns an actionable inline validation hint for a non-empty invalid input, or `null`
     * when the input is blank or valid.
     */
    fun validationHint(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return when {
            trimmed.length > MAX_LENGTH ->
                "Display name must be $MAX_LENGTH characters or fewer (${trimmed.length}/$MAX_LENGTH)."
            trimmed.lowercase(Locale.US) in DISALLOWED_DEFAULTS ->
                "Choose a name other than \"$trimmed\"."
            else -> null
        }
    }

    /**
     * Extracts up to two uppercase grapheme/code-point initials for the avatar gradient badge.
     */
    fun initials(raw: String?): String {
        val clean = usable(raw) ?: return ""
        return clean
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
            .take(2)
            .map { token ->
                val cp = token.codePointAt(0)
                String(Character.toChars(cp))
            }
            .joinToString(separator = "")
            .uppercase(Locale.US)
    }
}
