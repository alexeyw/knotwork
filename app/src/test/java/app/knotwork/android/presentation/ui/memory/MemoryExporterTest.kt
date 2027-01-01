package app.knotwork.android.presentation.ui.memory

import app.knotwork.android.R
import app.knotwork.android.domain.usecases.ExportMemoryBaseUseCase
import app.knotwork.android.presentation.state.TransientMessageRelay
import app.knotwork.android.presentation.ui.common.FakePickedDocument
import app.knotwork.android.presentation.ui.common.UiText
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.OutputStream

/**
 * Unit tests for [MemoryExporter]: a finished export holds the memory and says nothing by itself;
 * a failed one leaves no file, or names it, and is told even to a user who has left the screen.
 */
class MemoryExporterTest {

    private val exportMemoryBase = mockk<ExportMemoryBaseUseCase>()
    private val relay = TransientMessageRelay()

    private fun TestScope.exporter() = MemoryExporter(exportMemoryBase, relay, StandardTestDispatcher(testScheduler))

    /** Collects what the app-wide snackbar would say. */
    private fun TestScope.collectMessages(): List<UiText> {
        val messages = mutableListOf<UiText>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { relay.messages.collect { messages.add(it) } }
        return messages
    }

    /**
     * Lets the export write [text] as the real one does: into the stream, which it closes.
     *
     * @param meanwhile Runs before the first byte.
     */
    private fun exportWrites(text: String, meanwhile: suspend () -> Unit = {}) {
        coEvery { exportMemoryBase(target = any(), ids = null, nowMillis = any()) } coAnswers {
            meanwhile()
            firstArg<OutputStream>().use { it.write(text.toByteArray()) }
            3
        }
    }

    @Test
    fun `given a picked document when exported then it holds the memory and the count is returned`() = runTest {
        exportWrites("the memory")
        val messages = collectMessages()
        val picked = FakePickedDocument()

        assertEquals(3, exporter().exportTo(picked))

        assertEquals("the memory", picked.bytes.toString(Charsets.UTF_8))
        assertTrue("the picked stream must be closed", picked.stream.closed)
        assertFalse(picked.deleteAsked)
        assertEquals(emptyList<UiText>(), messages)
    }

    @Test
    fun `given a document that will not open when exported then it is removed and the failure said`() = runTest {
        exportWrites("the memory")
        val messages = collectMessages()
        val picked = FakePickedDocument(opens = false)

        assertNull(exporter().exportTo(picked))

        assertTrue("the empty file the picker created must be removed", picked.deleteAsked)
        assertEquals(listOf(UiText(R.string.memory_msg_export_error)), messages)
    }

    @Test
    fun `given the write fails when exported then the file is removed and the reason said`() = runTest {
        exportWrites("the memory")
        val messages = collectMessages()
        val picked = FakePickedDocument(failOnWrite = true)

        assertNull(exporter().exportTo(picked))

        assertTrue("an unfinished file must be removed", picked.deleteAsked)
        assertEquals(listOf(UiText.of(R.string.settings_memory_export_failed, "no space left on device")), messages)
    }

    @Test
    fun `given a failure without words when exported then a plain failure is said`() = runTest {
        coEvery { exportMemoryBase(any(), any(), any()) } throws IllegalStateException(" ")
        val messages = collectMessages()

        assertNull(exporter().exportTo(FakePickedDocument()))

        assertEquals(listOf(UiText(R.string.memory_msg_export_error)), messages)
    }

    @Test
    fun `given a file its provider will not delete when not exported then its name is said`() = runTest {
        exportWrites("the memory")
        val messages = collectMessages()

        assertNull(exporter().exportTo(FakePickedDocument(name = "memory.json", opens = false, deletes = false)))

        assertEquals(listOf(UiText.of(R.string.export_empty_file_left, "memory.json")), messages)
    }

    @Test
    fun `given the screen is left during an export when it fails then the failure is still said`() = runTest {
        val read = CompletableDeferred<Unit>()
        exportWrites("the memory") { read.await() }
        val messages = collectMessages()
        val exporter = exporter()
        val exporting = async { exporter.exportTo(FakePickedDocument(failOnWrite = true)) }
        runCurrent()

        launch { exporting.cancelAndJoin() }
        runCurrent()
        read.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertEquals(listOf(UiText.of(R.string.settings_memory_export_failed, "no space left on device")), messages)
    }
}
