@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.runs

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunRegistry
import dev.ryvn.kait.ktor.Kait
import dev.ryvn.kait.ktor.kaitRuns
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.routing.routing
import kotlin.time.Duration.Companion.minutes

data class Traveller(val id: String)

fun Application.bookingRuns(agent: Agent<Traveller>) {
    // region run-routes
    install(Kait) {
        principalId = { call -> call.principal<UserIdPrincipal>()?.name }
    }
    val runs = RunRegistry(agent, scope = this, maxEventsPerRun = 1024, retention = 5.minutes)
    routing {
        authenticate {
            kaitRuns(
                runs,
                context = { call -> Traveller(requireNotNull(call.principal<UserIdPrincipal>()).name) },
                path = "/runs",
            )
        }
    }
    // endregion
}
