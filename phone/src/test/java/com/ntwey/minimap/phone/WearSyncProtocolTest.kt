package com.ntwey.minimap.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WearSyncProtocolTest {

    @Test
    fun sanitizeCityPackFilenameValidatesAllowedExtensionsAndBlocksTraversal() {
        assertEquals("bern.mbtiles", PhoneWearProtocol.sanitizeCityPackFilename("bern.mbtiles"))
        assertEquals("bern_pois.json", PhoneWearProtocol.sanitizeCityPackFilename("bern_pois.json"))
        assertEquals("bern_walk_graph.json", PhoneWearProtocol.sanitizeCityPackFilename("bern_walk_graph.json"))

        assertNull(PhoneWearProtocol.sanitizeCityPackFilename("../evil.mbtiles"))
        assertNull(PhoneWearProtocol.sanitizeCityPackFilename("sub/bern.json"))
        assertNull(PhoneWearProtocol.sanitizeCityPackFilename("photo.jpg"))
        assertNull(PhoneWearProtocol.sanitizeCityPackFilename(""))
    }
}
