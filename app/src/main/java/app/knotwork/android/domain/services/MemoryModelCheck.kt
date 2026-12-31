package app.knotwork.android.domain.services

import app.knotwork.android.domain.constants.DefaultPrompts
import app.knotwork.android.domain.engine.LlmInferenceEngine
import app.knotwork.android.domain.models.MemoryModelVerdict
import app.knotwork.android.domain.repositories.LocalModelRepository
import app.knotwork.android.domain.repositories.MemorySettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

/**
 * Finds out, once per model file, whether the active local model can answer the question
 * memory extraction depends on.
 *
 * [PersonalStatementCheck] keeps ordinary questions out of long-term memory only on a model
 * able to tell them from facts about the user. A small one says "personal" to most of them,
 * and extraction then saves the questions and their answers. So before a model is asked about
 * the user's messages it is asked about
 * [DefaultPrompts.MemoryPersonalCheck.CONTROL_MESSAGES], which say nothing about anyone. A
 * model that takes [DefaultPrompts.MemoryPersonalCheck.CONTROL_WRONG_LIMIT] of them for facts
 * gets no extraction, and Settings → Memory says so.
 *
 * The verdict is stored for the last model asked, with the stamp of its file. A model chosen
 * again after another one is asked again.
 *
 * @property localModelRepository Names the active model and its file.
 * @property llmInferenceEngine Tells whether that model is still the one loaded.
 * @property personalStatementCheck Asks the question, exactly as it is asked about the
 *   user's messages.
 * @property memorySettings Keeps the verdict.
 */
class MemoryModelCheck @Inject constructor(
    private val localModelRepository: LocalModelRepository,
    private val llmInferenceEngine: LlmInferenceEngine,
    private val personalStatementCheck: PersonalStatementCheck,
    private val memorySettings: MemorySettings,
) {

    /**
     * The name of the active model when it is known to take ordinary questions for facts
     * about the user, or `null` when it is not known to.
     */
    val unfitModelName: Flow<String?> =
        combine(localModelRepository.getAllModels(), memorySettings.memoryModelVerdict) { models, verdict ->
            models.firstOrNull { it.isActive }
                ?.takeIf { verdict?.tellsFactsApart == false && verdict.subject == subjectOf(it.path) }
                ?.name
        }.distinctUntilChanged().flowOn(Dispatchers.IO)

    /**
     * Whether the active model, already loaded, tells facts about the user from ordinary
     * questions. Asks it when no stored verdict is about its file; that takes one short
     * model call per control message.
     *
     * @return The verdict, or `null` when there is none: no model is active, a call failed, or
     *   another model was loaded meanwhile. Nothing is stored then, and the next pass asks again.
     */
    suspend fun tellsFactsApart(): Boolean? {
        val model = localModelRepository.getActiveModel() ?: return null
        val subject = withContext(Dispatchers.IO) { subjectOf(model.path) }
        val stored = memorySettings.memoryModelVerdict.first()
        if (stored?.subject == subject) return stored.tellsFactsApart

        val answer = askControlMessages(model.path) ?: return null
        memorySettings.setMemoryModelVerdict(MemoryModelVerdict(subject, answer))
        return answer
    }

    /**
     * Asks about the control messages until the model has been wrong too often.
     *
     * @param modelPath The model the answers must come from. A run may load another one
     *   between two questions.
     * @return Whether the model stayed below the limit, or `null` when a call failed or the
     *   loaded model changed.
     */
    private suspend fun askControlMessages(modelPath: String): Boolean? {
        var wrong = 0
        for (message in DefaultPrompts.MemoryPersonalCheck.CONTROL_MESSAGES) {
            val personal = personalStatementCheck.saysSomethingPersonal(message)
            if (personal == null || llmInferenceEngine.currentModelPath != modelPath) return null
            if (personal) wrong++
            if (wrong == DefaultPrompts.MemoryPersonalCheck.CONTROL_WRONG_LIMIT) return false
        }
        return true
    }

    private fun subjectOf(modelPath: String): MemoryModelVerdict.Subject {
        val file = File(modelPath)
        return MemoryModelVerdict.Subject(modelPath, file.length(), file.lastModified(), QUESTIONS_HASH)
    }

    private companion object {
        val QUESTIONS_HASH: Int = (
            DefaultPrompts.MemoryPersonalCheck.CONTROL_MESSAGES.map(PersonalStatementCheck::prompt) +
                DefaultPrompts.MemoryPersonalCheck.CONTROL_WRONG_LIMIT.toString()
            ).hashCode()
    }
}
