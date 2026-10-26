package com.example.otgfastbootflasher.core.device

import com.example.otgfastbootflasher.core.testing.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileMatcherTest {
    private val a = Fixtures.profile(products = "alpha")
    private val b = Fixtures.profile(products = "beta")
    private val sideloadable = Fixtures.profile(products = "gamma", allowSideload = true)

    @Test fun fastbootMatchingIsExactWithNoCaseFoldingOrGuessing() {
        assertEquals(listOf(a), ProfileMatcher.forFastbootProduct(listOf(a, b), "alpha"))
        assertTrue(ProfileMatcher.forFastbootProduct(listOf(a, b), "Alpha").isEmpty())
        assertTrue(ProfileMatcher.forFastbootProduct(listOf(a, b), "alph").isEmpty())
        assertTrue(ProfileMatcher.forFastbootProduct(listOf(a, b), null).isEmpty())
        assertTrue(ProfileMatcher.forFastbootProduct(emptyList(), "alpha").isEmpty())
    }

    @Test fun recoveryMatchingNeedsSideloadPermissionAndAnAcceptedName() {
        assertTrue("alpha does not permit sideload", ProfileMatcher.forRecoveryDevice(listOf(a), "alpha").isEmpty())
        assertEquals(listOf(sideloadable), ProfileMatcher.forRecoveryDevice(listOf(a, sideloadable), "gamma"))
        assertTrue(ProfileMatcher.forRecoveryDevice(listOf(sideloadable), null).isEmpty())
    }

    @Test fun aStillMatchingCurrentSelectionIsKeptOtherwiseTheFirstMatchWins() {
        val a2 = Fixtures.profile(products = "alpha").let { it.copy(id = "second-alpha") }
        val matches = listOf(a, a2)
        assertEquals("second-alpha", ProfileMatcher.choose(matches, "second-alpha")?.id)
        assertEquals(a.id, ProfileMatcher.choose(matches, "unrelated")?.id)
        assertEquals(a.id, ProfileMatcher.choose(matches, null)?.id)
        assertNull(ProfileMatcher.choose(emptyList(), "alpha"))
    }
}
