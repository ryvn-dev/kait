package dev.ryvn.kait.openai

import dev.ryvn.kait.KaitConfigurationException

/**
 * The key [openAi] and [OpenAiChatModel] send, a type of its own so that a key and a model name cannot change places.
 * It cannot be read back: there is no accessor, and [toString] never prints it. Equality is by the key.
 */
public class ApiKey internal constructor(internal val value: String, internal val fromDefault: Boolean) {
    /** The key [value]; a blank one throws KaitConfigurationException (KAIT-E225). */
    public constructor(value: String) : this(value, fromDefault = false)

    init {
        if (value.isBlank()) {
            throw KaitConfigurationException(
                "KAIT-E225",
                "ApiKey got a blank value, which is no key. Pass the key itself, or ApiKey.fromEnv(\"$OPENAI_API_KEY\"), " +
                    "which is null when that variable is unset or blank.",
            )
        }
    }

    override fun equals(other: Any?): Boolean = other is ApiKey && other.value == value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = "ApiKey(hidden)"

    /** Reads keys from the environment. */
    public companion object {
        /**
         * The key in the environment variable [name], or null when it is unset or blank. Passed to [openAi], it goes to
         * whatever `baseUrl` names, as any key you pass; the key [openAi] reads by itself goes to `https://api.openai.com` only.
         */
        public fun fromEnv(name: String = OPENAI_API_KEY): ApiKey? = read(name, fromDefault = false, System::getenv)

        internal fun read(name: String, fromDefault: Boolean, env: (String) -> String?): ApiKey? =
            env(name)?.takeIf { it.isNotBlank() }?.let { ApiKey(it, fromDefault) }
    }
}

internal const val OPENAI_API_KEY = "OPENAI_API_KEY"

/** The key a caller who passes none gets, which [keyFor] gives to OpenAI's own host only. */
internal fun defaultApiKey(env: (String) -> String? = System::getenv): ApiKey? =
    ApiKey.read(OPENAI_API_KEY, fromDefault = true, env)

/** The key to send to [baseUrl]: [apiKey], unless it is the default one and [baseUrl] is not `https` to OpenAI's own host. */
internal fun keyFor(apiKey: ApiKey?, baseUrl: String): String? =
    apiKey?.takeUnless { it.fromDefault && !isOpenAiOverTls(baseUrl) }?.value
