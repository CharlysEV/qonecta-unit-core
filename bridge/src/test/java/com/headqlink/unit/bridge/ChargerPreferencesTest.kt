package com.headqlink.unit.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChargerPreferencesTest {

    private data class DummyCharger(
        val name: String,
        val operator: String,
        val kw: Double,
        val lat: Double,
        val lon: Double,
    )

    @Test
    fun detectNetworkIdMatchesCaseAndAccentInsensitively() {
        assertEquals("tesla", ChargerPreferences.detectNetworkId("Tesla", "Supercharger Atalaya"))
        assertEquals("zunder", ChargerPreferences.detectNetworkId("Easycharger", "Estación"))
        assertEquals("moeve", ChargerPreferences.detectNetworkId("Estación Cepsa", "Moeve Fast"))
        assertEquals("ionity", ChargerPreferences.detectNetworkId("", "IONITY Honrubia A-3"))
        assertNull(ChargerPreferences.detectNetworkId("Desconocido", "Cargador municipal"))
    }

    @Test
    fun softPriorityPrefersNetworkFallsBackGracefullyAndRespectsAvoid() {
        val zunder = DummyCharger("Zunder Motilla", "Zunder", 180.0, 39.5612, -1.9110)
        val ionity = DummyCharger("IONITY Honrubia", "IONITY", 350.0, 39.6132, -2.2814)
        val iber = DummyCharger("Iberdrola Requena", "Iberdrola", 150.0, 39.4902, -1.1012)

        // User prefers Zunder & avoids IONITY -> Zunder beats higher-kW Iberdrola, IONITY removed
        var cfg = ChargerPreferences.withNetworkState(ChargerPreferences.Config.EMPTY, "zunder", ChargerPreferences.STATE_PREFERRED, 100L)
        cfg = ChargerPreferences.withNetworkState(cfg, "ionity", ChargerPreferences.STATE_AVOID, 101L)

        val res1 = ChargerPreferences.rankAndSelect(
            items = listOf(ionity, zunder, iber),
            config = cfg,
            latOf = { it.lat },
            lonOf = { it.lon },
            kwOf = { it.kw },
            opOf = { it.operator },
            nameOf = { it.name },
        )
        assertEquals(zunder, res1.selected)
        assertFalse(res1.usedFallback)
        assertEquals(listOf(iber), res1.alternatives)

        // Corridor only has Iberdrola while user prefers Tesla -> soft fallback picks Iberdrola instead of failing
        val teslaOnly = ChargerPreferences.withNetworkState(ChargerPreferences.Config.EMPTY, "tesla", ChargerPreferences.STATE_PREFERRED, 200L)
        val res2 = ChargerPreferences.rankAndSelect(
            items = listOf(iber),
            config = teslaOnly,
            latOf = { it.lat },
            lonOf = { it.lon },
            kwOf = { it.kw },
            opOf = { it.operator },
            nameOf = { it.name },
        )
        assertEquals(iber, res2.selected)
        assertTrue(res2.usedFallback)
    }

    @Test
    fun stationMarkOverridesNetworkPreferenceAndMatchesNearbyCoords() {
        val teslaSite = DummyCharger("Tesla Honrubia", "Tesla", 250.0, 39.61320, -2.28140)
        val iberFav = DummyCharger("Iberdrola Top", "Iberdrola", 150.0, 39.49020, -1.10120)

        var cfg = ChargerPreferences.withNetworkState(ChargerPreferences.Config.EMPTY, "tesla", ChargerPreferences.STATE_PREFERRED, 100L)
        // Explicitly mark Iberdrola station as favorite and Tesla station (~100m offset) as avoided
        cfg = ChargerPreferences.withStationMark(cfg, iberFav.name, iberFav.operator, 39.49020, -1.10120, ChargerPreferences.STATE_PREFERRED, 101L)
        cfg = ChargerPreferences.withStationMark(cfg, teslaSite.name, teslaSite.operator, 39.61400, -2.28140, ChargerPreferences.STATE_AVOID, 102L)

        val res = ChargerPreferences.rankAndSelect(
            items = listOf(teslaSite, iberFav),
            config = cfg,
            latOf = { it.lat },
            lonOf = { it.lon },
            kwOf = { it.kw },
            opOf = { it.operator },
            nameOf = { it.name },
        )
        assertEquals(iberFav, res.selected)
        assertTrue(res.alternatives.isEmpty())
    }

    @Test
    fun jsonRoundTripPreservesStatesPricesAndMarks() {
        var cfg = ChargerPreferences.withNetworkState(ChargerPreferences.Config.EMPTY, "tesla", ChargerPreferences.STATE_PREFERRED, 12345L)
        cfg = ChargerPreferences.withNetworkPrice(cfg, "tesla", 0.37, 12346L)
        cfg = ChargerPreferences.withStationMark(cfg, "Zunder X", "Zunder", 40.1234, -3.5678, ChargerPreferences.STATE_PREFERRED, 12347L)

        val parsed = ChargerPreferences.Config.fromJsonString(cfg.toJsonString())
        assertEquals(12347L, parsed.updatedAtMs)
        assertEquals(ChargerPreferences.STATE_PREFERRED, parsed.networkStates["tesla"])
        assertNotNull(parsed.networkPricesEur["tesla"])
        assertEquals(0.37, parsed.networkPricesEur["tesla"]!!, 0.001)
        assertEquals(1, parsed.stationMarks.size)
        assertEquals("Zunder X", parsed.stationMarks[0].name)
        assertEquals(0.37, ChargerPreferences.estimatedPriceEurKwh(parsed, "Tesla", "Supercharger", 0.49), 0.001)
        assertEquals(0.49, ChargerPreferences.estimatedPriceEurKwh(parsed, "Ionity", "IONITY", 0.49), 0.001)
    }

    @Test
    fun favoriteRoutesAddUpdateRemoveAndRoundTripCleanly() {
        val r1 = ChargerPreferences.FavoriteRoute(
            id = "route_1",
            name = "Casa Playa",
            destination = "Dénia, Alicante",
            lat = 38.8408,
            lon = 0.1057,
            stopName = "IONITY La Gineta",
            stopLat = 39.1100,
            stopLon = -1.9900,
        )
        val r2 = ChargerPreferences.FavoriteRoute(
            id = "route_2",
            name = "Oficina Centro",
            destination = "Gran Vía 28, Madrid",
        )
        var cfg = ChargerPreferences.withSavedFavoriteRoute(ChargerPreferences.Config.EMPTY, r1, 500L)
        cfg = ChargerPreferences.withSavedFavoriteRoute(cfg, r2, 501L)
        cfg = ChargerPreferences.withSavedFavoriteRoute(cfg, r1.copy(stopName = "Tesla Atalaya"), 502L)

        val roundTrip = ChargerPreferences.Config.fromJsonString(cfg.toJsonString())
        assertEquals(2, roundTrip.favoriteRoutes.size)
        val loaded1 = roundTrip.favoriteRoutes.first { it.id == "route_1" }
        assertEquals("Tesla Atalaya", loaded1.stopName)
        assertTrue(loaded1.hasCoords)
        assertTrue(loaded1.hasStopCoords)

        val loaded2 = roundTrip.favoriteRoutes.first { it.id == "route_2" }
        assertFalse(loaded2.hasCoords)
        assertEquals("Gran Vía 28, Madrid", loaded2.destination)

        val afterDelete = ChargerPreferences.withRemovedFavoriteRoute(roundTrip, "route_1", 503L)
        assertEquals(1, afterDelete.favoriteRoutes.size)
        assertEquals("route_2", afterDelete.favoriteRoutes[0].id)
    }
}
