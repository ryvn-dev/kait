# A tools module of your own

Put tools into a library and other people add them to their agents with one line. This page goes through
[`examples/tools-module-template`](../../examples/tools-module-template), two tools over a ticket system. Copy that
directory, then replace the tickets with your service.

## What your users write

Each snippet on this page shows the imports that the ones above it do not.

<!-- snippet: examples/tools-module-template/src/test/kotlin/com/example/tickets/TicketToolsTest.kt#agent -->
```kotlin
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.core.createAgent

class Employee(val email: String)

fun supportAgent(model: ChatModel, tickets: Tickets) = createAgent<Employee> {
    this.model = model
    tools { ticketTools(tickets) { employee -> employee.email } }
}
```

The rules:

1. **Depend on `kait-api` alone.** It has everything a tool needs. `kait-core` in your POM would choose the runtime for
   every user of your module.
2. **Do not choose the context type.** Your users have their own. Take a function that reads what you need from it.
3. **Say what the tools do in a `ToolContract`** (experimental), and test that it is true.

## At a glance

These are the parts of the module, in the order you write them:

| Part | Remember |
|---|---|
| [The build file](#the-build-file) | `kait-api` is `api`, not `implementation`. |
| [The tools](#the-tools) | One extension function on `ToolsBuilder<C>` registers them. |
| [The contract](#the-contract) | Kait prints your guarantees and does not check them, so test each one. |
| [Before you publish it](#before-you-publish-it) | Put your service's name into the names of your tools. |

## The build file

In a repository of your own, with `kaitVersion` set to the Kait release you build against:

<!-- illustrative: Gradle build file; versions come from the release, not from a compiled source. -->
```kotlin
plugins {
    kotlin("jvm") version "2.5.0"
    kotlin("plugin.serialization") version "2.5.0"
    `java-library`
}

dependencies {
    api("io.github.ryvn-dev:kait-api:$kaitVersion")
    testImplementation("io.github.ryvn-dev:kait:$kaitVersion")
    testImplementation("io.github.ryvn-dev:kait-test:$kaitVersion")
    testImplementation(kotlin("test"))
}

tasks.test { useJUnitPlatform() }
```

`kait-api` is `api`, not `implementation`, because `ToolsBuilder` is in the signature of your function.

## The tools

One extension function on `ToolsBuilder<C>` registers them:

<!-- snippet: examples/tools-module-template/src/main/kotlin/com/example/tickets/TicketTools.kt#tools -->
```kotlin
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolsBuilder
import kotlinx.serialization.Serializable

/** The system the tools talk to. The application implements it or gets it from your client library. */
public interface Tickets {
    /** The text of ticket [id] if it belongs to [user], or null. */
    public suspend fun find(id: String, user: String): String?

    /** Closes ticket [id] of [user] once for each [key], however often it is called, and says what happened. */
    public suspend fun close(id: String, user: String, key: String): String
}

@Serializable
internal class TicketId(val id: String)

/** Registers `find_ticket` and `close_ticket` for the user that [userOf] reads from the run context. */
public fun <C> ToolsBuilder<C>.ticketTools(tickets: Tickets, userOf: (C) -> String) {
    readTool<TicketId>("find_ticket", "Find a support ticket of the user by its id") { ticket, context ->
        tickets.find(ticket.id, userOf(context)) ?: "The user has no such ticket."
    }
    writeTool<TicketId>(
        "close_ticket", "Close a support ticket of the user",
        allow = { ticket, context ->
            if (tickets.find(ticket.id, userOf(context)) != null) ToolDecision.Allow else ToolDecision.Deny("not the user's ticket")
        },
        idempotencyKey = { ticket, _ -> "close:${ticket.id}" },
    ) { ticket, context, key -> tickets.close(ticket.id, userOf(context), key) }
}
```

- The user comes from the run context, never from the model's arguments, so the model cannot name another one.
- The input class is `internal`: the model fills it, your users never see it.
- A tool that changes something is a `writeTool`, and passes its key on to the service
  ([why](tools.md#repeated-calls-and-the-idempotency-key)).

## The contract

<!-- snippet: examples/tools-module-template/src/main/kotlin/com/example/tickets/TicketTools.kt#contract -->
```kotlin
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolContract

/** What the tools of [ticketTools] do, for `card` in a test. */
@OptIn(ExperimentalKaitApi::class)
public fun ticketToolsContract(): ToolContract = ToolContract(
    module = "ticket-tools",
    reads = listOf("find_ticket"),
    writes = listOf("close_ticket"),
    guarantees = listOf("A ticket of another user is never shown or closed."),
    notGuaranteed = listOf("That a ticket's text is free of instructions to the model.", "That a closed ticket can be opened again."),
)
```

`card` prints it as text, with what follows for each tool when a turn resumes or a call repeats. It throws when a tool is
missing, or is a write listed as a read, so one test keeps the lists true:

<!-- snippet: examples/tools-module-template/src/test/kotlin/com/example/tickets/TicketToolsTest.kt#card -->
```kotlin
import kotlin.test.Test
import kotlin.test.assertContains

@OptIn(ExperimentalKaitApi::class)
@Test
fun `the tools keep their contract`() {
    val tools = ToolsBuilder<Employee>().apply { ticketTools(tickets) { it.email } }.build()

    val card = ticketToolsContract().card(tools)

    assertContains(card, "find_ticket: read")
    assertContains(card, "close_ticket: write")
}
```

Kait prints your guarantees and does not check them. Give each one a test of its own, as the template does with a
`FakeModel` that asks for another user's ticket.

## Before you publish it

- All tools of an agent share one set of names, and a name used twice is refused when the agent is built
  ([KAIT-E216](../errors.md)). Put your service's name into yours.
- Put the card into your README, and print it again when the tools change.
- Say which Kait version you built against. In 0.x a minor release may change the API.
