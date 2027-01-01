package app.knotwork.android.domain.services

import app.knotwork.android.domain.models.CloudProvider

/**
 * [ChatSystemRows] with the English values of the resources, for tests that run
 * without resources. A provider is named by its wire id.
 */
object EnglishChatSystemRows : ChatSystemRows {

    override fun toolDenied(toolName: String): String = "Tool '$toolName' denied by user."

    override fun clarificationReplyNotDelivered(): String = REPLY_NOT_DELIVERED

    override fun answerReachedLengthLimit(provider: CloudProvider): String =
        "The answer stopped at its length limit and may be incomplete (${provider.id})."

    /** The English row for a clarification reply that came too late. */
    const val REPLY_NOT_DELIVERED: String =
        "Reply was not delivered — the clarification had already been resolved with a default answer."
}
