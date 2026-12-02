package com.astrovno.driveguard.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OsmDirectionTest {
    @Test fun degrees() {
        assertEquals(90, OsmDirection.parse("90"))
        assertEquals(0, OsmDirection.parse("360"))
        assertEquals(340, OsmDirection.parse("-20"))
        assertEquals(270, OsmDirection.parse("-90"))
        assertEquals(124, OsmDirection.parse("123.5"))
        assertEquals(0, OsmDirection.parse(" 0 "))
    }

    @Test fun compass() {
        assertEquals(0, OsmDirection.parse("N"))
        assertEquals(225, OsmDirection.parse("sw"))
        assertEquals(248, OsmDirection.parse("WSW"))
        assertEquals(338, OsmDirection.parse("nnw"))
    }

    @Test fun unknownOrBothWays() {
        assertNull(OsmDirection.parse(null))
        assertNull(OsmDirection.parse(""))
        assertNull(OsmDirection.parse("forward"))
        assertNull(OsmDirection.parse("backward"))
        assertNull(OsmDirection.parse("both"))
        assertNull(OsmDirection.parse("90;270"))
        assertNull(OsmDirection.parse("720"))
    }
}
