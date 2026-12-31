package app.knotwork.android.data.local.settings

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import app.knotwork.android.domain.models.MemoryModelAnswers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The answers of the last asked model as [MemorySettingsStore] keeps them, on a real
 * file-backed DataStore: what is written is read back, a record that cannot be read holds no
 * answers, and answers dropped by turning automatic extraction on do not come back.
 */
class MemorySettingsStoreAnswersTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val dataStore = PreferenceDataStoreFactory.create(
        scope = scope,
        produceFile = { tempFolder.root.resolve("memory.preferences_pb") },
    )
    private val store = MemorySettingsStore(dataStore)

    private val answers = MemoryModelAnswers(
        subject = MemoryModelAnswers.Subject(
            modelPath = "/models/small.litertlm",
            fileSizeBytes = 5_000_000_000L,
            fileModifiedAtMs = 1_798_150_256_000L,
            questionsHash = -42,
        ),
        right = listOf(true, false, true),
    )

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `given answers when stored and read then they come back, and later ones replace them`() = runTest {
        assertNull(store.memoryModelAnswers.first())

        assertTrue(store.replaceMemoryModelAnswers(null, answers))
        assertEquals(answers, store.memoryModelAnswers.first())

        val later = answers.copy(right = answers.right + false)
        assertTrue(store.replaceMemoryModelAnswers(answers, later))
        assertEquals(later, store.memoryModelAnswers.first())
    }

    @Test
    fun `given other answers are stored than expected when replaced then nothing is written`() = runTest {
        assertFalse(store.replaceMemoryModelAnswers(answers, answers.copy(right = emptyList())))
        assertNull(store.memoryModelAnswers.first())

        store.replaceMemoryModelAnswers(null, answers)
        listOf(null, answers.copy(right = emptyList())).forEach { expected ->
            assertFalse(store.replaceMemoryModelAnswers(expected, answers.copy(right = listOf(false))))
            assertEquals(answers, store.memoryModelAnswers.first())
        }
    }

    @Test
    fun `given a record that cannot be read when read then it holds no answers and can be replaced`() = runTest {
        listOf("not json", "{}", """{"path":"/models/small.litertlm","right":[true]}""").forEach { raw ->
            dataStore.edit { it[stringPreferencesKey("memory_model_answers")] = raw }

            assertNull(raw, store.memoryModelAnswers.first())
            assertTrue(raw, store.replaceMemoryModelAnswers(null, answers))
            assertEquals(raw, answers, store.memoryModelAnswers.first())
        }
    }

    @Test
    fun `given answers when extraction is turned off and on then only turning it on drops them`() = runTest {
        store.replaceMemoryModelAnswers(null, answers)

        store.setAutoExtractEnabled(false)
        assertEquals(answers, store.memoryModelAnswers.first())

        store.setAutoExtractEnabled(true)
        assertNull(store.memoryModelAnswers.first())
    }
}
