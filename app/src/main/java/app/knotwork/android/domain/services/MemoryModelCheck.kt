package app.knotwork.android.domain.services

import app.knotwork.android.domain.constants.DefaultPrompts.MemoryPersonalCheck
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
 * able to tell them from facts about the user. One small model says "personal" to most of
 * them, and extraction then saves the questions and their answers; another never says it, and
 * nothing is ever saved. So before a model is asked about the user's messages it is asked
 * about [MemoryPersonalCheck.CONTROL_QUESTIONS], which say nothing about anyone, and
 * [MemoryPersonalCheck.CONTROL_FACTS]. A model that is wrong
 * [MemoryPersonalCheck.CONTROL_WRONG_LIMIT] times on either gets no extraction, and
 * Settings → Memory says so.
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
     * The name of the active model when it is known not to tell facts about the user from
     * ordinary questions, or `null` when nothing is known against it.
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

        var answer = answersRight(MemoryPersonalCheck.CONTROL_QUESTIONS, personal = false, model.path)
        if (answer == true) answer = answersRight(MemoryPersonalCheck.CONTROL_FACTS, personal = true, model.path)
        if (answer == null) return null
        memorySettings.setMemoryModelVerdict(MemoryModelVerdict(subject, answer))
        return answer
    }

    /**
     * Asks about control messages of one kind until the model has been wrong too often.
     *
     * @param messages The messages to ask about.
     * @param personal The right answer to each: whether they say something about the user.
     * @param modelPath The model the answers must come from. A run may load another one
     *   between two questions.
     * @return Whether the model stayed below the limit, or `null` when a call failed or the
     *   loaded model changed.
     */
    private suspend fun answersRight(messages: List<String>, personal: Boolean, modelPath: String): Boolean? {
        var wrong = 0
        for (message in messages) {
            val answer = personalStatementCheck.saysSomethingPersonal(message)
            if (answer == null || llmInferenceEngine.currentModelPath != modelPath) return null
            if (answer != personal) wrong++
            if (wrong == MemoryPersonalCheck.CONTROL_WRONG_LIMIT) return false
        }
        return true
    }

    private fun subjectOf(modelPath: String): MemoryModelVerdict.Subject {
        val file = File(modelPath)
        return MemoryModelVerdict.Subject(modelPath, file.length(), file.lastModified(), QUESTIONS_HASH)
    }

    private companion object {
        val QUESTIONS_HASH: Int = (
            listOf(MemoryPersonalCheck.CONTROL_QUESTIONS, MemoryPersonalCheck.CONTROL_FACTS)
                .map { messages -> messages.map(PersonalStatementCheck::prompt) } +
                MemoryPersonalCheck.CONTROL_WRONG_LIMIT
            ).hashCode()
    }
}
