package com.ntwey.minimap.wear

import com.ntwey.minimap.data.db.VisitedCellEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CityPackTransferProtocolTest {

    @Test
    fun sanitizeTransferFilenameAllowsValidPacksAndBlocksTraversal() {
        assertEquals("bern.mbtiles", CityPackTransferProtocol.sanitizeTransferFilename("bern.mbtiles"))
        assertEquals("bern_pois.json", CityPackTransferProtocol.sanitizeTransferFilename("bern_pois.json"))
        assertEquals("zurich-2026_walk_graph.json", CityPackTransferProtocol.sanitizeTransferFilename("zurich-2026_walk_graph.json"))

        assertNull(CityPackTransferProtocol.sanitizeTransferFilename("../secret.mbtiles"))
        assertNull(CityPackTransferProtocol.sanitizeTransferFilename("dir/bern.mbtiles"))
        assertNull(CityPackTransferProtocol.sanitizeTransferFilename(".hidden.json"))
        assertNull(CityPackTransferProtocol.sanitizeTransferFilename("malware.apk"))
        assertNull(CityPackTransferProtocol.sanitizeTransferFilename(""))
    }

    @Test
    fun progressBackupCodecRoundTripsCellsAndDiscoveredPois() {
        val original = ProgressBackupPayload(
            visitedCells = listOf(
                VisitedCellEntity(2183910, 1468221),
                VisitedCellEntity(2183911, 1468222),
            ),
            discoveredPois = linkedMapOf(
                "osm_node_1" to 1_700_000_000_000L,
                "osm_way_42" to 1_700_000_123_456L,
            ),
        )

        val encoded = ProgressBackupCodec.encode(original)
        val decoded = ProgressBackupCodec.decode(encoded)

        assertEquals(original.visitedCells, decoded.visitedCells)
        assertEquals(original.discoveredPois, decoded.discoveredPois)
    }
}
