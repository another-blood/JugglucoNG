package tk.glucodata

import org.junit.Assert.*
import org.junit.Test

class CgmNativeHistoryPolicyTest {
    private val second = 1_790_000_005L
    private fun reading(rewrite: Boolean = false, time: Long = second * 1000L + 321L) =
        CgmComputedReading(time, 110f, 90f, binding = CgmSampleBinding("sample", "device", "wear", "qr", "version", rewrite))
    @Test fun emptyWatchHistoryCanReceiveProvenBackfillWithoutAPhysicalReset() {
        assertEquals(listOf(reading()), CgmNativeHistoryPolicy.prepare(listOf(reading()), emptySet()))
    }
    @Test fun existingWatchHistoryRemainsUntouchedWithoutExplicitRecompute() {
        assertTrue(CgmNativeHistoryPolicy.prepare(listOf(reading()), setOf(second)).isEmpty())
    }
    @Test fun confirmedRewritePreservesOriginalNativeSecondsAndDoesNotRoundAnAlignedSlot() {
        assertEquals(listOf(reading(true)), CgmNativeHistoryPolicy.prepare(listOf(reading(true)), setOf(second)))
        assertTrue(CgmNativeHistoryPolicy.prepare(listOf(reading(true, second / 60 * 60_000)), setOf(second)).isEmpty())
    }
    @Test fun ambiguousAndUnknownWearInputsNeverOverwriteWatchHistory() {
        assertTrue(CgmNativeHistoryPolicy.prepare(listOf(reading(true)), setOf(second, second + 1)).isEmpty())
        assertTrue(CgmNativeHistoryPolicy.prepare(listOf(reading().copy(binding = null)), emptySet()).isEmpty())
    }
}
