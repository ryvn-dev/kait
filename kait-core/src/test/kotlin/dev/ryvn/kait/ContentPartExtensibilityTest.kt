@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

private data class ChartPart(val title: String) : ContentPart {
    override val type: String get() = "acme.chart"
    override fun payload(): JsonObject = buildJsonObject { put("title", title) }
}

class ContentPartExtensibilityTest {
    private val json = Json { encodeDefaults = true }

    @Test
    fun `unknown content part round trips through message serialization`() {
        val message = Message.User(
            "see chart",
            listOf(UnknownContentPart("acme.chart", buildJsonObject { put("title", "sales") })),
        )

        val decoded = json.decodeFromString<Message>(json.encodeToString<Message>(message))

        assertEquals(message, decoded)
        val part = assertIs<Message.User>(decoded).parts.single()
        assertEquals("acme.chart", part.type)
        assertEquals(buildJsonObject { put("title", "sales") }, part.payload())
    }

    @Test
    fun `consumer defined part serializes and rehydrates through a factory`() {
        val envelope = ChartPart("sales").toJson()

        val unknown = contentPartFromJson(envelope)
        assertIs<UnknownContentPart>(unknown)
        assertEquals(envelope, unknown.toJson())

        val rehydrated = contentPartFromJson(
            envelope,
            mapOf("acme.chart" to { payload ->
                ChartPart(payload.getValue("title").toString().trim('"'))
            }),
        )
        assertEquals(ChartPart("sales"), rehydrated)
    }

    @Test
    fun `malformed content part envelope fails loudly`() {
        assertFailsWith<SerializationException> {
            contentPartFromJson(buildJsonObject { put("payload", buildJsonObject { }) })
        }
        assertFailsWith<SerializationException> {
            contentPartFromJson(buildJsonObject { put("type", "acme.chart") })
        }
    }

    @Test
    fun `custom event carries a third party kind as an envelope`() {
        val event: AgentEvent = AgentEvent.Custom(
            "acme.progress",
            buildJsonObject { put("percent", 40) },
        )
        val custom = assertIs<AgentEvent.Custom>(event)
        assertEquals("acme.progress", custom.type)
    }
}
