package app.knotwork.android.data.local.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import app.knotwork.android.domain.constants.SettingsDefaults
import app.knotwork.android.domain.models.MemoryModelAnswers
import app.knotwork.android.domain.repositories.MemorySettings
import app.knotwork.android.domain.services.EmbeddingProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * [MemorySettings] over the app's preferences DataStore: retrieval tuning, automatic extraction,
 * compaction, the embedding provider with its re-embed marker, verbose memory logging, and chat-history
 * compression.
 *
 * The embedding provider, its re-embed marker, the last compaction time and the answers of the last
 * asked model are not tunables and are never written by a reset; everything else here is, through
 * [writeRecommendedDefaults].
 *
 * A class-level `@Singleton`, like every settings section (`SettingsSingletonScopeTest`).
 *
 * @property dataStore The app's one preferences DataStore.
 */
@Singleton
class MemorySettingsStore @Inject constructor(private val dataStore: DataStore<Preferences>) : MemorySettings {

    private object Keys {
        val MEMORY_LAST_COMPACTED_AT = longPreferencesKey("memory_last_compacted_at")
        val MEMORY_SEARCH_TOP_K = intPreferencesKey("memory_search_top_k")

        /**
         * The search threshold of every provider but the on-device one. Up to 0.15.0 it was the
         * only key and held the on-device value too; that value was one of another model's scale.
         */
        val MEMORY_SEARCH_THRESHOLD = floatPreferencesKey("memory_search_threshold")
        val MEMORY_SEARCH_THRESHOLD_ON_DEVICE = floatPreferencesKey("memory_search_threshold_on_device")
        val MEMORY_RECENCY_HALF_LIFE_DAYS = intPreferencesKey("memory_recency_half_life_days")
        val MEMORY_SUMMARY_DEFAULT_LIMIT = intPreferencesKey("memory_summary_default_limit")
        val ACTIVE_EMBEDDING_PROVIDER_ID = stringPreferencesKey("active_embedding_provider_id")
        val LAST_REEMBED_PROVIDER_ID = stringPreferencesKey("last_reembed_provider_id")
        val AUTO_EXTRACT_ENABLED = booleanPreferencesKey("auto_extract_enabled")
        val MEMORY_MODEL_ANSWERS = stringPreferencesKey("memory_model_answers")
        val MEMORY_COMPACTION_ENABLED = booleanPreferencesKey("memory_compaction_enabled")
        val MEMORY_COMPACTION_AGE_DAYS = intPreferencesKey("memory_compaction_age_days")
        val MAX_MEMORY_CHUNKS = intPreferencesKey("max_memory_chunks")
        val VERBOSE_MEMORY_LOGGING_ENABLED = booleanPreferencesKey("verbose_memory_logging_enabled")
        val CHAT_HISTORY_COMPRESSION_ENABLED = booleanPreferencesKey("chat_history_compression_enabled")
        val CHAT_HISTORY_COMPRESSION_THRESHOLD_TOKENS = intPreferencesKey("chat_history_compression_threshold_tokens")
        val CHAT_HISTORY_LIVE_WINDOW_SIZE = intPreferencesKey("chat_history_live_window_size")
    }

    override val memoryLastCompactedAt: Flow<Long> = dataStore.preferencesOrEmpty()
        .map { preferences ->
            preferences[Keys.MEMORY_LAST_COMPACTED_AT] ?: 0L
        }

    override suspend fun setMemoryLastCompactedAt(millis: Long) {
        dataStore.edit { preferences ->
            preferences[Keys.MEMORY_LAST_COMPACTED_AT] = millis
        }
    }

    override val memorySearchTopK: Flow<Int> = dataStore.preferencesOrEmpty()
        .map { preferences ->
            preferences[Keys.MEMORY_SEARCH_TOP_K]
                ?: SettingsDefaults.MEMORY_SEARCH_TOP_K_DEFAULT
        }

    override suspend fun setMemorySearchTopK(topK: Int) {
        dataStore.edit { preferences ->
            preferences[Keys.MEMORY_SEARCH_TOP_K] = topK
        }
    }

    override fun memorySearchThreshold(providerId: String): Flow<Float?> = dataStore.preferencesOrEmpty()
        .map { preferences -> preferences[searchThresholdKey(providerId)] }

