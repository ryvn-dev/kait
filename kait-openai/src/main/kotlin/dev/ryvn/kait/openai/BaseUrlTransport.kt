package dev.ryvn.kait.openai

import dev.ryvn.kait.KaitConfigurationException
import java.net.InetAddress
import java.net.URI

/**
 * Throws [KaitConfigurationException] (KAIT-E224) when [apiKey] would go in cleartext: [baseUrl] is plain
 * `http` to a host other than this machine (`localhost`, or an IPv4 or IPv6 loopback literal), and the caller did not
 * opt in with [allowKeyOverHttp]. Host names other than `localhost` are not resolved, so a name that points at this
 * machine is refused too; a URL that does not parse is left to the HTTP client.
 */
internal fun requireKeySentOverTls(apiKey: String?, baseUrl: String, allowKeyOverHttp: Boolean) {
    if (apiKey == null || allowKeyOverHttp) return
    val uri = runCatching { URI(baseUrl.trim()) }.getOrNull() ?: return
    if (!uri.scheme.equals("http", ignoreCase = true)) return
    val host = uri.host ?: return
    if (isLoopback(host)) return
    throw KaitConfigurationException(
        "KAIT-E224",
        "openAi baseUrl uses plain http to '$host' while an apiKey is set, so the key would be sent unencrypted. Use " +
            "https, use http only to this machine (localhost or a loopback address), pass no apiKey to a server " +
            "that needs none, or, on a network you trust, pass allowKeyOverHttp = true to send it over http anyway.",
    )
}

/**
 * Whether [baseUrl] is `https` to exactly OpenAI's API host. A look-alike such as `api.openai.com.example.org`, the
 * name in the user info or the path, and a URL that does not parse are not.
 */
internal fun isOpenAiOverTls(baseUrl: String): Boolean {
    val uri = runCatching { URI(baseUrl.trim()) }.getOrNull() ?: return false
    return uri.scheme.equals("https", ignoreCase = true) && uri.host.equals(OPENAI_API_HOST, ignoreCase = true)
}

/**
 * Throws [KaitConfigurationException] (KAIT-E225) when [apiKey] is null and [baseUrl] is OpenAI's API host,
 * `api.openai.com`, which needs a key. Any other host, such as a local server or a gateway, may need none; a URL that
 * does not parse is left to the HTTP client.
 */
internal fun requireKeyForOpenAi(apiKey: String?, baseUrl: String) {
    if (apiKey != null) return
    val host = runCatching { URI(baseUrl.trim()).host }.getOrNull() ?: return
    if (!host.equals(OPENAI_API_HOST, ignoreCase = true)) return
    throw KaitConfigurationException(
        "KAIT-E225",
        "openAi has no apiKey for $OPENAI_API_HOST, which needs one, so nothing was sent. Set the environment variable " +
            "$OPENAI_API_KEY, which is read for https://$OPENAI_API_HOST when you pass no apiKey, or pass " +
            "apiKey = ApiKey(...). A server that needs no key, such as Ollama or vLLM, takes its own baseUrl.",
    )
}

private const val OPENAI_API_HOST = "api.openai.com"

private fun isLoopback(host: String): Boolean {
    if (host.equals("localhost", ignoreCase = true)) return true
    val literal = host.removePrefix("[").removeSuffix("]")
    val isIpLiteral = literal.contains(':') || literal.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))
    return isIpLiteral && runCatching { InetAddress.getByName(literal).isLoopbackAddress }.getOrDefault(false)
}
