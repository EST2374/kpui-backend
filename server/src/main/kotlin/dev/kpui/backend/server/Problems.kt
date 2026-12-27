package dev.kpui.backend.server

import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemCodes
import dev.kpui.backend.core.ProblemException
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.ContentTransformationException
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respondText
import io.ktor.util.cio.ChannelIOException
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("dev.kpui.backend.server.Problems")

/** The `application/problem+json` media type of RFC 9457. */
public val ProblemJson: ContentType = ContentType("application", "problem+json")

/** Answers with [problem] as `application/problem+json`. */
public suspend fun ApplicationCall.respondProblem(problem: Problem) {
    respondText(KpuiJson.encodeToString(Problem.serializer(), problem), ProblemJson, HttpStatusCode.fromValue(problem.status))
}

/**
 * Turns everything that goes wrong into problem details. Details for people say what to do;
 * internals (exception messages, SQL, stack traces) go only to the log, under the request id.
 */
internal fun Application.installProblems() {
    install(StatusPages) {
        exception<ProblemException> { call, e ->
            e.headers.forEach { (name, value) -> call.response.headers.append(name, value) }
            call.respondProblem(e.problem)
        }
        exception<PayloadTooLargeException> { call, _ ->
            call.respondProblem(
                Problem(
                    title = "Request too large",
                    status = 413,
                    code = ProblemCodes.REQUEST_TOO_LARGE,
                    detail = "The body of the request is larger than this route accepts.",
                ),
            )
        }
        exception<BadRequestException> { call, _ ->
            // The exception's message can quote the request; it stays out of the answer.
            call.respondProblem(
                Problem(
                    title = "Invalid request",
                    status = 400,
                    code = ProblemCodes.REQUEST_INVALID,
                    detail = "The body or a parameter of the request is malformed.",
                ),
            )
        }
        // No body, or one whose Content-Type the route does not read: the caller's mistake, like a
        // body that is no JSON. Without this it was an "Internal error" with a stack trace in the
        // log, for anyone who asked without signing in.
        exception<ContentTransformationException> { call, _ ->
            call.respondProblem(
                Problem(
                    title = "Invalid request",
                    status = 400,
                    code = ProblemCodes.REQUEST_INVALID,
                    detail = "The request has no body, or its Content-Type is not the one this route reads.",
                ),
            )
        }
        // The client went away: an app was closed with its event stream open, a download was left.
        // Nobody is there to answer, and nothing failed here.
        exception<ChannelIOException> { _, e -> log.debug("The client went away", e) }
        exception<Throwable> { call, e ->
            log.error("Unhandled failure", e)
            call.respondProblem(
                Problem(
                    title = "Internal error",
                    status = 500,
                    code = ProblemCodes.INTERNAL,
                    detail = "The server failed. The X-Request-Id header names this request in its log.",
                ),
            )
        }
        status(HttpStatusCode.NotFound) { call, _ ->
            call.respondProblem(Problem(title = "Not found", status = 404, code = ProblemCodes.NOT_FOUND))
        }
        status(HttpStatusCode.MethodNotAllowed) { call, _ ->
            call.respondProblem(Problem(title = "Method not allowed", status = 405, code = ProblemCodes.METHOD_NOT_ALLOWED))
        }
    }
}