    override suspend fun setMemorySearchThreshold(providerId: String, threshold: Float) {
        dataStore.edit { preferences ->
            preferences[searchThresholdKey(providerId)] = threshold
        }
    }

    private fun searchThresholdKey(providerId: String): Preferences.Key<Float> =
        if (providerId == EmbeddingProvider.ID_MUSE) {
            Keys.MEMORY_SEARCH_THRESHOLD_ON_DEVICE
        } else {
            Keys.MEMORY_SEARCH_THRESHOLD
        }

    override val memoryRecencyHalfLifeDays: Flow<Int> = dataStore.preferencesOrEmpty()
        .map { preferences ->
            preferences[Keys.MEMORY_RECENCY_HALF_LIFE_DAYS]
                ?: SettingsDefaults.MEMORY_RECENCY_HALF_LIFE_DAYS_DEFAULT
        }

    override suspend fun setMemoryRecencyHalfLifeDays(days: Int) {
        dataStore.edit { preferences ->
            preferences[Keys.MEMORY_RECENCY_HALF_LIFE_DAYS] = days
        }
    }

    override val memorySummaryDefaultLimit: Flow<Int> = dataStore.preferencesOrEmpty()
        .map { preferences ->
            preferences[Keys.MEMORY_SUMMARY_DEFAULT_LIMIT]
                ?: SettingsDefaults.MEMORY_SUMMARY_DEFAULT_LIMIT_DEFAULT
        }

    override suspend fun setMemorySummaryDefaultLimit(limit: Int) {
        dataStore.edit { preferences ->
            preferences[Keys.MEMORY_SUMMARY_DEFAULT_LIMIT] = limit
        }
    }

    override val activeEmbeddingProviderId: Flow<String> = dataStore.preferencesOrEmpty()
        .map { preferences ->
            currentProviderId(preferences[Keys.ACTIVE_EMBEDDING_PROVIDER_ID])
                ?: SettingsDefaults.ACTIVE_EMBEDDING_PROVIDER_ID_DEFAULT
        }

    override suspend fun setActiveEmbeddingProviderId(id: String) {
        dataStore.edit { preferences ->
            // First provider switch ever: capture the provider the stored
            // vectors were created with, so the re-embed reminder banner can
            // compare it against the new active id. Done inside the same edit
            // so the capture and the switch land atomically.
            if (preferences[Keys.LAST_REEMBED_PROVIDER_ID] == null) {
                preferences[Keys.LAST_REEMBED_PROVIDER_ID] =
                    preferences[Keys.ACTIVE_EMBEDDING_PROVIDER_ID]
                        ?: SettingsDefaults.ACTIVE_EMBEDDING_PROVIDER_ID_DEFAULT
            }
            preferences[Keys.ACTIVE_EMBEDDING_PROVIDER_ID] = id
        }
    }

    override val lastReembedProviderId: Flow<String?> = dataStore.preferencesOrEmpty()
        .map { preferences -> currentProviderId(preferences[Keys.LAST_REEMBED_PROVIDER_ID]) }

    override suspend fun setLastReembedProviderId(id: String) {
        dataStore.edit { preferences ->
            preferences[Keys.LAST_REEMBED_PROVIDER_ID] = id
        }
    }

    /**
     * [stored] as the id a provider has today. Up to 0.15.0 the on-device provider was called
     * [REPLACED_ON_DEVICE_PROVIDER_ID]; whoever chose it chose the on-device one, and a restored
     * backup of such an install brings the id back.
     */
    private fun currentProviderId(stored: String?): String? =
        if (stored == REPLACED_ON_DEVICE_PROVIDER_ID) EmbeddingProvider.ID_MUSE else stored

    override val autoExtractEnabled: Flow<Boolean> = dataStore.preferencesOrEmpty()
        .map { preferences ->
            preferences[Keys.AUTO_EXTRACT_ENABLED] ?: SettingsDefaults.AUTO_EXTRACT_ENABLED_DEFAULT
        }

