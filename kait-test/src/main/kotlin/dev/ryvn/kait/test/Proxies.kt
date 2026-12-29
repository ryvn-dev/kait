package dev.ryvn.kait.test

import java.lang.reflect.Proxy

/**
 * How the proxies of the usual containers give the object behind them: the interface each implements, and the methods to call one
 * after the other. They are called by name, since kait-test depends on none of the containers.
 */
private val waysBehind = mapOf(
    "io.quarkus.arc.ClientProxy" to listOf("arc_contextualInstance"),
    "org.jboss.weld.proxy.WeldClientProxy" to listOf("getMetadata", "getContextualInstance"),
    "org.springframework.aop.framework.Advised" to listOf("getTargetSource", "getTarget"),
)

private fun interfacesOf(type: Class<*>): Sequence<Class<*>> = sequence {
    if (type.isInterface) yield(type)
    type.interfaces.forEach { yieldAll(interfacesOf(it)) }
    type.superclass?.let { yieldAll(interfacesOf(it)) }
}

private fun wayBehind(type: Class<*>): List<String>? = interfacesOf(type).firstNotNullOfOrNull { waysBehind[it.name] }

/**
 * Whether a container may keep [service] and make a new object behind it, so that the same [service] does not say that the same
 * object still runs.
 */
internal fun isProxy(service: Any): Boolean = Proxy.isProxyClass(service.javaClass) || wayBehind(service.javaClass) != null

/** The object behind the proxy [service]; null when it cannot be told, or there is none now. */
internal fun behindProxy(service: Any): Any? = try {
    wayBehind(service.javaClass)?.fold<String, Any?>(service) { from, name -> from?.let { publicMethod(it, name)?.invoke(it) } }
} catch (_: ReflectiveOperationException) {
    null
}

/** The method [name] of [target] as a public interface declares it, since the class of a proxy is often not public. */
private fun publicMethod(target: Any, name: String) =
    interfacesOf(target.javaClass).firstNotNullOfOrNull { type -> type.methods.firstOrNull { it.name == name && it.parameterCount == 0 } }
