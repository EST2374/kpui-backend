package dev.kpui.backend.sync

import kotlinx.serialization.Serializable

/** The problem codes of end-to-end encryption's keys (the contract's `Problem.code`). */
public object KeyCodes {
    /** The device set its keys already, to others; keys are set once per device. */
    public const val DEVICE_KEYS_SET: String = "keys.device_keys_set"

    /** The calling device has no keys yet; it sets them before it takes part in encryption. */
    public const val DEVICE_KEYS_MISSING: String = "keys.device_keys_missing"

    /** A key of that id exists in the space already. */
    public const val KEY_EXISTS: String = "keys.key_exists"

    /** An envelope names a device or recovery key that is not among the space's recipients. */
    public const val RECIPIENT_UNKNOWN: String = "keys.recipient_unknown"
}

/** `DeviceKeysUpload`: a device's public keys, base64url. */
@Serializable
public data class DeviceKeysUpload(val encryptionKey: String, val signingKey: String)

/** `DeviceKeys`. */
@Serializable
public data class DeviceKeysView(val deviceId: String, val accountId: String, val encryptionKey: String, val signingKey: String, val createdAt: String)

/** `RecoveryKeyUpload`. */
@Serializable
public data class RecoveryKeyUpload(val publicKey: String)

/** `RecoveryKey`. */
@Serializable
public data class RecoveryKeyView(val publicKey: String, val createdAt: String)

/** `EnvelopeUpload`: a space key wrapped for one recipient. */
@Serializable
public data class EnvelopeUpload(val recipient: String, val recipientId: String, val wrapped: String)

/** `NewSpaceKey`. */
@Serializable
public data class NewSpaceKey(val keyId: String, val envelopes: List<EnvelopeUpload>)

/** `EnvelopesUpload`. */
@Serializable
public data class EnvelopesUpload(val envelopes: List<EnvelopeUpload>)

/** `EnvelopesAdded`. */
@Serializable
public data class EnvelopesAdded(val added: Int)

/** `Envelope`. */
@Serializable
public data class EnvelopeView(
    val keyId: String,
    val recipient: String,
    val recipientId: String,
    val wrapped: String,
    val byDeviceId: String? = null,
    val createdAt: String,
)

/** `EnvelopeList`. */
@Serializable
public data class EnvelopeList(val items: List<EnvelopeView>)

/** `SpaceKey`: one key a space has had. */
@Serializable
public data class SpaceKeyView(val keyId: String, val createdAt: String)

/** `KeyRecipient`: a device of a member, or a member's recovery key. */
@Serializable
public data class KeyRecipient(
    val recipient: String,
    val recipientId: String,
    val accountId: String,
    val encryptionKey: String,
    val signingKey: String? = null,
    val hasCurrentKey: Boolean,
)

/** `SpaceKeys`: the encryption state of a space. */
@Serializable
public data class SpaceKeysView(
    val spaceId: String,
    val keyId: String? = null,
    val rotationNeeded: Boolean,
    val keys: List<SpaceKeyView>,
    val recipients: List<KeyRecipient>,
)
