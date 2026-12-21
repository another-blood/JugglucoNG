package tk.glucodata.data

import kotlin.math.abs
import tk.glucodata.data.calibration.CalibrationPointSwitches

/**
 * A driver may replace its derived history after an algorithm/calibration edit.
 * Identify records whose recorded lane's source actually changed. The caller
 * must also respect the display lock: changed source does not make a locked
 * presentation invalid while keeping displayed values is enabled.
 *
 * The displayed number is not that source: it can include graph smoothing or
 * software calibration. Comparing the record against the new sensor value
 * invalidated smoothed records even on an unchanged replay, and using that
 * comparison while reading accepted isolated equal-valued minutes as spikes.
 * A read cannot prove a rewrite; only the transaction holding before/after rows can.
 */
object RecordedDisplayVoiding {
    const val TOLERANCE_MGDL = 0.01f

    fun changedMinutes(
        records: List<ReadingDisplay>,
        sensorSerial: String,
        previous: List<HistoryReading>,
        rewritten: List<HistoryReading>,
        autoLaneRewritten: Boolean,
        rawLaneRewritten: Boolean,
    ): List<Long> {
        if (records.isEmpty() || previous.isEmpty() || rewritten.isEmpty()) return emptyList()
        if (!autoLaneRewritten && !rawLaneRewritten) return emptyList()
        fun index(readings: List<HistoryReading>): Map<Long, HistoryReading> =
            HistoryBucketReplacement.collapseReadings(
                readings.filter { tk.glucodata.SensorIdentity.matches(it.sensorSerial, sensorSerial) },
                ReadingDisplay.MINUTE_MS,
            ).associateBy { ReadingDisplay.minuteOf(it.timestamp) }
        val before = index(previous)
        val after = index(rewritten)
        return records.mapNotNull { record ->
            if (!tk.glucodata.SensorIdentity.matches(record.sensorSerial, sensorSerial)) return@mapNotNull null
            val raw = record.viewMode == 1 || record.viewMode == 3
            if (if (raw) !rawLaneRewritten else !autoLaneRewritten) return@mapNotNull null
            // Gaps outside the replacement buckets remain in Room; a first
            // insertion with no old source is not proof that a record is stale.
            val old = before[record.timestamp] ?: return@mapNotNull null
            val new = after[record.timestamp] ?: return@mapNotNull null
            val oldValue = if (raw) old.rawValue else old.value
            val newValue = if (raw) new.rawValue else new.value
            record.timestamp.takeIf {
                !oldValue.isFinite() || !newValue.isFinite() || abs(oldValue - newValue) > TOLERANCE_MGDL
            }
        }
    }

    /**
     * The minutes of [records] a removed calibration of [sensorId] can have
     * produced: the sensor's own, in a lane the calibration applied to, recorded
     * while it was switched on.
     *
     * A record belongs to whichever sensor won its minute, and in a two-sensor
     * store the other sensor's minutes sit between these. A calibration says
     * nothing about them, so they are never released on its account.
     *
     * A point with no sensor applies to none, and [SensorIdentity.matches] reads
     * a blank expectation as "any", so it is answered here.
     */
    fun minutesOfCalibratedLane(
        records: List<ReadingDisplay>,
        sensorId: String,
        rawLane: Boolean,
        autoLane: Boolean,
        pointSwitches: List<Long> = emptyList(),
    ): List<Long> {
        if (sensorId.isBlank()) return emptyList()
        return records.mapNotNull { record ->
            if (!tk.glucodata.SensorIdentity.matches(record.sensorSerial, sensorId)) return@mapNotNull null
            if (CalibrationPointSwitches.isOffAt(pointSwitches, record.recordedAt)) return@mapNotNull null
            val raw = record.viewMode == 1 || record.viewMode == 3
            record.timestamp.takeIf { if (raw) rawLane else autoLane }
        }
    }

