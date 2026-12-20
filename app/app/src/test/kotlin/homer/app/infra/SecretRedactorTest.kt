package homer.app.infra

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class SecretRedactorTest {
    @Test
    fun `redacts only declared secret values`() {
        val r = SecretRedactor.from(mapOf("A" to "sekret", "B" to "public"), setOf("A"))
        assertEquals("x *** y *** z", r.redact("x sekret y sekret z"))
        // B is not flagged secret, so its value is left intact.
        assertEquals("public stays", r.redact("public stays"))
    }

    @Test
    fun `redacts JSON-escaped occurrences of a multi-line secret`() {
        val secret = "-----BEGIN KEY-----\nabc\n-----END KEY-----"
        val r = SecretRedactor.from(mapOf("KEY" to secret), setOf("KEY"))
        val encoded = buildJsonObject { put("result", "leaked $secret here") }.toString()
        assertEquals("""{"result":"leaked *** here"}""", r.redact(encoded))
    }

    @Test
    fun `redacts JSON-escaped occurrences of a secret with quotes and backslashes`() {
        val secret = "pa\"ss\\word"
        val r = SecretRedactor.from(mapOf("PW" to secret), setOf("PW"))
        val encoded = buildJsonObject { put("output", "use $secret now") }.toString()
        assertEquals("""{"output":"use *** now"}""", r.redact(encoded))
        // The raw (unescaped) form is still redacted from plain text.
        assertEquals("use *** now", r.redact("use $secret now"))
    }

    @Test
    fun `redacts a double-encoded secret (JSON document stored as a string value)`() {
        val secret = "line1\nline2"
        val r = SecretRedactor.from(mapOf("S" to secret), setOf("S"))
        // Inner document contains the secret; the outer object stores it as a string
        // value, so the secret ends up escaped twice.
        val inner = buildJsonObject { put("token", secret) }.toString()
        val outer = buildJsonObject { put("payload", inner) }.toString()
        assertEquals("""{"payload":"{\"token\":\"***\"}"}""", r.redact(outer))
    }

    @Test
    fun `NONE and empty or missing secrets are no-ops`() {
        assertEquals("unchanged", SecretRedactor.NONE.redact("unchanged"))
        // Explicit empty host env: `from` now falls back to it for a name that is
        // not an env key, so leaving it to the real host would make this host-dependent.
        assertSame(SecretRedactor.NONE, SecretRedactor.from(mapOf("A" to ""), setOf("A"), hostEnv = { null }))
        assertSame(SecretRedactor.NONE, SecretRedactor.from(emptyMap(), setOf("A"), hostEnv = { null }))
    }

    @Test
    fun `masks the bare host credential inside a composite env value`() {
        // `Bearer @SYSENV:REPO_TOKEN` resolves to `Bearer <token>`; output holding just the token must be
        // masked too, not only the whole composite string.
        val token = "tok-ABCDEF123456"
        val r =
            SecretRedactor.from(
                env = mapOf("HEADER" to "Bearer $token"),
                // What SysEnvResolver.secretNamesFor returns for that raw value.
                secretEnvNames = setOf("HEADER", "REPO_TOKEN"),
                hostEnv = { name -> token.takeIf { name == "REPO_TOKEN" } },
            )

        assertEquals("auth: ***", r.redact("auth: Bearer $token"))
        assertEquals("token is ***", r.redact("token is $token"))
    }

    @Test
    fun `minNeedleLength excludes short needles from the value screen`() {
        // A short @SYSENV-sourced global ("0", "prod") must not become a needle, or it would match inside nearly
        // any rendered stem and hard-fail every command (ArtifactNameResolver's use).
        val r =
            SecretRedactor.from(
                env = mapOf("SHORT" to "0", "LONG" to "s3cr3t-value-long-enough"),
                secretEnvNames = setOf("SHORT", "LONG"),
                minNeedleLength = 8,
            )
        assertEquals("cmd_0", r.redact("cmd_0"))
        assertEquals("saw ***", r.redact("saw s3cr3t-value-long-enough"))
    }

    @Test
    fun `an env key shadows a same-named host variable`() {
        // Both the workspace value and the shadowed host value are screened (CWE-532, ADR-0047).
        val r =
            SecretRedactor.from(
                env = mapOf("TOKEN" to "workspace-value"),
                secretEnvNames = setOf("TOKEN"),
                hostEnv = { "host-value" },
            )

        assertEquals("saw ***", r.redact("saw workspace-value"))
        assertEquals("saw ***", r.redact("saw host-value"))
    }

    @Test
    fun `a referenced host secret is screened even when a workspace key shadows its name (CWE-532)`() {
        val hostToken = "tok-HOST-ABCDEF123456"
        val workspaceToken = "tok-WORKSPACE-654321"
        val r =
            SecretRedactor.from(
                env = mapOf("AUTH" to "Bearer $hostToken", "TOKEN" to workspaceToken),
                // What SysEnvResolver.secretNamesFor returns for that raw value.
                secretEnvNames = setOf("AUTH", "TOKEN"),
                hostEnv = { name -> hostToken.takeIf { name == "TOKEN" } },
            )

        assertEquals("auth: ***", r.redact("auth: Bearer $hostToken"))
        assertEquals("token is ***", r.redact("token is $hostToken"))
        assertEquals("workspace is ***", r.redact("workspace is $workspaceToken"))
    }

    @Test
    fun `minNeedleLength applies to each source of a shadowed secret name`() {
        val r =
            SecretRedactor.from(
                env = mapOf("SHORT_ENV" to "envshrt", "SHORT_HOST" to "hostlong"),
                secretEnvNames = setOf("SHORT_ENV", "SHORT_HOST"),
                hostEnv = { name ->
                    when (name) {
                        "SHORT_ENV" -> "host-long-enough"
                        "SHORT_HOST" -> "hostsht"
                        else -> null
                    }
                },
                minNeedleLength = 8,
            )

        // The below-floor workspace value does not suppress the host value under the same name.
        assertEquals("saw envshrt", r.redact("saw envshrt"))
        assertEquals("saw ***", r.redact("saw host-long-enough"))
        // The at-floor workspace value stays a needle; the below-floor host value is excluded.
        assertEquals("saw ***", r.redact("saw hostlong"))
        assertEquals("saw hostsht", r.redact("saw hostsht"))
    }

    @Test
    fun `escaped forms of a shadowed host value are masked at both levels`() {
        val hostSecret = "line1\npa\"ss\\word"
        val r =
            SecretRedactor.from(
                env = mapOf("TOKEN" to "workspace-value"),
                secretEnvNames = setOf("TOKEN"),
                hostEnv = { hostSecret },
            )

        val single = buildJsonObject { put("output", "use $hostSecret now") }.toString()
        val inner = buildJsonObject { put("token", hostSecret) }.toString()
        val double = buildJsonObject { put("payload", inner) }.toString()
        assertEquals("""{"output":"use *** now"}""", r.redact(single))
        assertEquals("""{"payload":"{\"token\":\"***\"}"}""", r.redact(double))
        assertEquals("use *** now", r.redact("use $hostSecret now"))
    }

    @Test
    fun `a secret of exactly minNeedleLength is redacted and one character shorter is not`() {
        val r =
            SecretRedactor.from(
                env = mapOf("AT" to "abcdefgh", "BELOW" to "ijklmno"),
                secretEnvNames = setOf("AT", "BELOW"),
                minNeedleLength = 8,
            )
        assertEquals("saw ***", r.redact("saw abcdefgh"))
        assertEquals("saw ijklmno", r.redact("saw ijklmno"))
    }

    @Test
    fun `a secret name absent from the env is resolved from the real host environment by default`() {
        val hostPath = requireNotNull(System.getenv("PATH")) { "PATH is expected to be set" }
        val r = SecretRedactor.from(env = emptyMap(), secretEnvNames = setOf("PATH"))
        assertEquals("p=***", r.redact("p=$hostPath"))
    }
}
