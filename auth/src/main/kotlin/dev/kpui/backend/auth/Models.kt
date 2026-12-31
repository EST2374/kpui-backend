package dev.kpui.backend.auth

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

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

/**
 * The scopes of API tokens (`ApiTokenScope`). A device session may do everything; an API token
 * only what its scopes allow, and nothing that manages the account (docs/architecture.md).
 */
public object Scopes {
    /** Read the spaces the account can read: changes, the events stream, spaces, blobs. */
    public const val SYNC_READ: String = "sync:read"

    /** Change entities and upload blobs (but not manage spaces). */
    public const val SYNC_WRITE: String = "sync:write"

    /** Read contacts over CardDAV, and nothing else. */
    public const val CONTACTS_READ: String = "contacts:read"

    /** Change contacts and address books over CardDAV. */
    public const val CONTACTS_WRITE: String = "contacts:write"

    /** Read calendars, events and tasks over CalDAV, and nothing else. */
    public const val CALENDAR_READ: String = "calendar:read"

    /** Change calendars, events and tasks over CalDAV. */
    public const val CALENDAR_WRITE: String = "calendar:write"

    /** Every scope. */
    public val ALL: Set<String> = setOf(SYNC_READ, SYNC_WRITE, CONTACTS_READ, CONTACTS_WRITE, CALENDAR_READ, CALENDAR_WRITE)
}

/** `DeviceInfo`: how a device names itself when it signs in. */
@Serializable
public data class DeviceInfo(val name: String, val platform: String)

/** `LoginRequest`; [totpCode] is a TOTP code or a recovery code, for accounts that have TOTP. */
@Serializable
public data class LoginRequest(val username: String, val password: String, val device: DeviceInfo, val totpCode: String? = null) {
    override fun toString(): String = "LoginRequest(username=$username, device=$device)"
}

/** `Invite`: the answer to making one, the only time its token is shown. */
@Serializable
public data class InviteView(val id: String, val token: String, val expiresAt: String) {
    override fun toString(): String = "InviteView(id=$id, expiresAt=$expiresAt)"
}

/** `OpenInvite`: one that nobody used yet, without its token; [createdBy] is the username of the admin who made it. */
@Serializable
public data class OpenInvite(val id: String, val role: String, val createdAt: String, val expiresAt: String, val createdBy: String? = null)

/** `InviteList`. */
@Serializable
public data class InviteList(val items: List<OpenInvite>)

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

/** `ApiTokenCreate`: a new API token for a script. */
@Serializable
public data class ApiTokenCreate(
    val name: String,
    val scopes: List<String>,
    val expiresInDays: Int,
    val password: String,
) {
    override fun toString(): String = "ApiTokenCreate(name=$name, scopes=$scopes, expiresInDays=$expiresInDays)"
}

/** `ApiToken`: an API token as its account sees it, without the token. */
@Serializable
public data class ApiTokenView(
    val id: String,
    val name: String,
    val scopes: List<String>,
    val createdAt: String,
    val expiresAt: String,
    val lastUsedOn: String,
)

/** `ApiTokenList`. */
@Serializable
public data class ApiTokenList(val items: List<ApiTokenView>)

/** `NewApiToken`: the answer to creating one, the only time the token itself is shown. */
@Serializable
public data class NewApiToken(val token: String, val apiToken: ApiTokenView) {
    override fun toString(): String = "NewApiToken(${apiToken.id})"
}

/** `DeviceLink`: a code for signing in a new device, shown as a QR code. */
@Serializable
public data class DeviceLinkView(val code: String, val expiresAt: String) {
    override fun toString(): String = "DeviceLinkView(expiresAt=$expiresAt)"
}

/** `LinkRequest`: a new device trades the code of a [DeviceLinkView] for a session. */
@Serializable
public data class LinkRequest(val code: String, val device: DeviceInfo) {
    override fun toString(): String = "LinkRequest(device=$device)"
}

/** `ConfirmPassword`: the password again, for a step that needs it. */
@Serializable
public data class ConfirmPassword(val password: String) {
    override fun toString(): String = "ConfirmPassword"
}

/** `PasswordChange`: the password of the account and the one to have from now on. */
@Serializable
public data class PasswordChange(val password: String, val newPassword: String, val signOutOthers: Boolean = false) {
    override fun toString(): String = "PasswordChange(signOutOthers=$signOutOthers)"
}

/** `TotpStatus`: whether the account signs in with a TOTP code. */
@Serializable
public data class TotpStatus(val enabled: Boolean, val enabledAt: String? = null, val recoveryCodesLeft: Int = 0)

