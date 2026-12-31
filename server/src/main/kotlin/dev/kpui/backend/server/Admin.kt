package dev.kpui.backend.server

import com.typesafe.config.ConfigFactory
import dev.kpui.backend.auth.Auth
import dev.kpui.backend.auth.Roles
import dev.kpui.backend.db.Dialect
import dev.kpui.backend.db.ServerState
import java.io.BufferedReader
import java.io.File
import java.io.PrintStream

/**
 * `kpui-backend admin ...`: the administration that a family's server needs without a web
 * interface. It runs on the configured database while the server may be running.
 */
public object AdminCommand {
    /** Runs [args] (after `admin`); returns the process's exit code. */
    public suspend fun run(services: Services, args: List<String>, input: BufferedReader, out: PrintStream, err: PrintStream): Int =
        run(services, args, input, out, err, FirstAccount("http://localhost:8080", draw = false))

    internal suspend fun run(services: Services, args: List<String>, input: BufferedReader, out: PrintStream, err: PrintStream, firstAccount: FirstAccount): Int {
        val auth = services.auth
        val flags = args.filter { it.startsWith("--") }.toSet()
        val words = args.filterNot { it.startsWith("--") }
        val role = if ("--admin" in flags) Roles.ADMIN else Roles.MEMBER
        val allowed = if (words.firstOrNull() == "reset-password") "--totp-off" else "--admin"
        val unknown = flags - allowed
        if (unknown.isNotEmpty()) {
            err.println("Unknown option: ${unknown.first()}")
            return 2
        }
        return when (words.firstOrNull()) {
            "create-user" -> {
                if (words.size != 3) {
                    err.println("Usage: kpui-backend admin create-user <username> <display name> [--admin]")
                    return 2
                }
                val password = password(words[1], input, err) ?: return 2
                try {
                    val account = auth.createAccount(words[1], words[2], password, role)
                    out.println("Created ${account.role} ${account.username}")
                    0
                } catch (e: IllegalArgumentException) {
                    err.println(e.message)
                    1
                }
            }
            "reset-password" -> {
                if (words.size != 2) {
                    err.println("Usage: kpui-backend admin reset-password <username> [--totp-off]")
                    return 2
                }
                if (auth.findAccount(words[1]) == null) {
                    err.println("There is no account ${words[1]}")
                    return 1
                }
                val password = password(words[1], input, err) ?: return 2
                try {
                    val totpOff = "--totp-off" in flags
                    val left = auth.resetPassword(words[1], password, totpOff)
                    out.println("${words[1]} has the new password" + if (totpOff) " and signs in without a code" else "")
                    if (left != null && !left.isEmpty) {
                        val what = listOf(left.devices to "device", left.apiTokens to "API token", left.passkeys to "passkey")
                            .filter { it.first > 0 }.joinToString { (count, name) -> if (count == 1) "1 $name" else "$count ${name}s" }
                        out.println("Still signed in as before: $what")
                        out.println("If somebody else knew the old password, ${words[1]} should look through these in the app and remove what is not theirs.")
                    }
                    0
                } catch (e: IllegalArgumentException) {
                    err.println(e.message)
                    1
                }
            }
            "backup" -> {
                // SQLite only: PostgreSQL is backed up with pg_dump (deploy/backup.sh).
                if (words.size > 2) {
                    err.println("Usage: kpui-backend admin backup [<file>]")
                    return 2
                }
                if (services.db.dialect != Dialect.SQLITE) {
                    err.println("admin backup copies SQLite; back up PostgreSQL with pg_dump (deploy/backup.sh)")
                    return 1
                }
                val backups = services.backups
                if (words.size == 1 && backups == null) {
                    err.println("Backups are off (kpui.backups.enabled). For a copy of the database alone: kpui-backend admin backup <file>")
                    return 1
                }
                if (words.size == 1) {
                    out.println("Backed up to ${backups!!.make()}")
                    return 0
                }
                val target = File(words[1])
                if (target.exists()) {
                    err.println("$target exists already")
                    return 1
                }
                services.db.copyTo(target.toPath())
                out.println("Backed up to $target")
                0
            }
            "renew-epoch" -> {
                // After a restore: every device's sync token names the old epoch, so each takes a
                // full snapshot instead of trusting positions the restored data may lack.
                out.println("New epoch ${ServerState.renewEpoch(services.db)}")
                0
            }
            "feedback-contacts" -> {
                // The addresses are not in the public issues; this is where the operator reads them.
                val contacts = services.feedback.contacts()
                if (contacts.isEmpty()) out.println("No sender of feedback left an address.")
                contacts.forEach { out.println("#${it.issue}\t${it.createdAt}\t${it.contact}\t${it.url}") }
                0
            }
            "feedback-forget" -> {
                val issue = words.getOrNull(1)?.removePrefix("#")?.toLongOrNull()
                if (words.size != 2 || issue == null) {
                    err.println("Usage: kpui-backend admin feedback-forget <issue number>")
                    return 2
                }
                out.println(if (services.feedback.forgetContact(issue)) "Deleted the address left with #$issue" else "No address was left with #$issue")
                0
            }
            "first-account" -> {
                if (words.size != 1) {
                    err.println("Usage: kpui-backend admin first-account")
                    return 2
                }
                firstAccount.show(auth, out, err)
            }
            "invite" -> {
                if (words.size != 1) {
                    err.println("Usage: kpui-backend admin invite [--admin]")
                    return 2
                }
                out.println(auth.createInvite(role))
                0
            }
            else -> {
                err.println("Unknown admin command. ${CommandLine.USAGE}")
                2
            }
        }
    }
}

/** Asks for a password on standard input, not as an argument: arguments show in the process list. */
private fun password(username: String, input: BufferedReader, err: PrintStream): String? {
    val password = System.console()?.readPassword("Password for $username: ")?.let(::String) ?: input.readLine()
    if (password == null) err.println("No password on standard input")
    return password
}

/** The development accounts of `dev/seed.conf`, made by `--dev` where they do not exist yet. */
public object DevSeed {
    /** Creates the accounts of [file] that are missing; returns the usernames created. */
    public suspend fun apply(auth: Auth, file: File): List<String> {
        if (!file.isFile) return emptyList()
        val accounts = ConfigFactory.parseFile(file).getConfigList("accounts")
        return accounts.mapNotNull { account ->
            val username = account.getString("username")
            if (auth.findAccount(username) != null) return@mapNotNull null
            auth.createAccount(username, account.getString("display-name"), account.getString("password"), account.getString("role"))
            username
        }
    }
}
