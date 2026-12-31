package app.knotwork.android.domain.services

import app.knotwork.android.domain.constants.DefaultPrompts.MemoryPersonalCheck
import app.knotwork.android.domain.constants.DefaultPrompts.MemoryPersonalCheck.CONTROL_FACTS
import app.knotwork.android.domain.constants.DefaultPrompts.MemoryPersonalCheck.CONTROL_QUESTIONS
import app.knotwork.android.domain.constants.DefaultPrompts.MemoryPersonalCheck.CONTROL_WRONG_LIMIT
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
        mistakenOn { false }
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

    /** A model that gives the wrong answer where [mistaken] says so, and none where it is `null`. */
    private fun mistakenOn(mistaken: (String) -> Boolean?) {
        asked.clear()
        coEvery { personalStatementCheck.saysSomethingPersonal(any()) } answers {
            val message = firstArg<String>()
            asked += message
            mistaken(message)?.let { wrong -> (message in CONTROL_FACTS) != wrong }
        }
    }

    @Test
    fun `given one mistake below the limit in each kind when asked then the model is fit`() = runTest {
        val allowed = CONTROL_QUESTIONS.take(CONTROL_WRONG_LIMIT - 1) + CONTROL_FACTS.take(CONTROL_WRONG_LIMIT - 1)
        mistakenOn { it in allowed }

        assertEquals(true, check.tellsFactsApart())
        assertEquals(CONTROL_QUESTIONS + CONTROL_FACTS, asked)
        assertEquals(true, stored.value?.tellsFactsApart)
    }

    @Test
    fun `given a model that sees a fact in everything when asked then it is unfit and is asked no more`() = runTest {
        mistakenOn { it in CONTROL_QUESTIONS }

        assertEquals(false, check.tellsFactsApart())
        assertEquals(CONTROL_QUESTIONS.take(CONTROL_WRONG_LIMIT), asked)
        assertEquals(false, stored.value?.tellsFactsApart)
    }

    @Test
    fun `given a model that sees a fact in nothing when asked then it is unfit`() = runTest {
        mistakenOn { it in CONTROL_FACTS }

        assertEquals(false, check.tellsFactsApart())
        assertEquals(CONTROL_QUESTIONS + CONTROL_FACTS.take(CONTROL_WRONG_LIMIT), asked)
        assertEquals(false, stored.value?.tellsFactsApart)
    }

    @Test
    fun `given the mistakes come last when asked then they still make the model unfit`() = runTest {
        listOf(CONTROL_QUESTIONS, CONTROL_FACTS).forEach { kind ->
            stored.value = null
            mistakenOn { it in kind.takeLast(CONTROL_WRONG_LIMIT) }

            assertEquals(false, check.tellsFactsApart())
        }
    }

    @Test
    fun `given a model that was asked when the next pass comes then the stored verdict answers`() = runTest {
        listOf(true, false).forEach { fit ->
            stored.value = null
            mistakenOn { !fit }
            check.tellsFactsApart()
            asked.clear()

            assertEquals(fit, check.tellsFactsApart())
            assertEquals(emptyList<String>(), asked)
        }
    }

    @Test
    fun `given another file or other questions when asked then the old verdict does not answer`() = runTest {
        mistakenOn { true }
        check.tellsFactsApart()
        val verdict = checkNotNull(stored.value)
        mistakenOn { false }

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
        listOf(CONTROL_QUESTIONS.last(), CONTROL_FACTS.last()).forEach { failing ->
            mistakenOn { if (it == failing) null else false }

            assertNull(check.tellsFactsApart())
            assertNull(stored.value)
        }

        mistakenOn { false }
        assertEquals(true, check.tellsFactsApart())
    }

    @Test
    fun `given a run loads another model between two questions when asked then there is no verdict`() = runTest {
        mistakenOn {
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
        val messages = CONTROL_QUESTIONS + CONTROL_FACTS

        assertEquals(messages.size, messages.toSet().size)
        assertEquals(emptyList<String>(), messages.filter { it in MemoryPersonalCheck.INSTRUCTION })
        listOf(CONTROL_QUESTIONS, CONTROL_FACTS).forEach { kind ->
            assertTrue(CONTROL_WRONG_LIMIT in 1..kind.size)
            assertTrue("no Russian message in $kind", kind.any { text -> text.any { it in 'а'..'я' } })
            assertTrue("no Spanish message in $kind", kind.any { text -> text.any { it in "¿éáí" } })
        }
    }
}
