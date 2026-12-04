package com.ntwey.minimap.data

import com.ntwey.minimap.data.routing.WalkGraph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile

class CityPackLoaderTest {

    @Test
    fun parsePoisJsonSkipsCorruptAndOutOfRangeItemsWithoutDroppingValidLandmarks() {
        val raw = """
            [
              {"id":"valid_1","name":"Zytglogge","category":"monument","lat":46.9480,"lon":7.4474,"hint":"Clock tower"},
              {"id":"bad_nan","name":"Broken NaN","lat":"not_a_number","lon":7.44},
              {"id":"bad_range","name":"Out Of Range","lat":146.9480,"lon":7.4474},
              {"id":"bad_lon","name":"Out Of Lon","lat":46.9480,"lon":-205.0},
              {"id":"","name":"Missing ID","lat":46.9480,"lon":7.4474},
              {"id":"valid_2","name":"Bärengraben","category":"attraction","lat":46.9482,"lon":7.4596,"hint":"Bear Park"}
            ]
        """.trimIndent()

        val pois = CityPackLoader.parsePoisJson(raw, citySlug = "bern")

        assertEquals(2, pois.size)
        assertEquals("valid_1", pois[0].id)
        assertEquals("bern", pois[0].citySlug)
        assertEquals("valid_2", pois[1].id)
    }

    @Test
    fun parsePoisJsonResolvesLocalizedNamesByDeviceLanguage() {
        val raw = """
            [
              {
                "id": "osm_munster",
                "name": "Berner Münster",
                "names": {"en": "Bern Minster", "de": "Berner Münster", "fr": "Collégiale de Berne"},
                "category": "church",
                "lat": 46.9472,
                "lon": 7.4514,
                "hint": "Gothic cathedral"
              }
            ]
        """.trimIndent()

        assertEquals("Bern Minster", CityPackLoader.parsePoisJson(raw, preferredLang = "en").first().name)
        assertEquals("Collégiale de Berne", CityPackLoader.parsePoisJson(raw, preferredLang = "fr").first().name)
        assertEquals("Berner Münster", CityPackLoader.parsePoisJson(raw, preferredLang = "ja").first().name)
    }

    @Test
    fun walkGraphRejectsNonFiniteAndOutOfRangeCoordinatesAndOversizedFiles() {
        assertThrows(IllegalArgumentException::class.java) {
            WalkGraph.fromJson("""{"nodes":[[95.0,7.44],[46.94,7.45]],"edges":[[0,1,10]]}""")
        }

        assertThrows(IllegalArgumentException::class.java) {
            WalkGraph.fromJson("""{"nodes":[[1e999999999,7.44],[46.94,7.45]],"edges":[[0,1,10]]}""")
        }

        assertThrows(IllegalArgumentException::class.java) {
            WalkGraph.fromJson("""{"nodes":[[46.94,7.45,123.0]],"edges":[]}""")
        }

        val temp = File.createTempFile("oversized_walk_graph", ".json")
        try {
            RandomAccessFile(temp, "rw").use { raf ->
                // Sparse file larger than MAX_GRAPH_FILE_BYTES without writing 25 MB to disk
                raf.setLength(WalkGraph.MAX_GRAPH_FILE_BYTES + 1024L)
            }
            assertThrows(IllegalArgumentException::class.java) {
                WalkGraph.fromFile(temp)
            }
        } finally {
            temp.delete()
        }
    }
}
