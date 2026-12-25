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

    fun decode(body: ByteArray, expectedRunId: UUID): ObservedReceiverEffects? {
        val root = (try { reader.readTree(body) } catch (_: JacksonException) { return null }) ?: return null
        if (!root.isObject || root.propertyNames().toSet() != setOf("runId", "mode", "processedEventCount", "welcomeNotificationCount")) return null
        val id = root.path("runId").takeIf { it.isString }?.asString() ?: return null
        if (!id.equals(expectedRunId.toString(), ignoreCase = true)) return null
        val mode = ObservedReceiverMode.entries.firstOrNull { it.name == root.path("mode").takeIf { node -> node.isString }?.asString() }
            ?: return null
        val processed = root.count("processedEventCount") ?: return null
        val notifications = root.count("welcomeNotificationCount") ?: return null
        return ObservedReceiverEffects(expectedRunId, mode, processed, notifications)
    }

    private fun JsonNode.count(name: String): Long? = path(name).let {
        if (!it.isIntegralNumber || !it.canConvertToLong()) null else it.asLong().takeIf { number -> number >= 0 }
    }
}
