package dev.kpui.backend.server

import com.typesafe.config.ConfigFactory
import dev.kpui.backend.auth.Auth
import dev.kpui.backend.auth.Roles
import java.io.BufferedReader
import java.io.File
import java.io.PrintStream

/**
 * `kpui-backend admin ...`: the administration that a family's server needs without a web
 * interface. It runs on the configured database while the server may be running.
 */
public object AdminCommand {
    /** Runs [args] (after `admin`); returns the process's exit code. */
    public suspend fun run(auth: Auth, args: List<String>, input: BufferedReader, out: PrintStream, err: PrintStream): Int {
        val flags = args.filter { it.startsWith("--") }.toSet()
        val words = args.filterNot { it.startsWith("--") }
        val role = if ("--admin" in flags) Roles.ADMIN else Roles.MEMBER
        val unknown = flags - "--admin"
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
                // From standard input, not an argument: arguments show in the process list.
                val password = System.console()?.readPassword("Password for ${words[1]}: ")?.let(::String)
                    ?: input.readLine()
                if (password == null) {
                    err.println("No password on standard input")
                    return 2
                }
                try {
                    val account = auth.createAccount(words[1], words[2], password, role)
                    out.println("Created ${account.role} ${account.username}")
                    0
                } catch (e: IllegalArgumentException) {
                    err.println(e.message)
                    1
                }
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
