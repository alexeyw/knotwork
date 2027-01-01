package app.knotwork.android.presentation.ui.common

import android.content.Context
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.app.ActivityOptionsCompat
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import app.knotwork.android.domain.models.MemoryStats
import app.knotwork.android.domain.models.UsageTelemetrySummary
import app.knotwork.android.domain.repositories.MemoryHistoryRepository
import app.knotwork.android.domain.repositories.MemoryRepository
import app.knotwork.android.domain.repositories.SettingsRepository
import app.knotwork.android.domain.usecases.BuildUsageTelemetryExportUseCase
import app.knotwork.android.presentation.state.TransientMessageRelay
import app.knotwork.android.presentation.ui.memory.MemoryExporter
import app.knotwork.android.presentation.ui.memory.MemoryScreen
import app.knotwork.android.presentation.ui.memory.MemoryViewModel
import app.knotwork.android.presentation.ui.navigation.AppShellScaffold
import app.knotwork.android.presentation.ui.settings.usage.UsageTelemetryScreen
import app.knotwork.android.presentation.ui.settings.usage.UsageTelemetryViewModel
import app.knotwork.design.theme.KnotworkTheme
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * The two exports that once ended in silence say what became of them: the provider refuses to
 * open the document the user picked and does not say what it holds, so the app leaves it and
 * names it. The view models and the app's shell, whose snackbar tells it, are the real ones, so
 * this holds the whole way from the picker's answer to the words.
 */
@RunWith(RobolectricTestRunner::class)
class RefusedExportScreensTest {

    @get:Rule
    val compose = createComposeRule()

    private val relay = TransientMessageRelay()

    private val settings = mockk<SettingsRepository>(relaxed = true) {
        every { memoryLastCompactedAt } returns flowOf(0L)
        every { usageTelemetryEnabled } returns flowOf(true)
    }

    /** The system's picker: answers every launch with [PICKED]. */
    private object Picker : ActivityResultRegistry(), ActivityResultRegistryOwner {
        override val activityResultRegistry: ActivityResultRegistry get() = this

        override fun <I, O> onLaunch(
            requestCode: Int,
            contract: ActivityResultContract<I, O>,
            input: I,
            options: ActivityOptionsCompat?,
        ) {
            dispatchResult(requestCode, PICKED)
        }
    }

    @Test
    fun `given a refused document when the statistics are saved then the user is told its name`() {
        val viewModel = UsageTelemetryViewModel(
            usageTelemetry = mockk(relaxed = true) {
                every { summary } returns flowOf(UsageTelemetrySummary.EMPTY)
                coEvery { currentSummary() } returns UsageTelemetrySummary.EMPTY
            },
            privacySettings = settings,
            pipelineRepository = mockk { every { observePipelineNames() } returns flowOf(emptyMap()) },
            buildExport = BuildUsageTelemetryExportUseCase(),
            messageRelay = relay,
            ioDispatcher = Dispatchers.Main,
        )
        show { UsageTelemetryScreen(onBack = {}, viewModel = viewModel) }

        compose.onNodeWithText("Export JSON").performScrollTo().performClick()

        compose.onNodeWithText(LEFT).assertIsDisplayed()
    }

    @Test
    fun `given a refused document when the memory is exported then the user is told its name`() {
        val memories = mockk<MemoryRepository>(relaxed = true) {
            coEvery { getAllMemories() } returns emptyList()
            every { observeStats() } returns flowOf(MemoryStats(0, 0L, 0))
        }
        val history = mockk<MemoryHistoryRepository>(relaxed = true) {
            coEvery { getAllHistory() } returns emptyMap()
            coEvery { getPendingUpdates() } returns emptyList()
        }
        val viewModel = MemoryViewModel(
            chatRepository = mockk(relaxed = true),
            memoryRepository = memories,
            memorySettings = settings,
            embeddingProviderResolver = mockk(relaxed = true),
            memoryExporter = MemoryExporter(mockk(relaxed = true), relay, Dispatchers.Main),
            saveMessageToMemoryUseCase = mockk(relaxed = true),
            memoryCompactionUseCase = mockk(relaxed = true),
            estimateCompactionUseCase = mockk(relaxed = true),
            retrieveRelevantMemoryUseCase = mockk(relaxed = true),
            memoryHistoryRepository = history,
        )
        show { MemoryScreen(viewModel = viewModel) }

        compose.runOnIdle { viewModel.requestExportAll() }

        compose.onNodeWithText(LEFT).assertIsDisplayed()
    }

    private fun show(screen: @Composable () -> Unit) {
        val resolver = ApplicationProvider.getApplicationContext<Context>().contentResolver
        shadowOf(resolver).registerOutputStreamSupplier(PICKED) { throw SecurityException("refused") }
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides Picker) {
                KnotworkTheme {
                    AppShellScaffold(rememberNavController(), relay) { screen() }
                }
            }
        }
    }

    private companion object {
        val PICKED: Uri = Uri.parse("content://app.knotwork.test.absent/document/export.json")
        const val LEFT = "Not saved. If the file export.json is empty or incomplete, delete it yourself."
    }
}
