package tk.glucodata

/** Keep the acquisition snapshot with the frame even across a delayed raw-lane retry. */
data class CgmLiveInput(
    val acquisition: CgmAcquisitionContext,
    val time: Long,
    val index: Int,
    val fingerprint: String,
    val payload: String? = null,
    val revision: Boolean = false,
) {
    fun reading(value: Float, raw: Float, rate: Float?, binding: CgmSampleBinding?) =
        CgmComputedReading(time, value, raw, rate, binding)

    fun sample(value: Float, raw: Float) =
        CgmAcquiredSample(time, index, fingerprint, value, raw, revision, payload)

    fun store(serial: String, timestamp: Long, value: Float, raw: Float, rate: Float): Boolean {
        // The shared native path can select a nearby minute. Never claim that slot as this input.
        if (time != timestamp || value <= 0) return false
        val binding = CgmProvenance.safely(Applic.app) { it.capture(acquisition, listOf(sample(value, raw)))[time] }
            ?: return false
        return HistorySyncAccess.storeCgmReadings(serial, listOf(reading(value, raw, rate, binding)), blocking = false)
    }
}
