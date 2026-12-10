package tk.glucodata

/** Wear has no Room: fill proven gaps, preserve unknown native slots and their original seconds. */
internal object CgmNativeHistoryPolicy {
    fun prepare(readings: List<CgmComputedReading>, existingSeconds: Set<Long>): List<CgmComputedReading> {
        val buckets = existingSeconds.groupBy { it / 60L }
        return readings.filter { reading ->
            val binding = reading.binding
            if (binding?.wearId == null || binding.parameterVersionId == null) false
            else {
                val existing = buckets[reading.timestampMs / 60_000L].orEmpty()
                existing.isEmpty() || (binding.allowHistoryRewrite && existing.size == 1 && existing.single() == reading.timestampMs / 1000L)
            }
        }
    }
}
