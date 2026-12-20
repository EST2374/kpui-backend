package dev.kpui.backend.push

import kotlinx.serialization.Serializable

/*
 * The bodies of the push routes, as the contract names them. Field names are camelCase here and
 * snake_case on the wire.
 */

/** The problem codes of push (the contract's `Problem.code`). */
public object PushCodes {
    /** The device's push server did not take a message (the test of an endpoint). */
    public const val DELIVERY_FAILED: String = "push.delivery_failed"
}

/** `PushConfig`: what a device needs before it registers with its distributor. */
@Serializable
public data class PushConfigView(val vapidPublicKey: String)

/** `PushKeys`: the device's keys for message encryption (RFC 8291), in base64url. */
@Serializable
public data class PushKeys(val p256dh: String, val auth: String) {
    override fun toString(): String = "PushKeys"
}

/** `PushRegistration`: the endpoint a device got from its distributor, and its keys if it has any. */
@Serializable
public data class PushRegistration(val endpoint: String, val keys: PushKeys? = null) {
    // The endpoint is a capability: whoever has it can send to the device.
    override fun toString(): String = "PushRegistration"
}

/** `PushSubscription`: what the server keeps to reach a device in the background. */
@Serializable
public data class PushSubscription(
    val endpoint: String,
    /** Whether messages are encrypted for the device (it gave keys). */
    val encrypted: Boolean,
    val createdAt: String,
    val updatedAt: String,
    /** Since when the endpoint has not taken messages; absent while it works. */
    val failingSince: String? = null,
) {
    override fun toString(): String = "PushSubscription(encrypted=$encrypted)"
}

/** A subscription in the export, with the device it belongs to. */
@Serializable
public data class ExportedSubscription(
    val deviceId: String,
    val endpoint: String,
    val encrypted: Boolean,
    val createdAt: String,
    val updatedAt: String,
    val failingSince: String? = null,
)

/** `PushMessage`: what a message says once the device decrypted it. Never content. */
@Serializable
public data class PushMessage(val type: String) {
    public companion object {
        /** Something the device syncs changed: pull, and list the spaces again. */
        public const val CHANGED: String = "changed"

        /** The answer to `testPush`. */
        public const val TEST: String = "test"
    }
}