/** `TotpSetup`: the secret of a TOTP setup, to put into an authenticator app, shown once. */
@Serializable
public data class TotpSetup(val secret: String, val otpauthUri: String) {
    override fun toString(): String = "TotpSetup"
}

/** `TotpConfirm`: the first code of the authenticator app, which turns TOTP on. */
@Serializable
public data class TotpConfirm(val code: String) {
    override fun toString(): String = "TotpConfirm"
}

/** `RecoveryCodes`: codes for signing in without the authenticator, each once, shown once. */
@Serializable
public data class RecoveryCodes(val codes: List<String>) {
    override fun toString(): String = "RecoveryCodes(${codes.size})"
}

/** What the auth module exports of an account (`account.json` in the export). */
@Serializable
public data class AccountExport(
    val account: AccountView,
    val devices: List<ExportedDevice>,
    val invitesCreated: List<ExportedInvite>,
    val apiTokens: List<ExportedApiToken> = emptyList(),
    /** TOTP, on or being set up, without the secret or the recovery codes. */
    val totp: ExportedTotp? = null,
    /** The passkeys, without their keys. */
    val passkeys: List<ExportedPasskey> = emptyList(),
    /** The codes for adding a device that are open, without the codes. */
    val deviceLinks: List<ExportedDeviceLink> = emptyList(),
)

/** What is stored about TOTP, in the export. */
@Serializable
public data class ExportedTotp(
    val enabled: Boolean,
    val setUpAt: String,
    val enabledAt: String? = null,
    /** When the last code was used, to the half minute that codes last. */
    val lastCodeUsedAt: String? = null,
    val recoveryCodesLeft: Int = 0,
    val recoveryCodesMadeAt: String? = null,
)

/** An open device link in the export: which device showed the code, and when. */
@Serializable
public data class ExportedDeviceLink(val shownBy: String, val createdAt: String, val expiresAt: String)

/** A passkey in the export, without its key. */
@Serializable
public data class ExportedPasskey(
    val id: String,
    val name: String,
    val createdAt: String,
    val lastUsedOn: String? = null,
    val synced: Boolean,
    /** The number of the signature's algorithm (COSE), such as -7. */
    val algorithm: Int,
    /** How often the authenticator says it has signed; 0 when it does not count. */
    val signatureCounter: Long,
)

/** An API token in the export, without its secret. */
@Serializable
public data class ExportedApiToken(
    val id: String,
    val name: String,
    val scopes: List<String>,
    val createdAt: String,
    val expiresAt: String,
    val lastUsedOn: String,
    val revokedAt: String? = null,
)

/** A device session in the export, revoked ones included. */
@Serializable
public data class ExportedDevice(
    val id: String,
    val name: String,
    val platform: String,
    val createdAt: String,
    val lastSeenOn: String,
    /** When the device is signed out unless it is used before. */
    val expiresAt: String,
    val revokedAt: String? = null,
    /** How many of its used refresh tokens are remembered, by the day they were used. */
    val refreshedOn: Map<String, Int> = emptyMap(),
)

/** An invite the account made, without its token. */
@Serializable
public data class ExportedInvite(
    val role: String,
    val createdAt: String,
    val expiresAt: String,
    val usedAt: String? = null,
)

/**
 * `PasskeyCreationOptions` and `PasskeyRequestOptions`: [publicKey] is WebAuthn's
 * `PublicKeyCredentialCreationOptionsJSON` or `PublicKeyCredentialRequestOptionsJSON`, in the
 * specification's camelCase, which the app hands to the platform as it is.
 */
@Serializable
public data class PasskeyOptions(val publicKey: JsonObject)

/** `PasskeyCreate`: a name, and the authenticator's `RegistrationResponseJSON` as it came. */
@Serializable
public data class PasskeyCreate(val name: String, val credential: JsonObject) {
    override fun toString(): String = "PasskeyCreate(name=$name)"
}

/** `PasskeySignIn`: the authenticator's `AuthenticationResponseJSON` as it came, and the device. */
@Serializable
public data class PasskeySignIn(val credential: JsonObject, val device: DeviceInfo) {
    override fun toString(): String = "PasskeySignIn(device=$device)"
}

/** `Passkey`: a passkey as its account sees it. */
@Serializable
public data class PasskeyView(
    val id: String,
    val name: String,
    val createdAt: String,
    /** The day only, as for devices; null until it signs a device in. */
    val lastUsedOn: String? = null,
    /** Whether the passkey is synced between the user's devices (backed up), or bound to one. */
    val synced: Boolean,
)

/** `PasskeyList`. */
@Serializable
public data class PasskeyList(val items: List<PasskeyView>)

/** `PasskeyUpdate`. */
@Serializable
public data class PasskeyUpdate(val name: String)
