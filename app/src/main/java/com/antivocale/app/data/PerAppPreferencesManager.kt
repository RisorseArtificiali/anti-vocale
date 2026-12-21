package com.antivocale.app.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * Manages per-app notification preferences using Jetpack DataStore.
 *
 * Allows users to customize notification behavior based on which app
 * shared audio (WhatsApp, Telegram, Signal, etc.).
 *
 * Preferences are stored per package name:
 * - autoCopy: Auto-copy transcription to clipboard
 * - showShareAction: Show share button in notification
 * - notificationSound: Notification sound identifier
 * - quickShareBack: Use one-tap "Send to [App]" vs share sheet
 */

/**
 * Single process-wide DataStore for per-app notification preferences. Top-level on
 * purpose: the androidx `preferencesDataStore` delegate must exist once per file;
 * instance-level delegates create competing DataStores on the same file and throw
 * "multiple DataStores active" when a second instance reads (TASK-327: the result
 * notification refresher constructs its own manager per page tap).
 */
private val Context.perAppPreferencesDataStore: DataStore<Preferences> by
    preferencesDataStore(
        name = "per_app_notification_preferences",
        // TASK-908: see reportingReplaceCorruptionHandler.
        corruptionHandler = reportingReplaceCorruptionHandler("per-app"))

/**
 * TASK-757: the ONE per-app-prefs-with-defaults read (postResult and the
 * page-repost refresher shared verbatim duplicates). Cancellation is NOT
 * swallowed: a cancelled caller must not continue posting.
 */
suspend fun PerAppPreferencesManager.prefsOrDefault(
    sourcePackage: String?,
): AppNotificationPreferences = try {
    if (sourcePackage != null) getCurrentPreferences(sourcePackage)
    else AppNotificationPreferences.default()
} catch (e: kotlin.coroutines.cancellation.CancellationException) {
    throw e
} catch (e: Exception) {
    android.util.Log.w("PerAppPreferences", "Failed to get per-app preferences for $sourcePackage, using defaults", e)
    AppNotificationPreferences.default()
}

class PerAppPreferencesManager(private val context: Context) {

    /**
     * TASK-1219 migration: clear the WhatsApp family's stored auto-copy keys
     * once so the new OFF default applies. WHY A MIGRATION IS NEEDED:
     * [updatePreferencesForPackage] bulk-persists ALL four per-app keys on
     * any single toggle, so any user who ever changed any per-app switch for
     * WhatsApp or WhatsApp Business on an older build has auto_copy=true
     * stored from the old default, and the stored value beats the default -
     * the clipboard bug would persist for exactly that population. A stored
     * true cannot be distinguished between "deliberate" and "captured from
     * the old default", so the migration removes the key for both; users
     * who deliberately want auto-copy re-enable it once (the release notes
     * say so). Removals and the done-marker land in ONE DataStore edit
     * (atomic: no half-migrated state; a failure retries next launch, and
     * re-running on cleared keys is a no-op).
     */
    suspend fun migrateWhatsAppAutoCopyDefaultToOff() {
        val already = context.perAppPreferencesDataStore.data.first()[whatsappAutoCopyMigrationMarker] == true
        if (already) return
        context.perAppPreferencesDataStore.edit { prefs ->
            prefs.remove(autoCopyKeyForPackage(WHATSAPP))
            prefs.remove(autoCopyKeyForPackage(WHATSAPP_BUSINESS))
            prefs[whatsappAutoCopyMigrationMarker] = true
        }
        android.util.Log.i(
            "PerAppPreferences",
            "WhatsApp auto-copy default migration applied (stored keys cleared, default now off)",
        )
    }

    private val whatsappAutoCopyMigrationMarker =
        booleanPreferencesKey("whatsapp_autocopy_default_off_migrated_v1")

    /**
     * Test seam for the TASK-1219 migration: writes the raw per-app
     * auto-copy key exactly as an old-build store carries it. The public
     * toggle cannot produce this state anymore (it now captures the new
     * default), so the migration test seeds the store directly.
     */
    @androidx.annotation.VisibleForTesting
    internal suspend fun debugSeedRawAutoCopy(packageName: String, value: Boolean) {
        context.perAppPreferencesDataStore.edit { prefs ->
            prefs[autoCopyKeyForPackage(packageName)] = value
        }
    }

