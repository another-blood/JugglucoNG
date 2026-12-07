package tk.glucodata.drivers.sibionics

internal object SibionicsStartupRecovery {
    /** A fingerprint may have been committed before native mirroring finished. */
    fun needsLocalRebuild(savedFingerprint: String, currentFingerprint: String,
        forced: Boolean, probeRevisionPending: Boolean): Boolean =
        forced || probeRevisionPending || savedFingerprint != currentFingerprint

    /** Only replay the exact input range represented by the persisted cursor. */
    fun sourcesForCheckpoint(
        samples: List<SibionicsSourceSample>,
        nextIndex: Int,
        variant: SibionicsConstants.Variant,
    ): List<SibionicsSourceSample>? {
        if (nextIndex <= 1) return null
        val sources = samples.takeWhile { it.index < nextIndex }
        if (!SibionicsAlgorithmRebuilder.isContiguousFromSensorStart(sources) ||
            sources.last().index != nextIndex - 1 ||
            sources.any { it.variantId != variant.ordinal }
        ) return null
        return sources
    }
}
