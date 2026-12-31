package app.knotwork.android.data.engine

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.http.client.KoogHttpClient
import ai.koog.prompt.Prompt
import ai.koog.prompt.executor.clients.LLMClient
import ai.koog.prompt.executor.clients.anthropic.AnthropicClientSettings
import ai.koog.prompt.executor.clients.anthropic.AnthropicLLMClient
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.streaming.StreamFrame
import app.knotwork.android.domain.models.CloudProvider
import kotlinx.coroutines.flow.Flow

/**
 * Builds the Koog client of Anthropic: Koog's own, except that an answer may be as long as the
 * model can write, and that it also serves the Claude models Koog has no constant for.
 *
 * Koog's client sends a model under the id its own table holds and refuses a model outside the
 * table before any request is made. The table given here is Koog's with the [ProviderPageModel]s
 * of Anthropic added, each under its own id.
 *
 * Anthropic's API has no default answer length — every request has to name `max_tokens` — and Koog's
 * client names 2048 when its caller names nothing. A model's thinking counts towards the same
 * number, and an answer that reaches it ends normally, with the stop reason `max_tokens`, so a
 * caller takes the first part for the whole. The client built here names the model's own limit
 * ([LLModel.maxOutputTokens]) instead. That costs nothing by itself: only tokens the model
 * writes are billed, and Anthropic's rate limits do not count the number asked for.
 *
 * The limit is set here rather than where a prompt is built because a Cloud node, a structured
 * step and `delegate_task` each build their own, for any provider. The other providers accept a
 * request without the number and apply a default of theirs, and Koog names none for them.
 */
internal object AnthropicClients {

    /** The id each Claude model is sent under: Koog's table and the models it does not name yet. */
    private val modelIds: Map<LLModel, String> = AnthropicClientSettings().modelVersionsMap +
        ProviderPageModel.entries
            .filter { it.provider == CloudProvider.ANTHROPIC }
            .associate { it.model to it.model.id }

    /**
     * Builds the client.
     *
     * @param apiKey The user's Anthropic key.
     * @param http The transport the client runs on.
     * @return The raw, un-retried client.
     */
    fun client(apiKey: String, http: KoogHttpClient.Factory): LLMClient = FullLengthAnswers(apiKey, http)

    /**
     * Koog's client with the answer limit of the model it asks. A limit the caller named is kept.
     *
     * @param apiKey The user's Anthropic key.
     * @param http The transport the client runs on.
     */
    private class FullLengthAnswers(apiKey: String, http: KoogHttpClient.Factory) :
        AnthropicLLMClient(
            apiKey = apiKey,
            settings = AnthropicClientSettings(
                modelVersionsMap = modelIds,
                timeoutConfig = CloudClientTimeouts.CONFIG,
            ),
            httpClientFactory = http,
        ) {

        override suspend fun execute(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Message.Assistant =
            super.execute(prompt.upToLimitOf(model), model, tools)

        override fun executeStreaming(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Flow<StreamFrame> =
            super.executeStreaming(prompt.upToLimitOf(model), model, tools)

        /** This prompt, asking for as many tokens as [model] can write unless it already names a limit. */
        private fun Prompt.upToLimitOf(model: LLModel): Prompt =
            withParams(params.copy(maxTokens = params.maxTokens ?: model.maxOutputTokens?.toInt()))
    }
}
