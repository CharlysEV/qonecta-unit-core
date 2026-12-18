package com.shilapi.xcertplay.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class P2pStaleGroupPolicyTest {
    // WifiP2pManager.ERROR / BUSY, inlined so the test does not need the Android stub.
    private val error = 0
    private val busy = 2

    @Test
    fun `a removed group is never treated as stale`() {
        assertFalse(P2pStaleGroupPolicy.isStale(null, "p2p0", interfaceExists = false))
        assertFalse(P2pStaleGroupPolicy.isStale(null, null, interfaceExists = false))
    }

    /** Ticket #95: the C10 reported DIRECT-…-Android while p2p0 was gone and remove kept answering BUSY. */
    @Test
    fun `a refused remove with the interface gone is stale`() {
        assertTrue(P2pStaleGroupPolicy.isStale(busy, "p2p0", interfaceExists = false))
        assertTrue(P2pStaleGroupPolicy.isStale(-1, "p2p-p2p0-0", interfaceExists = false))
    }

    @Test
    fun `a refused remove with no interface name is stale`() {
        assertTrue(P2pStaleGroupPolicy.isStale(busy, null, interfaceExists = false))
        assertTrue(P2pStaleGroupPolicy.isStale(error, " ", interfaceExists = false))
    }

    /** A live group still carries traffic: CarPlay must keep waiting for it, never build over it. */
    @Test
    fun `a refused remove of a group whose interface exists is not stale`() {
        assertFalse(P2pStaleGroupPolicy.isStale(busy, "p2p0", interfaceExists = true))
    }
}
