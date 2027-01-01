package app.knotwork.android.presentation.ui.settings

import android.content.Context
import app.knotwork.android.R
import app.knotwork.android.domain.models.MemoryExportDocument
import app.knotwork.android.domain.models.MemoryImportStrategy
import app.knotwork.android.domain.usecases.ExportMemoryBaseUseCase
import app.knotwork.android.domain.usecases.MemoryImportUseCase
import app.knotwork.android.presentation.ui.common.FakePickedDocument
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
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
    private val memoryExport = mockk<ExportMemoryBaseUseCase>(relaxed = true)

    /** Echoes the argument of the one-argument failure string, so a test sees what would be shown. */
    private val context = mockk<Context>(relaxed = true) {
        every { getString(R.string.settings_memory_import_failed, *anyVararg()) } answers {
            "Import failed: ${(args[1] as Array<*>).joinToString()}"
        }
        every { getString(R.string.settings_memory_import_failed_generic) } returns "Import failed."
        every { getString(R.string.settings_memory_import_unreadable) } returns "Unreadable."
        every { getString(R.string.memory_msg_export_error) } returns "Not exported."
        every { getString(R.string.settings_memory_export_failed, *anyVararg()) } answers {
            "Export failed: ${(args[1] as Array<*>).joinToString()}"
        }
        every { getString(R.string.export_unfinished_file_left, *anyVararg()) } answers {
            "Left: ${(args[1] as Array<*>).joinToString()}"
        }
    }

    private fun TestScope.delegate() = MemorySettingsDelegate(
        scope = this,
        state = state,
        appContext = context,
        memorySettings = mockk(relaxed = true),
        memoryRepository = mockk(relaxed = true),
        memorySearchStatsTracker = mockk(relaxed = true),
        embeddingProviders = emptyMap(),
        memoryModelCheck = mockk(relaxed = true),
        clearAllMemoryUseCase = mockk(relaxed = true),
        exportMemoryBaseUseCase = memoryExport,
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
    fun `given a document that will not open when exported then it is removed and the failure said`() = runTest {
        val picked = FakePickedDocument(opens = false)

        delegate().exportMemoryBase(picked)

        assertEquals("Not exported.", shownSnackbar())
        assertTrue("the empty file the picker created must be removed", picked.deleteAsked)
    }

    @Test
    fun `given the memory cannot be read when exported then the file is removed and the reason said`() = runTest {
        coEvery { memoryExport(any(), any(), any()) } throws IllegalStateException("store closed")
        val picked = FakePickedDocument()

        delegate().exportMemoryBase(picked)

        assertEquals("Export failed: store closed", shownSnackbar())
        assertTrue("the empty file must be removed", picked.deleteAsked)
    }

    @Test
    fun `given a failed export its provider will not delete when told then the file is named`() = runTest {
        delegate().exportMemoryBase(FakePickedDocument(name = "memory-base.json", opens = false, deletes = false))

        assertEquals("Left: memory-base.json", shownSnackbar())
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
