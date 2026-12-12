package com.gmch.codexremote

import com.gmch.codexremote.data.digestParts
import org.junit.Assert.*
import org.junit.Test

class ScopedStorageTest {
    @Test fun environmentAndRootSeparateEditorsButNotPairing() {
        val base = ConnectionProfile(user="fixture", host="host", root="/one", environmentId="a")
        assertNotEquals(base.identity, base.copy(root="/two").identity)
        assertNotEquals(base.identity, base.copy(environmentId="b").identity)
        assertNotEquals(base.identity, base.copy(socket="/other").identity)
        assertEquals(base.identity, base.copy(name="renamed").identity)
        assertEquals(base.identity, base.resumeIdentity)
        assertEquals(base, ConnectionProfile.from(base.json()))
        assertNotEquals(digestParts("a:b","c"), digestParts("a","b:c"))
    }
}
