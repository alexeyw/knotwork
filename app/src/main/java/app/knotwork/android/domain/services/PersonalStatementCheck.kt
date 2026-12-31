package app.knotwork.android.domain.services

import app.knotwork.android.domain.constants.DefaultPrompts
import app.knotwork.android.domain.engine.LlmInferenceEngine
import app.knotwork.android.domain.engine.NodeInference
import app.knotwork.android.domain.engine.structured.EngineStructuredInferenceClient
import app.knotwork.android.domain.engine.structured.GateResult
import app.knotwork.android.domain.engine.structured.RepairListener
import app.knotwork.android.domain.engine.structured.StructuredOutputGate
import app.knotwork.android.domain.prompt.ChatTranscript
import app.knotwork.android.domain.repositories.MetricsRepository
import app.knotwork.android.domain.repositories.RunSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import timber.log.Timber
import javax.inject.Inject

/**
 * Asks the local model one question before a memory-extraction pass: does a
 * message of the user's say anything about the user.
 *
 * Most conversations hold no such thing, and a local model told to extract facts
 * from one of them saves what it finds anyway — the answer to the question
 * ("The capital of France is Paris"), the request itself ("Asked for the names of
 * three oceans"). Telling it to return an empty list does not stop that, in any
 * wording measured; asking a one-word question first does, on a model able to
 * answer it (the figures are on [DefaultPrompts.MemoryPersonalCheck.INSTRUCTION]).
 *
 * The model is shown one message at a time, and only the user's own: a fact about
 * the user is something the user said, and an assistant's answer is what the model
 * mistakes for one. Shown a whole chat, it often overlooks the one personal message
 * among ordinary questions.
 *
 * The call is made outside a pipeline run, like the extraction it precedes, so it
 * goes through [NodeInference.Unrecorded]: the user's sampler, nothing recorded.
 *
 * Never throws for a model that fails. A reply that is no answer after every repair
 * counts as "no", because a wrong "yes" writes to long-term memory; a call that
 * failed has no answer, and the message can be asked about again. Cancellation
 * propagates.
 *
 * @property llmInferenceEngine Local model the question is asked of.
 * @property structuredOutputGate Validate-and-repair gate holding the reply to one
 *   answer word.
 * @property runSettings Source of the configured repair ceiling
 *   ([RunSettings.structuredOutputMaxRepairs]).
 * @property metricsRepository Sink for the repair-attempt counter, keyed
 *   [METRICS_KEY].
 */
class PersonalStatementCheck @Inject constructor(
    private val llmInferenceEngine: LlmInferenceEngine,
    private val structuredOutputGate: StructuredOutputGate,
    private val runSettings: RunSettings,
    private val metricsRepository: MetricsRepository,
) {

    /**
     * Whether [message] says anything about the user.
     *
     * @param message One message the user wrote.
     * @return `true` when the model says it does; `false` when it says it does not or
     *   gives no answer after every repair, and for a blank message, which is not
     *   worth a model call; `null` when the call failed.
     */
    suspend fun saysSomethingPersonal(message: String): Boolean? {
        if (message.isBlank()) return false
        val maxRepairs = runSettings.structuredOutputMaxRepairs.first()
        val result = try {
            structuredOutputGate.runToken(
                inference = EngineStructuredInferenceClient(llmInferenceEngine, NodeInference.Unrecorded),
                prompt = prompt(message),
                allowed = ANSWERS,
                nodeName = METRICS_KEY,
                maxRepairs = maxRepairs,
                listener = RepairListener { _, _, _ -> metricsRepository.recordStructuredOutputRepair(METRICS_KEY) },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Personal statement check inference failed")
            return null
        }
        return when (result) {
            is GateResult.Success -> result.value == DefaultPrompts.MemoryPersonalCheck.ANSWER_PERSONAL
            is GateResult.Failed -> {
                Timber.tag(TAG).w("Personal statement check gave no answer after %d repairs", result.repairs)
                false
            }
        }
    }

    /** Shared constants and the prompt builder, public so a measurement can send the exact prompt. */
    companion object {
        private const val TAG = "PersonalStatementCheck"

        /**
         * Synthetic key under which the check's structured-output repair attempts are
         * counted in [app.knotwork.android.domain.models.AgentMetrics.repairAttemptsPerNode]
         * (the check is not a pipeline node).
         */
        const val METRICS_KEY: String = "MEMORY_PERSONAL_CHECK"

        private val ANSWERS: Set<String> = setOf(
            DefaultPrompts.MemoryPersonalCheck.ANSWER_PERSONAL,
            DefaultPrompts.MemoryPersonalCheck.ANSWER_TASK,
        )

        /**
         * Builds the full prompt: the instruction, the message as the only entry of a
         * list, and the closing line. The message is rendered through
         * [ChatTranscript.entry], so it can neither open an entry of its own nor answer
         * in the model's place from the first column.
         *
         * @param message One message the user wrote.
         * @return The prompt sent to the model.
         */
        fun prompt(message: String): String = DefaultPrompts.MemoryPersonalCheck.INSTRUCTION +
            "\n\nMessages:\n" + ChatTranscript.entry(prefix = "- ", content = message) +
            "\n\n" + DefaultPrompts.MemoryPersonalCheck.CLOSING
    }
}