    /**
     * Auto-lane records drawn from a Libre 1/2 history row that a native re-sync
     * has since taken off the Auto line.
     *
     * Libre's own 15-minute history used to be exported into the same Auto
     * lane as its stream, so a minute could be presented -- and recorded -- with
     * the history value. It now has its own lane: the minute's Auto value is
     * the stream reading, or nothing where the stream covers it. A record left
     * holding the history number would keep drawing it on the Stream line.
     *
     * Voided only where the stored row the record came from was a history row
     * ([historyTimestamps]) and the minute's re-synced row is a different
     * reading or carries no Auto value. A calibration change, a scan or any
     * other rewrite leaves the record alone.
     */
    fun displacedHistoryMinutes(
        records: List<ReadingDisplay>,
        sensorSerial: String,
        rewritten: List<HistoryReading>,
        previousByMinute: Map<Long, HistoryReading>,
        historyTimestamps: Set<Long>,
    ): List<Long> {
        if (records.isEmpty() || rewritten.isEmpty() || historyTimestamps.isEmpty()) return emptyList()
        val byMinute = HashMap<Long, HistoryReading>(rewritten.size)
        for (reading in rewritten) {
            if (!tk.glucodata.SensorIdentity.matches(reading.sensorSerial, sensorSerial)) continue
            byMinute[ReadingDisplay.minuteOf(reading.timestamp)] = reading
        }
        val voided = ArrayList<Long>()
        for (record in records) {
            if (record.viewMode == 1 || record.viewMode == 3) continue
            if (!tk.glucodata.SensorIdentity.matches(record.sensorSerial, sensorSerial)) continue
            val before = previousByMinute[record.timestamp] ?: continue
            if (before.timestamp !in historyTimestamps) continue
            val after = byMinute[record.timestamp] ?: continue
            val autoGone = !after.value.isFinite() || after.value <= 0f
            if (after.timestamp != before.timestamp || autoGone) voided.add(record.timestamp)
        }
        return voided
    }

    fun minutesToVoid(
        records: List<ReadingDisplay>,
        sensorSerial: String,
        rewritten: List<HistoryReading>,
        autoLaneIntegrated: Boolean,
        rawLaneIntegrated: Boolean,
        invalidateMissing: Boolean = true,
    ): List<Long> {
        if (records.isEmpty() || rewritten.isEmpty()) return emptyList()
        if (!autoLaneIntegrated && !rawLaneIntegrated) return emptyList()
        // The last reading in a minute is the one a bucket replace keeps.
        val byMinute = HashMap<Long, HistoryReading>(rewritten.size)
        for (reading in rewritten) {
            if (!tk.glucodata.SensorIdentity.matches(reading.sensorSerial, sensorSerial)) continue
            byMinute[ReadingDisplay.minuteOf(reading.timestamp)] = reading
        }
        if (byMinute.isEmpty()) return emptyList()
        val first = byMinute.keys.min()
        val last = byMinute.keys.max()
        val voided = ArrayList<Long>()
        for (record in records) {
            if (record.timestamp < first || record.timestamp > last) continue
            if (!tk.glucodata.SensorIdentity.matches(record.sensorSerial, sensorSerial)) continue
            if (!invalidateMissing && record.timestamp !in byMinute) continue
            if (!recordStandsFor(record, byMinute[record.timestamp], autoLaneIntegrated, rawLaneIntegrated)) {
                voided.add(record.timestamp)
            }
        }
        return voided
    }

    /**
     * Whether [record] still describes the number [reading] holds in the
     * record's lane — the one question both the rebuild-time voiding and the
     * read-time check ask, so they cannot answer it differently.
     *
     * True whenever the lane is not integrated: the record then holds the
     * app's own calibration of the number and is allowed to differ from it.
     * On an integrated lane the record can only ever equal the stored number
     * or be stale, so a missing reading or a different number is stale.
     */
    fun recordStandsFor(
        record: ReadingDisplay,
        reading: HistoryReading?,
        autoLaneIntegrated: Boolean,
        rawLaneIntegrated: Boolean,
    ): Boolean {
        val rawLane = record.viewMode == 1 || record.viewMode == 3
        if (if (rawLane) !rawLaneIntegrated else !autoLaneIntegrated) return true
        val current = when {
            reading == null -> Float.NaN
            rawLane -> reading.rawValue
            else -> reading.value
        }
        return current.isFinite() && current > 0f && abs(current - record.displayMgdl) <= TOLERANCE_MGDL
    }
}
