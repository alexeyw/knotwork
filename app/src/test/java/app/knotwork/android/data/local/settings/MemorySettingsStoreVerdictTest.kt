package app.knotwork.android.data.local.settings

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import app.knotwork.android.domain.models.MemoryModelVerdict
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The verdict on the last asked model as [MemorySettingsStore] keeps it, on a real
 * file-backed DataStore: what is written is read back, a record that cannot be read is no
 * verdict, and turning automatic extraction on forgets it.
 */
class MemorySettingsStoreVerdictTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val dataStore = PreferenceDataStoreFactory.create(
        scope = scope,
        produceFile = { tempFolder.root.resolve("memory.preferences_pb") },
    )
    private val store = MemorySettingsStore(dataStore)

    private val verdict = MemoryModelVerdict(
        subject = MemoryModelVerdict.Subject(
            modelPath = "/models/small.litertlm",
            fileSizeBytes = 5_000_000_000L,
            fileModifiedAtMs = 1_798_150_256_000L,
            questionsHash = -42,
        ),
        tellsFactsApart = false,
    )

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `given a verdict when stored and read then it comes back, and a later one replaces it`() = runTest {
        assertNull(store.memoryModelVerdict.first())

        store.setMemoryModelVerdict(verdict)
        assertEquals(verdict, store.memoryModelVerdict.first())

        store.setMemoryModelVerdict(verdict.copy(tellsFactsApart = true))
        assertEquals(verdict.copy(tellsFactsApart = true), store.memoryModelVerdict.first())
    }

    @Test
    fun `given a record that cannot be read when read then there is no verdict`() = runTest {
        listOf("not json", "{}", """{"path":"/models/small.litertlm"}""").forEach { raw ->
            dataStore.edit { it[stringPreferencesKey("memory_model_verdict")] = raw }

            assertNull(raw, store.memoryModelVerdict.first())
        }
    }

    @Test
    fun `given a verdict when extraction is turned off and on then only turning it on forgets the verdict`() = runTest {
        store.setMemoryModelVerdict(verdict)

        store.setAutoExtractEnabled(false)
        assertEquals(verdict, store.memoryModelVerdict.first())

        store.setAutoExtractEnabled(true)
        assertNull(store.memoryModelVerdict.first())
    }
}
