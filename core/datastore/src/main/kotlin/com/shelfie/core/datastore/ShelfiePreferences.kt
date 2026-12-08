package com.shelfie.core.datastore

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.shelfie.core.model.ShelfSortOrder
import com.shelfie.core.model.ThemeMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Local, non-syncing preference storage.
 *
 * The MediaStore watermark lives here rather than in memory. A ContentObserver
 * is only ever a hint — it is unreliable across OEM skins and is not delivered
 * while the process is dead — so the watermark is the actual source of truth
 * for "what have I already seen", and reconciliation is self-healing.
 */
@Singleton
class ShelfiePreferences @Inject constructor(
    private val dataStore: DataStore<Preferences>,
) {

    val watermark: Flow<Long> = dataStore.data.map { it[KEY_WATERMARK] ?: 0L }

    val onboardingComplete: Flow<Boolean> =
        dataStore.data.map { it[KEY_ONBOARDING_COMPLETE] ?: false }

    /**
     * Whether the one-time feature walkthrough has been shown.
     *
     * Separate from [onboardingComplete]: onboarding is the permission flow that must
     * finish before the app is usable, whereas the walkthrough is a dismissible tour
     * shown once on top of the working app. Keeping them apart means the walkthrough
     * can be reset or re-run without disturbing the permission state.
     */
    val walkthroughSeen: Flow<Boolean> =
        dataStore.data.map { it[KEY_WALKTHROUGH_SEEN] ?: false }

    /**
     * Entitlement is cached locally so the app works with no network at all.
     *
     * True when the user owns the full version by **either** route: a Play purchase
     * (`KEY_FULL_VERSION`, which Play's restore check keeps in sync) **or** a
     * developer-issued supporter code (`KEY_SUPPORTER_UNLOCKED`).
     *
     * The two are kept in separate keys on purpose. The restore path sets the Play
     * flag to false whenever Play reports no purchase — which is correct for a
     * refund, but would wrongly revoke a supporter unlock on every launch if the two
     * shared one key. Keeping them apart means a supporter unlock survives the
     * launch-time Play check, while a real refund still clears the Play purchase.
     */
    val isFullVersion: Flow<Boolean> =
        dataStore.data.map { (it[KEY_FULL_VERSION] ?: false) || (it[KEY_SUPPORTER_UNLOCKED] ?: false) }

    val lastReconcileAt: Flow<Long> = dataStore.data.map { it[KEY_LAST_RECONCILE] ?: 0L }

    /**
     * Which version of the text extraction pipeline produced the text currently on
     * disk.
     *
     * Defaults to 1 rather than 0 for installs that predate this key, because those
     * installs do have indexed text — it was produced by pipeline 1. Treating them
     * as version 0 would be equivalent, but naming the version they actually ran
     * keeps the comparison in the migration honest.
     */
    val textPipelineVersion: Flow<Int> =
        dataStore.data.map { it[KEY_TEXT_PIPELINE_VERSION] ?: 1 }

    /**
     * Wallpaper-derived colour, on by default on Android 12+ (where it is available).
     *
     * History worth keeping: defaulting this on once made the app look washed out —
     * Android derives the scheme from the wallpaper, and for many wallpapers the dark
     * result is a low-saturation grey that hides the amber brand accent. It was
     * turned off for that reason, then turned back on by product decision so the app
     * matches the user's system colours out of the box. Anyone who prefers the brand
     * palette can switch it off in Settings.
     */
    val useDynamicColor: Flow<Boolean> =
        dataStore.data.map { it[KEY_DYNAMIC_COLOR] ?: true }

    /**
     * Whether opening the app requires the phone's screen lock.
     *
     * Off by default. A lock on a screenshot organiser is a reasonable thing to want
     * and an unreasonable thing to impose, and defaulting it on would put an
     * authentication prompt in front of a first launch before the user had any idea
     * what the app was.
     */
    val appLockEnabled: Flow<Boolean> =
        dataStore.data.map { it[KEY_APP_LOCK] ?: false }

    /**
     * Light, dark, or follow the phone. Stored by enum name, decoded leniently.
     */
    val themeMode: Flow<ThemeMode> =
        dataStore.data.map { ThemeMode.fromName(it[KEY_THEME_MODE]) }

    /**
     * Grid ordering. Stored by enum name, and an unrecognised value falls back to
     * the default rather than throwing, so a downgrade cannot crash the shelf.
     */
    val shelfSortOrder: Flow<ShelfSortOrder> =
        dataStore.data.map { ShelfSortOrder.fromNameOrDefault(it[KEY_SHELF_SORT]) }

    /**
     * Folders the user has opted into beyond the automatic screenshot detection,
     * stored as lower-cased folder names.
     *
     * Empty by default, which means "only what looks like a screenshot". Because the
     * discovery filter treats this set as additive, an empty set reproduces the
     * original behaviour exactly.
     */
    val extraFolders: Flow<Set<String>> =
        dataStore.data.map { it[KEY_EXTRA_FOLDERS] ?: emptySet() }

    /** Advances the watermark; never moves backwards. */
    suspend fun advanceWatermark(dateAddedSeconds: Long) {
        dataStore.edit { prefs ->
            val current = prefs[KEY_WATERMARK] ?: 0L
            if (dateAddedSeconds > current) {
                prefs[KEY_WATERMARK] = dateAddedSeconds
            }
        }
    }

    // resetWatermark lived here and had no callers. Forcing a full re-scan does not
    // need it: ScreenshotRepository.discoverAll ignores the watermark outright, which
    // is both cheaper and safer than moving a stored value backwards.

    suspend fun setOnboardingComplete(complete: Boolean) {
        dataStore.edit { it[KEY_ONBOARDING_COMPLETE] = complete }
    }

    suspend fun setWalkthroughSeen(seen: Boolean) {
        dataStore.edit { it[KEY_WALKTHROUGH_SEEN] = seen }
    }

    suspend fun setFullVersion(purchased: Boolean) {
        dataStore.edit { it[KEY_FULL_VERSION] = purchased }
    }

    /**
     * Records a supporter-code unlock. Deliberately separate from [setFullVersion]
     * so the launch-time Play restore check, which may clear the Play purchase flag,
     * can never revoke it.
     */
    suspend fun setSupporterUnlocked(unlocked: Boolean) {
        dataStore.edit { it[KEY_SUPPORTER_UNLOCKED] = unlocked }
    }

    suspend fun setDynamicColor(enabled: Boolean) {
        dataStore.edit { it[KEY_DYNAMIC_COLOR] = enabled }
    }

    suspend fun setAppLockEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_APP_LOCK] = enabled }
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        dataStore.edit { it[KEY_THEME_MODE] = mode.name }
    }

    suspend fun setShelfSortOrder(order: ShelfSortOrder) {
        dataStore.edit { it[KEY_SHELF_SORT] = order.name }
    }

    suspend fun setExtraFolders(folderKeys: Set<String>) {
        dataStore.edit { it[KEY_EXTRA_FOLDERS] = folderKeys }
    }

    suspend fun setTextPipelineVersion(version: Int) {
        dataStore.edit { it[KEY_TEXT_PIPELINE_VERSION] = version }
    }

    suspend fun setLastReconcileAt(epochSeconds: Long) {
        dataStore.edit { it[KEY_LAST_RECONCILE] = epochSeconds }
    }

    private companion object {
        val KEY_WATERMARK = longPreferencesKey("mediastore_watermark_seconds")
        val KEY_ONBOARDING_COMPLETE = booleanPreferencesKey("onboarding_complete")
        val KEY_WALKTHROUGH_SEEN = booleanPreferencesKey("walkthrough_seen")
        val KEY_FULL_VERSION = booleanPreferencesKey("full_version_purchased")
        val KEY_SUPPORTER_UNLOCKED = booleanPreferencesKey("supporter_unlocked")
        val KEY_LAST_RECONCILE = longPreferencesKey("last_reconcile_seconds")
        val KEY_TEXT_PIPELINE_VERSION = intPreferencesKey("text_pipeline_version")
        val KEY_THEME_MODE = stringPreferencesKey("theme_mode")
        val KEY_APP_LOCK = booleanPreferencesKey("app_lock_enabled")
        val KEY_DYNAMIC_COLOR = booleanPreferencesKey("use_dynamic_color")
        val KEY_SHELF_SORT = stringPreferencesKey("shelf_sort_order")
        val KEY_EXTRA_FOLDERS = stringSetPreferencesKey("extra_indexed_folders")
    }
}
