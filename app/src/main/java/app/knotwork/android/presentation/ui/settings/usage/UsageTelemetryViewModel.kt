package app.knotwork.android.presentation.ui.settings.usage

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.knotwork.android.R
import app.knotwork.android.di.IoDispatcher
import app.knotwork.android.domain.repositories.PipelineRepository
import app.knotwork.android.domain.repositories.PrivacySettings
import app.knotwork.android.domain.repositories.UsageTelemetryRepository
import app.knotwork.android.domain.usecases.BuildUsageTelemetryExportUseCase
import app.knotwork.android.presentation.state.TransientMessageRelay
import app.knotwork.android.presentation.ui.common.PickedDocument
import app.knotwork.android.presentation.ui.common.PickedDocumentSave
import app.knotwork.android.presentation.ui.common.UiText
import app.knotwork.android.presentation.ui.common.messageOr
import app.knotwork.android.presentation.ui.common.save
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.inject.Inject

/**
 * ViewModel for the on-device Usage statistics screen (Settings → Privacy).
 *
 * Observes the live [UsageTelemetryRepository.summary], the recording opt-in and
 * the pipeline catalogue (to resolve per-pipeline ids to names), and exposes the
 * voluntary export actions. **No path here makes a network call** — the share /
 * export simply renders the local figures the user already has.
 *
 * @property usageTelemetry Source of the on-device statistics + reset action.
 * @property privacySettings Owns the recording opt-in flag.
 * @property pipelineRepository Resolves `pipelineId → name` for the rows/export.
 * @property buildExport Pure renderer of the text / JSON export documents.
 * @property messageRelay Tells the user about a failed export, on whatever screen they are by then.
 * @property ioDispatcher Carries the JSON export's reading, rendering and writing.
 */
@HiltViewModel
class UsageTelemetryViewModel @Inject constructor(
    private val usageTelemetry: UsageTelemetryRepository,
    private val privacySettings: PrivacySettings,
    private val pipelineRepository: PipelineRepository,
    private val buildExport: BuildUsageTelemetryExportUseCase,
    private val messageRelay: TransientMessageRelay,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : ViewModel() {

    /** Live screen state aggregated from the counters, the opt-in and pipeline names. */
    val uiState: StateFlow<UsageTelemetryUiState> = combine(
        usageTelemetry.summary,
        privacySettings.usageTelemetryEnabled,
        pipelineRepository.observePipelineNames(),
    ) { summary, recordingEnabled, pipelineNames ->
        UsageTelemetryUiState(
            loading = false,
            recordingEnabled = recordingEnabled,
            summary = summary,
            pipelineNames = pipelineNames,
        )
    }
        // A repository read error must not strand the screen on the LOADING
        // spinner: surface a settled, empty state instead.
        .catch { e ->
            Timber.e(e, "Usage-statistics state read failed; showing empty state")
            emit(UsageTelemetryUiState.LOADING.copy(loading = false))
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(SUBSCRIPTION_TIMEOUT_MS), UsageTelemetryUiState.LOADING)

    private val _events = MutableSharedFlow<UsageTelemetryEvent>(extraBufferCapacity = 1)

    /** One-shot events (share the rendered text through the system share sheet). */
    val events: SharedFlow<UsageTelemetryEvent> = _events

    /**
     * Flips the local-recording opt-in.
     *
     * @param enabled `true` to record local usage counters, `false` to stop.
     */
    fun setRecordingEnabled(enabled: Boolean) {
        viewModelScope.launch { privacySettings.setUsageTelemetryEnabled(enabled) }
    }

    /** Renders the current statistics to text and emits a share event. */
    fun shareAsText() {
        val state = uiState.value
        val export = buildExport(state.summary, state.pipelineNames, generatedAtLabel())
        _events.tryEmit(UsageTelemetryEvent.ShareText(export.text))
    }

    /**
     * Renders the statistics to JSON and writes them into [picked], the document the
     * user picked. Once started the save runs to its end, and a failure is told even if the
     * user has left the screen.
     *
     * The statistics are read anew rather than taken from [uiState]: after a process death
     * behind the picker the document arrives before the first read, when that state is all
     * zeroes, and it is all zeroes after a failed read too.
     *
     * @param picked The document the picker created.
     */
    fun writeJsonExport(picked: PickedDocument) {
        viewModelScope.launch {
            withContext(NonCancellable) {
                val outcome = picked.save(ioDispatcher) { stream ->
                    val summary = usageTelemetry.currentSummary()
                    val names = pipelineRepository.observePipelineNames().first()
                    val export = buildExport(summary, names, generatedAtLabel())
                    stream.write(export.json.toByteArray())
                }
                if (outcome is PickedDocumentSave.Failed) {
                    messageRelay.post(outcome.messageOr(UiText(R.string.settings_usage_export_failed)))
                }
            }
        }
    }

    /** Clears every recorded counter, regardless of the recording opt-in. */
    fun reset() {
        viewModelScope.launch { usageTelemetry.reset() }
    }

    /** Device-local "generated at" label for the export header. */
    private fun generatedAtLabel(): String =
        LocalDateTime.now().format(DateTimeFormatter.ofPattern(GENERATED_AT_PATTERN, Locale.getDefault()))

    private companion object {
        const val SUBSCRIPTION_TIMEOUT_MS = 5_000L

        /** Timestamp pattern for the export header; mirrors the string resource. */
        const val GENERATED_AT_PATTERN = "dd MMM yyyy HH:mm"
    }
}
