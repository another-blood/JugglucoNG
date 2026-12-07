package tk.glucodata.drivers.sibionics

/** A journal is normally archived on restart; this also rejects mixed/legacy wear inputs. */
internal data class SibionicsRebuildScope(val startMs: Long, val boundary: LongRange? = null) {
    fun accepts(samples: List<SibionicsSourceSample>, variant: SibionicsConstants.Variant): Boolean {
        if (startMs <= 0L || samples.isEmpty()) return false
        val window = boundary ?: (startMs..Long.MAX_VALUE)
        return samples.all { sample ->
            sample.index >= 0 && sample.variantId == variant.ordinal && sample.timestampMs >= startMs &&
                sample.timestampMs in window && kotlin.math.abs(
                    SibionicsSessionPolicy.impliedStartMs(sample.index, sample.timestampMs) - startMs
                ) <= SibionicsSessionPolicy.LAST_SEEN_SLACK_MS
        } && samples.zipWithNext().all { (a, b) -> b.timestampMs > a.timestampMs }
    }
}
