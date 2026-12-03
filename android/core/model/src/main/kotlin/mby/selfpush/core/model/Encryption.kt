package mby.selfpush.core.model

/** Whether this phone's end-to-end encryption keys are set up. */
enum class EncryptionStatus {
    /** Keys are being made or registered; the next sync finishes it. */
    PREPARING,

    /** The server has this phone's public keys. */
    READY,

    /** An older server allows encrypted sharing only while exactly one account is enabled. */
    NEEDS_ONE_ACCOUNT,

    /** Android could not create the key that protects the private keys; tried again on the next sync. */
    KEYSTORE_UNAVAILABLE,

    /**
     * The private keys can't be read, or the server holds different keys for
     * this device. Keys are never replaced under the same device: remove the
     * device and enroll again.
     */
    KEYS_LOST,
}

/**
 * Another device of the account, as encrypted sharing sees it. [pairedBy]
 * names the device that vouched for it, when it was not paired directly.
 */
data class EncryptionPeer(val deviceId: String, val name: String, val state: PeerState, val pairedBy: String? = null)

enum class PeerState {
    /** Paired with this device or vouched for, and the server still lists it with the same keys. */
    PAIRED,

    /** Has keys on the server but is not paired with this phone. */
    UNPAIRED,

    /** Active, but its app has not registered keys yet. */
    NOT_READY,

    /**
     * Paired here, but the server lists other keys for it. Never trusted again:
     * the other phone must be removed and enrolled as a new device.
     */
    KEYS_CHANGED,

    /** Paired here, but no longer active on the server (revoked or removed). */
    UNAVAILABLE,
}
