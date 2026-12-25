package dev.kpui.backend.feedback

import dev.kpui.backend.auth.AccountData
import dev.kpui.backend.auth.rateLimited
import dev.kpui.backend.core.FieldError
import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemCodes
import dev.kpui.backend.core.ProblemException
import dev.kpui.backend.core.invalidRequest
import dev.kpui.backend.db.Database
import dev.kpui.backend.db.queryList
import dev.kpui.backend.db.update
import kotlinx.serialization.Serializable
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** The feedback service's settings; the service is off without them. */
public data class FeedbackConfig(
    /** The repository the issues go to, as `owner/name`. */
    val repository: String,
    /** A token that may create issues there and nothing else (fine-grained, "Issues: read and write"). */
    val token: String,
    /** GitHub's API; another address only for tests and GitHub Enterprise. */
    val api: String = "https://api.github.com",
    /** How many reports one client address may send in an hour. */
    val perHour: Int = 5,
    /** How many reports the service takes in an hour from everyone together. */
    val perHourTotal: Int = 60,
    /** How long an address a sender left to be answered at is kept. */
    val contactRetention: Duration = Feedback.DEFAULT_CONTACT_RETENTION,
) {
    init {
        require(REPOSITORY.matches(repository)) { "kpui.feedback.github-repository is owner/name: $repository" }
        require(token.isNotBlank()) { "kpui.feedback.github-token is needed with kpui.feedback.github-repository" }
        val uri = runCatching { URI(api) }.getOrNull()
        require(uri?.host != null && (uri.scheme == "https" || (uri.scheme == "http" && (uri.host == "localhost" || uri.host == "127.0.0.1"))) && !api.endsWith("/")) {
            "kpui.feedback.github-api is an https address without a trailing slash: $api"
        }
        require(perHour >= 1 && perHourTotal >= perHour) { "kpui.feedback.per-hour is at least 1 and at most kpui.feedback.per-hour-total" }
    }

    override fun toString(): String = "FeedbackConfig(repository=$repository, api=$api, perHour=$perHour, perHourTotal=$perHourTotal)"

    private companion object {
        val REPOSITORY = Regex("^[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9._-]{1,100}$")
    }
}

/** `FeedbackReport`: what an app sends (kpui's docs/USER-FEEDBACK.md). */
@Serializable
public data class FeedbackReport(
    val app: String,
    val kind: String,
    val text: String,
    val kpui: String? = null,
    val platform: String? = null,
    val contact: String? = null,
)

/** `FeedbackReceipt`: the issue a report became. */
@Serializable
public data class FeedbackReceipt(val issue: Long, val url: String)

/** An address a sender left, as the operator reads it. */
public data class FeedbackContact(val issue: Long, val url: String, val contact: String, val createdAt: Instant)

/** The problem codes of feedback (the contract's `Problem.code`). */
public object FeedbackCodes {
    /** The issue tracker did not take the report; the app offers its other ways. */
    public const val TRACKER_FAILED: String = "feedback.tracker_failed"
}

/**
 * Feedback from the apps for people without a GitHub account (docs/architecture.md,
 * "Feedback"): a report becomes an issue in the project's repository, made with a token only
 * this server has, so that no app carries one.
 *
 * The route is open to anyone, and what comes in is published under the project's name, so
 * the service is narrow: a few reports an hour per client address and a ceiling for everyone
 * together, fields and lengths checked, and nobody mentioned and nothing referred to (`@name`
 * in a report notifies nobody, `owner/name#1` leaves no trace in that issue). The sender's
 * address is counted in memory for the hour and never stored or logged.
 * An address the sender left to be answered at stays out of the public issue; it is kept
 * beside the issue's number for the operator and deleted after [FeedbackConfig.contactRetention].
 */
