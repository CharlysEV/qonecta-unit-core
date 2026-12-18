package com.headqlink.unit.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class BridgeTest {

    private class MemStore : TokenStore {
        var map: Map<String, String> = emptyMap()
        override fun loadTokens() = map
        override fun saveTokens(tokens: Map<String, String>) { map = tokens }
    }

    private val madrid = NavPoint(40.416775, -3.703790, "Madrid")
    private val c1 = NavPoint(40.9, -4.1, "Cargador 1")
    private val c2 = NavPoint(41.5, -4.7, "Cargador 2")
    private val c3 = NavPoint(42.0, -5.2, "Cargador 3")
    private val c4 = NavPoint(42.6, -5.6, "Cargador 4")

    // --- Mensajes ---------------------------------------------------------------------------

    @Test
    fun codec_roundTripsEveryMessage() {
        val msgs = listOf(
            BridgeMessage.Hello(1, "SM-S938B", "0.1.0", token = "abc"),
            BridgeMessage.Hello(1, "SM-S938B", "0.1.0", pairCode = "012345"),
            BridgeMessage.Welcome(1, "Leapmotor C10", "tok", newlyPaired = true, carAppVersion = "0.1.17-unit", carVersionCode = 18),
            BridgeMessage.Denied(BridgeMessage.Denied.BAD_CODE),
            BridgeMessage.Navigate("n1", madrid, listOf(c1, c2)),
            BridgeMessage.Navigate("n2", madrid, listOf(c1), BridgeConstants.NAV_APP_WAZE),
            BridgeMessage.NavResult("n1", ok = false, error = BridgeMessage.NavResult.ERR_NO_MAPS, viaSent = 2),
            BridgeMessage.NavResult("n2", ok = false, error = BridgeMessage.NavResult.ERR_NO_WAZE, viaSent = 0),
            BridgeMessage.HttpFetch("h1", "https://api.open-meteo.com/v1/elevation?latitude=40.4", "GET", timeoutMs = 8000),
            BridgeMessage.HttpFetch(
                id = "h2",
                url = "https://ha.local/api/states",
                method = "GET",
                timeoutMs = 7000,
                headers = mapOf("Authorization" to "Bearer secret-tok"),
            ),
            BridgeMessage.HttpResult("h1", status = 200, body = "{\"elevation\":[655.0]}"),
            BridgeMessage.ApkPushStart(
                id = "ota1",
                fileName = "QonectaUnit_0.1.17-unit.apk",
                sizeBytes = 42_123_456L,
                sha256 = "abcdef0123456789",
                versionName = "0.1.17-unit",
                versionCode = 18,
                httpUrls = listOf("http://192.168.43.1:8788/download/com.tencent.qqmusiccar.apk"),
            ),
            BridgeMessage.ApkPushReady(id = "ota1", tcpPort = 5300, rfcommAvailable = true, alreadyCached = false),
            BridgeMessage.ApkPushStatus(id = "ota1", stage = "installer", progressPct = 100, message = "Instalador abierto", done = true, ok = true),
            BridgeMessage.LabCommand("lab1", BridgeMessage.LabCommand.SNAPSHOT, "0"),
            BridgeMessage.LabCommand("lab2", BridgeMessage.LabCommand.PROBE),
            BridgeMessage.LabResult("lab1", BridgeMessage.LabCommand.SNAPSHOT, ok = true, text = "Foto · cámara 0", jpegBase64 = "/9j/4AAQ"),
            BridgeMessage.LabResult("car-7", BridgeMessage.LabCommand.CAMERAS, ok = false, text = "", data = "[{\"id\":\"0\"}]"),
            BridgeMessage.Ping,
            BridgeMessage.Pong,
        )
        msgs.forEach { assertEquals(it, BridgeCodec.decode(it.encode())) }
    }

    @Test
    fun codec_unknownTypeIsTolerated() {
        assertEquals(BridgeMessage.Unknown("telemetry"), BridgeCodec.decode("{\"t\":\"telemetry\",\"soc\":78}"))
    }

    @Test
    fun codec_namesWithAccentsAndQuotesSurvive() {
        val p = NavPoint(43.0, -8.0, "Área de servicio \"O Pino\" · A Coruña")
        val back = BridgeCodec.decode(BridgeMessage.Navigate("x", p).encode()) as BridgeMessage.Navigate
        assertEquals(p.name, back.dest.name)
    }

    // --- Enlace de Google Maps -------------------------------------------------------------

    @Test
    fun maps_withoutStopsUsesGoogleNavigation() {
        val b = MapsRoute.build(madrid, emptyList())
        assertEquals("google.navigation:q=40.416775,-3.703790&mode=d", b.uri)
        assertTrue(b.reachesDestination)
        assertTrue(b.waypoints.isEmpty())
    }

    @Test
    fun maps_withStopsUsesDirUrlLikeQonectaPlus() {
        val b = MapsRoute.build(madrid, listOf(c1, c2))
        assertTrue(b.uri.startsWith("https://www.google.com/maps/dir/?api=1&destination=40.416775,-3.703790&travelmode=driving&dir_action=navigate&waypoints="))
        assertTrue(b.uri.endsWith("40.900000%2C-4.100000%7C41.500000%2C-4.700000"))
        assertEquals(listOf(c1, c2), b.waypoints)
        assertTrue(b.reachesDestination)
    }

    @Test
    fun maps_moreThanThreeStopsNavigatesToTheFourth() {
        val b = MapsRoute.build(madrid, listOf(c1, c2, c3, c4))
        assertEquals(listOf(c1, c2, c3), b.waypoints)
        assertEquals(c4, b.target)
        assertFalse(b.reachesDestination)
    }

    @Test
    fun maps_invalidStopsAreDropped() {
        val b = MapsRoute.build(madrid, listOf(NavPoint(0.0, 0.0), c1, NavPoint(95.0, 0.0)))
        assertEquals(listOf(c1), b.waypoints)
    }

    @Test
    fun waze_withoutStopsTargetsDestinationAndWithStopsTargetsFirstStop() {
        val direct = MapsRoute.buildWaze(madrid, emptyList())
        assertEquals("https://waze.com/ul?ll=40.416775,-3.703790&navigate=yes", direct.uri)
        assertEquals(madrid, direct.target)
        assertTrue(direct.reachesDestination)
        assertTrue(direct.waypoints.isEmpty())

        val withStop = MapsRoute.buildWaze(madrid, listOf(NavPoint(0.0, 0.0), c1, c2))
        assertEquals("https://waze.com/ul?ll=40.900000,-4.100000&navigate=yes", withStop.uri)
        assertEquals(c1, withStop.target)
        assertFalse(withStop.reachesDestination)
        assertEquals(listOf(c1), withStop.waypoints)
    }

    // --- Emparejamiento ---------------------------------------------------------------------

    @Test
    fun pairing_codeIsSingleUseAndGivesAPersistentToken() {
        val store = MemStore()
        val reg = PairingRegistry(store)
        val code = reg.startPairing()
        assertEquals(6, code.length)
        val token = reg.consumePairCode(code, "Mi móvil")
        assertNotNull(token)
        assertTrue(reg.isValidToken(token!!))
        assertEquals("Mi móvil", store.map[token])
        assertNull("El código no se puede reutilizar", reg.consumePairCode(code, "Otro"))
    }

    @Test
    fun pairing_wrongOrExpiredCodeIsRejected() {
        var now = 1_000L
        val reg = PairingRegistry(MemStore(), clock = { now })
        val code = reg.startPairing()
        assertNull(reg.consumePairCode(if (code == "000000") "111111" else "000000", "x"))
        now += BridgeConstants.PAIR_CODE_VALIDITY_MS + 1
        assertFalse(reg.isPairing())
        assertNull(reg.consumePairCode(code, "x"))
    }

    // --- Conversación completa por un socket real -----------------------------------------

    @Test
    fun pairing_tooManyWrongCodesCancelsPairing() {
        val reg = PairingRegistry(MemStore())
        val code = reg.startPairing()
        val wrong = if (code == "000000") "111111" else "000000"
        repeat(BridgeConstants.PAIR_CODE_MAX_FAILURES - 1) { assertNull(reg.consumePairCode(wrong, "x")) }
        assertTrue(reg.isPairing())
        assertNull(reg.consumePairCode(wrong, "x"))
        assertFalse(reg.isPairing())
        // Even the right code no longer works: the user has to start pairing again.
        assertNull(reg.consumePairCode(code, "x"))
        val again = reg.startPairing()
        assertNotNull(reg.consumePairCode(again, "Pixel"))
    }

    @Test
    fun endToEnd_pairThenNavigateThenReconnectWithToken() {
        val reg = PairingRegistry(MemStore())
        val server = ServerSocket(0, 2, InetAddress.getLoopbackAddress())
        val serverSession = AtomicReference<BridgeServerSession?>()
        val accepted = java.util.concurrent.CountDownLatch(1)

        fun acceptOne() = thread(isDaemon = true) {
            val s = server.accept()
            val session = BridgeServerSession(LineChannel(s.getInputStream(), s.getOutputStream()) { s.close() }, "tcp", reg, "Leapmotor C10")
            if (session.handshake()) {
                serverSession.set(session)
                accepted.countDown()
                session.runLoop()
            } else {
                accepted.countDown()
            }
        }

        // 1) Emparejar con el código
        val code = reg.startPairing()
        acceptOne()
        val sock = Socket(InetAddress.getLoopbackAddress(), server.localPort)
        val client = BridgeClientSession(LineChannel(sock.getInputStream(), sock.getOutputStream()) { sock.close() }, "tcp")
        val welcome = client.handshake(BridgeMessage.Hello(1, "SM-S938B", "0.1.0", pairCode = code)) as BridgeMessage.Welcome
        assertTrue(welcome.newlyPaired)
        val received = AtomicReference<BridgeMessage.Navigate?>()
        thread(isDaemon = true) {
            client.runLoop { nav ->
                received.set(nav)
                BridgeMessage.NavResult(nav.id, ok = true, viaSent = nav.via.size)
            }
        }
        accepted.await()

        // 2) El coche manda la ruta y el móvil contesta
        val result = serverSession.get()!!.navigate(madrid, listOf(c1, c2), timeoutMs = 5_000)
        assertNotNull(result)
        assertTrue(result!!.ok)
        assertEquals(2, result.viaSent)
        assertEquals(madrid, received.get()!!.dest)
        client.channel.close()

        // 3) Reconectar más tarde solo con el token
        acceptOne()
        val sock2 = Socket(InetAddress.getLoopbackAddress(), server.localPort)
        val client2 = BridgeClientSession(LineChannel(sock2.getInputStream(), sock2.getOutputStream()) { sock2.close() }, "tcp")
        val again = client2.handshake(BridgeMessage.Hello(1, "SM-S938B", "0.1.0", token = welcome.token))
        assertTrue(again is BridgeMessage.Welcome && !again.newlyPaired)
        client2.channel.close()

        // 4) Un token inventado se rechaza
        acceptOne()
        val sock3 = Socket(InetAddress.getLoopbackAddress(), server.localPort)
        val client3 = BridgeClientSession(LineChannel(sock3.getInputStream(), sock3.getOutputStream()) { sock3.close() }, "tcp")
        val denied = client3.handshake(BridgeMessage.Hello(1, "Intruso", "0.1.0", token = "inventado"))
        assertEquals(BridgeMessage.Denied(BridgeMessage.Denied.BAD_TOKEN), denied)
        server.close()
    }

    @Test
    fun lab_commandResultAndUnsolicitedCarResultReachThePhone() {
        val reg = PairingRegistry(MemStore())
        val code = reg.startPairing()
        val server = ServerSocket(0, 2, InetAddress.getLoopbackAddress())
        val sessionRef = AtomicReference<BridgeServerSession>()
        val ready = java.util.concurrent.CountDownLatch(1)
        val photo = "B".repeat(600 * 1024)
        thread(isDaemon = true) {
            val s = server.accept()
            val session = BridgeServerSession(
                LineChannel(s.getInputStream(), s.getOutputStream()) { s.close() }, "tcp", reg, "C10",
                labHandler = { cmd -> BridgeMessage.LabResult(cmd.id, cmd.cmd, ok = true, text = "cam ${cmd.arg}", jpegBase64 = photo) },
            )
            session.handshake()
            sessionRef.set(session)
            ready.countDown()
            session.runLoop()
        }
        val sock = Socket(InetAddress.getLoopbackAddress(), server.localPort)
        val client = BridgeClientSession(LineChannel(sock.getInputStream(), sock.getOutputStream()) { sock.close() }, "tcp")
        client.handshake(BridgeMessage.Hello(1, "m", "0", pairCode = code))
        val unsolicited = AtomicReference<BridgeMessage.LabResult?>()
        val gotUnsolicited = java.util.concurrent.CountDownLatch(1)
        client.onUnsolicitedLabResult = { unsolicited.set(it); gotUnsolicited.countDown() }
        thread(isDaemon = true) { client.runLoop { BridgeMessage.NavResult(it.id, ok = true) } }
        ready.await()

        val res = client.labCommand(BridgeMessage.LabCommand.SNAPSHOT, "1", timeoutMs = 5_000)
        assertNotNull(res)
        assertTrue(res!!.ok)
        assertEquals("cam 1", res.text)
        assertEquals(photo.length, res.jpegBase64.length)
        assertNull("A requested result is not also reported as unsolicited", unsolicited.get())

        assertTrue(sessionRef.get().sendLabResult(BridgeMessage.LabResult("car-1", BridgeMessage.LabCommand.PROBE, ok = true, text = "informe")))
        assertTrue(gotUnsolicited.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue(unsolicited.get()!!.fromCar)
        assertEquals("informe", unsolicited.get()!!.text)
        sock.close()
        server.close()
    }

    @Test
    fun lab_olderCarWithoutHandlerAnswersUnsupported() {
        val reg = PairingRegistry(MemStore())
        val code = reg.startPairing()
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        thread(isDaemon = true) {
            val s = server.accept()
            val session = BridgeServerSession(LineChannel(s.getInputStream(), s.getOutputStream()) { s.close() }, "tcp", reg, "C10")
            session.handshake()
            session.runLoop()
        }
        val sock = Socket(InetAddress.getLoopbackAddress(), server.localPort)
        val client = BridgeClientSession(LineChannel(sock.getInputStream(), sock.getOutputStream()) { sock.close() }, "tcp")
        client.handshake(BridgeMessage.Hello(1, "m", "0", pairCode = code))
        thread(isDaemon = true) { client.runLoop { BridgeMessage.NavResult(it.id, ok = true) } }
        val res = client.labCommand(BridgeMessage.LabCommand.PROBE, timeoutMs = 5_000)
        assertNotNull(res)
        assertFalse(res!!.ok)
        assertEquals("unsupported", res.text)
        sock.close()
        server.close()
    }

    @Test
    fun navigate_returnsNullWhenThePhoneNeverAnswers() {
        val reg = PairingRegistry(MemStore())
        val code = reg.startPairing()
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val sessionRef = AtomicReference<BridgeServerSession>()
        val ready = java.util.concurrent.CountDownLatch(1)
        thread(isDaemon = true) {
            val s = server.accept()
            val session = BridgeServerSession(LineChannel(s.getInputStream(), s.getOutputStream()) { s.close() }, "tcp", reg, "C10")
            session.handshake()
            sessionRef.set(session)
            ready.countDown()
            session.runLoop()
        }
        val sock = Socket(InetAddress.getLoopbackAddress(), server.localPort)
        val client = BridgeClientSession(LineChannel(sock.getInputStream(), sock.getOutputStream()) { sock.close() }, "tcp")
        client.handshake(BridgeMessage.Hello(1, "m", "0", pairCode = code))
        ready.await()
        // El móvil no lee: no hay respuesta
        assertNull(sessionRef.get().navigate(madrid, emptyList(), timeoutMs = 300))
        sock.close()
        server.close()
    }

    @Test
    fun lineChannel_handlesPayloadsOver256KbWithoutDroppingSession() {
        val bigBody = "A".repeat(400 * 1024)
        val msg = BridgeMessage.HttpResult("hBig", status = 200, body = bigBody)
        val encoded = msg.encode() + "\n"
        val ch = LineChannel(encoded.byteInputStream(Charsets.UTF_8), java.io.ByteArrayOutputStream())
        val line = ch.readLine()
        assertNotNull(line)
        val decoded = BridgeCodec.decode(line!!) as BridgeMessage.HttpResult
        assertEquals(bigBody.length, decoded.body.length)
        assertEquals(200, decoded.status)
    }

    @Test
    fun qrPayload_roundTripsAndAcceptsPlainPin() {
        val orig = CompanionQrPayload.Payload(
            pairCode = "482910",
            btName = "Leapmotor C10",
            btMac = "AA:BB:CC:DD:EE:FF",
            channel = "extended",
            carVersion = "0.6.3-extended",
            ips = listOf("192.168.49.1", "192.168.1.42"),
        )
        val encoded = CompanionQrPayload.encode(orig)
        assertTrue(encoded.startsWith("qonecta-pair://v1?"))
        assertTrue(encoded.contains("ip="))
        assertEquals(orig, CompanionQrPayload.decode(encoded))
        assertEquals("482910", CompanionQrPayload.decode("482910")?.pairCode)
        assertEquals(listOf("192.168.49.1"), CompanionQrPayload.decode("https://qonecta.app/pair?code=123456&ip=192.168.49.1")?.ips)
        assertNull(CompanionQrPayload.decode("invalid"))
    }

    @Test
    fun shareLocationParser_extractsGeoMapsAndPlainCoords() {
        val g = ShareLocationParser.parse("geo:40.4168,-3.7038?q=40.4168,-3.7038(Sol%20Madrid)")!!
        assertTrue(g.hasCoordinates)
        assertEquals(40.4168, g.lat, 0.0001)
        assertEquals(-3.7038, g.lon, 0.0001)
        assertEquals("Sol Madrid", g.label)

        val m = ShareLocationParser.parse("Ionity Aranjuez\nhttps://www.google.com/maps/place/Ionity/@40.031,-3.602,16z/data=!3d40.0321!4d-3.6045")!!
        assertTrue(m.hasCoordinates)
        assertEquals(40.0321, m.lat, 0.0001)
        assertEquals(-3.6045, m.lon, 0.0001)
        assertEquals("Ionity Aranjuez", m.label)

        val p = ShareLocationParser.parse("48,1401 11,5763")!!
        assertTrue(p.hasCoordinates)
        assertEquals(48.1401, p.lat, 0.0001)
        assertEquals(11.5763, p.lon, 0.0001)
    }

    @Test
    fun lineChannel_bufferedReadsMultipleLinesCrlfLargeLineAndEofWithoutNewline() {
        val bigText = "X".repeat(40_000)
        val raw = "first-line\r\nsecond-line\n$bigText\r\ntrailing-without-newline"
        val ch = LineChannel(raw.byteInputStream(Charsets.UTF_8), java.io.ByteArrayOutputStream())
        assertEquals("first-line", ch.readLine())
        assertEquals("second-line", ch.readLine())
        assertEquals(bigText, ch.readLine())
        assertEquals("trailing-without-newline", ch.readLine())
        assertNull(ch.readLine())
    }
}
