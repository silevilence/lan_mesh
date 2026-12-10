package org.lanmesh.android

import org.junit.Assert.assertThrows
import org.junit.Test

class UpdateIdentityTest {
    private val release = AndroidRelease("0.6.1", 6001, "", "", 1, "")

    @Test fun acceptsOnlyTheAdvertisedNewerVersionAndMatchingSigners() {
        fun verify(name: String = "mesh", code: Long = 6001, version: String = "0.6.1",
                   current: Long = 6000, sameKey: Boolean = true) =
            validateUpdateIdentity(name, code, version, "mesh", current, release, sameKey)
        verify()
        assertThrows(IllegalArgumentException::class.java) { verify(name = "other") }
        assertThrows(IllegalArgumentException::class.java) { verify(current = 6001) }
        assertThrows(IllegalArgumentException::class.java) { verify(code = 6002) }
        assertThrows(IllegalArgumentException::class.java) { verify(version = "0.7.0") }
        assertThrows(IllegalArgumentException::class.java) { verify(sameKey = false) }
    }
}
