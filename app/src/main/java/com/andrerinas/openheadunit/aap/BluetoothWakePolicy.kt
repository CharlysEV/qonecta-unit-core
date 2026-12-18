package com.andrerinas.openheadunit.aap

import java.util.UUID

/**
 * Rules for the Native AA wake poke: which of the phone's Bluetooth records it may reach for, when
 * it may connect at all, and which stored MACs are worth keeping.
 *
 * The poke raises an ACL connection so the phone notices a wireless-capable head unit. It is
 * load-bearing — some units never connect without it — so nothing here switches it off. What the
 * rules decide is when a poke would cost more than it gains.
 *
 * Pure and unit-tested; the sockets live in `NativeAaHandshakeManager`.
 */
object BluetoothWakePolicy {

    /** Handsfree Profile — Audio Gateway. The phone's hands-free side; a call rides on this. */
    val HFP_AG_UUID: UUID = UUID.fromString("0000111f-0000-1000-8000-00805f9b34fb")

    /**
     * Headset Profile — Audio Gateway. Long stored under the name `A2DP_SOURCE_UUID`, which it never
     * was: A2DP Source is `0000110a`. Both values are confirmed against
     * nisargjhaveri/WirelessAndroidAutoDongle and mossyhub/openautolink.
     */
    val HSP_AG_UUID: UUID = UUID.fromString("00001112-0000-1000-8000-00805f9b34fb")

    /**
     * The records a poke tries, in order — openautolink's ConnectProfile fallback chain.
     *
     * Deliberately not a setting. A selectable HSP-AG-only mode was built and removed once the rig
     * measured a successful HSP-AG poke leaving this unit's hands-free link down for three minutes,
     * the same outcome as HFP-AG: a phone serves both records from one headset connection, so which
     * one is asked for was never the lever. [shouldPoke] is.
     */
    val POKE_TARGETS: List<UUID> = listOf(HFP_AG_UUID, HSP_AG_UUID)

    /** Reader-facing name for a target, so a log says what was touched rather than a UUID. */
    fun profileName(uuid: UUID): String = when (uuid) {
        HFP_AG_UUID -> "HFP-AG"
        HSP_AG_UUID -> "HSP-AG"
        else -> uuid.toString()
    }

    /** What this head unit's own Bluetooth stack says about its hands-free link. */
    enum class HandsFreeLink {
        /** A link is up. Poking would take the phone's slot away from it. */
        CONNECTED,

        /** No link. Nothing for a poke to displace. */
        ABSENT,

        /** The adapter would not say. Pokes anyway — see [shouldPoke]. */
        UNREADABLE;

        companion object {
            /** Maps [com.andrerinas.openheadunit.utils.BluetoothHelper.handsFreeLinkState]'s
             *  three-valued answer, so the null case is named rather than implied. */
            fun of(connected: Boolean?): HandsFreeLink = when (connected) {
                true -> CONNECTED
                false -> ABSENT
                null -> UNREADABLE
            }
        }
    }

    /**
     * Whether the wake poke may run, given what this head unit's own hands-free link is doing.
     *
     * Measured, not theorised: a poke that connects takes the phone's single hands-free slot and
     * this unit's own client is dropped to make room. `HfpClientConnectionService` logged its
     * disconnect from the same peer 4 ms after `socket.connect()` returned, and the link stayed down
     * eight minutes until a Bluetooth adapter cycle. The user sees a head unit reporting Bluetooth
     * disconnected while the phone reports it connected, and calls coming out of the phone.
     *
     * Skipping costs nothing, because a live hands-free link *is* the ACL connection a poke exists
     * to create. Units where the poke is load-bearing have no such link to read, so they keep
     * today's behaviour — as does [HandsFreeLink.UNREADABLE], since an adapter that will not report
     * its profiles must not silently disable a mechanism some units cannot connect without.
     */
    fun shouldPoke(handsFreeLink: HandsFreeLink): Boolean = handsFreeLink != HandsFreeLink.CONNECTED

    /**
     * How to wake a bonded phone for Wireless Android Auto when the car's native hands-free (HFP)
     * link may already have connected before this app registered `AA_UUID`.
     */
    enum class ConnectedWakeAction {
        /** No live HFP link (or state unreadable): safe to run the standard RFCOMM wake poke. */
        RFCOMM_POKE,

        /** Voice call or ringtone active: never disturb HFP under any circumstance. */
        SKIP_CALL_ACTIVE,

        /**
         * HFP is already connected on an automatic background pass: try at most one clean OEM
         * `HEADSET_CLIENT` disconnect→reconnect cycle so the phone re-reads `AA_UUID` without
         * stealing the HFP slot; never run a raw RFCOMM poke in the background retry loop.
         */
        CYCLE_HEADSET_CLIENT_ONLY,

