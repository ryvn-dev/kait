package io.quarkus.arc

/** What the client proxies of Quarkus implement, with the one method that kait-test calls by its name. */
@Suppress("FunctionName")
interface ClientProxy {
    fun arc_contextualInstance(): Any
}
