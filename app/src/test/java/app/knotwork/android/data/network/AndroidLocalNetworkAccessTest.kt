package app.knotwork.android.data.network

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException

/** [AndroidLocalNetworkAccess]: when an address needs the permission, and when it does not. */
class AndroidLocalNetworkAccessTest {

    private val lookedUp = mutableListOf<String>()

    /** What names resolve to; a name missing here does not resolve. A literal is its own address. */
    private val names = mapOf(
        "ha.example.com" to listOf("192.168.178.127"),
        "both.example.com" to listOf("203.0.113.7", "10.0.0.5"),
        "public.example.com" to listOf("203.0.113.7"),
        "192.168.178.127" to listOf("192.168.178.127"),
        "fd00::5" to listOf("fd00::5"),
        "127.0.0.1" to listOf("127.0.0.1"),
    )

    private fun access(
        sdk: Int = Build.VERSION_CODES.CINNAMON_BUN,
        permission: Int = PackageManager.PERMISSION_DENIED,
    ): AndroidLocalNetworkAccess {
        val context = mockk<Context> { every { checkPermission(any(), any(), any()) } returns permission }
        return AndroidLocalNetworkAccess(context, UnconfinedTestDispatcher()).apply {
            sdkInt = sdk
            resolve = { host ->
                lookedUp += host
                names[host]?.map(InetAddress::getByName) ?: throw UnknownHostException(host)
            }
        }
    }

    @Test
    fun `given Android 17 without the permission when asked then only local addresses need it`() = runTest {
        val expected = mapOf(
            "http://192.168.178.127/api/mcp" to true,
            "http://[fd00::5]:8123/mcp" to true,
            "https://ha.example.com/api/mcp" to true,
            "https://both.example.com/mcp" to true,
            "https://public.example.com/mcp" to false,
            "http://127.0.0.1:11434" to false,
            "https://nowhere.example.com/mcp" to false,
            "not a url" to false,
        )
        val access = access()

        assertEquals(expected, expected.mapValues { (url, _) -> access.needsPermission(url) })
    }

    @Test
    fun `given a local name when asked then it needs the permission without a lookup`() = runTest {
        // Looking the name up is what the missing permission stops.
        val access = access()

        assertTrue(access.needsPermission("http://homeassistant.local:8123/api/mcp"))
        assertTrue(access.needsPermission("http://HomeAssistant.LOCAL:8123/api/mcp"))
        assertEquals(emptyList<String>(), lookedUp)
    }

    @Test
    fun `given the permission when asked then nothing needs it`() = runTest {
        val access = access(permission = PackageManager.PERMISSION_GRANTED)

        assertFalse(access.needsPermission("http://192.168.178.127/api/mcp"))
        assertFalse(access.needsPermission("http://homeassistant.local/api/mcp"))
    }

    @Test
    fun `given an Android before 17 when asked then nothing needs it, though the permission reads as denied`() =
        runTest {
            val access = access(sdk = Build.VERSION_CODES.CINNAMON_BUN - 1)

            assertFalse(access.needsPermission("http://192.168.178.127/api/mcp"))
            assertFalse(access.needsPermission("http://homeassistant.local/api/mcp"))
            assertEquals(emptyList<String>(), lookedUp)
        }
}
