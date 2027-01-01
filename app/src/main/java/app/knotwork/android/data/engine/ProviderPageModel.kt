package app.knotwork.android.data.engine

import ai.koog.prompt.executor.clients.anthropic.AnthropicModels
import ai.koog.prompt.executor.clients.deepseek.DeepSeekModels
import ai.koog.prompt.executor.clients.google.GoogleModels
import ai.koog.prompt.executor.clients.openai.OpenAIModels
import ai.koog.prompt.llm.LLModel
import app.knotwork.android.domain.models.CloudProvider
import java.time.LocalDate

/**
 * The models the app offers that Koog has no constant for, each taken from its provider's own page.
 *
 * Koog's lists follow the providers with a delay: 1.5.0, released on 23 December 2026, still names
 * none of these. Each model here is a copy of the Koog constant closest to it, so it keeps the
 * capabilities Koog's client routes by; the copy changes the id and, where the page gives other
 * numbers, the context window and the longest answer.
 *
 * `CloudModelListGuardTest` holds the list: an entry has to be offered, and once Koog declares a
 * model with the same id the build fails until Koog's constant takes the entry's place.
 *
 * @property provider The provider that serves the model.
 * @property model What a run sends, and what [KoogModelMapper] offers.
 * @property page The provider's page the id, the capabilities and the limits were read from.
 * @property checkedOn The day they were read.
 */
internal enum class ProviderPageModel(
    val provider: CloudProvider,
    val model: LLModel,
    val page: String,
    val checkedOn: LocalDate,
) {
    /** GPT-6 Luna, OpenAI's cost-efficient line. */
    GPT_6_LUNA(
        provider = CloudProvider.OPENAI,
        model = OpenAIModels.Chat.GPT5_6Luna.copy(id = "gpt-6-luna"),
        page = "https://developers.openai.com/api/docs/models/gpt-6-luna",
        checkedOn = LocalDate.of(2026, 12, 31),
    ),

    /** GPT-6.1 Terra, OpenAI's fast line. */
    GPT_6_1_TERRA(
        provider = CloudProvider.OPENAI,
        model = OpenAIModels.Chat.GPT5_6Terra.copy(id = "gpt-6.1-terra"),
        page = "https://developers.openai.com/api/docs/models/gpt-6.1-terra",
        checkedOn = LocalDate.of(2026, 12, 31),
    ),

    /** GPT-6.2 Sol, OpenAI's line for everyday work. */
    GPT_6_2_SOL(
        provider = CloudProvider.OPENAI,
        model = OpenAIModels.Chat.GPT5_6Sol.copy(id = "gpt-6.2-sol"),
        page = "https://developers.openai.com/api/docs/models/gpt-6.2-sol",
        checkedOn = LocalDate.of(2026, 12, 31),
    ),

    /** GPT-6.3 Astra, OpenAI's flagship. It also takes audio, which the app does not send. */
    GPT_6_3_ASTRA(
        provider = CloudProvider.OPENAI,
        model = OpenAIModels.Chat.GPT5_6Sol.copy(id = "gpt-6.3-astra"),
        page = "https://developers.openai.com/api/docs/models/gpt-6.3-astra",
        checkedOn = LocalDate.of(2026, 12, 31),
    ),

    /** Claude Haiku 5.5: a five times larger context window than Haiku 4.5 and twice its answer limit. */
    CLAUDE_HAIKU_5_5(
        provider = CloudProvider.ANTHROPIC,
        model = AnthropicModels.Haiku_4_5.copy(
            id = "claude-haiku-5-5",
            contextLength = 1_000_000,
            maxOutputTokens = 128_000,
        ),
        page = "https://platform.claude.com/docs/en/models/haiku-5-5/overview",
        checkedOn = LocalDate.of(2026, 12, 31),
    ),

    /** Claude Sonnet 5.6. */
    CLAUDE_SONNET_5_6(
        provider = CloudProvider.ANTHROPIC,
        model = AnthropicModels.Sonnet_5.copy(id = "claude-sonnet-5-6"),
        page = "https://platform.claude.com/docs/en/models/sonnet-5-6/overview",
        checkedOn = LocalDate.of(2026, 12, 31),
    ),

    /** Claude Opus 5.5, offered beside 5.6 because Anthropic keeps the data sent to 5.6 for 30 days. */
    CLAUDE_OPUS_5_5(
        provider = CloudProvider.ANTHROPIC,
        model = AnthropicModels.Opus_5.copy(id = "claude-opus-5-5"),
        page = "https://platform.claude.com/docs/en/models/opus-5-5/overview",
        checkedOn = LocalDate.of(2026, 12, 31),
    ),

    /** Claude Opus 5.6. */
    CLAUDE_OPUS_5_6(
        provider = CloudProvider.ANTHROPIC,
        model = AnthropicModels.Opus_5.copy(id = "claude-opus-5-6"),
        page = "https://platform.claude.com/docs/en/models/opus-5-6/overview",
        checkedOn = LocalDate.of(2026, 12, 31),
    ),

    /** Claude Fable 5.2. */
    CLAUDE_FABLE_5_2(
        provider = CloudProvider.ANTHROPIC,
        model = AnthropicModels.Fable_5.copy(id = "claude-fable-5-2"),
        page = "https://platform.claude.com/docs/en/models/fable-5-2/overview",
        checkedOn = LocalDate.of(2026, 12, 31),
    ),

    /** Gemini Helium, Google's line for high-volume work; the one of the three with a free tier. */
    GEMINI_HELIUM(
        provider = CloudProvider.GOOGLE,
        model = GoogleModels.Gemini3_7Flash.copy(id = "gemini-helium"),
        page = "https://aistudio.google.com/docs/models/gemini-helium",
        checkedOn = LocalDate.of(2026, 12, 31),
    ),

    /** Gemini Carbon, Google's most capable reasoning model. */
    GEMINI_4_CARBON(
        provider = CloudProvider.GOOGLE,
        model = GoogleModels.Gemini3_7Flash.copy(id = "gemini-4-carbon"),
        page = "https://aistudio.google.com/docs/models/gemini-4-carbon",
        checkedOn = LocalDate.of(2026, 12, 31),
    ),

    /** Gemini Neon, the faster of the two Gemini 4 lines. */
    GEMINI_4_NEON(
        provider = CloudProvider.GOOGLE,
        model = GoogleModels.Gemini3_7Flash.copy(id = "gemini-4-neon"),
        page = "https://aistudio.google.com/docs/models/gemini-4-neon",
        checkedOn = LocalDate.of(2026, 12, 31),
    ),

    /** DeepSeek Flash: what `deepseek-v4-flash` and `deepseek-v4-flash-vision-exp` are served by today. */
    DEEPSEEK_FLASH(
        provider = CloudProvider.DEEPSEEK,
        model = DeepSeekModels.DeepSeekV4FlashVisionExp.copy(id = "deepseek-flash"),
        page = "https://api-docs.deepseek.com/quick_start/pricing",
        checkedOn = LocalDate.of(2026, 12, 31),
    ),
}
