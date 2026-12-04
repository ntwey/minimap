package com.ntwey.minimap.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WearSyncProtocolTest {

    @Test
    fun sanitizeCityPackFilenameValidatesAllowedExtensionsAndBlocksTraversal() {
        assertEquals("bern.mbtiles", MobileWearProtocol.sanitizeCityPackFilename("bern.mbtiles"))
        assertEquals("bern_pois.json", MobileWearProtocol.sanitizeCityPackFilename("bern_pois.json"))
        assertEquals("bern_walk_graph.json", MobileWearProtocol.sanitizeCityPackFilename("bern_walk_graph.json"))

        assertNull(MobileWearProtocol.sanitizeCityPackFilename("../evil.mbtiles"))
        assertNull(MobileWearProtocol.sanitizeCityPackFilename("sub/bern.json"))
        assertNull(MobileWearProtocol.sanitizeCityPackFilename("photo.jpg"))
        assertNull(MobileWearProtocol.sanitizeCityPackFilename(""))
    }
}
