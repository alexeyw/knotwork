package app.knotwork.android.domain.services

import app.knotwork.android.domain.models.CloudProvider

/**
 * The sentences the app writes into a chat's history as `SYSTEM` rows while a run
 * goes on: a tool call the user denied, a clarification reply that arrived too
 * late to be used, a cloud answer that stopped at a length limit.
 *
 * Each row is shown in the chat, written in the interface language at the moment
 * it is saved and then kept as written; a model reading the history reads it in
 * the language of the conversation (decisions §113.14). Rows saved earlier stay as
 * they were. The hidden rows the tool gate records for the model — its
 * observation, its own denial record, a blocked call — are tool results and stay
 * English.
 *
 * The implementation reads string resources, which the domain layer cannot.
 */
interface ChatSystemRows {

    /**
     * The row recording that the user denied a tool call.
     *
     * @param toolName The name of the tool the call was for, as the agent named it.
     * @return The sentence in the interface language.
     */
    fun toolDenied(toolName: String): String

    /**
     * The row recording that the user's clarification reply was not used: the
     * request had already been resolved with its default answer.
     *
     * @return The sentence in the interface language.
     */
    fun clarificationReplyNotDelivered(): String

    /**
     * The row recording that a cloud answer the run used stopped at a length
     * limit, so it may be incomplete.
     *
     * @param provider The provider that stopped the answer.
     * @return The sentence in the interface language, naming the provider as the
     *   settings do.
     */
    fun answerReachedLengthLimit(provider: CloudProvider): String
}
