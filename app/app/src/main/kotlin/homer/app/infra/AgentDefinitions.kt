package homer.app.infra

import com.charleskorn.kaml.Yaml
import homer.app.models.Agent
import kotlinx.serialization.json.Json

/**
 * The one decoder of an agent definition, shared by the reload scan and the write gate: a 422 answers
 * what this decode reports, so the two cannot fork the parser configuration (ADR-0004).
 */
internal object AgentDefinitions {
    private val json = Json { ignoreUnknownKeys = true }

    /** [content] decoded as YAML when [isYaml], else JSON. */
    fun decode(
        content: String,
        isYaml: Boolean,
    ): Agent =
        if (isYaml) {
            Yaml.default.decodeFromString(Agent.serializer(), content)
        } else {
            json.decodeFromString<Agent>(content)
        }
}
