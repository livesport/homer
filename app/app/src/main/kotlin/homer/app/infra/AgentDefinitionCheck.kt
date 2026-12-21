package homer.app.infra

import homer.app.models.Agent

/**
 * The definition-local checks shared by the reload scan ([AgentScanner]) and the agent-file write gate:
 * name, [AgentDefinitionValidator.checkDefinition] and the `@SYSENV:` allowlist refusal. Catalog-context
 * checks (duplicate names, cross-agent hooks) stay at reload (ADR-0004, ADR-0068).
 */
internal class AgentDefinitionCheck(
    private val validator: AgentDefinitionValidator,
    private val sysEnvAllowlist: AgentSysEnvAllowlist,
) {
    /**
     * The name, definition and `@SYSENV:` checks, in order: [agent]'s validated name and whether its cron
     * schedule is disabled, or `null` at the first failure, which reported itself into [errors]. It only
     * reports, logging no refusal itself; its warn-only notes, the unknown-runner alias warns, still log (ADR-0004).
     */
    fun check(
        agent: Agent,
        rel: String,
        errors: MutableList<String>,
    ): Pair<String, Boolean>? {
        val validatedName = validator.checkAgentName(agent, rel, errors) ?: return null
        val cronDisabled = validator.checkDefinition(agent, rel, errors) ?: return null
        val refusal = sysEnvAllowlist.refusal(agent) ?: return validatedName to cronDisabled
        errors.add("Agent '${agent.name}' in $rel $refusal")
        return null
    }
}
