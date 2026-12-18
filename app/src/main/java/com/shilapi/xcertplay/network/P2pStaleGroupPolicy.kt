package com.shilapi.xcertplay.network

/**
 * Decides when a Wi-Fi Direct group that the framework still reports is only a leftover.
 *
 * Seen on a Leapmotor C10 (#95): after Android Auto had used Wi-Fi Direct, the framework kept
 * reporting the AA group `DIRECT-…` while its `p2p0` interface no longer existed, and every
 * removeGroup was answered BUSY for minutes. CarPlay waited for that group to go away and never
 * started. A group whose remove was refused and that has no network interface behind it carries
 * no traffic, so CarPlay may create its own group over it instead of waiting forever.
 */
internal object P2pStaleGroupPolicy {
    /** How many removeGroup calls are tried, with a cancelConnect between them, before deciding. */
    const val REMOVE_ATTEMPTS = 3

    /**
     * @param removeFailure null when removeGroup succeeded, otherwise the failure reason
     *   (a timeout counts as a failure).
     * @param interfaceName the interface the framework reports for the group, if any.
     * @param interfaceExists whether that interface exists on the device right now.
     */
    fun isStale(removeFailure: Int?, interfaceName: String?, interfaceExists: Boolean): Boolean {
        if (removeFailure == null) return false
        return interfaceName.isNullOrBlank() || !interfaceExists
    }
}
