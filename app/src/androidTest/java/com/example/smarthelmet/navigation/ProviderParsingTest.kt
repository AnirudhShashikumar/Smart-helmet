package com.example.smarthelmet.navigation

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProviderParsingTest {
    @Test fun photonKeepsCoordinatesAndRemovesNearbyDuplicateNames() {
        val json = JSONObject("""
            {"features":[
              {"geometry":{"coordinates":[77.592,12.977]},"properties":{"name":"Park","city":"Bengaluru","osm_value":"park"}},
              {"geometry":{"coordinates":[77.5921,12.977]},"properties":{"name":"Park","city":"Bengaluru"}},
              {"geometry":{"coordinates":[77.6,12.977]},"properties":{"name":"Park","city":"Bengaluru"}},
              {"geometry":{"coordinates":[77.6,112.977]},"properties":{"name":"Invalid"}}
            ]}
        """.trimIndent())
        val results = PhotonGeocoder().parsePlaces(json)
        assertEquals(2, results.size)
        assertEquals("Bengaluru", results.first().address)
        assertEquals(Coordinate(12.977, 77.592), results.first().coordinate)
    }

    @Test fun osrmBuildsConnectedGeometryAndMeasuresTheProviderTurn() {
        val json = JSONObject("""
            {"code":"Ok","routes":[{"distance":218,"duration":42,"legs":[{"steps":[
              {"name":"First Road","duration":20,"maneuver":{"type":"depart","bearing_after":0},"geometry":{"coordinates":[[77,12],[77,12.001]]}},
              {"name":"Second Road","duration":22,"maneuver":{"type":"turn","modifier":"right"},"geometry":{"coordinates":[[77,12.001],[77.001,12.001]]}},
              {"name":"Second Road","duration":0,"maneuver":{"type":"arrive","modifier":"left"},"geometry":{"coordinates":[[77.001,12.001]]}}
            ]}]}]}
        """.trimIndent())
        val route = OsrmRouter().parseRoutes(json).single()
        assertEquals(3, route.geometry.size)
        assertEquals(218.0, route.distance, 0.1)
        assertEquals(111.2, route.maneuvers[1].atMeters, 0.3)
        assertEquals("Turn right onto Second Road", route.maneuvers[1].instruction)
        assertEquals("Your destination is on the left", route.maneuvers.last().instruction)
    }

    @Test(expected = java.io.IOException::class)
    fun rejectsProviderNoRouteResponse() {
        OsrmRouter().parseRoutes(JSONObject("""{"code":"NoRoute"}"""))
    }
}
