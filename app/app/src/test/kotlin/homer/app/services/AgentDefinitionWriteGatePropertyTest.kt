package homer.app.services

import homer.app.fixtures.TestFixtures
import homer.app.models.Agent
import homer.app.models.Command
import homer.app.models.CronConfig
import homer.app.models.OnTimeout
import homer.app.models.ResultEnvParam
import homer.app.models.SrcType
import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.element
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The write gate and the reload scan run one definition check (ADR-0004, ADR-0047 rule 8): a generated
 * definition the scan rejects is refused with the same errors by the gate, and one it loads is written.
 */
class AgentDefinitionWriteGatePropertyTest {
    private data class Candidate(
        val name: String,
        val runner: String?,
        val cron: CronConfig?,
        val stopWithoutOnStop: Boolean,
        val binding: String?,
    )

    private val candidate: Arb<Candidate> =
        Arb.bind(
            Arb.element("cand", "cand_1", "bad name", "../escape", ""),
            Arb.element<String?>(null, "local", "ghost"),
            Arb.element<CronConfig?>(null, CronConfig("0 * * * *"), CronConfig("not a cron")),
            Arb.element(true, false),
            Arb.element<String?>(null, "CAPTURED", "PATH", "1BAD"),
        ) { name, runner, cron, stopWithoutOnStop, binding ->
            Candidate(name, runner, cron, stopWithoutOnStop, binding)
        }

    private fun contentOf(c: Candidate): String {
        val cmd =
            Command.Cmd(
                cmd = listOf("echo", "hi"),
                onTimeout = if (c.stopWithoutOnStop) OnTimeout.STOP else OnTimeout.FAIL,
                resultEnvParam = c.binding?.let { listOf(ResultEnvParam(SrcType.STD_OUT, it)) }.orEmpty(),
            )
        return Json.encodeToString(Agent(name = c.name, commands = listOf(cmd), runner = c.runner, cron = c.cron))
    }

    private fun writeAgent(
        root: Path,
        name: String,
        json: String,
    ) {
        val dir = Files.createDirectories(root.resolve(name))
        Files.writeString(dir.resolve("agent.json"), json)
    }

    private val parentJson = """{"name":"parent","commands":[{"type":"cmd","cmd":"echo hi","timeout":60}]}"""

    @Test
    fun `the gate refuses whatever the scan refuses and writes what the scan loads`() {
        runTest {
            checkAll(60, candidate) { c ->
                val content = contentOf(c)
                val scanRoot = Files.createTempDirectory("gate-property-scan")
                val writeRoot = Files.createTempDirectory("gate-property-write")
                try {
                    writeAgent(scanRoot, "parent", parentJson)
                    val scanDir = Files.createDirectories(scanRoot.resolve("parent/nodes/candidate"))
                    Files.writeString(scanDir.resolve("agent.json"), content)
                    val scanService = AgentsService(scanRoot.toString(), TestFixtures.mockLogger())
                    val scanErrors = scanService.loadErrors.errors

                    writeAgent(writeRoot, "parent", parentJson)
                    val writeService = AgentsService(writeRoot.toString(), TestFixtures.mockLogger())
                    val files = AgentFilesService(writeService, TestFixtures.mockLogger())

                    val result =
                        files.write("parent", "nodes/candidate/agent.json", content, authorizeCreateAgent = { true })

                    if (c.name !in scanService.agents.keys) {
                        val refusal = assertIs<AgentFilesService.FileOpResult.SchemaInvalid>(result, content)
                        assertEquals(scanErrors, refusal.errors, "gate and scan must report the same refusal for $content")
                        val target = writeRoot.resolve("parent/nodes/candidate/agent.json")
                        assertTrue(Files.notExists(target), "a refused definition must not be written")
                        assertEquals(setOf("parent"), writeService.agents.keys)
                    } else {
                        assertIs<AgentFilesService.FileOpResult.Ok<Unit>>(result, content)
                        val target = writeRoot.resolve("parent/nodes/candidate/agent.json")
                        assertEquals(content, Files.readString(target), "an accepted definition must be written")
                        assertTrue(c.name in writeService.agents.keys, "an accepted definition must load")
                    }
                } finally {
                    scanRoot.toFile().deleteRecursively()
                    writeRoot.toFile().deleteRecursively()
                }
            }
        }
    }
}
