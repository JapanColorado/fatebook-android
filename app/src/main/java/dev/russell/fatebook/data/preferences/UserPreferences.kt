package dev.russell.fatebook.data.preferences

import android.content.Context
import android.content.SharedPreferences
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

/** Which of the daily-tick notification kinds the user wants; see ReminderTick. */
data class NotificationToggles(
    val dailyReminder: Boolean = true,
    val readyToResolve: Boolean = true,
    val resolvingSoon: Boolean = true,
)

@Singleton
class UserPreferences @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    // Lazy: MasterKey/Tink initialization takes 100-400ms and this singleton is
    // built during the Hilt graph in Application.onCreate — defer the cost to
    // the first secure read instead of every cold start.
    private val encryptedPrefs: SharedPreferences by lazy {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            "fatebook_secure_prefs",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    // --- API Key (encrypted) ---

    // Cached after first read: ApiKeyInterceptor reads this on every HTTP
    // request, and each uncached read is an AES-GCM decrypt. The lock keeps a
    // concurrent first read from caching the old key over a racing set() —
    // that stale value would then be served until process death.
    private val apiKeyLock = Any()
    private var cachedApiKey: String? = null
    private var apiKeyLoaded = false

    var apiKey: String?
        get() = synchronized(apiKeyLock) {
            if (!apiKeyLoaded) {
                cachedApiKey = encryptedPrefs.getString(KEY_API_KEY, null)
                apiKeyLoaded = true
            }
            cachedApiKey
        }
        set(value) = synchronized(apiKeyLock) {
            encryptedPrefs.edit().putString(KEY_API_KEY, value).apply()
            cachedApiKey = value
            apiKeyLoaded = true
            if (hasApiKeyLazy.isInitialized()) hasApiKeyLazy.value.value = !value.isNullOrBlank()
        }

    val hasApiKey: Boolean
        get() = !apiKey.isNullOrBlank()

    // Reactive mirror of hasApiKey so the nav graph can bounce to onboarding if
    // the key is cleared while the app is running. Lazy so the first secure
    // read still happens on first use, not at construction.
    private val hasApiKeyLazy = lazy { MutableStateFlow(hasApiKey) }
    val hasApiKeyFlow: StateFlow<Boolean>
        get() = hasApiKeyLazy.value

    /**
     * An encrypted string kept in memory after its first read. Every uncached
     * read is a decrypt, and these are read on the main thread and, for the user
     * id, once per cache change by the scoring pipeline.
     */
    private inner class CachedSecureString(private val key: String) {
        private var loaded = false
        private var cached: String? = null

        @Synchronized
        fun get(): String? {
            if (!loaded) {
                cached = encryptedPrefs.getString(key, null)
                loaded = true
            }
            return cached
        }

        @Synchronized
        fun set(value: String?) {
            encryptedPrefs.edit().putString(key, value).apply()
            cached = value
            loaded = true
        }
    }

    private val userIdValue = CachedSecureString(KEY_USER_ID)
    private val displayNameValue = CachedSecureString(KEY_DISPLAY_NAME)

    /**
     * The Fatebook user id we believe belongs to this API key. The public API
     * never states it; QuestionRepository infers it from the feed (the
     * forecaster seen on the most questions) and stores it here once.
     */
    var userId: String?
        get() = userIdValue.get()
        set(value) = userIdValue.set(value)

    /**
     * Open the encrypted store and read its values into memory. Called from a
     * background thread at app start: creating the store (keystore + Tink) takes
     * 100-400ms, and the first screen needs the key on the main thread to pick
     * its start destination. Started early, most or all of that wait is over by
     * the time the main thread asks.
     */
    fun warmUp() {
        apiKey
        userId
        displayName
    }

    // --- Notification settings (DataStore) ---

    val notificationsEnabled: Flow<Boolean> =
        context.dataStore.data.map { it[NOTIFICATIONS_ENABLED] ?: false }

    val reminderHour: Flow<Int> =
        context.dataStore.data.map { it[REMINDER_HOUR] ?: 9 }

    val reminderMinute: Flow<Int> =
        context.dataStore.data.map { it[REMINDER_MINUTE] ?: 0 }

    val lastPredictionDateEpochMs: Flow<Long> =
        context.dataStore.data.map { it[LAST_PREDICTION_DATE] ?: 0L }

    /** Feed sort order; value is a [dev.russell.fatebook.ui.feed.FeedSort] name. */
    val feedSort: Flow<String> =
        context.dataStore.data.map { it[FEED_SORT] ?: "RESOLVE_BY" }

    /**
     * True once the full question history has been synced into Room.
     * From then on refresh() re-fetches all pages, not just the first —
     * otherwise the next pull-to-refresh would prune the synced history.
     */
    val fullHistorySynced: Flow<Boolean> =
        context.dataStore.data.map { it[FULL_HISTORY_SYNCED] ?: false }

    /** Set when the onboarding pager finishes; informational only (the nav gate keys on the API key). */
    val onboardingComplete: Flow<Boolean> =
        context.dataStore.data.map { it[ONBOARDING_COMPLETE] ?: false }

    /** Per-kind notification toggles; all default on. The master switch is [notificationsEnabled]. */
    val notificationToggles: Flow<NotificationToggles> =
        context.dataStore.data.map {
            NotificationToggles(
                dailyReminder = it[NOTIFY_DAILY_REMINDER] ?: true,
                readyToResolve = it[NOTIFY_READY_TO_RESOLVE] ?: true,
                resolvingSoon = it[NOTIFY_RESOLVING_SOON] ?: true,
            )
        }

    var displayName: String?
        get() = displayNameValue.get()
        set(value) = displayNameValue.set(value)

    suspend fun setNotificationsEnabled(enabled: Boolean) {
        context.dataStore.edit { it[NOTIFICATIONS_ENABLED] = enabled }
    }

    suspend fun setReminderTime(hour: Int, minute: Int) {
        context.dataStore.edit {
            it[REMINDER_HOUR] = hour
            it[REMINDER_MINUTE] = minute
        }
    }

    suspend fun setLastPredictionDate(epochMs: Long) {
        context.dataStore.edit { it[LAST_PREDICTION_DATE] = epochMs }
    }

    suspend fun setFeedSort(sort: String) {
        context.dataStore.edit { it[FEED_SORT] = sort }
    }

    suspend fun setFullHistorySynced(synced: Boolean) {
        context.dataStore.edit { it[FULL_HISTORY_SYNCED] = synced }
    }

    suspend fun setOnboardingComplete(complete: Boolean) {
        context.dataStore.edit { it[ONBOARDING_COMPLETE] = complete }
    }

    suspend fun setDailyReminderEnabled(enabled: Boolean) {
        context.dataStore.edit { it[NOTIFY_DAILY_REMINDER] = enabled }
    }

    suspend fun setReadyToResolveEnabled(enabled: Boolean) {
        context.dataStore.edit { it[NOTIFY_READY_TO_RESOLVE] = enabled }
    }

    suspend fun setResolvingSoonEnabled(enabled: Boolean) {
        context.dataStore.edit { it[NOTIFY_RESOLVING_SOON] = enabled }
    }

    companion object {
        private const val KEY_API_KEY = "api_key"
        private const val KEY_DISPLAY_NAME = "display_name"
        private const val KEY_USER_ID = "user_id"
        private val NOTIFICATIONS_ENABLED = booleanPreferencesKey("notifications_enabled")
        private val REMINDER_HOUR = intPreferencesKey("reminder_hour")
        private val REMINDER_MINUTE = intPreferencesKey("reminder_minute")
        private val LAST_PREDICTION_DATE = longPreferencesKey("last_prediction_date")
        private val FEED_SORT = stringPreferencesKey("feed_sort")
        private val FULL_HISTORY_SYNCED = booleanPreferencesKey("full_history_synced")
        private val ONBOARDING_COMPLETE = booleanPreferencesKey("onboarding_complete")
        private val NOTIFY_DAILY_REMINDER = booleanPreferencesKey("notify_daily_reminder")
        private val NOTIFY_READY_TO_RESOLVE = booleanPreferencesKey("notify_ready_to_resolve")
        private val NOTIFY_RESOLVING_SOON = booleanPreferencesKey("notify_resolving_soon")
    }
}