        /**
         * User explicitly tapped to connect while HFP is already connected: first try a clean OEM
         * `HEADSET_CLIENT` disconnect→reconnect cycle; if the OS refuses `HEADSET_CLIENT` control
         * (e.g. `SecurityException`), run ONE targeted RFCOMM wake poke so `GH.WifiBluetoothRcvr`
         * fires on the phone and reconnects to `AA_UUID`.
         */
        CYCLE_HEADSET_CLIENT_OR_MANUAL_RFCOMM_POKE,
    }

    /** Pure decision rule for waking a bonded phone without disturbing active calls or background HFP. */
    fun connectedWakeAction(
        handsFreeLink: HandsFreeLink,
        isManualUserRequest: Boolean,
        isVoiceCallActive: Boolean,
    ): ConnectedWakeAction = when {
        isVoiceCallActive -> ConnectedWakeAction.SKIP_CALL_ACTIVE
        shouldPoke(handsFreeLink) -> ConnectedWakeAction.RFCOMM_POKE
        isManualUserRequest -> ConnectedWakeAction.CYCLE_HEADSET_CLIENT_OR_MANUAL_RFCOMM_POKE
        else -> ConnectedWakeAction.CYCLE_HEADSET_CLIENT_ONLY
    }

    /**
     * Puro: mientras nuestra propia rotación limpia de `HEADSET_CLIENT` (disconnect → delay → connect)
     * está en curso, ignoramos el broadcast `STATE_DISCONNECTED` que nosotros mismos provocamos para
     * no lanzar un poke RFCOMM crudo que secuestre la ranura HFP del coche.
     */
    fun shouldIgnoreHandsFreeDrop(
        nowElapsedMs: Long,
        cycleGraceUntilElapsedMs: Long,
    ): Boolean = nowElapsedMs < cycleGraceUntilElapsedMs

    /** What a stored Auto Start MAC's pairing state read as, when the poke went looking for it. */
    enum class BondReading {
        /** Paired. Safe to poke. */
        BONDED,

        /** A positive not-paired answer, taken from a working adapter. */
        NOT_BONDED,

        /** Not a Bluetooth address at all, so it can never become valid. */
        MALFORMED,

        /** The adapter is off, or would not answer. Says nothing about the device. */
        UNREADABLE
    }

    /**
     * Whether a poke may open a socket to a device in this state.
     *
     * Only a confirmed pairing. A poke is a raw RFCOMM `connect()` to a device we assume already
     * trusts us; against an unpaired one the OS starts a new pairing negotiation as a side effect,
     * which the user sees as the head unit asking to pair every time the phone's radio comes back.
     *
     * Strict where [shouldForget] is lenient: refusing to poke costs a retry seconds later.
     */
    fun mayPoke(reading: BondReading): Boolean = reading == BondReading.BONDED

    /**
     * Whether a stored MAC should be dropped from the Auto Start list.
     *
     * Only on evidence the device is genuinely gone. **Never on [BondReading.UNREADABLE]** —
     * `getBondState()` answers "not bonded" when the Bluetooth service is merely unavailable, so
     * treating that as unpaired would delete the user's configured device on any poke round that
     * landed while the adapter was off. This head unit's Bluetooth is known to cycle itself, so that
     * window is reachable, and the deletion is written straight through to device-protected storage
     * where nothing would restore it.
     *
     * Lenient where [mayPoke] is strict: a MAC kept one round too long costs nothing, because
     * [mayPoke] will not poke it.
     */
    fun shouldForget(reading: BondReading): Boolean =
        reading == BondReading.NOT_BONDED || reading == BondReading.MALFORMED

    /** Apple's iAP2-over-Bluetooth service record, advertised by iPhones and iPads. */
    val APPLE_IAP2_UUID: UUID = UUID.fromString("00000000-deca-fade-deca-deafdecacafe")

    /**
     * Whether a bonded device is an Apple device, which can never answer an Android Auto wake.
     *
     * Ticket #95: with no Auto Start device chosen, the fallback woke every paired device, and on
     * an iPhone owner's C10 that meant cycling the iPhone's hands-free link every few seconds while
     * CarPlay was meant to be running. The iAP2 record is the reliable sign; the name is a fallback
     * for when the adapter has not cached the phone's service records yet.
     */
    fun isAppleDevice(name: String?, uuids: Collection<UUID>?): Boolean {
        if (uuids?.contains(APPLE_IAP2_UUID) == true) return true
        val n = name?.lowercase() ?: return false
        return n.contains("iphone") || n.contains("ipad")
    }
}
