package app.knotwork.android.data.engine

import ai.koog.prompt.executor.clients.anthropic.AnthropicModels
import ai.koog.prompt.executor.clients.deepseek.DeepSeekModels
import ai.koog.prompt.executor.clients.google.GoogleModels
import ai.koog.prompt.executor.clients.openai.OpenAIModels
import ai.koog.prompt.llm.LLModel
import app.knotwork.android.domain.models.CloudProvider

/**
 * The models the app offers for each hosted provider Koog lists, and each one's default: Koog's
 * own [LLModel] constants and, for a model Koog does not name yet, a [ProviderPageModel].
 *
 * No [LLModel] is built here by hand: a constant carries the capabilities Koog's client routes by
 * (OpenAI's Responses-only models, for one), and a [ProviderPageModel] copies them from one. The
 * id a user saved maps back to its model through [offeredModels]; [KoogCloudModelCatalog] decides
 * what a saved id that is not offered falls back to.
 *
 * Every chat constant Koog declares for these four providers is either offered here or left out
 * with a reason: `CloudModelListGuardTest` holds the two in step, so a Koog upgrade fails the
 * build until its new models are sorted.
 */
object KoogModelMapper {

    /**
     * A provider's offer.
     *
     * @property default The model used when nothing is chosen, or the choice is not offered.
     *   Always one of [offered].
     * @property offered The models the provider's list shows, in that order.
     */
    private class Offer(val default: LLModel, val offered: List<LLModel>)

    private val OPENAI = Offer(
        default = OpenAIModels.Chat.GPT5_4,
        offered = listOf(
            OpenAIModels.Chat.GPT5_1,
            OpenAIModels.Chat.GPT5_2,
            OpenAIModels.Chat.GPT5_2Pro,
            OpenAIModels.Chat.GPT5_3Codex,
            OpenAIModels.Chat.GPT5_4,
            OpenAIModels.Chat.GPT5_4Mini,
            OpenAIModels.Chat.GPT5_4Pro,
            OpenAIModels.Chat.GPT5_5,
            OpenAIModels.Chat.GPT5_6Sol,
            OpenAIModels.Chat.GPT5_6Terra,
            OpenAIModels.Chat.GPT5_6Luna,
            ProviderPageModel.GPT_6_LUNA.model,
            ProviderPageModel.GPT_6_1_TERRA.model,
            ProviderPageModel.GPT_6_2_SOL.model,
            ProviderPageModel.GPT_6_3_ASTRA.model,
        ),
    )

    private val ANTHROPIC = Offer(
        default = AnthropicModels.Sonnet_4_6,
        offered = listOf(
            AnthropicModels.Haiku_4_5,
            ProviderPageModel.CLAUDE_HAIKU_5_5.model,
            AnthropicModels.Sonnet_4_6,
            AnthropicModels.Sonnet_5,
            ProviderPageModel.CLAUDE_SONNET_5_6.model,
            AnthropicModels.Opus_4_6,
            AnthropicModels.Opus_4_7,
            AnthropicModels.Opus_4_8,
            AnthropicModels.Opus_5,
            ProviderPageModel.CLAUDE_OPUS_5_5.model,
            ProviderPageModel.CLAUDE_OPUS_5_6.model,
            AnthropicModels.Fable_5,
            ProviderPageModel.CLAUDE_FABLE_5_2.model,
        ),
    )

    private val GOOGLE = Offer(
        default = GoogleModels.Gemini3_Flash_Preview,
        offered = listOf(
            GoogleModels.Gemini2_5Flash,
            GoogleModels.Gemini2_5FlashLite,
            GoogleModels.Gemini3_Flash_Preview,
            GoogleModels.Gemini3_1Pro_Preview,
            GoogleModels.Gemini3_5Flash,
            GoogleModels.Gemini3_5FlashLite,
            GoogleModels.Gemini3_6Flash,
            GoogleModels.Gemini3_7Flash,
            ProviderPageModel.GEMINI_HELIUM.model,
            ProviderPageModel.GEMINI_4_CARBON.model,
            ProviderPageModel.GEMINI_4_NEON.model,
        ),
    )

    private val DEEPSEEK = Offer(
        default = ProviderPageModel.DEEPSEEK_FLASH.model,
        offered = listOf(
            ProviderPageModel.DEEPSEEK_FLASH.model,
            DeepSeekModels.DeepSeekV4Pro,
        ),
    )

    /** The offer of [provider], or `null` for a provider whose model is typed. */
    private fun offerOf(provider: CloudProvider): Offer? = when (provider) {
        CloudProvider.OPENAI -> OPENAI
        CloudProvider.ANTHROPIC -> ANTHROPIC
        CloudProvider.GOOGLE -> GOOGLE
        CloudProvider.DEEPSEEK -> DEEPSEEK
        CloudProvider.OPENROUTER, CloudProvider.GROQ, CloudProvider.OLLAMA, CloudProvider.OPENAI_COMPATIBLE -> null
    }

    /**
     * The models the app offers for [provider], in the order its list shows them.
     *
     * @param provider The provider.
     * @return The models themselves, or `null` for a provider whose model is typed.
     */
    fun offeredModels(provider: CloudProvider): List<LLModel>? = offerOf(provider)?.offered

    /**
     * The model [provider] uses when nothing is chosen or the choice is not offered.
     *
     * @param provider The provider.
     * @return The model itself, or `null` for a provider whose model is typed.
     */
    fun defaultModel(provider: CloudProvider): LLModel? = offerOf(provider)?.default
}
