package dev.kpui.backend.sync

import dev.kpui.backend.auth.Principal
import dev.kpui.backend.auth.Tokens
import dev.kpui.backend.core.Ids
import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemCodes
import dev.kpui.backend.core.ProblemException
import dev.kpui.backend.db.Database
import dev.kpui.backend.db.queryList
import dev.kpui.backend.db.queryOne
import dev.kpui.backend.db.update
import java.sql.Connection
import java.sql.ResultSet
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Shared spaces (B7): a family's shopping list, a shared album. Every space has exactly one
 * owner, who renames, deletes, invites and decides roles; editors write, viewers read. A
 * personal space is never shared. Accounts join with an invitation token that the owner passes
 * on (a link, a QR code), so that nobody can look up who else has an account on the server.
 *
 * Joining needs nothing else from sync: the next pull includes the new space from its first
 * entity on, and a space the account left is no longer pulled. Membership changes are told to
 * the accounts' events streams, so that their apps list their spaces again.
 */
public class Spaces(
    private val db: Database,
    private val sync: SyncEngine,
    private val clock: Clock = Clock.systemUTC(),
    /** Called with the ids of deleted spaces after they are gone from the database: their blobs go. */
    private val onDeleted: suspend (List<String>) -> Unit = {},
    private val invitationTtl: Duration = Duration.ofDays(7),
) {
    private val ids = Ids(clock)

    /** Makes a shared space owned by [principal]'s account. */
    public suspend fun create(principal: Principal, name: String): SpaceView {
        val id = ids.next().toString()
        val now = clock.millis()
        db.write { connection ->
            connection.update("INSERT INTO spaces (id, kind, name, created_at) VALUES (?, 'shared', ?, ?)", id, name, now)
            connection.update("INSERT INTO space_members (space_id, account_id, role, joined_at) VALUES (?, ?, 'owner', ?)", id, principal.accountId.toString(), now)
        }
        sync.membershipChanged(listOf(principal.accountId.toString()), id)
        return SpaceView(id, KIND_SHARED, name, ROLE_OWNER)
    }

    /** The space [spaceId] as [principal]'s account sees it. */
    public suspend fun get(principal: Principal, spaceId: String): SpaceView = db.read { view(it, principal, spaceId) }

    /** Renames a space; only its owner may. */
    public suspend fun rename(principal: Principal, spaceId: String, name: String): SpaceView = db.write { connection ->
        requireOwner(view(connection, principal, spaceId))
        connection.update("UPDATE spaces SET name = ? WHERE id = ?", name, spaceId)
        view(connection, principal, spaceId)
    }.also { notifyMembers(spaceId) }

    /** Deletes a shared space with everything in it, at once; only its owner may. */
    public suspend fun delete(principal: Principal, spaceId: String) {
        val members = db.write { connection ->
            sync.lock(connection, spaceId)
            val space = view(connection, principal, spaceId)
            requireOwner(space)
            requireShared(space)
            val members = memberIds(connection, spaceId)
            // Entities, references, blobs' rows, memberships and invitations go with it (cascades).
            connection.update("DELETE FROM spaces WHERE id = ?", spaceId)
            members
        }
        onDeleted(listOf(spaceId))
        sync.membershipChanged(members, spaceId)
    }

    // ---- members ----

    /** The members of a space, for any of them. */
    public suspend fun members(principal: Principal, spaceId: String): List<Member> = db.read { connection ->
        view(connection, principal, spaceId)
        connection.queryList(
            """SELECT m.account_id, a.username, a.display_name, m.role, m.joined_at FROM space_members m
               JOIN accounts a ON a.id = m.account_id WHERE m.space_id = ? ORDER BY m.joined_at, m.account_id""",
            spaceId,
        ) { memberRow(it) }
    }

    /**
     * Gives member [accountId] the role [role]; only the owner may. Making another member the
     * owner hands the space over: the old owner becomes an editor.
     */
    public suspend fun changeRole(principal: Principal, spaceId: String, accountId: String, role: String): Member {
        val member = db.write { connection ->
            // First of all: whoever waited here must see who the owner is by now.
            sync.lock(connection, spaceId)
            requireOwner(view(connection, principal, spaceId))
            val self = accountId == principal.accountId.toString()
            if (self && role != ROLE_OWNER) throw ownerRequired()
            connection.queryOne("SELECT role FROM space_members WHERE space_id = ? AND account_id = ?", spaceId, accountId) { it.getString(1) }
                ?: throw notFound("No such member.")
            if (role == ROLE_OWNER && !self) {
                connection.update("UPDATE space_members SET role = ? WHERE space_id = ? AND account_id = ?", ROLE_EDITOR, spaceId, principal.accountId.toString())
            }
            connection.update("UPDATE space_members SET role = ? WHERE space_id = ? AND account_id = ?", role, spaceId, accountId)
            member(connection, spaceId, accountId)
        }
        sync.membershipChanged(listOf(accountId, principal.accountId.toString()), spaceId)
        return member
    }

    /**
     * Removes member [accountId]: the owner removes others, and every member but the owner may
     * leave. The owner hands the space over or deletes it instead. The member's entities stay
     * in the space: they belong to it, not to who wrote them.
     */
    public suspend fun removeMember(principal: Principal, spaceId: String, accountId: String) {
        db.write { connection ->
            sync.lock(connection, spaceId)
            val space = view(connection, principal, spaceId)
            val self = accountId == principal.accountId.toString()
            when {
                space.kind != KIND_SHARED -> throw personalSpace()
                self && space.role == ROLE_OWNER -> throw ownerRequired()
                !self -> requireOwner(space)
            }
            val removed = connection.update("DELETE FROM space_members WHERE space_id = ? AND account_id = ?", spaceId, accountId)
            if (removed == 0) throw notFound("No such member.")
        }
        sync.membershipChanged(listOf(accountId), spaceId)
        notifyMembers(spaceId)
    }

    // ---- invitations ----

    /** Makes an invitation to a shared space for role [role]; only its owner may. The token is in the answer only. */
    public suspend fun invite(principal: Principal, spaceId: String, role: String): SpaceInvitation = db.write { connection ->
        val space = view(connection, principal, spaceId)
        requireOwner(space)
        requireShared(space)
        val id = ids.next().toString()
        val token = Tokens.next()
        val now = clock.millis()
        val expires = now + invitationTtl.toMillis()
        connection.update(
            "INSERT INTO space_invitations (id, space_id, token_hash, role, created_by, created_at, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
            id, spaceId, Tokens.hash(token), role, principal.accountId.toString(), now, expires,
        )
        SpaceInvitation(id, spaceId, role, Instant.ofEpochMilli(now).toString(), Instant.ofEpochMilli(expires).toString(), principal.accountId.toString(), token)
    }

    /** The open invitations of a space, for its owner. */
    public suspend fun invitations(principal: Principal, spaceId: String): List<SpaceInvitation> = db.read { connection ->
        requireOwner(view(connection, principal, spaceId))
        connection.queryList(
            "SELECT * FROM space_invitations WHERE space_id = ? AND expires_at > ? ORDER BY created_at, id",
            spaceId, clock.millis(),
        ) { invitationRow(it) }
    }

    /** Withdraws an invitation; only the space's owner may. */
    public suspend fun revokeInvitation(principal: Principal, spaceId: String, invitationId: String): Unit = db.write { connection ->
        requireOwner(view(connection, principal, spaceId))
        val deleted = connection.update("DELETE FROM space_invitations WHERE id = ? AND space_id = ?", invitationId, spaceId)
        if (deleted == 0) throw notFound("No such invitation.")
    }

    /** Joins the space of invitation [token] with its role; the invitation is used up. */
    public suspend fun join(principal: Principal, token: String): SpaceView {
        val space = db.write { connection ->
            val invitation = connection.queryOne(
                "SELECT * FROM space_invitations WHERE token_hash = ? AND expires_at > ?",
                Tokens.hash(token), clock.millis(),
            ) { invitationRow(it) } ?: throw invitationInvalid()
            sync.lock(connection, invitation.spaceId)
            // On PostgreSQL several can have found it, or it is being withdrawn: the row decides who
            // uses it up. What fails below rolls this back, and the invitation stays open.
            if (connection.update("DELETE FROM space_invitations WHERE id = ?", invitation.id) == 0) throw invitationInvalid()
            val account = principal.accountId.toString()
            if (connection.queryOne("SELECT 1 FROM space_members WHERE space_id = ? AND account_id = ?", invitation.spaceId, account) { true } != null) {
                throw ProblemException(Problem(title = "Already a member", status = 409, code = SpaceCodes.ALREADY_MEMBER, detail = "The account is in the space already."))
            }
            val count = connection.queryOne("SELECT COUNT(*) FROM space_members WHERE space_id = ?", invitation.spaceId) { it.getInt(1) } ?: 0
            if (count >= MAX_MEMBERS) {
                throw ProblemException(Problem(title = "Space full", status = 409, code = SpaceCodes.FULL, detail = "A space has at most $MAX_MEMBERS members."))
            }
            connection.update(
                "INSERT INTO space_members (space_id, account_id, role, joined_at) VALUES (?, ?, ?, ?)",
                invitation.spaceId, account, invitation.role, clock.millis(),
            )
            view(connection, principal, invitation.spaceId)
        }
        notifyMembers(space.id)
        return space
    }

    // ---- retention and export ----

    /** Deletes invitations that expired before [expiredBefore]; returns how many. */
    public suspend fun purgeExpiredInvitations(expiredBefore: Instant): Int = db.write {
        it.update("DELETE FROM space_invitations WHERE expires_at < ?", expiredBefore.toEpochMilli())
    }

    /** The open invitations [accountId] made, without tokens, for the export. */
    public suspend fun invitationsBy(accountId: UUID): List<SpaceInvitation> = db.read { connection ->
        connection.queryList("SELECT * FROM space_invitations WHERE created_by = ? ORDER BY created_at, id", accountId.toString()) { invitationRow(it) }
    }

    // ---- helpers ----

    /** The space as the account sees it; 404 if it is not a member, so that others' spaces stay unknown. */
    private fun view(connection: Connection, principal: Principal, spaceId: String): SpaceView =
        connection.queryOne(
            "SELECT s.id, s.kind, s.name, m.role FROM spaces s JOIN space_members m ON m.space_id = s.id WHERE s.id = ? AND m.account_id = ?",
            spaceId, principal.accountId.toString(),
        ) { SpaceView(it.getString(1), it.getString(2), it.getString(3), it.getString(4)) } ?: throw notFound("No such space.")

    private fun member(connection: Connection, spaceId: String, accountId: String): Member =
        connection.queryOne(
            """SELECT m.account_id, a.username, a.display_name, m.role, m.joined_at FROM space_members m
               JOIN accounts a ON a.id = m.account_id WHERE m.space_id = ? AND m.account_id = ?""",
            spaceId, accountId,
        ) { memberRow(it) } ?: throw notFound("No such member.")

    private fun memberIds(connection: Connection, spaceId: String): List<String> =
        connection.queryList("SELECT account_id FROM space_members WHERE space_id = ?", spaceId) { it.getString(1) }

    private suspend fun notifyMembers(spaceId: String) {
        sync.membershipChanged(db.read { memberIds(it, spaceId) }, spaceId)
    }

    private fun memberRow(row: ResultSet) = Member(
        accountId = row.getString(1),
        username = row.getString(2),
        displayName = row.getString(3),
        role = row.getString(4),
        joinedAt = Instant.ofEpochMilli(row.getLong(5)).toString(),
    )

    private fun invitationRow(row: ResultSet) = SpaceInvitation(
        id = row.getString("id"),
        spaceId = row.getString("space_id"),
        role = row.getString("role"),
        createdAt = Instant.ofEpochMilli(row.getLong("created_at")).toString(),
        expiresAt = Instant.ofEpochMilli(row.getLong("expires_at")).toString(),
        createdBy = row.getString("created_by"),
    )

    private fun requireOwner(space: SpaceView) {
        if (space.role != ROLE_OWNER) {
            throw ProblemException(Problem(title = "Not the owner", status = 403, code = SyncCodes.NO_ACCESS, detail = "Only the space's owner may do this."))
        }
    }

    private fun requireShared(space: SpaceView) {
        if (space.kind != KIND_SHARED) throw personalSpace()
    }

    private fun invitationInvalid() = ProblemException(
        Problem(title = "Invalid invitation", status = 403, code = SpaceCodes.INVITATION_INVALID, detail = "The invitation is unknown, used or expired."),
    )

    private fun personalSpace() = ProblemException(
        Problem(title = "Personal space", status = 409, code = SpaceCodes.PERSONAL_SPACE, detail = "The personal space cannot be shared, left or deleted."),
    )

    private fun ownerRequired() = ProblemException(
        Problem(title = "Owner required", status = 409, code = SpaceCodes.OWNER_REQUIRED, detail = "Make another member the owner first, or delete the space."),
    )

    private fun notFound(detail: String) = ProblemException(Problem(title = "Not found", status = 404, code = ProblemCodes.NOT_FOUND, detail = detail))

    public companion object {
        /** The most members a space may have. */
        public const val MAX_MEMBERS: Int = 50

        /** The roles of a member. */
        public const val ROLE_OWNER: String = "owner"
        public const val ROLE_EDITOR: String = "editor"
        public const val ROLE_VIEWER: String = "viewer"

        /** The kind of a space made with [create]. */
        public const val KIND_SHARED: String = "shared"
    }
}
