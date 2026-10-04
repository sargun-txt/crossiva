package com.singheverything.crossiva

/** Transport completion only: presence neither pairs the device nor installs a key. */
internal class PairingPresenceHandshake {
    private var pending = false
    fun begin(write: (ByteArray) -> Boolean): Boolean {
        if (pending) return false
        pending = true
        if (!write(BleControlProtocol.LEGACY_PAIR_PRESENCE.copyOf())) {
            pending = false
            return false
        }
        return true
    }
    fun complete(gattStatus: Int): Boolean {
        val wasPending = pending
        pending = false
        return wasPending && gattStatus == 0
    }
}