public class Feedback(
    private val db: Database,
    private val clock: Clock = Clock.systemUTC(),
    private val config: FeedbackConfig? = null,
    tracker: IssueTracker? = null,
) : AccountData {
    private val tracker: IssueTracker? = tracker ?: config?.let(::GitHubIssues)
    private val perAddress = ConcurrentHashMap<String, ArrayDeque<Long>>()
    private val total = ArrayDeque<Long>()

    /** Whether the service is configured; without, its route answers 404. */
    public val enabled: Boolean get() = config != null

    /**
     * Takes [report] from the client at [address] and makes its issue. Invalid fields are a
     * 400, too many reports a 429, a tracker that does not take it a 502; in each case the app
     * keeps the report and offers its other ways.
     */
    public suspend fun submit(address: String, report: FeedbackReport): FeedbackReceipt {
        val config = config
        val tracker = tracker
        if (config == null || tracker == null) {
            throw ProblemException(Problem(title = "Not found", status = 404, code = ProblemCodes.NOT_FOUND, detail = "This server takes no feedback."))
        }
        val text = report.text.trim()
        val errors = buildList {
            if (report.app.isBlank() || report.app.length > MAX_APP || report.app.any { it.isISOControl() }) add(FieldError("app", "is 1 to $MAX_APP characters on one line"))
            if (report.kind !in KINDS) add(FieldError("kind", "is wish, bug or other"))
            if (text.isEmpty() || text.length > MAX_TEXT) add(FieldError("text", "is 1 to $MAX_TEXT characters"))
            if (report.kpui != null && (report.kpui.length > MAX_VERSION || report.kpui.any { it.isISOControl() })) add(FieldError("kpui", "is at most $MAX_VERSION characters on one line"))
            if (report.platform != null && (report.platform.length > MAX_LINE || report.platform.any { it.isISOControl() })) add(FieldError("platform", "is at most $MAX_LINE characters on one line"))
            if (report.contact != null && (report.contact.length > MAX_LINE || report.contact.any { it.isISOControl() })) add(FieldError("contact", "is at most $MAX_LINE characters on one line"))
        }
        if (errors.isNotEmpty()) throw invalidRequest(errors)
        // Only a valid report counts, so that a mistake of the app's does not lock a person out.
        take(address, config)?.let { throw rateLimited(it) }

        val (label, tag) = KINDS.getValue(report.kind)
        val app = report.app.trim()
        val issue = tracker.create(title(app, label, text), body(app, text, report.kpui, report.platform), listOf(LABEL, tag))
            ?: throw ProblemException(
                Problem(title = "Not passed on", status = 502, code = FeedbackCodes.TRACKER_FAILED, detail = "The report could not be passed on just now. Send it another way."),
            )
        report.contact?.trim()?.takeIf { it.isNotEmpty() }?.let { contact ->
            db.write {
                it.update(
                    "INSERT INTO feedback_contacts (issue_number, issue_url, contact, created_at) VALUES (?, ?, ?, ?) ON CONFLICT (issue_number) DO NOTHING",
                    issue.number, issue.url.take(MAX_URL), contact, clock.millis(),
                )
            }
        }
        return FeedbackReceipt(issue.number, issue.url)
    }

    /** The addresses senders left, newest first, for the operator. */
    public suspend fun contacts(): List<FeedbackContact> = db.read { connection ->
        connection.queryList("SELECT issue_number, issue_url, contact, created_at FROM feedback_contacts ORDER BY created_at DESC, issue_number DESC") {
            FeedbackContact(it.getLong(1), it.getString(2), it.getString(3), Instant.ofEpochMilli(it.getLong(4)))
        }
    }

    /** Deletes the address left with the report that became [issue]; whether there was one. */
    public suspend fun forgetContact(issue: Long): Boolean = db.write { it.update("DELETE FROM feedback_contacts WHERE issue_number = ?", issue) == 1 }

    /** Senders have no account: nothing of theirs is in an account's export. */
    override suspend fun exportFiles(accountId: UUID): Map<String, String> = emptyMap()

    /** Deletes the addresses senders left longer ago than [FeedbackConfig.contactRetention]. */
    override suspend fun purge(expiredBefore: Instant): Int {
        // Also with the service turned off again: what it stored before still runs out.
        val keep = config?.contactRetention ?: DEFAULT_CONTACT_RETENTION
        return db.write { it.update("DELETE FROM feedback_contacts WHERE created_at < ?", clock.instant().minus(keep).toEpochMilli()) }
    }

    /** Counts a report of [address]: null if it may come, else the seconds until one may. */
    private fun take(address: String, config: FeedbackConfig): Long? = synchronized(total) {
        val now = clock.millis()
        val from = now - HOUR
        while (total.isNotEmpty() && total.first() <= from) total.removeFirst()
        perAddress.values.removeIf { times ->
            while (times.isNotEmpty() && times.first() <= from) times.removeFirst()
            times.isEmpty()
        }
        val own = perAddress[address]
        val wait = when {
            own != null && own.size >= config.perHour -> own.first() + HOUR - now
            total.size >= config.perHourTotal -> total.first() + HOUR - now
            else -> null
        }
        if (wait != null) return@synchronized (wait + 999) / 1000
        perAddress.getOrPut(address) { ArrayDeque() }.addLast(now)
        total.addLast(now)
        null
    }

    public companion object {
        /** The label every issue of the service gets, with `bug`, `enhancement` or `question`. */
        public const val LABEL: String = "feedback"

        /** The most characters of a report's text, as the apps cut it. */
        public const val MAX_TEXT: Int = 8000

        /** The route's body limit: the longest text in the widest characters, escaped, and the other fields. */
        public const val BODY_LIMIT: Long = 128 * 1024

        /** How long an address a sender left is kept unless the operator sets another time. */
        public val DEFAULT_CONTACT_RETENTION: Duration = Duration.ofDays(90)

        private const val MAX_APP = 64
        private const val MAX_VERSION = 64
        private const val MAX_LINE = 200
        private const val MAX_URL = 500
        private const val TITLE_TEXT = 60
        private const val HOUR = 3_600_000L

        /** What a title says for each kind, and the label the issue gets. */
        private val KINDS = mapOf("wish" to ("Wish" to "enhancement"), "bug" to ("Bug" to "bug"), "other" to ("Feedback" to "question"))

        /** `[App] Wish: first line`, as the apps' mail and their GitHub link write it. */
        internal fun title(app: String, label: String, text: String): String {
            val first = text.lineSequence().first().trim()
            return "[${quiet(app)}] $label: " + quiet(if (first.length > TITLE_TEXT) first.take(TITLE_TEXT - 1).trimEnd() + "…" else first)
        }

        /** The text, then what the sender chose to add about the app. */
        internal fun body(app: String, text: String, kpui: String?, platform: String?): String = buildString {
            append(quiet(text))
            append("\n\n---\n")
            append("App: ").append(quiet(app)).append('\n')
            kpui?.takeIf { it.isNotBlank() }?.let { append("kpui: ").append(quiet(it.trim())).append('\n') }
            platform?.takeIf { it.isNotBlank() }?.let { append("Platform: ").append(quiet(it.trim())).append('\n') }
            append("\nSent with the app's feedback form, without a GitHub account.\n")
        }

        /**
         * [text] so that it mentions nobody and refers to nothing. GitHub notifies `@name` and
         * `@org/team`, and writes "mentioned this issue" under every issue, pull request and
         * commit a text refers to, in any repository; what an anonymous sender writes must do
         * neither under the project's name.
         *
         * The text stays readable: a zero-width space breaks what GitHub would recognize
         * ([RECOGNIZED]), and an address on github.com goes through `redirect.github.com`,
         * GitHub's own way to link without leaving a reference.
         */
        internal fun quiet(text: String): String =
            text.replace(GITHUB_HOST, "redirect.github.com").replace(RECOGNIZED) { it.value + "\u200B" }

        /**
         * `github.com` and `www.github.com`, but no other host that ends or begins like it. An
         * underscore beside it is Markdown's emphasis, not a part of the host, and Markdown drops
         * a backslash before a dot.
         */
        private val GITHUB_HOST = Regex("""(?<![a-z0-9.-])(?:www\\?\.)?github\\?\.com(?![a-z0-9-])""", RegexOption.IGNORE_CASE)

        /**
         * What a zero-width space goes behind: `@name`; the `#` of `#1` and `owner/name#1`; `GH-1`;
         * and what could hide one of these or an address from the lines above, since GitHub reads
         * the text as Markdown: entities (`&num;`), HTML tags, the targets of Markdown links, and
         * hosts with escaped or non-ASCII characters.
         */
        private val RECOGNIZED = Regex(
            """@|#(?=[0-9])|GH-(?=[0-9])|&(?=#?[a-z0-9]+;)|<(?=[a-z/!?])|](?=[(\[:])|https?:(?=//[^/\s]*[%\u0080-\uFFFF])""",
            RegexOption.IGNORE_CASE,
        )
    }
}
