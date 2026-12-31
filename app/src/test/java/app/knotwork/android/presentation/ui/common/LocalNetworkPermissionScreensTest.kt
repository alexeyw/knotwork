package app.knotwork.android.presentation.ui.common

import android.Manifest
import android.provider.Settings
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.SavedStateHandle
import app.knotwork.android.data.engine.KoogCloudModelCatalog
import app.knotwork.android.data.network.FakeLocalNetworkAccess
import app.knotwork.android.domain.connection.ConnectionCheckResult
import app.knotwork.android.domain.connection.ConnectionFailure
import app.knotwork.android.domain.connection.McpConnectionChecker
import app.knotwork.android.domain.connection.ProviderConnectionChecker
import app.knotwork.android.domain.models.CloudProvider
import app.knotwork.android.domain.models.McpConnectionStatus
import app.knotwork.android.domain.models.McpServerConfig
import app.knotwork.android.domain.models.ProviderId
import app.knotwork.android.domain.repositories.ApiKeyRepository
import app.knotwork.android.domain.repositories.McpServerRepository
import app.knotwork.android.domain.repositories.SettingsRepository
import app.knotwork.android.domain.repositories.ToolRepository
import app.knotwork.android.presentation.ui.settings.provider.ProviderDetailScreen
import app.knotwork.android.presentation.ui.settings.provider.ProviderDetailViewModel
import app.knotwork.android.presentation.ui.tools.McpServerConfigScreen
import app.knotwork.android.presentation.ui.tools.McpServerConfigViewModel
import app.knotwork.android.presentation.ui.tools.ToolsScreen
import app.knotwork.android.presentation.ui.tools.ToolsViewModel
import app.knotwork.design.theme.KnotworkTheme
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import kotlin.time.TestTimeSource

/**
 * Every screen whose ViewModel asks for the local network shows the system's question and hands
 * the answer back. A screen that did not would leave the action waiting for ever.
 */
@RunWith(RobolectricTestRunner::class)
class LocalNetworkPermissionScreensTest {

    @get:Rule
    val compose = createComposeRule()

    private val localNetwork = FakeLocalNetworkAccess(missing = true)
    private val blocked = ConnectionCheckResult.Failed("192.168.1.20", ConnectionFailure.LocalNetworkBlocked)
    private val settings = mockk<SettingsRepository>(relaxed = true) {
        every { approvedCleartextOrigins } returns MutableStateFlow(setOf(OLLAMA_URL))
        every { blockNetworkFromLocalModel } returns MutableStateFlow(false)
        every { mcpServers } returns MutableStateFlow(emptyList())
    }

    /** The system's side: remembers what was asked and answers when told to. */
    private object System : ActivityResultRegistry(), ActivityResultRegistryOwner {
        val asked = mutableListOf<Pair<Int, Any?>>()
        override val activityResultRegistry: ActivityResultRegistry get() = this

        override fun <I, O> onLaunch(
            requestCode: Int,
            contract: ActivityResultContract<I, O>,
            input: I,
            options: ActivityOptionsCompat?,
        ) {
            asked += requestCode to input
        }
    }

    private fun show(screen: @Composable () -> Unit) {
        System.asked.clear()
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides System) { KnotworkTheme { screen() } }
        }
        compose.waitForIdle()
    }

    /** The system asked exactly once, for the local network; refuses it. */
    private fun refuseTheOneQuestion() {
        compose.waitForIdle()
        assertEquals(listOf(Manifest.permission.ACCESS_LOCAL_NETWORK), System.asked.map { it.second })
        compose.runOnIdle { System.dispatchResult(System.asked.single().first, false) }
        compose.waitForIdle()
    }

    /** Presses *Open settings* in the test row and checks that the app's page in Android settings opened. */
    private fun openSettingsFromTheRow() {
        compose.onNodeWithText("Open settings").performScrollTo().performClick()
        compose.waitForIdle()
        val opened = shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, opened.action)
        assertEquals("package:${RuntimeEnvironment.getApplication().packageName}", opened.data.toString())
    }

    @Test
    fun `given the MCP form when a local server is tested then the question shows and a refusal leads to settings`() {
        val checker = mockk<McpConnectionChecker> { coEvery { check(any()) } returns blocked }
        val viewModel = McpServerConfigViewModel(
            savedStateHandle = SavedStateHandle(),
            toolSettings = settings,
            networkSettings = settings,
            connectionChecker = checker,
            localNetworkAccess = localNetwork,
            timeSource = TestTimeSource(),
        )
        show { McpServerConfigScreen(onDone = {}, onCancel = {}, viewModel = viewModel) }

        compose.runOnIdle { viewModel.onUrlChange("https://192.168.1.20/mcp") }
        compose.waitForIdle()
        compose.runOnIdle { viewModel.onTestConnection() }
        refuseTheOneQuestion()

        coVerify(exactly = 1) { checker.check(any()) }
        openSettingsFromTheRow()
        assertEquals(ConnectionTestState.Idle, viewModel.connectionTestState.value)
        coVerify(exactly = 1) { checker.check(any()) }
    }

    @Test
    fun `given a provider form when a local server is tested then it asks and a refusal leads to settings`() {
        val keys = mockk<ApiKeyRepository>(relaxed = true) {
            every { getModel(CloudProvider.OLLAMA) } returns MutableStateFlow(null)
            every { getBaseUrl(CloudProvider.OLLAMA) } returns MutableStateFlow(OLLAMA_URL)
            every { getOllamaContextWindowSize() } returns MutableStateFlow(4096)
        }
        val checker = mockk<ProviderConnectionChecker> {
            every { destination(any(), any()) } returns "192.168.1.20"
            coEvery { check(any(), any()) } returns blocked
        }
        val viewModel =
            ProviderDetailViewModel(keys, settings, checker, KoogCloudModelCatalog(), localNetwork, TestTimeSource())
        show { ProviderDetailScreen(providerId = ProviderId.Ollama, onBack = {}, viewModel = viewModel) }

        compose.runOnIdle { viewModel.startConnectionTest() }
        refuseTheOneQuestion()

        coVerify(exactly = 1) { checker.check(any(), any()) }
        openSettingsFromTheRow()
        assertEquals(ConnectionTestState.Idle, viewModel.connectionTestState.value)
    }

    @Test
    fun `given the Tools screen when a local server is refreshed then the question is shown and the refresh runs`() {
        val server = McpServerConfig(url = "http://192.168.1.20/mcp")
        every { settings.mcpServers } returns MutableStateFlow(listOf(server))
        val servers = mockk<McpServerRepository> {
            every { observeConnectionStatus(any()) } returns MutableStateFlow(McpConnectionStatus.Connecting)
            coEvery { fetchToolList(any(), any()) } returns Result.success(emptyList())
        }
        val viewModel = ToolsViewModel(
            toolSettings = settings,
            toolRepository = mockk<ToolRepository>(relaxed = true),
            mcpServerRepository = servers,
            localNetworkAccess = localNetwork,
        )
        show { ToolsScreen(viewModel = viewModel) }
        assertEquals(emptyList<Any?>(), System.asked)

        compose.runOnIdle { viewModel.refreshServer(server.url) }
        refuseTheOneQuestion()

        coVerify(exactly = 1) { servers.fetchToolList(server, forceRefresh = true) }
    }

    private companion object {
        const val OLLAMA_URL = "http://192.168.1.20:11434"
    }
}
