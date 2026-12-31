package app.knotwork.android.domain.services

import app.knotwork.android.domain.constants.DefaultPrompts.MemoryPersonalCheck
import app.knotwork.android.domain.engine.LlmInferenceEngine
import app.knotwork.android.domain.models.MemoryModelAnswers
import app.knotwork.android.domain.repositories.LocalModelRepository
import app.knotwork.android.domain.repositories.MemorySettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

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
 * Every answer is stored as it comes, for the last model asked, with the stamp of its file.
 * A pass is cancelled whenever the next reply in its chat finishes, and a model that reasons
 * before it answers can take a minute over one message: the next pass goes on from the first
 * message not asked yet. A model chosen again after another one is asked again.
 *
 * A singleton, so that passes of two chats do not ask the same messages side by side.
 *
 * @property localModelRepository Names the active model and its file.
 * @property llmInferenceEngine Tells whether that model is still the one loaded.
 * @property personalStatementCheck Asks the question, exactly as it is asked about the
 *   user's messages.
 * @property memorySettings Keeps the answers.
 */
@Singleton
class MemoryModelCheck @Inject constructor(
    private val localModelRepository: LocalModelRepository,
    private val llmInferenceEngine: LlmInferenceEngine,
    private val personalStatementCheck: PersonalStatementCheck,
    private val memorySettings: MemorySettings,
) {

    /** Held while a model is asked: a second pass waits and finds the answers stored. */
    private val asking = Mutex()

    /**
     * The name of the active model when it is known not to tell facts about the user from
     * ordinary questions, or `null` when nothing is known against it.
     */
    val unfitModelName: Flow<String?> =
        combine(localModelRepository.getAllModels(), memorySettings.memoryModelAnswers) { models, answers ->
            models.firstOrNull { it.isActive }
                ?.takeIf {
                    answers != null && verdictOn(answers.right) == false && answers.subject == subjectOf(it.path)
                }
                ?.name
        }.distinctUntilChanged().flowOn(Dispatchers.IO)

    /**
     * Whether the active model, already loaded, tells facts about the user from ordinary
     * questions. Asks it what the stored answers about its file leave open; that takes one
     * short model call per control message.
     *
     * @return The verdict, or `null` when there is none yet: no model is active, a call
     *   failed, another model was loaded meanwhile, or the answers were dropped because the
     *   user wants the model asked afresh. The answers stored by then are kept, and the next
     *   pass goes on from them.
     */
    suspend fun tellsFactsApart(): Boolean? = asking.withLock {
        val model = localModelRepository.getActiveModel() ?: return null
        val subject = withContext(Dispatchers.IO) { subjectOf(model.path) }
        var stored = memorySettings.memoryModelAnswers.first()
        var right = stored?.takeIf { it.subject == subject }?.right.orEmpty()
        while (verdictOn(right) == null) {
            right = right + (answersRight(CONTROLS[right.size], model.path) ?: return null)
            val answers = MemoryModelAnswers(subject, right)
            if (!memorySettings.replaceMemoryModelAnswers(stored, answers)) return null
            stored = answers
        }
        verdictOn(right)
    }

    /**
     * Asks about one control message.
     *
     * @param control The message to ask about.
     * @param modelPath The model the answer must come from. A run may load another one
     *   between two messages.
     * @return Whether the answer was right, or `null` when the call failed or the loaded
     *   model changed.
     */
    private suspend fun answersRight(control: Control, modelPath: String): Boolean? {
        val answer = personalStatementCheck.saysSomethingPersonal(control.message)
        if (answer == null || llmInferenceEngine.currentModelPath != modelPath) return null
        return answer == control.personal
    }

    private fun subjectOf(modelPath: String): MemoryModelAnswers.Subject {
        val file = File(modelPath)
        return MemoryModelAnswers.Subject(modelPath, file.length(), file.lastModified(), QUESTIONS_HASH)
    }

    /**
     * @property message What the model is asked about.
     * @property personal The right answer: whether it says something about the user.
     */
    private data class Control(val message: String, val personal: Boolean)

    private companion object {
        /** Every control message in the order it is asked: the questions, then the facts. */
        val CONTROLS: List<Control> =
            MemoryPersonalCheck.CONTROL_QUESTIONS.map { Control(it, personal = false) } +
                MemoryPersonalCheck.CONTROL_FACTS.map { Control(it, personal = true) }

        val QUESTIONS_HASH: Int = (
            CONTROLS.map { PersonalStatementCheck.prompt(it.message) to it.personal } to
                MemoryPersonalCheck.CONTROL_WRONG_LIMIT
            ).hashCode()

        /**
         * What the answers so far say about the model.
         *
         * @param right Whether each answer was right, in the order of [CONTROLS].
         * @return `false` as soon as the model was wrong too often on either kind, `true` when
         *   every message was asked and it was not, `null` while that is open.
         */
        fun verdictOn(right: List<Boolean>): Boolean? {
            val questions = right.take(MemoryPersonalCheck.CONTROL_QUESTIONS.size)
            val facts = right.drop(MemoryPersonalCheck.CONTROL_QUESTIONS.size)
            val unfit = listOf(questions, facts).any { kind ->
                kind.count { !it } >= MemoryPersonalCheck.CONTROL_WRONG_LIMIT
            }
            return if (unfit) {
                false
            } else if (right.size >= CONTROLS.size) {
                true
            } else {
                null
            }
        }
    }
}