    override suspend fun setAutoExtractEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[Keys.AUTO_EXTRACT_ENABLED] = enabled
            if (enabled) preferences.remove(Keys.MEMORY_MODEL_ANSWERS)
        }
    }

    override val memoryModelAnswers: Flow<MemoryModelAnswers?> = dataStore.preferencesOrEmpty()
        .map { preferences -> decodeAnswers(preferences[Keys.MEMORY_MODEL_ANSWERS]) }

    override suspend fun replaceMemoryModelAnswers(
        previous: MemoryModelAnswers?,
        answers: MemoryModelAnswers,
    ): Boolean {
        var replaced = false
        dataStore.edit { preferences ->
            replaced = decodeAnswers(preferences[Keys.MEMORY_MODEL_ANSWERS]) == previous
            if (replaced) preferences[Keys.MEMORY_MODEL_ANSWERS] = encodeAnswers(answers)
        }
        return replaced
    }

    override val memoryCompactionEnabled: Flow<Boolean> = dataStore.preferencesOrEmpty()
        .map { preferences ->
            preferences[Keys.MEMORY_COMPACTION_ENABLED]
                ?: SettingsDefaults.MEMORY_COMPACTION_ENABLED_DEFAULT
        }

    override suspend fun setMemoryCompactionEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[Keys.MEMORY_COMPACTION_ENABLED] = enabled
        }
    }

    override val memoryCompactionAgeDays: Flow<Int> = dataStore.preferencesOrEmpty()
        .map { preferences ->
            preferences[Keys.MEMORY_COMPACTION_AGE_DAYS]
                ?: SettingsDefaults.MEMORY_COMPACTION_AGE_DAYS_DEFAULT
        }

    override suspend fun setMemoryCompactionAgeDays(days: Int) {
        dataStore.edit { preferences ->
            preferences[Keys.MEMORY_COMPACTION_AGE_DAYS] = days
        }
    }

    override val maxMemoryChunks: Flow<Int> = dataStore.preferencesOrEmpty()
        .map { preferences ->
            preferences[Keys.MAX_MEMORY_CHUNKS]
                ?: SettingsDefaults.MAX_MEMORY_CHUNKS_DEFAULT
        }

    override suspend fun setMaxMemoryChunks(limit: Int) {
        dataStore.edit { preferences ->
            preferences[Keys.MAX_MEMORY_CHUNKS] = limit
        }
    }

    override val verboseMemoryLoggingEnabled: Flow<Boolean> = dataStore.preferencesOrEmpty()
        .map { preferences ->
            preferences[Keys.VERBOSE_MEMORY_LOGGING_ENABLED]
                ?: SettingsDefaults.VERBOSE_MEMORY_LOGGING_ENABLED_DEFAULT
        }

    override suspend fun setVerboseMemoryLoggingEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[Keys.VERBOSE_MEMORY_LOGGING_ENABLED] = enabled
        }
    }

    override val chatHistoryCompressionEnabled: Flow<Boolean> = dataStore.preferencesOrEmpty()
        .map { preferences ->
            preferences[Keys.CHAT_HISTORY_COMPRESSION_ENABLED]
                ?: SettingsDefaults.CHAT_HISTORY_COMPRESSION_ENABLED_DEFAULT
        }

    override suspend fun setChatHistoryCompressionEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[Keys.CHAT_HISTORY_COMPRESSION_ENABLED] = enabled
        }
    }

    override val chatHistoryCompressionThresholdTokens: Flow<Int> = dataStore.preferencesOrEmpty()
        .map { preferences ->
            preferences[Keys.CHAT_HISTORY_COMPRESSION_THRESHOLD_TOKENS]
                ?: SettingsDefaults.CHAT_HISTORY_COMPRESSION_THRESHOLD_TOKENS_DEFAULT
        }

    override suspend fun setChatHistoryCompressionThresholdTokens(tokens: Int) {
        dataStore.edit { preferences ->
            preferences[Keys.CHAT_HISTORY_COMPRESSION_THRESHOLD_TOKENS] = tokens
        }
    }

    override val chatHistoryLiveWindowSize: Flow<Int> = dataStore.preferencesOrEmpty()
        .map { preferences ->
            preferences[Keys.CHAT_HISTORY_LIVE_WINDOW_SIZE]
                ?: SettingsDefaults.CHAT_HISTORY_LIVE_WINDOW_DEFAULT
        }

    override suspend fun setChatHistoryLiveWindowSize(size: Int) {
        dataStore.edit { preferences ->
            preferences[Keys.CHAT_HISTORY_LIVE_WINDOW_SIZE] = size
        }
    }

    /**
     * Writes every recommended default of this section into [preferences], as part of the one atomic
     * edit of "Reset all settings": memory tuning, extraction, compaction, verbose logging and
     * chat-history compression.
     *
     * @param preferences The preferences being edited by the reset.
     */
    internal fun writeRecommendedDefaults(preferences: MutablePreferences) {
        preferences[Keys.MEMORY_SUMMARY_DEFAULT_LIMIT] = SettingsDefaults.MEMORY_SUMMARY_DEFAULT_LIMIT_DEFAULT
        preferences[Keys.MEMORY_SEARCH_TOP_K] = SettingsDefaults.MEMORY_SEARCH_TOP_K_DEFAULT
        // Without a value of the user's the search takes the default of the provider's scale.
        preferences.remove(Keys.MEMORY_SEARCH_THRESHOLD)
        preferences.remove(Keys.MEMORY_SEARCH_THRESHOLD_ON_DEVICE)
        preferences[Keys.MEMORY_RECENCY_HALF_LIFE_DAYS] = SettingsDefaults.MEMORY_RECENCY_HALF_LIFE_DAYS_DEFAULT
        preferences[Keys.MEMORY_COMPACTION_ENABLED] = SettingsDefaults.MEMORY_COMPACTION_ENABLED_DEFAULT
        preferences[Keys.MEMORY_COMPACTION_AGE_DAYS] = SettingsDefaults.MEMORY_COMPACTION_AGE_DAYS_DEFAULT
        preferences[Keys.MAX_MEMORY_CHUNKS] = SettingsDefaults.MAX_MEMORY_CHUNKS_DEFAULT
        preferences[Keys.AUTO_EXTRACT_ENABLED] = SettingsDefaults.AUTO_EXTRACT_ENABLED_DEFAULT
        preferences[Keys.VERBOSE_MEMORY_LOGGING_ENABLED] = SettingsDefaults.VERBOSE_MEMORY_LOGGING_ENABLED_DEFAULT
        preferences[Keys.CHAT_HISTORY_COMPRESSION_ENABLED] = SettingsDefaults.CHAT_HISTORY_COMPRESSION_ENABLED_DEFAULT
        preferences[Keys.CHAT_HISTORY_COMPRESSION_THRESHOLD_TOKENS] =
            SettingsDefaults.CHAT_HISTORY_COMPRESSION_THRESHOLD_TOKENS_DEFAULT
        preferences[Keys.CHAT_HISTORY_LIVE_WINDOW_SIZE] = SettingsDefaults.CHAT_HISTORY_LIVE_WINDOW_DEFAULT
    }

    private fun encodeAnswers(answers: MemoryModelAnswers): String = JSONObject()
        .put(ANSWERS_PATH, answers.subject.modelPath)
        .put(ANSWERS_SIZE, answers.subject.fileSizeBytes)
        .put(ANSWERS_MODIFIED_AT, answers.subject.fileModifiedAtMs)
        .put(ANSWERS_QUESTIONS, answers.subject.questionsHash)
        .put(ANSWERS_RIGHT, JSONArray(answers.right))
        .toString()

    /** A record that cannot be read holds no answers: the model is asked again. */
    private fun decodeAnswers(raw: String?): MemoryModelAnswers? {
        if (raw == null) return null
        return try {
            val json = JSONObject(raw)
            val right = json.getJSONArray(ANSWERS_RIGHT)
            MemoryModelAnswers(
                subject = MemoryModelAnswers.Subject(
                    modelPath = json.getString(ANSWERS_PATH),
                    fileSizeBytes = json.getLong(ANSWERS_SIZE),
                    fileModifiedAtMs = json.getLong(ANSWERS_MODIFIED_AT),
                    questionsHash = json.getInt(ANSWERS_QUESTIONS),
                ),
                right = List(right.length(), right::getBoolean),
            )
        } catch (e: JSONException) {
            Timber.w(e, "Stored memory model answers are unreadable; the model will be asked again")
            null
        }
    }

    private companion object {
        /** The on-device provider's id up to 0.15.0. */
        const val REPLACED_ON_DEVICE_PROVIDER_ID = "use"

        const val ANSWERS_PATH = "path"
        const val ANSWERS_SIZE = "size"
        const val ANSWERS_MODIFIED_AT = "modifiedAt"
        const val ANSWERS_QUESTIONS = "questions"
        const val ANSWERS_RIGHT = "right"
    }
}
