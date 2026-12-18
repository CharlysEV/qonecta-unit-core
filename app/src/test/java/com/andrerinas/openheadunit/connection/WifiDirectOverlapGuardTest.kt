package com.andrerinas.openheadunit.connection

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #128 / #138: the 60 s join recovery and the "stalled >15s" reset ran two create flows at once.
 * The late one renamed the expected group, failed BUSY, took our working group for another app's
 * and stopped Wi-Fi Direct until the next start. These guards keep that from coming back.
 */
class WifiDirectOverlapGuardTest {
    private val src: String by lazy {
        val rel = "src/main/java/com/andrerinas/openheadunit/connection/WifiDirectManager.kt"
        listOf(File(rel), File("app/$rel")).first { it.exists() }.readText()
    }

    private fun body(signature: String): String {
        val start = src.indexOf(signature)
        assertTrue("missing $signature", start >= 0)
        val next = src.indexOf("\n    private fun ", start + signature.length)
        return src.substring(start, if (next > 0) next else src.length)
    }

    @Test
    fun everyCreateAttemptStandsDownWhenOurGroupIsUp() {
        assertTrue(body("private fun createQuietGroup(").contains("ourGroupAlreadyUp(\"native create attempt"))
        assertTrue(body("private fun createQuietGroup(").contains("ourGroupAlreadyUp(\"native create retry"))
        assertTrue(body("private fun standardCreateGroup(").contains("ourGroupAlreadyUp(\"standard create attempt"))
        assertTrue(body("private fun standardCreateGroup(").contains("ourGroupAlreadyUp(\"standard create retry"))
    }

    @Test
    fun failedCreateGivesBackTheNameOfTheGroupOnTheRadio() {
        val create = body("private fun createQuietGroup(")
        val fail = create.substring(create.indexOf("if (supersededByStop(gen, \"native create result\"))"))
        assertTrue(fail.contains("sessionOwnership.expect(previousName)"))
        assertTrue(fail.indexOf("sessionOwnership.expect(previousName)") < fail.indexOf("removeOwnedGroup("))
    }

    @Test
    fun stallClockRestartsWithEachAttempt() {
        assertTrue(body("private fun createQuietGroup(").contains("groupCreateStartedAtElapsedMs = SystemClock.elapsedRealtime()"))
        assertTrue(body("private fun standardCreateGroup(").contains("groupCreateStartedAtElapsedMs = SystemClock.elapsedRealtime()"))
        val recreate = body("private fun recreateNativeGroup(")
        assertTrue(recreate.contains("isGroupOwner = false"))
        assertTrue(recreate.contains("groupCreateStartedAtElapsedMs = SystemClock.elapsedRealtime()"))
    }
}
