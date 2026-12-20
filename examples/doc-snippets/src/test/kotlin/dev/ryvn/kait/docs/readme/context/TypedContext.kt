package dev.ryvn.kait.docs.readme.context

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.ktor.conversationIdFor
import dev.ryvn.kait.openai.openAi
import kotlinx.serialization.Serializable

@Serializable
data class AccountInput(val accountId: String)

private val accounts = object {
    fun find(accountId: String, tenantId: String): String = "account $accountId in $tenantId"
}

private val audit = object {
    fun log(userId: String, messages: Int) = Unit
}

// region context-agent
data class RequestContext(val userId: String, val tenantId: String)

val agent = createAgent<RequestContext> {
    model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-6-luna")
    checkpointer = InMemoryCheckpointer()
    tools {
        readTool<AccountInput>("lookup_account", "Look up an account") { input, context ->
            accounts.find(input.accountId, tenantId = context.tenantId)
        }
    }
    middleware {
        beforeAgent { state, context ->
            audit.log(context.userId, state.messages.size)
            state
        }
    }
}
// endregion

@OptIn(ExperimentalKaitApi::class)
suspend fun handle(message: String, sessionId: String, userId: String, tenantId: String): String {
    // region context-invoke
    // In a Ktor handler, per request:
    val result = agent.invoke(message, conversationId = conversationIdFor(userId, sessionId), context = RequestContext(userId, tenantId))
    // endregion
    return result.text
}
