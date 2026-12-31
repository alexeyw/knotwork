package app.knotwork.android.domain.services

import app.knotwork.android.domain.constants.DefaultPrompts.MemoryPersonalCheck
import app.knotwork.android.domain.engine.LlmInferenceEngine
import app.knotwork.android.domain.models.LocalModel
import app.knotwork.android.domain.models.MemoryModelVerdict
import app.knotwork.android.domain.repositories.LocalModelRepository
import app.knotwork.android.domain.repositories.MemorySettings
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Unit tests for [MemoryModelCheck]: which answers make a model unfit, when it is asked
 * again, and when no verdict is reached at all.
 */
class MemoryModelCheckTest {

    @get:Rule
    val folder: TemporaryFolder = TemporaryFolder()

    private val models = MutableStateFlow<List<LocalModel>>(emptyList())
    private val stored = MutableStateFlow<MemoryModelVerdict?>(null)
    private val asked = mutableListOf<String>()
    private var loadedPath: String? = null

    private val personalStatementCheck = mockk<PersonalStatementCheck>()
    private lateinit var check: MemoryModelCheck

    @Before
    fun setup() {
        val repository = mockk<LocalModelRepository>()
        every { repository.getAllModels() } returns models
        coEvery { repository.getActiveModel() } answers { models.value.firstOrNull { it.isActive } }
        val engine = mockk<LlmInferenceEngine>()
        every { engine.currentModelPath } answers { loadedPath }
        val settings = mockk<MemorySettings>()
        every { settings.memoryModelVerdict } returns stored
        coEvery { settings.setMemoryModelVerdict(any()) } answers { stored.value = firstArg() }
        check = MemoryModelCheck(repository, engine, personalStatementCheck, settings)
        activate("small")
        answer { false }
    }

    /** Puts a model file on disk, makes it the active model and loads it. */
    private fun activate(name: String): File {
        val file = File(folder.root, "$name.litertlm").apply { if (!exists()) writeText(name) }
        models.value = listOf(
            LocalModel(id = 2, name = "idle", path = "/idle", size = 1, isActive = false),
            LocalModel(id = 1, name = name, path = file.absolutePath, size = file.length(), isActive = true),
        )
        loadedPath = file.absolutePath
        return file
    }

    /** Answers by the number of the question, counted from one since the last call of this. */
    private fun answer(personal: (Int) -> Boolean?) {
        asked.clear()
        coEvery { personalStatementCheck.saysSomethingPersonal(any()) } answers {
            asked += firstArg<String>()
            personal(asked.size)
        }
    }

    @Test
    fun `given a model one mistake below the limit when asked then it is fit and every question was put`() = runTest {
        answer { it < MemoryPersonalCheck.CONTROL_WRONG_LIMIT }

        assertEquals(true, check.tellsFactsApart())
        assertEquals(MemoryPersonalCheck.CONTROL_MESSAGES, asked)
        assertEquals(true, stored.value?.tellsFactsApart)
    }

    @Test
    fun `given a model at the limit when asked then it is unfit and is asked nothing more`() = runTest {
        answer { true }

        assertEquals(false, check.tellsFactsApart())
        assertEquals(MemoryPersonalCheck.CONTROL_WRONG_LIMIT, asked.size)
        assertEquals(false, stored.value?.tellsFactsApart)
    }

    @Test
    fun `given the mistakes come last when asked then they still make the model unfit`() = runTest {
        val total = MemoryPersonalCheck.CONTROL_MESSAGES.size
        answer { it > total - MemoryPersonalCheck.CONTROL_WRONG_LIMIT }

        assertEquals(false, check.tellsFactsApart())
    }

    @Test
    fun `given a model that was asked when the next pass comes then the stored verdict answers`() = runTest {
        listOf(true, false).forEach { fit ->
            stored.value = null
            answer { !fit }
            check.tellsFactsApart()
            asked.clear()

            assertEquals(fit, check.tellsFactsApart())
            assertEquals(emptyList<String>(), asked)
        }
    }

    @Test
    fun `given another file or other questions when asked then the old verdict does not answer`() = runTest {
        answer { true }
        check.tellsFactsApart()
        val verdict = checkNotNull(stored.value)
        answer { false }

        // The file was replaced under the same name: only another length, then only another time.
        val file = activate("small").apply { appendText(" but newer") }
        assertTrue(file.setLastModified(verdict.subject.fileModifiedAtMs))
        assertEquals(true, check.tellsFactsApart())
        stored.value = verdict.copy(subject = verdict.subject.copy(fileSizeBytes = file.length()))
        assertTrue(file.setLastModified(verdict.subject.fileModifiedAtMs + 60_000))
        assertEquals(true, check.tellsFactsApart())

        // A release changed the questions.
        val current = checkNotNull(stored.value)
        stored.value = MemoryModelVerdict(current.subject.copy(questionsHash = 1), tellsFactsApart = false)
        assertEquals(true, check.tellsFactsApart())

        // The user chose another model.
        stored.value = current.copy(tellsFactsApart = false)
        activate("large")
        assertEquals(true, check.tellsFactsApart())
    }

    @Test
    fun `given a call that failed when asked then there is no verdict and the next pass asks again`() = runTest {
        answer { if (it == 2) null else false }

        assertNull(check.tellsFactsApart())
        assertNull(stored.value)

        answer { false }
        assertEquals(true, check.tellsFactsApart())
    }

    @Test
    fun `given a run loads another model between two questions when asked then there is no verdict`() = runTest {
        answer {
            loadedPath = "/another"
            true
        }

        assertNull(check.tellsFactsApart())
        assertNull(stored.value)
        assertEquals(1, asked.size)
    }

    @Test
    fun `given no active model when asked then there is no verdict`() = runTest {
        models.value = emptyList()

        assertNull(check.tellsFactsApart())
        assertEquals(emptyList<String>(), asked)
    }

    @Test
    fun `given verdicts when the settings ask then only an unfit active model is named`() = runTest {
        assertNull("nothing is known yet", check.unfitModelName.first())

        check.tellsFactsApart()
        assertNull("the model is fit", check.unfitModelName.first())

        stored.value = checkNotNull(stored.value).copy(tellsFactsApart = false)
        assertEquals("small", check.unfitModelName.first())

        activate("large")
        assertNull("the verdict is about another model", check.unfitModelName.first())

        models.value = emptyList()
        assertNull("no model is active", check.unfitModelName.first())
    }

    @Test
    fun `the control messages are distinct, in every shipped language, and not the instruction's examples`() {
        val messages = MemoryPersonalCheck.CONTROL_MESSAGES

        assertEquals(messages.size, messages.toSet().size)
        assertTrue(MemoryPersonalCheck.CONTROL_WRONG_LIMIT in 1..messages.size)
        assertTrue("no Russian message", messages.any { text -> text.any { it in 'а'..'я' } })
        assertTrue("no Spanish message", messages.any { it.startsWith("¿") })
        assertEquals(emptyList<String>(), messages.filter { it in MemoryPersonalCheck.INSTRUCTION })
    }
}
