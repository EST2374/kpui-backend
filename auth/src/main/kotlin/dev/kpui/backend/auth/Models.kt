package dev.kpui.backend.auth

import kotlinx.serialization.Serializable

/*
 * The bodies of the auth, account and devices routes, as the contract names them. Field names
 * are camelCase here and snake_case on the wire (the server's JSON naming strategy).
 */

/** The platforms the contract knows (`Platform`); it is extensible, so clients add values later. */
public val PLATFORMS: Set<String> = setOf("android", "linux", "windows", "macos", "web", "other")

/** The roles an account can have (`Account.role`). */
public object Roles {
    /** May invite others; the first account is one. */
    public const val ADMIN: String = "admin"

    /** Everybody else. */
    public const val MEMBER: String = "member"

    /** Both. */
    public val ALL: Set<String> = setOf(ADMIN, MEMBER)
}

/** `DeviceInfo`: how a device names itself when it signs in. */
@Serializable
public data class DeviceInfo(val name: String, val platform: String)

/** `LoginRequest`. */
@Serializable
public data class LoginRequest(val username: String, val password: String, val device: DeviceInfo) {
    override fun toString(): String = "LoginRequest(username=$username, device=$device)"
}

/** `RegisterRequest`. */
@Serializable
public data class RegisterRequest(
    val inviteToken: String,
    val username: String,
    val displayName: String,
    val password: String,
    val device: DeviceInfo,
) {
    override fun toString(): String = "RegisterRequest(username=$username, device=$device)"
}

/** `RefreshRequest`. */
@Serializable
public data class RefreshRequest(val refreshToken: String) {
    override fun toString(): String = "RefreshRequest"
}

/** `Account`. */
@Serializable
public data class AccountView(
    val id: String,
    val username: String,
    val displayName: String,
    val role: String,
    val personalSpaceId: String,
    val createdAt: String,
)

/** `Device`: a device session as its account sees it. */
@Serializable
public data class DeviceView(
    val id: String,
    val name: String,
    val platform: String,
    val createdAt: String,
    val lastSeenOn: String,
    val current: Boolean,
)

/** `DevicePage`. */
@Serializable
public data class DevicePage(val items: List<DeviceView>, val nextCursor: String? = null)

/** `DeviceUpdate`. */
@Serializable
public data class DeviceUpdate(val name: String)

/** `Session`: the tokens of a signed-in device, with its account and device. */
@Serializable
public data class SessionView(
    val accessToken: String,
    val accessExpiresAt: String,
    val refreshToken: String,
    val refreshExpiresAt: String,
    val account: AccountView,
    val device: DeviceView,
) {
    override fun toString(): String = "SessionView(account=${account.id}, device=${device.id})"
}

/** What the auth module exports of an account (`account.json` in the export). */
@Serializable
public data class AccountExport(
    val account: AccountView,
    val devices: List<ExportedDevice>,
    val invitesCreated: List<ExportedInvite>,
)

/** A device session in the export, revoked ones included. */
@Serializable
public data class ExportedDevice(
    val id: String,
    val name: String,
    val platform: String,
    val createdAt: String,
    val lastSeenOn: String,
    val revokedAt: String? = null,
)

/** An invite the account made, without its token. */
@Serializable
public data class ExportedInvite(
    val role: String,
    val createdAt: String,
    val expiresAt: String,
    val usedAt: String? = null,
)
