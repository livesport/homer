package homer.app.services

import homer.app.fixtures.AgentFixtures
import homer.app.fixtures.TestFixtures
import homer.app.infra.AgentDefinitionCheck
import homer.app.infra.AgentDefinitionValidator
import homer.app.infra.AgentInputChecks
import homer.app.infra.AgentInputResolver
import homer.app.infra.AgentLoadErrors
import homer.app.infra.AgentSysEnvAllowlist
import homer.app.infra.InputSchemaValidator
import homer.app.infra.ParamValidator
import homer.app.infra.SysEnvResolver
import homer.app.services.AgentFilesService.FileOpResult
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertTimeoutPreemptively
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AgentDefinitionWriteGateTest {
    private val logger = TestFixtures.mockLogger()

    private fun gate(
        aliases: Set<String> = setOf("local"),
        allowed: Set<String> = setOf("LISTED"),
        sysEnv: (String) -> String? = { null },
    ): AgentDefinitionWriteGate {
        val inputChecks = AgentInputChecks(logger, ParamValidator())
        val validator =
            AgentDefinitionValidator(
                logger,
                runnerAliases = aliases,
                runnerTagSets = { emptyList() },
                inputResolver = AgentInputResolver(),
                inputSchemaValidator = InputSchemaValidator(),
                inputChecks = inputChecks,
            )
        return AgentDefinitionWriteGate(
            logger,
            AgentDefinitionCheck(validator, AgentSysEnvAllowlist(allowed)),
            SysEnvResolver(sysEnv),
        )
    }

    private val gate = gate()

    @Test
    fun `a write landing on a non-definition file passes without a grant check`() {
        val denial = gate.denial("notes.txt", "notes.txt", "agent", "anything") { error("no grant check expected") }
        assertNull(denial)
    }

    @Test
    fun `a definition declaring an ungranted name is denied as not-found`() {
        val denial = gate.denial("nodes/agent.yaml", "alias.txt", "nodes", AgentFixtures.validAgentYaml()) { false }
        assertEquals(FileOpResult.NotFound("File not found: alias.txt"), denial)
    }

    @Test
    fun `a granted valid definition passes`() {
        val granted = mutableListOf<String>()
        val denial =
            gate.denial("nodes/agent.yaml", "nodes/agent.yaml", "nodes", AgentFixtures.validAgentYaml()) {
                granted.add(it)
                true
            }
        assertNull(denial)
        assertEquals(listOf("test_agent_yaml"), granted)
    }

    @Test
    fun `an unparsable nested definition is denied as not-found, fail closed`() {
        val denial = gate.denial("nodes/agent.yaml", "nodes/agent.yaml", "nodes", "not: valid agent yaml") { true }
        assertIs<FileOpResult.NotFound>(denial)
    }

    @Test
    fun `an unparsable root definition reports its parse errors`() {
        val denial = gate.denial("agent.yaml", "agent.yaml", "agent", "not: valid agent yaml") { true }

        val errors = assertIs<FileOpResult.SchemaInvalid>(denial).errors
        assertEquals(1, errors.size, errors.toString())
        val error = errors.single()
        assertFalse(error.any { it.isISOControl() }, error)
        assertTrue(error.length <= AgentLoadErrors.MAX_MESSAGE_CHARS, error)
        assertFalse("valid agent yaml" in error, "the refusal must not echo the definition body: $error")
    }

    @Test
    fun `a granted json definition without commands or with a bad name is schema-invalid`() {
        val badName =
            gate.denial("agent.json", "agent.json", "agent", """{"name": "bad name", "commands": []}""") { true }
        assertEquals(
            FileOpResult.SchemaInvalid(listOf("Invalid agent name 'bad name' in agent")),
            badName,
        )
        val noCommands =
            gate.denial("agent.json", "agent.json", "agent", """{"name": "good_name", "commands": []}""") { true }
        assertEquals(
            FileOpResult.SchemaInvalid(listOf("Agent 'good_name' in agent has no commands")),
            noCommands,
        )
    }

    @Test
    fun `CWE-20 a definition naming an unknown runner alias is schema-invalid and not written`() {
        val content = AgentFixtures.validAgentYaml() + "\nrunner: ghost\n"

        val denial = gate.denial("agent.yaml", "agent.yaml", "agent", content) { true }

        val errors = assertIs<FileOpResult.SchemaInvalid>(denial).errors
        assertEquals(1, errors.size, errors.toString())
        assertTrue(errors.single().contains("unknown runner 'ghost'"), errors.toString())
        assertFalse(errors.single().contains("local"), "the refusal must not list the configured aliases")
    }

    @Test
    fun `CWE-200 a runnerCmd step naming an unknown runner is schema-invalid and lists no alias`() {
        val content =
            AgentFixtures.validAgentYaml() + "\nonStop:\n  - !<runnerCmd>\n    runner: ghost\n    execute: echo stop-done\n"

        val denial = gate.denial("agent.yaml", "agent.yaml", "agent", content) { true }

        val errors = assertIs<FileOpResult.SchemaInvalid>(denial).errors
        assertEquals(1, errors.size, errors.toString())
        assertTrue(errors.single().contains("unknown runner 'ghost' in a runnerCmd"), errors.toString())
        assertFalse(errors.single().contains("local"), "the refusal must not list the configured aliases")
    }

    @Test
    fun `CWE-20 a definition with an invalid cron is schema-invalid`() {
        val content = AgentFixtures.validAgentYaml() + "\ncron:\n  expression: \"not a cron\"\n"

        val denial = gate.denial("agent.yaml", "agent.yaml", "agent", content) { true }

        val errors = assertIs<FileOpResult.SchemaInvalid>(denial).errors
        assertEquals(1, errors.size, errors.toString())
        assertTrue(errors.single().contains("invalid cron schedule"), errors.toString())
    }

    @Test
    fun `CWE-20 a definition with onTimeout stop and no onStop steps is schema-invalid`() {
        val content = AgentFixtures.validAgentYaml().replace("timeout: 60", "timeout: 60\n    onTimeout: stop")

        val denial = gate.denial("agent.yaml", "agent.yaml", "agent", content) { true }

        val errors = assertIs<FileOpResult.SchemaInvalid>(denial).errors
        assertEquals(1, errors.size, errors.toString())
        assertTrue(errors.single().contains("declares no onStop steps"), errors.toString())
    }

    @Test
    fun `CWE-20 a definition with an invalid command binding is schema-invalid`() {
        val content =
            AgentFixtures.validAgentYaml().replace(
                "    timeout: 60",
                "    timeout: 60\n    resultEnvParam:\n      - src: STD_OUT\n        envName: PATH",
            )

        val denial = gate.denial("agent.yaml", "agent.yaml", "agent", content) { true }

        val errors = assertIs<FileOpResult.SchemaInvalid>(denial).errors
        assertEquals(1, errors.size, errors.toString())
        assertTrue(errors.single().contains("invalid envName 'PATH'"), errors.toString())
    }

    @Test
    fun `CWE-20 a definition with a ReDoS-prone inputSchema pattern is schema-invalid`() {
        val content =
            AgentFixtures.validAgentYaml() +
                "\ninputSchema:\n  type: object\n  properties:\n    s:\n      type: string\n" +
                "      pattern: \"^(a+)+$\"\n"

        val denial =
            assertTimeoutPreemptively(Duration.ofSeconds(5)) {
                gate.denial("agent.yaml", "agent.yaml", "agent", content) { true }
            }

        val errors = assertIs<FileOpResult.SchemaInvalid>(denial).errors
        assertEquals(1, errors.size, errors.toString())
        assertTrue(errors.single().contains("ReDoS"), errors.toString())
    }

    @Test
    fun `CWE-20 a definition naming an ungranted name with an unknown runner answers not-found, not schema-invalid`() {
        val content = AgentFixtures.validAgentYaml() + "\nrunner: ghost\n"

        val denial = gate.denial("nodes/agent.yaml", "nodes/agent.yaml", "nodes", content) { false }

        assertEquals(FileOpResult.NotFound("File not found: nodes/agent.yaml"), denial)
    }

    @Test
    fun `CWE-20 a refusal is one line and bounded to the load-error message cap`() {
        val longName = "bad " + "a".repeat(5000)
        val content = """{"name": "$longName", "commands": []}"""

        val denial = gate.denial("agent.json", "agent.json", "agent", content) { true }

        val error = assertIs<FileOpResult.SchemaInvalid>(denial).errors.single()
        assertEquals(2048, error.length)
        assertFalse(error.any { it.isISOControl() })
    }

    @Test
    fun `a definition whose hook names something that is not a run status is schema-invalid`() {
        val denial =
            gate.denial(
                "agent.yaml",
                "agent.yaml",
                "agent",
                AgentFixtures.validAgentYaml() + "\nhooks:\n  - STARTED: notifier\n",
            ) { true }

        assertIs<FileOpResult.SchemaInvalid>(denial)
    }

    @Test
    fun `a definition whose hook targets the declaring agent is schema-invalid`() {
        val denial =
            gate.denial(
                "agent.yaml",
                "agent.yaml",
                "agent",
                AgentFixtures.validAgentYaml() + "\nhooks:\n  - FINISHED: test_agent_yaml\n",
            ) { true }

        assertIs<FileOpResult.SchemaInvalid>(denial)
    }

    @Test
    fun `a definition with a valid hook passes`() {
        val denial =
            gate.denial(
                "agent.yaml",
                "agent.yaml",
                "agent",
                AgentFixtures.validAgentYaml() + "\nhooks:\n  - FINISHED: notifier\n",
            ) { true }

        assertNull(denial)
    }

    @Test
    fun `a definition whose unsatisfiable cron the loader disables is accepted`() {
        val content =
            AgentFixtures.validAgentYaml() +
                "\ncron:\n  expression: \"0 * * * *\"\n" +
                "inputSchema:\n  type: object\n  properties:\n    who:\n      type: string\n" +
                "  required:\n    - who\n"

        assertNull(gate.denial("agent.yaml", "agent.yaml", "agent", content) { true })
    }

    @Test
    fun `a definition whose env names an unlisted host variable is schema-invalid, naming it`() {
        val content = AgentFixtures.validAgentYaml() + "\n  TOKEN: \"Bearer @SYSENV:UNLISTED\"\n"

        val denial = gate.denial("agent.yaml", "agent.yaml", "agent", content) { true }

        val error = assertIs<FileOpResult.SchemaInvalid>(denial).errors.single()
        assertTrue("'UNLISTED'" in error && "agentSysEnvAllowlist" in error, error)
        assertFalse("@SYSENV:UNLISTED" in error, "the refusal must name the variable, not echo its expression")
    }

    @Test
    fun `a definition whose env names only listed host variables passes`() {
        val content = AgentFixtures.validAgentYaml() + "\n  TOKEN: \"Bearer @SYSENV:LISTED\"\n"

        val resolving = gate(sysEnv = { if (it == "LISTED") "open-sesame" else null })
        assertNull(resolving.denial("agent.yaml", "agent.yaml", "agent", content) { true })
    }

    @Test
    fun `CWE-20 a definition whose listed host variable is unset is schema-invalid, naming it`() {
        val content = AgentFixtures.validAgentYaml() + "\n  TOKEN: \"Bearer @SYSENV:LISTED\"\n"

        val denial = gate.denial("agent.yaml", "agent.yaml", "agent", content) { true }

        val error = assertIs<FileOpResult.SchemaInvalid>(denial).errors.single()
        assertTrue("'LISTED'" in error, error)
        assertFalse("Bearer" in error, "the refusal must name the variable, not echo its value")
    }

    @Test
    fun `a definition whose cron enabled names an unlisted host variable is schema-invalid, naming it`() {
        val content =
            AgentFixtures.validAgentYaml() +
                "\ncron:\n  expression: \"* * * * *\"\n  enabled: \"@SYSENV:UNLISTED\"\n"

        val denial = gate.denial("agent.yaml", "agent.yaml", "agent", content) { true }

        val error = assertIs<FileOpResult.SchemaInvalid>(denial).errors.single()
        assertTrue(
            "'UNLISTED'" in error &&
                "cron.enabled" in error &&
                "agentSysEnvAllowlist" in error,
            error,
        )
    }

    @Test
    fun `a definition whose cron enabled names only a listed host variable passes`() {
        val content =
            AgentFixtures.validAgentYaml() +
                "\ncron:\n  expression: \"* * * * *\"\n  enabled: \"@SYSENV:LISTED\"\n"

        assertNull(gate(sysEnv = { if (it == "LISTED") "true" else null }).denial("agent.yaml", "agent.yaml", "agent", content) { true })
    }

    @Test
    fun `CWE-20 a definition whose cron enabled resolves to a non-boolean is schema-invalid, naming it`() {
        val content =
            AgentFixtures.validAgentYaml() +
                "\ncron:\n  expression: \"* * * * *\"\n  enabled: \"@SYSENV:LISTED\"\n"

        val denial = gate(sysEnv = { if (it == "LISTED") "maybe" else null }).denial("agent.yaml", "agent.yaml", "agent", content) { true }

        val error = assertIs<FileOpResult.SchemaInvalid>(denial).errors.single()
        assertTrue("'LISTED'" in error && "cron.enabled" in error, error)
        assertFalse("maybe" in error, "the refusal must name the variable, not echo its value")
    }

    @Test
    fun `a write through the gate logs no ERROR line, refused or accepted`() {
        val bad = AgentFixtures.validAgentYaml() + "\nrunner: ghost\n"

        val refused = gate.denial("agent.yaml", "agent.yaml", "agent", bad) { true }

        assertIs<FileOpResult.SchemaInvalid>(refused)
        assertNull(gate.denial("agent.yaml", "agent.yaml", "agent", AgentFixtures.validAgentYaml()) { true })

        verify(exactly = 0) { logger.error(any<String>()) }
        verify(exactly = 0) { logger.error(any<String>(), any<Any>()) }
        verify(exactly = 0) { logger.error(any<String>(), any<Any>(), any<Any>()) }
        verify(exactly = 0) { logger.error(any<String>(), any<Throwable>()) }
        verify(exactly = 0) { logger.error(any<String>(), *anyVararg<Any>()) }
    }
}
