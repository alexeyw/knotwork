package app.knotwork.android.presentation.ui.settings.usage

import androidx.lifecycle.viewModelScope
import app.knotwork.android.R
import app.knotwork.android.domain.models.OnboardingJourney
import app.knotwork.android.domain.models.PipelineRunStatus
import app.knotwork.android.domain.models.PipelineRunTally
import app.knotwork.android.domain.models.UsageTelemetrySummary
import app.knotwork.android.domain.repositories.PipelineRepository
import app.knotwork.android.domain.repositories.SettingsRepository
import app.knotwork.android.domain.repositories.UsageTelemetryRepository
import app.knotwork.android.domain.usecases.BuildUsageTelemetryExportUseCase
import app.knotwork.android.presentation.state.TransientMessageRelay
import app.knotwork.android.presentation.ui.common.FakePickedDocument
import app.knotwork.android.presentation.ui.common.UiText
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Verifies the [UsageTelemetryViewModel] state aggregation, opt-in, export and reset wiring. */
class UsageTelemetryViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    private lateinit var usageTelemetry: UsageTelemetryRepository
    private lateinit var settingsRepository: SettingsRepository
    private lateinit var pipelineRepository: PipelineRepository
    private lateinit var viewModel: UsageTelemetryViewModel
    private val relay = TransientMessageRelay()

    private val summary = UsageTelemetrySummary(
        runsByPipeline = listOf(PipelineRunTally("pipe-1", 3)),
        runsByOutcome = mapOf(PipelineRunStatus.COMPLETED to 3),
        triggerFiresByKind = mapOf("CHARGING" to 2),
        activeDays = 1,
        firstActiveDay = "2026-06-25",
        lastActiveDay = "2026-06-25",
        onboarding = OnboardingJourney.EMPTY,
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        usageTelemetry = mockk(relaxed = true)
        settingsRepository = mockk(relaxed = true)
        pipelineRepository = mockk()
        every { usageTelemetry.summary } returns flowOf(summary)
        coEvery { usageTelemetry.currentSummary() } returns summary
        every { settingsRepository.usageTelemetryEnabled } returns flowOf(true)
        every { pipelineRepository.observePipelineNames() } returns flowOf(mapOf("pipe-1" to "Daily digest"))
        viewModel = createViewModel()
    }

    private fun createViewModel() = UsageTelemetryViewModel(
        usageTelemetry = usageTelemetry,
        privacySettings = settingsRepository,
        pipelineRepository = pipelineRepository,
        buildExport = BuildUsageTelemetryExportUseCase(),
        messageRelay = relay,
        ioDispatcher = testDispatcher,
    )

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `given sources when observed then uiState combines summary, opt-in and pipeline names`() = runTest {
        val state = viewModel.uiState.first { !it.loading }

        assertTrue(state.recordingEnabled)
        assertEquals(3, state.summary.totalRuns)
        assertEquals("Daily digest", state.pipelineNames["pipe-1"])
    }

    @Test
    fun `given a toggle when set then the opt-in is persisted`() = runTest {
        viewModel.setRecordingEnabled(false)
        advanceUntilIdle()

        coVerify(exactly = 1) { settingsRepository.setUsageTelemetryEnabled(false) }
    }

    @Test
    fun `given reset when invoked then the repository clears the statistics`() = runTest {
        viewModel.reset()
        advanceUntilIdle()

        coVerify(exactly = 1) { usageTelemetry.reset() }
    }

    @Test
    fun `given share when invoked then a populated text export is emitted`() = runTest {
        // Keep a subscriber alive so the stateIn value stays hot, then await it.
        backgroundScope.launch { viewModel.uiState.collect {} }
        viewModel.uiState.first { !it.loading }

        // Capture the one-shot event with a subscriber registered before the emit.
        val event = async { viewModel.events.first() }
        runCurrent()
        viewModel.shareAsText()

        val text = (event.await() as UsageTelemetryEvent.ShareText).text
        assertTrue(text.contains("Daily digest: 3"))
        assertTrue(text.contains("stored only on this device"))
    }

    @Test
    fun `given a picked document when saved then the statistics are written and nothing is said`() = runTest {
        val messages = collectMessages()
        val picked = FakePickedDocument()

        viewModel.writeJsonExport(picked)
        advanceUntilIdle()

        assertTrue(picked.bytes.toString(Charsets.UTF_8).contains("Daily digest"))
        assertTrue("the picked stream must be closed", picked.stream.closed)
        assertFalse(picked.deleteAsked)
        assertEquals(emptyList<UiText>(), messages)
    }

    @Test
    fun `given the screen has read nothing yet when saved then the file holds the statistics, not zeroes`() = runTest {
        // A process death while the picker was open: the new view model gets the document
        // before its first read.
        every { usageTelemetry.summary } returns MutableSharedFlow()
        viewModel = createViewModel()
        val picked = FakePickedDocument()

        viewModel.writeJsonExport(picked)
        advanceUntilIdle()

        assertTrue(picked.bytes.toString(Charsets.UTF_8).contains("Daily digest"))
    }

    @Test
    fun `given the screen is left while the statistics are read when they come then the file is whole`() = runTest {
        val read = CompletableDeferred<UsageTelemetrySummary>()
        coEvery { usageTelemetry.currentSummary() } coAnswers { read.await() }
        val picked = FakePickedDocument()
        viewModel.writeJsonExport(picked)
        advanceUntilIdle()

        viewModel.viewModelScope.cancel()
        read.complete(summary)
        advanceUntilIdle()

        assertTrue(picked.bytes.toString(Charsets.UTF_8).contains("Daily digest"))
        assertTrue(picked.stream.closed)
    }

    @Test
    fun `given the screen is left while the statistics are read when that fails then the failure is still said`() =
        runTest {
            val read = CompletableDeferred<UsageTelemetrySummary>()
            coEvery { usageTelemetry.currentSummary() } coAnswers { read.await() }
            val messages = collectMessages()
            viewModel.writeJsonExport(FakePickedDocument())
            advanceUntilIdle()

            viewModel.viewModelScope.cancel()
            read.completeExceptionally(IllegalStateException("store closed"))
            advanceUntilIdle()

            assertEquals(listOf(UiText(R.string.settings_usage_export_failed)), messages)
        }

    @Test
    fun `given the statistics cannot be read when saved then the failure is said and no zeroes are written`() =
        runTest {
            coEvery { usageTelemetry.currentSummary() } throws IllegalStateException("store closed")
            val messages = collectMessages()
            val picked = FakePickedDocument()

            viewModel.writeJsonExport(picked)
            advanceUntilIdle()

            assertEquals("", picked.bytes.toString(Charsets.UTF_8))
            assertTrue(picked.deleteAsked)
            assertEquals(listOf(UiText(R.string.settings_usage_export_failed)), messages)
        }

    @Test
    fun `given a document that will not open when saved then it is removed and the failure said`() = runTest {
        val messages = collectMessages()
        val picked = FakePickedDocument(opens = false)

        viewModel.writeJsonExport(picked)
        advanceUntilIdle()

        assertTrue("the empty file the picker created must be removed", picked.deleteAsked)
        assertEquals(listOf(UiText(R.string.settings_usage_export_failed)), messages)
    }

    @Test
    fun `given the write fails and the file stays when saved then its name is said`() = runTest {
        val messages = collectMessages()

        viewModel.writeJsonExport(FakePickedDocument(name = "usage.json", failOnWrite = true, deletes = false))
        advanceUntilIdle()

        assertEquals(listOf(UiText.of(R.string.export_empty_file_left, "usage.json")), messages)
    }

    /** Collects what the app-wide snackbar would say. */
    private fun TestScope.collectMessages(): List<UiText> {
        val messages = mutableListOf<UiText>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { relay.messages.collect { messages.add(it) } }
        return messages
    }
}
