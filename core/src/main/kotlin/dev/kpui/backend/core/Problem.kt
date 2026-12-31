package dev.kpui.backend.core

import kotlinx.serialization.Serializable

/**
 * An error as every route answers it: RFC 9457 problem details with a stable machine-readable
 * [code]. The codes are listed in the contract (`Problem.code` in `api/openapi.yaml`); clients
 * branch on them, so a code never changes its meaning.
 */
@Serializable
public data class Problem(
    /** A URI reference naming the kind of problem; `about:blank` where the code says enough. */
    val type: String = "about:blank",
    /** A short summary for people, the same for every occurrence of the code. */
    val title: String,
    /** The HTTP status. */
    val status: Int,
    /** The stable code, for example `auth.invalid_credentials`. */
    val code: String,
    /** What went wrong this time, for people. Never internals (no SQL, no stack traces). */
    val detail: String? = null,
    /** Field errors of a `request.invalid` problem. */
    val errors: List<FieldError>? = null,
    /** The oldest contract the server takes, in a `client.outdated` problem. */
    val oldestContract: String? = null,
)

/** One invalid field of a request. */
@Serializable
public data class FieldError(
    /** The field's JSON path, for example `device.name`. */
    val field: String,
    /** What is wrong with it. */
    val message: String,
)

/** The codes of the problems the server itself answers; modules add their own. */
public object ProblemCodes {
    /** The request is malformed or invalid. */
    public const val REQUEST_INVALID: String = "request.invalid"

    /** The request's body is larger than the server accepts for the route. */
    public const val REQUEST_TOO_LARGE: String = "request.too_large"

    /** The route exists, but not with this method. */
    public const val METHOD_NOT_ALLOWED: String = "request.method_not_allowed"

    /** No such route, or no such resource for this account. */
    public const val NOT_FOUND: String = "not_found"

    /** A bug or an outage on the server; the log has the details under the request id. */
    public const val INTERNAL: String = "internal"

    /** Too many requests; the `Retry-After` header says when to try again. */
    public const val RATE_LIMITED: String = "rate_limited"
}

/**
 * Thrown anywhere in a request to answer with [problem], and with [headers] beside it (a 429's
 * `Retry-After`, a 401's `WWW-Authenticate`). It carries no stack trace: it is an answer, not a
 * failure of the server.
 */
public class ProblemException(
    public val problem: Problem,
    public val headers: Map<String, String> = emptyMap(),
) : RuntimeException(problem.title, null, false, false)

/** A `request.invalid` problem listing [errors]. */
public fun invalidRequest(errors: List<FieldError>, detail: String = "Some fields of the request are invalid."): ProblemException =
    ProblemException(Problem(title = "Invalid request", status = 400, code = ProblemCodes.REQUEST_INVALID, detail = detail, errors = errors))

/**
 * Collects the field errors of a request and throws them together, so that a client learns of
 * every invalid field at once:
 * ```
 * validate {
 *     check("username", username.isNotEmpty()) { "must not be empty" }
 * }
 * ```
 */
public inline fun validate(block: Validation.() -> Unit) {
    val validation = Validation().apply(block)
    if (validation.errors.isNotEmpty()) throw invalidRequest(validation.errors)
}

/** The errors found by a [validate] block. */
public class Validation {
    /** What was found so far. */
    public val errors: MutableList<FieldError> = mutableListOf()

    /** Records an error for [field] unless [ok]. */
    public inline fun check(field: String, ok: Boolean, message: () -> String) {
        if (!ok) errors += FieldError(field, message())
    }

    /**
     * Checks that [value] has between [min] and [max] characters, none of them NUL (U+0000): that
     * is no part of any text, and PostgreSQL has no place for it, where SQLite would store it.
     */
    public fun length(field: String, value: String, min: Int, max: Int) {
        check(field, NUL !in value) { "must not have a NUL character" }
        check(field, value.length in min..max) {
            if (min == max) "must have $min characters" else "must have between $min and $max characters"
        }
    }

    public companion object {
        /** The character no text that is stored or looked up may have; see [length]. */
        public const val NUL: Char = '\u0000'
    }
}
