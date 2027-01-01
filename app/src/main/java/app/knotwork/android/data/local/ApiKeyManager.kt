package app.knotwork.android.data.local

import android.content.Context
import app.knotwork.android.data.backup.BackedUpSecrets
import app.knotwork.android.data.local.crypto.AeadCipher
import app.knotwork.android.data.local.crypto.KeystoreBackedPrefsStore
import app.knotwork.android.data.local.crypto.SecureValueUnreadableException
import app.knotwork.android.domain.constants.SettingsDefaults
import app.knotwork.android.domain.models.CloudProvider
import app.knotwork.android.domain.repositories.ApiKeyRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Concrete implementation of [ApiKeyRepository] that securely stores API keys
 * in a [KeystoreBackedPrefsStore] — values encrypted with AES-GCM under a
 * dedicated, non-exportable Android Keystore key.
 *
 * **Recovery semantics — deliberately different from [EncryptedDbPassphraseProvider].**
 * A stored value that can never be decrypted again (the Keystore key was lost during a
 * backup/restore, the blob does not authenticate) is treated as absent: the entry is removed
 * and the getter returns `null`. That is safe here because API keys are user-re-enterable —
 * the worst outcome is the user pasting their keys again. A Keystore failure that may pass
 * removes nothing: the getter returns `null` for now and the next access reads the entry
 * again, so a key stored intact survives a busy Keystore. The database passphrase provider
 * never drops its secret on any failure: it cannot be re-derived, and destroying it would
 * render the encrypted database permanently unreadable.
 *
 * Earlier releases kept the keys in `EncryptedSharedPreferences` (deprecated upstream and
 * removed from this project without a data migration, as permitted by the pre-release storage
 * policy); a leftover legacy file is ignored — previously stored keys simply have to be
 * re-entered once.
 *
 * @param context The application context used to create the shared preferences.
 * @param cipher The AEAD boundary used to protect the stored values.
 */
