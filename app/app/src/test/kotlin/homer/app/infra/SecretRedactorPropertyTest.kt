package homer.app.infra

import io.kotest.property.Arb
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.map
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * [SecretRedactor.redact]'s no-leak property over generated secret values (ADR-0047 rule 7, CWE-532): a declared
 * secret must not survive in telemetry or log text, verbatim or JSON-escaped. A failure message names only
 * lengths and indexes, never the value that leaked.
 */
class SecretRedactorPropertyTest {
    /**
     * Credentials carry quotes, backslashes, control characters and non-ASCII, so the generated
     * values do too. `*` is excluded: `***` is the mask itself, so a value made of `*` would be
     * indistinguishable from an already-redacted one.
     */
    private val secretChars =
        listOf(
            'a',
            'Z',
            '0',
            '_',
            '-',
            ' ',
            '\t',
            '\n',
            '"',
            '\\',
            '\'',
            '<',
            '>',
            '&',
            '/',
            '$',
            '{',
            '}',
            ':',
            '=',
            'é',
            '☃',
        )

    private val secrets: Arb<String> = Arb.list(Arb.element(secretChars), 1..64).map { it.joinToString("") }

    /** The JSON-escaped spelling kotlinx writes for [value] inside a document, without the quotes. */
    private fun escapedForm(value: String): String = JsonPrimitive(value).toString().removeSurrounding("\"")

    /** A redactor whose single secret name carries distinct workspace and host values. */
    private fun shadowedRedactor(
        workspaceSecret: String,
        hostSecret: String,
    ): SecretRedactor =
        SecretRedactor.from(
            env = mapOf(SECRET_NAME to workspaceSecret),
            secretEnvNames = setOf(SECRET_NAME),
            hostEnv = { name -> hostSecret.takeIf { name == SECRET_NAME } },
        )

    @Test
    fun `no occurrence of a generated secret survives redaction`() {
        runTest {
            checkAll(200, secrets, secrets) { workspaceSecret, hostSecret ->
                val redactor = shadowedRedactor(workspaceSecret, hostSecret)
                val redacted = redactor.redact("before $workspaceSecret and $hostSecret after")
                assertFalse(
                    redacted.contains(workspaceSecret),
                    "a ${workspaceSecret.length}-character workspace secret survived redaction " +
                        "at index ${redacted.indexOf(workspaceSecret)}",
                )
                assertFalse(
                    redacted.contains(hostSecret),
                    "a ${hostSecret.length}-character host secret survived redaction " +
                        "at index ${redacted.indexOf(hostSecret)}",
                )
            }
        }
    }

    /**
     * Callers redact encoded text (`JsonElement.toString()`), where a secret's quotes, backslashes
     * and newlines appear escaped — the form `from` adds needles for. The escaped spelling of either
     * the workspace or the shadowed host value must not survive in a redacted document either.
     */
    @Test
    fun `no escaped occurrence of a generated secret survives redaction of a JSON document`() {
        runTest {
            checkAll(200, secrets, secrets) { workspaceSecret, hostSecret ->
                val redactor = shadowedRedactor(workspaceSecret, hostSecret)
                val encoded =
                    buildJsonObject {
                        put("workspace", "before $workspaceSecret after")
                        put("host", "before $hostSecret after")
                    }.toString()
                val redacted = redactor.redact(encoded)
                val workspaceEscaped = escapedForm(workspaceSecret)
                assertFalse(
                    redacted.contains(workspaceEscaped),
                    "the ${workspaceEscaped.length}-character escaped form of a ${workspaceSecret.length}-character " +
                        "workspace secret survived redaction at index ${redacted.indexOf(workspaceEscaped)}",
                )
                val hostEscaped = escapedForm(hostSecret)
                assertFalse(
                    redacted.contains(hostEscaped),
                    "the ${hostEscaped.length}-character escaped form of a ${hostSecret.length}-character " +
                        "host secret survived redaction at index ${redacted.indexOf(hostEscaped)}",
                )
            }
        }
    }

    /**
     * The redactor's other half of the contract (see the class KDoc and SERVER.md's content-egress
     * note): a value that is *not* flagged secret is left alone. The two pools are disjoint — the
     * secret is digits, the public value letters — so the public value can never contain it.
     */
    @Test
    fun `a value that is not flagged secret survives verbatim`() {
        val digits: Arb<String> = Arb.list(Arb.element('0', '1', '2', '3', '4', '5', '6', '7', '8', '9'), 1..32).map { it.joinToString("") }
        val public: Arb<String> = Arb.list(Arb.element('a', 'Z', ' ', '-'), 1..32).map { it.joinToString("") }

        runTest {
            checkAll(100, digits, public) { secret, value ->
                val redactor =
                    SecretRedactor.from(
                        env = mapOf(SECRET_NAME to secret, PUBLIC_NAME to value),
                        secretEnvNames = setOf(SECRET_NAME),
                        hostEnv = { null },
                    )
                assertEquals(value, redactor.redact(value), "a value not flagged secret must survive verbatim")
            }
        }
    }

    private companion object {
        const val SECRET_NAME = "SECRET"
        const val PUBLIC_NAME = "PUBLIC"
    }
}
