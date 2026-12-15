package ca.housecast.controller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Parses the JSON shape GET /api/state returns (captured from the admin server). */
class StateParserTest {
    private val sample = """
    {"snapserver":{"connected":true,"host":"192.168.1.60"},
     "nodes":[
      {"id":"hc-fakeA","registered":true,"name":"Garage Dewalt","approved":true,"online":true,"last_seen":1764358000.5,
       "info":{"model":"Google Pixel 3","android":"12"},
       "status":{"route":"bt:11:22","route_name":"DEWALT","sync_error_ms":0.21,"buffer_ms":980.4,"underruns":1,"battery":81,"charging":true,"wifi_rssi":-58},
       "latency_by_route":{"bt:11:22":185,"wired":0},
       "snap":{"connected":true,"volume":42,"muted":false,"latency":185,"group_id":"g1","ip":"192.168.1.80","client":"HouseCast"}},
      {"id":"hc-fakeB","registered":false,"name":"fake","approved":false,"online":false,"last_seen":null,
       "info":{},"status":{},"latency_by_route":{},
       "snap":{"connected":true,"volume":100,"muted":true,"latency":0,"group_id":"g2","ip":"192.168.1.81","client":"Snapdroid"}},
      {"id":"hc-off","registered":true,"name":"Bedroom","approved":true,"online":false,"last_seen":1764000000,
       "info":{},"status":{},"latency_by_route":{},"snap":null}
     ],
     "groups":[{"id":"g1","name":"Outside","stream_id":"Plexamp","muted":false,"clients":["hc-fakeA"]},
               {"id":"g2","name":"","stream_id":"Plexamp","muted":true,"clients":["hc-fakeB"]}],
     "streams":[{"id":"Plexamp","status":"playing"}],
     "players":{"Plexamp":{"reachable":true,"state":"playing","time_ms":1000,"duration_ms":200000,"volume":null,
                "title":"Song","artist":"Band","album":"LP","year":null,"art":"http://10.0.0.2:32400/photo"}},
     "auto_approve":false}
    """.trimIndent()

    @Test
    fun parsesEverything() {
        val s = StateParser.parse(sample)
        assertTrue(s.snapConnected)
        assertEquals(3, s.nodes.size)
        val a = s.nodes[0]
        assertEquals("Garage Dewalt", a.name)
        assertEquals("DEWALT", a.routeName)
        assertEquals(81, a.battery)
        assertEquals(true, a.charging)
        assertEquals(mapOf("bt:11:22" to 185, "wired" to 0), a.latencyByRoute)
        assertEquals(185, a.snap!!.latency)
        assertTrue(a.streaming)
        val b = s.nodes[1]
        assertNull(b.lastSeen)
        assertNull(b.battery)
        assertNull(b.charging)
        assertEquals("Snapdroid", b.snap!!.client)
        assertNull(s.nodes[2].snap)
        assertEquals(listOf("hc-fakeB"), s.groups[1].clients)
        assertTrue(s.groups[1].muted)
        assertEquals("Song", s.players.single().title)
        assertEquals(200000L, s.players.single().durationMs)
    }

    @Test
    fun parsesLiveEmptyServer() {
        val s = StateParser.parse("""{"snapserver":{"connected":true,"host":"192.168.1.60"},"nodes":[],"groups":[],"streams":[{"id":"Plexamp","status":"idle"}],"players":{"Plexamp":{"reachable":false,"state":"unknown"}},"auto_approve":false}""")
        assertEquals(0, s.nodes.size)
        assertEquals("unknown", s.players.single().state)
        assertNull(s.players.single().title)
        assertEquals(listOf("skipPrevious", "playpause", "skipNext"), s.players.single().controls)
    }

    @Test
    fun parsesSpotifyPlayerControls() {
        val s = StateParser.parse("""{"snapserver":{"connected":true,"host":"h"},"nodes":[],"groups":[],"streams":[],"players":{"HouseCast":{"reachable":true,"state":"paused","controls":["skipPrevious","playpause","skipNext"]},"Spotify":{"reachable":true,"state":"playing","title":"Song","on_speakers":true,"controls":["stop"]}},"auto_approve":false}""")
        val spotify = s.players.single { it.name == "Spotify" }
        assertEquals(listOf("stop"), spotify.controls)
        assertEquals(true, spotify.onSpeakers)
        assertEquals(false, s.players.single { it.name == "HouseCast" }.onSpeakers)
    }
}
