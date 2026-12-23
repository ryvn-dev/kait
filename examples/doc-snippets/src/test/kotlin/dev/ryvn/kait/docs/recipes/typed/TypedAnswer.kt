package dev.ryvn.kait.docs.recipes.typed

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import kotlinx.serialization.Serializable

@Serializable
data class Contact(val name: String, val company: String?, val email: String?)

suspend fun contactIn(message: String, model: ChatModel): Contact {
    val agent = createAgent(model) { systemPrompt = "Find the contact details." }
    return agent.invoke<Contact>(message)
}

suspend fun main() {
    val message = "Hi, Ada here, from Lovelace Ltd. Can you call me back?"
    val contact = contactIn(message, openAi("gpt-6-luna"))
    println("${contact.name} of ${contact.company}, ${contact.email ?: "no address"}")
}