    /**
     * Test seam: clears the migration marker. Robolectric's DataStore file
     * persists across gradle runs in the build tree, so without this the
     * migration under test silently early-returns on a warm build dir.
     */
    @androidx.annotation.VisibleForTesting
    internal suspend fun debugResetMigrationMarker() {
        context.perAppPreferencesDataStore.edit { prefs ->
            prefs.remove(whatsappAutoCopyMigrationMarker)
        }
    }
    companion object {
        /**
         * Key for tracking whether the user has seen the per-app onboarding tooltip
         */
        private val SEEN_PER_APP_ONBOARDING = booleanPreferencesKey("seen_per_app_onboarding")

        /**
         * GH #192 (TASK-1050): the packages the user ADDED to the per-app
         * screen manually. The screen's manual list used to be Compose
         * remember state, so entries vanished on re-entry; this set is the
         * persisted membership the screen reconciles against.
         */
        private val MANUAL_PACKAGES = stringSetPreferencesKey("manual_packages")

        /**
         * Preference key suffixes
         */
        private const val AUTO_COPY_SUFFIX = "_auto_copy"
        private const val SHOW_SHARE_ACTION_SUFFIX = "_show_share_action"
        private const val NOTIFICATION_SOUND_SUFFIX = "_notification_sound"
        private const val QUICK_SHARE_BACK_SUFFIX = "_quick_share_back"

        /**
         * Package names for common apps
         */
        const val WHATSAPP = "com.whatsapp"

        /** Review F1: the Business client's package; same defaults family. */
        const val WHATSAPP_BUSINESS = "com.whatsapp.w4b"
        const val TELEGRAM = "org.telegram.messenger"
        const val SIGNAL = "org.thoughtcrime.securesms"
    }

    /**
     * Get preference key for auto-copy setting for a specific package
     */
    private fun autoCopyKeyForPackage(packageName: String) =
        booleanPreferencesKey("${packageName}${AUTO_COPY_SUFFIX}")

    /**
     * Get preference key for share action visibility for a specific package
     */
    private fun showShareActionKeyForPackage(packageName: String) =
        booleanPreferencesKey("${packageName}${SHOW_SHARE_ACTION_SUFFIX}")

    /**
     * Get preference key for notification sound for a specific package
     */
    private fun notificationSoundKeyForPackage(packageName: String) =
        stringPreferencesKey("${packageName}${NOTIFICATION_SOUND_SUFFIX}")

    /**
     * Get preference key for Quick Share Back for a specific package
     */
    private fun quickShareBackKeyForPackage(packageName: String) =
        booleanPreferencesKey("${packageName}${QUICK_SHARE_BACK_SUFFIX}")

    /**
     * Observe notification preferences for a specific package.
     *
     * @param packageName Package name (e.g., "com.whatsapp")
     * @return Flow emitting AppNotificationPreferences
     */
    fun getPreferencesForPackage(packageName: String): Flow<AppNotificationPreferences> {
        return context.perAppPreferencesDataStore.data.map { preferences ->
            val defaultPrefs = getDefaultPreferences(packageName)
            AppNotificationPreferences(
                autoCopy = preferences[autoCopyKeyForPackage(packageName)] ?: defaultPrefs.autoCopy,
                showShareAction = preferences[showShareActionKeyForPackage(packageName)] ?: defaultPrefs.showShareAction,
                notificationSound = preferences[notificationSoundKeyForPackage(packageName)] ?: defaultPrefs.notificationSound,
                quickShareBack = preferences[quickShareBackKeyForPackage(packageName)] ?: defaultPrefs.quickShareBack
            )
        }.distinctUntilChanged()
    }

    /**
     * Get current preferences for a specific package (blocking).
     *
     * @param packageName Package name
     * @return Current preferences for the package
     */
    suspend fun getCurrentPreferences(packageName: String): AppNotificationPreferences {
        return getPreferencesForPackage(packageName).first()
    }

    /**
     * Update notification preferences for a specific package.
     *
     * @param packageName Package name
     * @param update Function transforming current preferences to new preferences
     */
    suspend fun updatePreferencesForPackage(
        packageName: String,
        update: AppNotificationPreferences.() -> AppNotificationPreferences
    ) {
        context.perAppPreferencesDataStore.edit { preferences ->
            val current = getCurrentPreferences(packageName)
            val updated = current.update()

            preferences[autoCopyKeyForPackage(packageName)] = updated.autoCopy
            preferences[showShareActionKeyForPackage(packageName)] = updated.showShareAction
            preferences[notificationSoundKeyForPackage(packageName)] = updated.notificationSound
            preferences[quickShareBackKeyForPackage(packageName)] = updated.quickShareBack
        }
    }

