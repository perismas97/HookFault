package com.hookfault.verification

import org.springframework.stereotype.Component
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.util.UUID

@Component
class ReceiverSnapshotDecoder(mapper: ObjectMapper) {
    private val reader = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)

    fun decode(body: ByteArray, expectedRunId: UUID, supportsProfiles: Boolean = false): ObservedReceiverEffects? {
        val root = (try { reader.readTree(body) } catch (_: JacksonException) { return null }) ?: return null
        val keys = setOf("runId", "mode", "processedEventCount", "welcomeNotificationCount") + if (supportsProfiles) setOf("profiles") else emptySet()
        if (!root.isObject || root.propertyNames().toSet() != keys) return null
        val id = root.path("runId").takeIf { it.isString }?.asString() ?: return null
        if (!id.equals(expectedRunId.toString(), ignoreCase = true)) return null
        val mode = ObservedReceiverMode.entries.firstOrNull { it.name == root.path("mode").takeIf { node -> node.isString }?.asString() }
            ?: return null
        val processed = root.count("processedEventCount") ?: return null
        val notifications = root.count("welcomeNotificationCount") ?: return null
        val profiles = if (supportsProfiles) {
            val nodes = root.path("profiles")
            if (!nodes.isArray || nodes.size() > 2) return null
            nodes.values().map { profile(it) ?: return null }.also { list ->
                if (list.map { it.userId }.toSet().size != list.size) return null
            }
        } else null
        return ObservedReceiverEffects(expectedRunId, mode, processed, notifications, profiles)
    }

    private fun profile(node: JsonNode): ReceiverProfileState? {
        if (!node.isObject || node.propertyNames().toSet() != setOf("userId", "version", "displayName", "eventId")) return null
        val userId = node.uuid("userId") ?: return null
        val eventId = node.uuid("eventId") ?: return null
        val version = node.path("version")
        if (!version.isIntegralNumber || !version.canConvertToInt() || version.asInt() <= 0) return null
        val name = node.path("displayName").takeIf { it.isString }?.asString() ?: return null
        if (name.isBlank() || name.length > 100) return null
        return ReceiverProfileState(userId, version.asInt(), name, eventId)
    }

    private fun JsonNode.uuid(name: String): UUID? {
        val value = path(name).takeIf { it.isString }?.asString() ?: return null
        if (value.length != 36) return null
        return runCatching { UUID.fromString(value) }.getOrNull()?.takeIf { it.toString().equals(value, ignoreCase = true) }
    }

    private fun JsonNode.count(name: String): Long? = path(name).let {
        if (!it.isIntegralNumber || !it.canConvertToLong()) null else it.asLong().takeIf { number -> number >= 0 }
    }
}
