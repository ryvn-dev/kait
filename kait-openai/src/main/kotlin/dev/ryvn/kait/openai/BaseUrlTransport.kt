package dev.ryvn.kait.openai

import dev.ryvn.kait.KaitConfigurationException
import java.net.InetAddress
import java.net.URI

/**
 * Throws [KaitConfigurationException] (KAIT-E224) when a non-blank [apiKey] would go in cleartext: [baseUrl] is plain
 * `http` to a host other than this machine (`localhost`, or an IPv4 or IPv6 loopback literal). Host names other than
 * `localhost` are not resolved, so a name that points at this machine is refused too; a URL that does not parse is
 * left to the HTTP client.
 */
internal fun requireKeySentOverTls(apiKey: String?, baseUrl: String) {
    if (apiKey.isNullOrBlank()) return
    val uri = runCatching { URI(baseUrl.trim()) }.getOrNull() ?: return
    if (!uri.scheme.equals("http", ignoreCase = true)) return
    val host = uri.host ?: return
    if (isLoopback(host)) return
    throw KaitConfigurationException(
        "KAIT-E224",
        "openAi baseUrl uses plain http to '$host' while an apiKey is set, so the key would be sent unencrypted. Use " +
            "https, use http only to this machine (localhost or a loopback address), or pass no apiKey to a server " +
            "that needs none.",
    )
}

private fun isLoopback(host: String): Boolean {
    if (host.equals("localhost", ignoreCase = true)) return true
    val literal = host.removePrefix("[").removeSuffix("]")
    val isIpLiteral = literal.contains(':') || literal.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))
    return isIpLiteral && runCatching { InetAddress.getByName(literal).isLoopbackAddress }.getOrDefault(false)
}
