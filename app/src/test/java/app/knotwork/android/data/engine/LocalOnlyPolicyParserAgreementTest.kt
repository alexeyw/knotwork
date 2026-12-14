package app.knotwork.android.data.engine

import app.knotwork.android.domain.services.CleartextPolicy
import app.knotwork.android.domain.services.LocalOnlyPolicy
import io.ktor.http.Url
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Checks [LocalOnlyPolicy] against the parser that actually opens the connection.
 *
 * The policy reads the host with its own small parser ([CleartextPolicy.hostOf]),
 * while the Koog Ollama client hands the same string to Ktor. If the two disagree
 * about which host a URL names, the policy approves one host and the request goes
 * to another — so every URL the policy calls local must name, for Ktor, exactly
 * the host the policy judged.
 */
class LocalOnlyPolicyParserAgreementTest {

    @Test
    fun `given adversarial urls when judged local then Ktor resolves the same host`() {
        val disagreements = ADVERSARIAL_URLS.mapNotNull { url ->
            if (!LocalOnlyPolicy.isLocalEndpoint(url)) return@mapNotNull null
            val policyHost = CleartextPolicy.hostOf(url)
            val ktorHost = try {
                Url(url).host
            } catch (e: IllegalArgumentException) {
                // Ktor refuses to build the URL, so no connection is opened at all.
                return@mapNotNull null
            }
            // Ktor keeps the brackets of an IPv6 literal; the policy drops them.
            val sameHost = ktorHost.equals(policyHost, ignoreCase = true) ||
                ktorHost.equals("[$policyHost]", ignoreCase = true)
            if (sameHost) null else "$url → policy=$policyHost ktor=$ktorHost"
        }
        assertEquals(emptyList<String>(), disagreements)
    }

    @Test
    fun `given the adversarial urls when judged then the IPv6 ones the rule admits are among them`() {
        // The agreement above is vacuous for a URL the policy refuses, so name the ones it must
        // have compared.
        val judgedLocal = ADVERSARIAL_URLS.filter { LocalOnlyPolicy.isLocalEndpoint(it) }
        assertEquals(
            emptyList<String>(),
            listOf(
                "https://[::1]:11434",
                "http://[200:1234:5678::1]:11434",
                "http://[FD00::1]:80",
                "http://[fd00:0:0:0:0:0:0:1]",
                "http://user:pass@[fd00::1]:11434",
            ) - judgedLocal.toSet(),
        )
    }

    private companion object {
        val ADVERSARIAL_URLS = listOf(
            "https://192.168.1.42:11434",
            "http://localhost:11434/api",
            "https://evil.example\\@192.168.1.42:11434",
            "https://evil.example\\.192.168.1.42",
            "https://192.168.1.42:11434@evil.example",
            "https://user:pass@192.168.1.42:11434",
            "https://evil.example#@192.168.1.42",
            "https://evil.example?@192.168.1.42",
            "https://evil.example;@192.168.1.42",
            "https://evil.example%40192.168.1.42",
            "https://evil.example%2F@192.168.1.42",
            "https://evil.example @192.168.1.42",
            "https://evil.example\t@192.168.1.42",
            "https:/192.168.1.42:11434",
            "https:\\\\evil.example\\@192.168.1.42",
            "HTTPS://192.168.1.42",
            "https://010.0.0.1",
            "https://192.168.1.42.",
            "https://127.1",
            "https://0x7f.0.0.1",
            "https://[::1]:11434",
            "https://[::ffff:192.168.1.42]",
            "http://[200:1234:5678::1]:11434",
            "http://[0200:1234::1]",
            "http://[FD00::1]:80",
            "http://[fd00:0:0:0:0:0:0:1]",
            "http://user:pass@[fd00::1]:11434",
            "http://[fe80::1%25wlan0]:80",
            "http://[fe80::1%wlan0]:80",
            "http://[::ffff:c0a8:12a]",
            "http://[fd00::1",
            "http://fd00::1]:80",
            "http://[fd00::1].evil.example",
            "http://[fd00::1]@evil.example",
            "http://evil.example\\@[fd00::1]",
            "http://[fd00::1]evil.example:80",
            "http://[fd00::1]:80evil",
            "http://[fd00::1:80",
            "http://[fd00::g]",
            "http://[fd00:::1]",
            "http://[fd00::1.2.3.4]",
            "http://[fd00::1]:80@evil.example",
            "http://[fd00::1]%2eevil.example",
            "//192.168.1.42:11434",
            "192.168.1.42:11434",
        )
    }
}
