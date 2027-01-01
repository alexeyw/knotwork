package app.knotwork.android.presentation.ui.settings

import android.content.Context
import app.knotwork.android.R
import app.knotwork.android.domain.models.MemoryExportDocument
import app.knotwork.android.domain.models.MemoryImportStrategy
import app.knotwork.android.domain.usecases.MemoryImportUseCase
import app.knotwork.android.presentation.ui.common.FakePickedDocument
import app.knotwork.android.presentation.ui.memory.MemoryExporter
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.io.InputStream
import kotlin.time.Duration.Companion.seconds

/**
 * Unit tests for [MemorySettingsDelegate] — the memory import and export where a
 * failure meets the user.
 */
class MemorySettingsDelegateTest {

    private val document = MemoryExportDocument(embeddingProviderId = "use", exportedAt = 0L, chunks = emptyList())
    private val state = MutableStateFlow(
        SettingsUiState(
            pendingImport = PendingMemoryImport(document, providerMismatch = false, schemaMismatch = false),
        ),
    )
    private val memoryImport = mockk<MemoryImportUseCase>(relaxed = true)
    private val memoryExporter = mockk<MemoryExporter>()

    /** Echoes the argument of the one-argument failure string, so a test sees what would be shown. */
    private val context = mockk<Context>(relaxed = true) {
        every { getString(R.string.settings_memory_import_failed, *anyVararg()) } answers {
            "Import failed: ${(args[1] as Array<*>).joinToString()}"
        }
        every { getString(R.string.settings_memory_import_failed_generic) } returns "Import failed."
        every { getString(R.string.settings_memory_import_unreadable) } returns "Unreadable."
        every { getString(R.string.settings_memory_export_success, *anyVararg()) } answers {
            "Exported ${(args[1] as Array<*>).joinToString()}."
        }
    }

    private fun TestScope.delegate(screen: CoroutineScope = this) = MemorySettingsDelegate(
        scope = screen,
        state = state,
        appContext = context,
        memorySettings = mockk(relaxed = true),
        memoryRepository = mockk(relaxed = true),
        memorySearchStatsTracker = mockk(relaxed = true),
        embeddingProviders = emptyMap(),
        memoryModelCheck = mockk(relaxed = true),
        clearAllMemoryUseCase = mockk(relaxed = true),
        memoryExporter = memoryExporter,
        memoryImportUseCase = memoryImport,
        reembedAllMemoriesUseCase = mockk(relaxed = true),
        observeEmbeddingProvider = mockk(relaxed = true),
        memoryReembedScheduler = mockk(relaxed = true),
    )

    @Test
    fun `given the store fails while importing then the snackbar does not quote the database`() = runTest {
        // What SQLite says is for the log; the user is told the import did not happen.
        coEvery { memoryImport.import(any(), any()) } throws IllegalStateException("disk I/O error (code 4874)")
        val delegate = delegate()

        delegate.confirmImport(MemoryImportStrategy.Merge)
        advanceUntilIdle()

        val shown = state.value.snackbarMessage.orEmpty()
        assertTrue("a snackbar is shown", shown.isNotBlank())
        assertFalse("database text reached the user: $shown", shown.contains("disk I/O error"))
        assertNull(state.value.pendingImport)
    }

    @Test
    fun `given the store refuses the import then the snackbar says nothing was saved`() = runTest {
        every { context.getString(R.string.settings_memory_import_not_saved) } returns
            "Import failed — nothing was saved."
        coEvery { memoryImport.import(any(), any()) } returns Result.failure(IllegalStateException("disk I/O error"))
        val delegate = delegate()

        delegate.confirmImport(MemoryImportStrategy.Replace)
        advanceUntilIdle()

        assertEquals("Import failed — nothing was saved.", state.value.snackbarMessage)
    }

    @Test
    fun `given the import runs out of memory then the failure is reported, not thrown`() = runTest {
        // A large file's transaction can exhaust the heap; that is a failed import,
        // not a reason to take the app down.
        coEvery { memoryImport.import(any(), any()) } throws OutOfMemoryError("Java heap space")
        val delegate = delegate()

        delegate.confirmImport(MemoryImportStrategy.Replace)
        advanceUntilIdle()

        assertEquals("Import failed.", state.value.snackbarMessage)
    }

    @Test
    fun `given a file that will not open when imported then the snackbar says it could not be read`() = runTest {
        val refusals = listOf<() -> InputStream?>(
            { null },
            { throw FileNotFoundException("open failed: ENOENT") },
            { throw SecurityException("Permission Denial: reading com.example.Provider") },
        )
        val delegate = delegate()
        refusals.forEach { open ->
            state.update { it.copy(snackbarMessage = null) }

            delegate.importMemory(open)

            assertEquals("Unreadable.", shownSnackbar())
        }
    }

    @Test
    fun `given the screen is left while a file opens when imported then its stream is closed`() = runTest {
        val screen = CoroutineScope(StandardTestDispatcher(testScheduler))
        val closed = CompletableDeferred<Unit>()
        val stream = object : ByteArrayInputStream("{}".toByteArray()) {
            override fun close() {
                closed.complete(Unit)
            }
        }

        delegate(screen).importMemory {
            screen.cancel()
            stream
        }
        testScheduler.advanceUntilIdle()

        val wasClosed = withContext(Dispatchers.Default) { withTimeoutOrNull(SHOWN_WITHIN) { closed.await() } }
        assertNotNull("the stream was left open", wasClosed)
    }

    @Test
    fun `given a finished export when memory is exported then the snackbar says how many memories it holds`() =
        runTest {
            val picked = FakePickedDocument()
            coEvery { memoryExporter.exportTo(picked) } returns 7

            delegate().exportMemoryBase(picked)
            advanceUntilIdle()

            assertEquals("Exported 7.", state.value.snackbarMessage)
        }

    @Test
    fun `given a failed export when memory is exported then nothing is added to what the exporter said`() = runTest {
        coEvery { memoryExporter.exportTo(any()) } returns null

        delegate().exportMemoryBase(FakePickedDocument())
        advanceUntilIdle()

        assertNull(state.value.snackbarMessage)
    }

    /** The message shown once the work on the real I/O dispatcher is done. */
    private suspend fun shownSnackbar(): String = withContext(Dispatchers.Default) {
        withTimeoutOrNull(SHOWN_WITHIN) { state.first { it.snackbarMessage != null }.snackbarMessage }
    } ?: "nothing was said"

    private companion object {
        /** Longer than any of these steps takes; spent in full only when nothing is said. */
        val SHOWN_WITHIN = 3.seconds
    }
}
