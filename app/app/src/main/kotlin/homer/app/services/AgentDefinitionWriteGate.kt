package homer.app.services

import homer.app.infra.AgentDefinitionCheck
import homer.app.infra.AgentDefinitions
import homer.app.infra.AgentLoadErrors
import homer.app.infra.CronEnabled
import homer.app.infra.SysEnvResolver
import org.slf4j.Logger

/**
 * The grant and definition gate of an [AgentFilesService.write] landing on a definition file: a write
 * creating an agent needs the create-agent grant on the declared name, and every definition passes the
 * shared [AgentDefinitionCheck] plus the `@SYSENV:` resolution the scan does after it (ADR-0004).
 */
internal class AgentDefinitionWriteGate(
    private val logger: Logger,
    private val definitionCheck: AgentDefinitionCheck,
    private val sysEnvResolver: SysEnvResolver,
) {
    /**
     * The denial of a write landing at [landingRel] (relative to the agent's real directory), or null
     * when the write may proceed. [relPath] is the name the request used, the only one a 404 may echo;
     * [rel] is the definition's catalog identity, which validation messages carry as load errors do.
     */
    fun denial(
        landingRel: String,
        relPath: String,
        rel: String,
        content: String,
        authorizeCreateAgent: (String) -> Boolean,
    ): AgentFilesService.FileOpResult<Unit>? {
        val isYaml = landingRel.endsWith(".yaml")
        // Any definition write needs the create-agent grant on its declared name; one that does not
        // parse is denied alike, the root definition excepted (ADR-0068, ADR-0047 rule 3, CWE-285).
        if (isDefFileName(landingRel)) {
            val declared = declaredAgentName(content, isYaml)
            if (declared == null) {
                if (!isAgentDef(landingRel)) return AgentFilesService.FileOpResult.NotFound("File not found: $relPath")
            } else if (!authorizeCreateAgent(declared)) {
                return AgentFilesService.FileOpResult.NotFound("File not found: $relPath")
            }
        }

        // At any depth: a written definition that fails validation would still mark
        // its directory as a nested-agent boundary no parent request can then reach.
        if (isDefFileName(landingRel)) {
            val errors = validateAgentDefinition(rel, content, isYaml)
            if (errors.isNotEmpty()) return AgentFilesService.FileOpResult.SchemaInvalid(errors)
        }
        return null
    }

    private fun validateAgentDefinition(
        rel: String,
        content: String,
        isYaml: Boolean,
    ): List<String> =
        try {
            val agent = AgentDefinitions.decode(content, isYaml)
            val errors = mutableListOf<String>()
            val checked = definitionCheck.check(agent, rel, errors)
            // A non-null verdict means the scan loads the definition even if it reported a
            // non-fatal error, such as disabling an unsatisfiable cron schedule.
            if (checked == null) {
                AgentLoadErrors.of(errors.ifEmpty { listOf("Agent definition rejected") }).errors
            } else {
                // The scan resolves the `@SYSENV:` values and the cron switch after the shared
                // check, and a resolution failure there drops the agent; refuse it alike.
                sysEnvResolver.resolveMapValues(agent.env)
                agent.cron?.let { CronEnabled.resolve(it.enabled, sysEnvResolver) }
                emptyList()
            }
        } catch (e: Exception) {
            logger.debug("Agent definition rejected: {}", e.message)
            AgentLoadErrors.of(listOf(e.message ?: "Failed to parse agent definition")).errors
        }

    /** The `name:` a definition declares, when it parses; null when it does not (the schema validation reports that). */
    private fun declaredAgentName(
        content: String,
        isYaml: Boolean,
    ): String? =
        try {
            AgentDefinitions.decode(content, isYaml).name
        } catch (_: Exception) {
            null
        }
}
