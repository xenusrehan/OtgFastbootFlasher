package com.example.otgfastbootflasher.core.operations

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OplusLockCheckTest {
    @Test fun neverScannedOrUnknownSerialIsNotScanned() {
        assertEquals(OplusLockStatus.NotScanned, OplusLockCheck.status(null, "abc"))
        assertEquals(OplusLockStatus.NotScanned, OplusLockCheck.status(OplusScanResult(null, emptyList()), "abc"))
        assertEquals(OplusLockStatus.NotScanned, OplusLockCheck.status(OplusScanResult("abc", emptyList()), null))
        assertEquals(OplusLockStatus.NotScanned, OplusLockCheck.status(OplusScanResult("abc", emptyList()), " "))
    }

    @Test fun scanOfAnotherPhoneNeverCountsAsCleanOrMissing() {
        assertEquals(OplusLockStatus.NotScanned, OplusLockCheck.status(OplusScanResult("phoneA", emptyList()), "phoneB"))
        assertEquals(OplusLockStatus.NotScanned, OplusLockCheck.status(OplusScanResult("phoneA", listOf("my_company_b")), "phoneB"))
    }

    @Test fun sameSerialReportsCleanOrMissing() {
        assertEquals(OplusLockStatus.Clean, OplusLockCheck.status(OplusScanResult("abc", emptyList()), "abc"))
        val st = OplusLockCheck.status(OplusScanResult("abc", listOf("my_company_b", "my_preload_b")), " abc ")
        assertTrue(st is OplusLockStatus.Missing)
        assertEquals(listOf("my_company_b", "my_preload_b"), (st as OplusLockStatus.Missing).partitions)
    }

    private fun vars(preloadA: Long?): Map<String, String> {
        val m = LinkedHashMap<String, String>()
        m["partition-size:super"] = "0x200000000"
        if (preloadA != null) {
            m["is-logical:my_preload_a"] = "yes"
            m["partition-size:my_preload_a"] = "0x%X".format(preloadA)
        }
        return m
    }

    @Test fun detectsTheBundledStubOnlyByExactSizeOnTheCurrentSlot() {
        assertTrue(OplusLockCheck.detectBundledStub(vars(2_150_400L), "a"))
        assertTrue(OplusLockCheck.detectBundledStub(vars(2_150_400L), "_a"))
        assertEquals(false, OplusLockCheck.detectBundledStub(vars(471_760_896L), "a"))   // genuine my_preload
        assertEquals(false, OplusLockCheck.detectBundledStub(vars(4_096L), "a"))         // placeholder
        assertEquals(false, OplusLockCheck.detectBundledStub(vars(null), "a"))           // absent
        assertEquals(false, OplusLockCheck.detectBundledStub(vars(2_150_400L), "b"))     // other slot
        assertEquals(false, OplusLockCheck.detectBundledStub(vars(2_150_400L), null))
    }

    @Test fun stubInstalledNeedsTheSamePhoneAndOverridesCleanAndMissing() {
        val stub = OplusScanResult("abc", emptyList(), bundledStubInstalled = true)
        assertEquals(OplusLockStatus.StubInstalled, OplusLockCheck.status(stub, "abc"))
        assertEquals(OplusLockStatus.StubInstalled, OplusLockCheck.status(stub.copy(missing = listOf("my_company_b")), "abc"))
        // A scan of another phone never reports the stub (or anything else) for this one.
        assertEquals(OplusLockStatus.NotScanned, OplusLockCheck.status(stub, "other"))
        assertEquals(OplusLockStatus.NotScanned, OplusLockCheck.status(stub, null))
    }
}
