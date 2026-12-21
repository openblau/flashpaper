package com.joeblau.flashpaper

import android.content.SharedPreferences

internal data class PendingPhoneLink(
    val accountUid: String?,
    val url: String,
)

internal class PendingPhoneLinkStore(
    private val preferences: SharedPreferences,
) {
    @Synchronized
    fun save(accountUid: String?, url: String): PendingPhoneLink {
        require(url.isNotBlank())
        preferences.edit()
            .putString(key(accountUid), url)
            .remove(LEGACY_KEY)
            .apply()
        return PendingPhoneLink(accountUid, url)
    }

    @Synchronized
    fun pendingFor(accountUid: String?): PendingPhoneLink? {
        migrateLegacy(accountUid)
        scoped(accountUid)?.let { return it }
        if (accountUid == null) return null

        val unassigned = scoped(null) ?: return null
        preferences.edit()
            .putString(key(accountUid), unassigned.url)
            .remove(key(null))
            .apply()
        return PendingPhoneLink(accountUid, unassigned.url)
    }

    @Synchronized
    fun migrateDemoScopedToUnassigned(demoUid: String) {
        val demoKey = key(demoUid)
        val stranded = preferences.getString(demoKey, null) ?: return
        val editor = preferences.edit().remove(demoKey)
        if (stranded.isNotBlank() && preferences.getString(UNASSIGNED_KEY, null).isNullOrBlank()) {
            editor.putString(UNASSIGNED_KEY, stranded)
        }
        editor.apply()
    }

    @Synchronized
    fun clear(link: PendingPhoneLink) {
        val storageKey = key(link.accountUid)
        val editor = preferences.edit()
        if (preferences.getString(storageKey, null) == link.url) {
            editor.remove(storageKey)
        }
        if (preferences.getString(LEGACY_KEY, null) == link.url) {
            editor.remove(LEGACY_KEY)
        }
        editor.apply()
    }

    private fun scoped(accountUid: String?): PendingPhoneLink? =
        preferences.getString(key(accountUid), null)
            ?.takeIf { it.isNotBlank() }
            ?.let { PendingPhoneLink(accountUid, it) }

    private fun migrateLegacy(accountUid: String?) {
        val legacy = preferences.getString(LEGACY_KEY, null) ?: return
        val targetKey = if (legacy.isBlank()) null else key(accountUid)
        preferences.edit().apply {
            remove(LEGACY_KEY)
            if (targetKey != null && !preferences.contains(targetKey)) {
                putString(targetKey, legacy)
            }
        }.apply()
    }

    private fun key(accountUid: String?): String =
        if (accountUid == null) UNASSIGNED_KEY else "$ACCOUNT_KEY_PREFIX$accountUid"

    companion object {
        const val PREFERENCES_NAME = "pending_phone_links"
        const val LEGACY_KEY = "pendingPhoneLink"
        private const val UNASSIGNED_KEY = "pendingPhoneLink.unassigned"
        private const val ACCOUNT_KEY_PREFIX = "pendingPhoneLink.account."
    }
}
