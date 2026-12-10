package org.lanmesh.android

import org.junit.Assert.assertEquals
import org.junit.Test

class NicknameProfileTest {
    @Test fun migrationPreservesChoiceAcrossRestarts() {
        assertEquals("手机", nicknameProfile(null, emptyList(), "手机").name)
        assertEquals("甲", nicknameProfile(null, listOf("甲", "甲"), "手机").name)
        assertEquals(NicknameProfile(null, listOf("乙", "甲")), nicknameProfile(null, listOf("乙", "甲", "乙"), "手机"))
        assertEquals(NicknameProfile("丙"), nicknameProfile("丙", listOf("乙", "甲"), "手机"))
    }
}
