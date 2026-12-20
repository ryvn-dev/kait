@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

class MiddlewareBuilderHookNamesTest {
    @Test
    fun `each MiddlewareBuilder hook registers under its hook name in order`() {
        val agent = createAgent {
            model = FakeModel.scripted("x")
            middleware {
                beforeAgent { state -> state }
                beforeModel { state -> state }
                wrapModelCall { request, handler -> handler(request) }
                wrapToolCall { request, handler -> handler(request) }
                afterModel { state -> state }
                afterAgent { state -> state }
            }
        }
        val names = agent.manifest()["middleware"]!!.jsonArray
            .map { it.jsonObject["name"]!!.jsonPrimitive.content }
        val hookNames = listOf(
            "beforeAgent", "beforeModel", "wrapModelCall",
            "wrapToolCall", "afterModel", "afterAgent",
        )
        assertEquals(hookNames, names.filter { it in hookNames })
    }

    @Test
    fun `context hook overloads register under the same hook names`() {
        val agent = createAgent<String> {
            model = FakeModel.scripted("x")
            middleware {
                beforeAgent { state, _ -> state }
                beforeModel { state, _ -> state }
                wrapModelCall { request, _, handler -> handler(request) }
                wrapToolCall { request, _, handler -> handler(request) }
                afterModel { state, _ -> state }
                afterAgent { state, _ -> state }
                afterAgent { state, _, _ -> state }
            }
        }
        val names = agent.manifest()["middleware"]!!.jsonArray
            .map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertEquals(
            listOf(
                "beforeAgent", "beforeModel", "wrapModelCall", "wrapToolCall",
                "afterModel", "afterAgent", "afterAgent#2",
            ),
            names.filter { !it.startsWith("Retry") },
        )
    }
}
