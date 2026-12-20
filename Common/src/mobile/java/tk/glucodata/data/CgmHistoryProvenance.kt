package tk.glucodata.data

import android.content.Context
import tk.glucodata.Applic
import tk.glucodata.CgmProvenance
import tk.glucodata.GlucoseReadingSource

/** A passive/native resync may not claim historical parameters or undo an explicit revision. */
internal object CgmHistoryProvenance {
    fun managed(serial: String, context: Context? = Applic.app): Boolean =
        serial.startsWith("ANY:", true) || serial.startsWith("SIBI:", true) ||
            CgmProvenance.safely(context) { it.ownsAlias(serial) } == true

    fun row(serial: String, reading: tk.glucodata.CgmComputedReading): HistoryReading {
        val binding = reading.binding
        return HistoryReading(timestamp = reading.timestampMs, sensorSerial = reading.storageSensorId ?: serial,
            value = reading.valueMgdl, rawValue = reading.rawMgdl, rate = reading.rate,
            cgmDeviceId = binding?.deviceId, wearSessionId = binding?.wearId,
            probeQrId = binding?.qrId, parameterVersionId = binding?.parameterVersionId, cgmSampleId = binding?.sampleId)
    }

    fun envelope(stored: HistoryReading, original: tk.glucodata.CgmComputedReading): tk.glucodata.CgmComputedReading {
        val binding = if (stored == row(stored.sensorSerial, original).copy(id = stored.id, firstStoredAt = stored.firstStoredAt)) original.binding
            else if (stored.cgmSampleId != null && stored.cgmDeviceId != null) tk.glucodata.CgmSampleBinding(
                stored.cgmSampleId, stored.cgmDeviceId, stored.wearSessionId, stored.probeQrId, stored.parameterVersionId, false) else null
        return tk.glucodata.CgmComputedReading(stored.timestamp, stored.value, stored.rawValue, stored.rate, binding, stored.sensorSerial)
    }

    fun resolve(existing: HistoryReading?, incoming: HistoryReading, context: Context? = Applic.app,
        rewriteAuthorized: Boolean = false): HistoryReading {
        // References arrive with the original immutable write envelope. Never look up
        // today's QR/version here: an older queued write may execute after a rescan.
        return merge(existing, incoming, rewriteAuthorized,
            incoming.cgmSampleId != null || managed(incoming.sensorSerial, context))
    }

    internal fun merge(existing: HistoryReading?, incoming: HistoryReading, rewrite: Boolean, managed: Boolean): HistoryReading {
        if (existing == null) return incoming
        if (!managed && existing.cgmSampleId == null) return incoming
        // Provenance migration itself never changes a historical value or its original timestamp.
        if (!rewrite || incoming.wearSessionId == null || incoming.parameterVersionId == null ||
            (existing.cgmSampleId != null && existing.cgmSampleId != incoming.cgmSampleId) ||
            (existing.wearSessionId != null && existing.wearSessionId != incoming.wearSessionId) ||
            (existing.cgmDeviceId != null && existing.cgmDeviceId != incoming.cgmDeviceId) ||
            existing.timestamp != incoming.timestamp) return existing
        return incoming.copy(id = existing.id, firstStoredAt = existing.firstStoredAt, source = existing.source)
    }
}