@Singleton
class ApiKeyManager @Inject constructor(@ApplicationContext context: Context, cipher: AeadCipher) :
    ApiKeyRepository,
    BackedUpSecrets {

    private val store = KeystoreBackedPrefsStore(
        context = context,
        prefsName = PREFS_NAME,
        keyAlias = KEY_ALIAS,
        cipher = cipher,
    )

    /**
     * One observable per stored entry, keyed by entry name and created on first access from
     * the stored value, so a write through one reader is seen by every other reader of the
     * same entry.
     */
    private val entries = ConcurrentHashMap<String, MutableStateFlow<String?>>()

    /**
     * Entries whose last read failed in a way that may pass. Each is read again on its next
     * access ([entry]) until a read settles, and a write settles it too.
     */
    private val unreadForNow: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val ollamaContextFlow by lazy {
        MutableStateFlow(
            readOrNull(OLLAMA_CONTEXT_ENTRY)?.toIntOrNull() ?: SettingsDefaults.OLLAMA_CONTEXT_WINDOW_DEFAULT,
        )
    }

    override val storeName: String = PREFS_NAME

    /** Each provider's chosen model and server address, and the Ollama context window — not secrets. */
    override suspend fun alwaysEntries(): Map<String, String> = buildMap {
        CloudProvider.entries.forEach { provider ->
            listOf(modelEntry(provider), baseUrlEntry(provider)).forEach { name ->
                peek(name)?.let { put(name, it) }
            }
        }
        peek(OLLAMA_CONTEXT_ENTRY)?.let { put(OLLAMA_CONTEXT_ENTRY, it) }
    }

    /** Each provider's API key. */
    override suspend fun secretEntries(): Map<String, String> = buildMap {
        CloudProvider.entries.forEach { provider ->
            peek(apiKeyEntry(provider))?.let { put(apiKeyEntry(provider), it) }
        }
    }

    /**
     * Reads an entry for a backup without the recovery policy of [readOrNull]: an entry the Keystore cannot
     * decrypt for now is left out of the backup and left in place, never dropped because a backup ran.
     */
    private fun peek(name: String): String? = entries[name]?.value ?: try {
        store.getString(name)
    } catch (e: SecureValueUnreadableException) {
        Timber.w(e, "Stored API-key entry '%s' left out of a backup: unreadable for now.", name)
        null
    }

    /**
     * Each provider's model and server address and the Ollama context window; each provider's API key only
     * with [secrets]. Written synchronously: the restore's own copy is destroyed right after.
     */
    override suspend fun restore(entries: Map<String, String>, secrets: Boolean): Int {
        var written = 0
        CloudProvider.entries.forEach { provider ->
            val names = listOf(modelEntry(provider), baseUrlEntry(provider)) +
                listOfNotNull(apiKeyEntry(provider).takeIf { secrets })
            names.forEach { name ->
                entries[name]?.let {
                    store.putString(name, it, synchronous = true)
                    entry(name).value = it
                    written++
                }
            }
        }
        entries[OLLAMA_CONTEXT_ENTRY]?.toIntOrNull()?.let {
            store.putString(OLLAMA_CONTEXT_ENTRY, it.toString(), synchronous = true)
            ollamaContextFlow.value = it
            written++
        }
        return written
    }

    override fun getApiKey(provider: CloudProvider): Flow<String?> = entry(apiKeyEntry(provider)).asStateFlow()

    override suspend fun setApiKey(provider: CloudProvider, key: String?) = write(apiKeyEntry(provider), key)

    override fun getModel(provider: CloudProvider): Flow<String?> = entry(modelEntry(provider)).asStateFlow()

    override suspend fun setModel(provider: CloudProvider, model: String?) = write(modelEntry(provider), model)

    override fun getBaseUrl(provider: CloudProvider): Flow<String?> = entry(baseUrlEntry(provider)).asStateFlow()

    override suspend fun setBaseUrl(provider: CloudProvider, url: String?) = write(baseUrlEntry(provider), url)

    override fun getOllamaContextWindowSize(): Flow<Int> = ollamaContextFlow.asStateFlow()

    override suspend fun setOllamaContextWindowSize(size: Int) {
        store.putString(OLLAMA_CONTEXT_ENTRY, size.toString(), synchronous = false)
        ollamaContextFlow.value = size
    }

    /**
     * The observable of the entry [name], seeded from the store the first time it is asked for.
     * While the entry's last read failed in a way that may pass, every access reads it again and
     * publishes what a settled read finds.
     */
    private fun entry(name: String): MutableStateFlow<String?> {
        val flow = entries.computeIfAbsent(name) { MutableStateFlow(readOrNull(it)) }
        if (name in unreadForNow) {
            val value = readOrNull(name)
            if (name !in unreadForNow) flow.value = value
        }
        return flow
    }

    /** Persists [value] under [name] (removing the entry for `null`) and publishes it. */
    private fun write(name: String, value: String?) {
        saveString(name, value)
        entry(name).value = value
        // The value just written is the answer: a read that failed before it — or while [entry]
        // first seeded the observable — has nothing left to recover.
        unreadForNow -= name
    }

    /**
     * Reads a stored value, applying the re-enterable-secret recovery policy: an entry that can
     * never be decrypted again is dropped and reported as absent; one the Keystore cannot open
     * for now is kept, reported as absent and marked to be read again ([unreadForNow]). Neither
     * propagates the error.
     */
    private fun readOrNull(key: String): String? = try {
        store.getString(key).also { unreadForNow -= key }
    } catch (e: SecureValueUnreadableException) {
        if (e.permanent) {
            Timber.e(e, "Stored API-key entry '%s' can never be read again; treating it as unset.", key)
            unreadForNow -= key
            store.remove(key)
        } else {
            Timber.w(e, "Stored API-key entry '%s' is unreadable for now; keeping it to read again.", key)
            unreadForNow += key
        }
        null
    }

    private fun saveString(key: String, value: String?) {
        if (value == null) {
            store.remove(key)
        } else {
            store.putString(key, value, synchronous = false)
        }
    }

    private companion object {
        /** Name of the [KeystoreBackedPrefsStore] preferences file holding the API keys. */
        const val PREFS_NAME = BackedUpSecrets.API_KEYS_STORE

        /** Android Keystore alias of the AEAD key dedicated to the API-key store. */
        const val KEY_ALIAS = "knotwork.api_keys"

        /** Entry holding the Ollama context window, the one slot that is not per provider. */
        const val OLLAMA_CONTEXT_ENTRY = "ollama_context"

        /**
         * Entry names are derived from the provider's wire id, which can never change either.
         * Every name shipped before the store was keyed by provider already had this shape
         * (`openai_api_key`, `deepseek_model`, `ollama_base_url`, …), so the derivation reads
         * existing installs' values without a migration; `ApiKeyManagerTest` pins the shipped
         * names.
         */
        fun apiKeyEntry(provider: CloudProvider): String = "${provider.id}_api_key"

        /** Entry name of [provider]'s chosen model id. */
        fun modelEntry(provider: CloudProvider): String = "${provider.id}_model"

        /** Entry name of [provider]'s server address. */
        fun baseUrlEntry(provider: CloudProvider): String = "${provider.id}_base_url"
    }
}
