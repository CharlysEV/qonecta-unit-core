package com.shilapi.xcertplay.orchestration

import com.shilapi.xcertplay.orchestration.IphonePermissionGate.Denial
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IphonePermissionGateTest {

    private val before = "/dev/bus/usb/001/004" // the iPhone as plugged in
    private val after = "/dev/bus/usb/001/005"  // the same iPhone back in its CarPlay configuration

    @Test
    fun `one dialog per iPhone at a time`() {
        assertTrue(IphonePermissionGate.shouldAsk(pending = null, device = before))
        assertFalse(IphonePermissionGate.shouldAsk(pending = before, device = before))
        // Reconnected as a new device: that one has to be asked.
        assertTrue(IphonePermissionGate.shouldAsk(pending = before, device = after))
    }

    @Test
    fun `cancel in the dialog of the plugged iPhone is the user's no`() {
        assertEquals(
            Denial.USER,
            IphonePermissionGate.denial(pending = after, device = after, attached = true, hasPermission = false, waiting = true),
        )
    }

    @Test
    fun `the dialog of the iPhone before it reconnected does not count`() {
        // #158–161: its device is gone, so the system closes its dialog with a no.
        assertEquals(
            Denial.STALE,
            IphonePermissionGate.denial(pending = after, device = before, attached = false, hasPermission = false, waiting = true),
        )
        assertEquals(
            Denial.STALE,
            IphonePermissionGate.denial(pending = before, device = before, attached = false, hasPermission = false, waiting = true),
        )
    }

    @Test
    fun `a no after the permission was given does not count`() {
        assertEquals(
            Denial.STALE,
            IphonePermissionGate.denial(pending = after, device = after, attached = true, hasPermission = true, waiting = true),
        )
    }

    @Test
    fun `a no that arrives once CarPlay is running does not stop it`() {
        assertEquals(
            Denial.STALE,
            IphonePermissionGate.denial(pending = after, device = after, attached = true, hasPermission = false, waiting = false),
        )
    }

    @Test
    fun `an iPhone that leaves right after the dialog twice in a minute is unstable`() {
        assertTrue(IphonePermissionGate.quickDrop(askedAt = 1_000L, now = 3_000L))
        assertFalse(IphonePermissionGate.unstable(drops = listOf(3_000L), now = 3_000L))
        assertTrue(IphonePermissionGate.unstable(drops = listOf(3_000L, 17_000L), now = 17_000L))
    }

    @Test
    fun `unplugging the iPhone after a while or long ago is not a quick drop`() {
        assertFalse(IphonePermissionGate.quickDrop(askedAt = 0L, now = 3_000L))
        assertFalse(IphonePermissionGate.quickDrop(askedAt = 1_000L, now = 1_000L + IphonePermissionGate.QUICK_DROP_MILLIS + 1))
        assertFalse(IphonePermissionGate.unstable(drops = listOf(3_000L, 70_000L), now = 70_000L))
    }
}