    /**
     * Get default preferences for a specific package.
     *
     * Returns sensible defaults based on common app usage patterns:
     * - WhatsApp: one-tap send-back ON (auto-copy is OFF by default,
     *   TASK-1219: the per-app default must not defeat the global toggle)
     * - Telegram: Share action ON (good forwarding capabilities)
     * - Others: Conservative defaults
     *
     * @param packageName Package name
     * @return Default preferences for this package
     */
    private fun getDefaultPreferences(packageName: String): AppNotificationPreferences {
        return when (packageName) {
            WHATSAPP, WHATSAPP_BUSINESS ->
                // Review F1: the KnownApp table maps w4b into the WhatsApp
                // family; this dispatch must agree, or an auto-transcribed
                // Business note loses the one-tap send-back
                // (ResultNotificationFactory gates Send-to on
                // prefs.quickShareBack), contradicting the README parity
                // claim. Pinned by PerAppPreferencesManagerTest.
                AppNotificationPreferences.whatsappDefaults()
            TELEGRAM -> AppNotificationPreferences.telegramDefaults()
            SIGNAL -> AppNotificationPreferences.telegramDefaults() // Similar to Telegram
            else -> AppNotificationPreferences.default()
        }
    }

    /**
     * GH #192 (TASK-1050): the persisted manually-added packages, for the
     * per-app screen's "Manually Added" section. Empty until the user adds
     * one; the screen filters out the built-in known apps when rendering.
     */
    val manualPackages: Flow<Set<String>> = context.perAppPreferencesDataStore.data.map { preferences ->
        preferences[MANUAL_PACKAGES] ?: emptySet()
    }.distinctUntilChanged()

    /** Records a manually added package (idempotent). */
    suspend fun addManualPackage(packageName: String) {
        context.perAppPreferencesDataStore.edit { preferences ->
            val current = preferences[MANUAL_PACKAGES] ?: emptySet()
            preferences[MANUAL_PACKAGES] = current + packageName
        }
    }

    /**
     * Clear all preferences for a specific package.
     *
     * This will reset to defaults on next read, and a manually added
     * package leaves the manual list (GH #192).
     *
     * @param packageName Package name
     */
    suspend fun clearPreferencesForPackage(packageName: String) {
        context.perAppPreferencesDataStore.edit { preferences ->
            preferences.remove(autoCopyKeyForPackage(packageName))
            preferences.remove(showShareActionKeyForPackage(packageName))
            preferences.remove(notificationSoundKeyForPackage(packageName))
            preferences.remove(quickShareBackKeyForPackage(packageName))
            val manual = preferences[MANUAL_PACKAGES] ?: emptySet()
            if (packageName in manual) {
                // Both a missing key and an empty set read identically
                // through [manualPackages], so the plain assignment is the
                // whole story.
                preferences[MANUAL_PACKAGES] = manual - packageName
            }
        }
    }

    /**
     * Clear all per-app preferences.
     *
     * This will reset everything to defaults.
     */
    suspend fun clearAllPreferences() {
        context.perAppPreferencesDataStore.edit { preferences ->
            preferences.clear()
            // Review round (code-review on 397424c1): the migration marker
            // must survive Reset All. clear() drops it, so the next cold
            // start re-runs the one-shot migration and deletes the
            // WhatsApp/Business auto-copy keys the user just deliberately
            // re-enabled after the reset, silently reverting their choice.
            preferences[whatsappAutoCopyMigrationMarker] = true
        }
    }

    /**
     * Flow emitting whether the user has seen the per-app onboarding tooltip.
     */
    val hasSeenOnboarding: Flow<Boolean> = context.perAppPreferencesDataStore.data.map { preferences ->
        preferences[SEEN_PER_APP_ONBOARDING] ?: false
    }

    /**
     * Mark the per-app onboarding tooltip as seen.
     */
    suspend fun markOnboardingSeen() {
        context.perAppPreferencesDataStore.edit { preferences ->
            preferences[SEEN_PER_APP_ONBOARDING] = true
        }
    }
}
