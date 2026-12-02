package com.astrovno.driveguard.data

import org.junit.Assert.assertEquals
import org.junit.Test

class CameraSyncProtocolTest {
    @Test fun canonicalStringMatchesServerFormat() {
        // Same layout as server/src/auth.js canonicalString().
        val text = CameraSyncProtocol.canonical("post", "/v1/cameras", 1_700_000_000_000L, "abcdef0123456789", "{}".toByteArray())
        assertEquals("POST\n/v1/cameras\n1700000000000\nabcdef0123456789\n44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a", text)
    }

    @Test fun deviceIdIsFirst32HexOfSha256() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223", CameraSyncProtocol.deviceId("abc".toByteArray()))
    }

    @Test fun syncAreaIsCoarseAndStable() {
        val a = CameraSyncProtocol.syncArea(52.52, 13.40)
        val b = CameraSyncProtocol.syncArea(52.10, 13.95)
        assertEquals(CameraSyncProtocol.SyncArea(51, 11, 54, 16), a)
        assertEquals(a.key, CameraSyncProtocol.syncArea(52.6, 13.1).key)
        assertEquals("51,11,54,16", b.key)
    }
}
