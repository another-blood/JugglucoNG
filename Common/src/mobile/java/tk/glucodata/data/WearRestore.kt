package tk.glucodata.data

import android.content.Context
import androidx.room.withTransaction
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject
import tk.glucodata.CgmProvenanceStore

/** Import and erasure cannot race each other. The BLE loop does not acquire this mutex. */
internal val wearMaintenance = Mutex()

internal data class WearRestoreReport(
    val added: Int, val repeated: Int, val conflicts: Int, val deleted: Int, val unknown: Int,
    val latest: String?, val protectedSettings: Boolean = false,
) {
    fun label() = "新增 $added · 重复 $repeated · 保留本机或冲突 $conflicts · 已删除跳过 $deleted · 新增归属未知 $unknown" +
        if (protectedSettings) " · 保留本机设置和活动校准" else ""
}

internal object WearRestore {
    fun encodeDisplay(row: ReadingDisplay) = JSONObject().put("minute",row.timestamp)
        .put("serial",row.sensorSerial).put("value",row.displayMgdl.toDouble()).put("mode",row.viewMode)
        .put("fingerprint",row.calibrationFingerprint).put("recorded",row.recordedAt)

    fun decodeDisplay(r: JSONObject) = ReadingDisplay(r.getLong("minute"),r.getString("serial"),
        r.getDouble("value").toFloat(),r.getInt("mode"),r.getLong("fingerprint"),r.getLong("recorded")).also {
        require(it.isUsable && it.timestamp==ReadingDisplay.minuteOf(it.timestamp) && it.sensorSerial.isNotBlank())
    }

    fun protectRuntime(context: Context) = runCatching {
        !tk.glucodata.Natives.activeSensors().isNullOrEmpty()
    }.getOrDefault(false) || context.getSharedPreferences("tk.glucodata_preferences",Context.MODE_PRIVATE)
        .all.any { (it,v) -> (it in setOf("anytime_sensors","sibionics_managed_sensors","mq_sensors") &&
            v is Set<*> && v.isNotEmpty()) || it.startsWith("anytime_wear_id_") || it.startsWith("sibionics_wear_id_") ||
            it.startsWith("mq_wear_") || it.startsWith("mq_candidate_") }

    /** No local Room row is replaced, even when an old export lacks the immutable references. */
    suspend fun merge(room: HistoryDatabase, store: CgmProvenanceStore, source: WearBackup.Catalog?,
                      rows: List<HistoryReading>, markers: List<DeletedHistoryReading>,
                      displays: List<ReadingDisplay>,
                      onInserted: suspend (List<HistoryReading>) -> Unit = {}): WearRestoreReport = room.withTransaction {
        val dao=room.historyDao()
        val wear=room.wearHistoryDao()
        check(wear.pending().isEmpty()) { "上次清理尚未完成，请重试" }
        val existing=hashMapOf<Pair<String,Long>,HistoryReading>()
        val deleted=dao.getDeletedReadingsSince(0).mapTo(hashSetOf()) { it.sensorSerial to it.timestamp }
        val incomingKeys=rows.mapTo(hashSetOf()) { it.sensorSerial to it.timestamp }
        val query=incomingKeys + markers.map { it.sensorSerial to it.timestamp }
        query.groupBy({ it.first },{ it.second }).forEach { (serial,times) ->
            times.chunked(500).forEach { page ->
                for (r in dao.getSensorReadingsAtTimestamps(serial,page)) existing[serial to r.timestamp]=r
            }
        }
        val newMarkers=markers.filter {
            val key=it.sensorSerial to it.timestamp
            key !in existing && key !in deleted
        }
        deleted.addAll(newMarkers.map { it.sensorSerial to it.timestamp })
        dao.insertDeletedReadings(newMarkers)
        val byId = rows.mapNotNull { it.cgmSampleId }.distinct().chunked(500)
            .flatMap { wear.bySample(it) }.associateBy { it.cgmSampleId }
        var repeats=0
        var conflicts=0
        var skipped=0
        val seen=hashMapOf<Pair<String,Long>,HistoryReading>()
        val seenIds=hashSetOf<String>()
        val blocks=wear.blocked(rows.flatMap { it.blockKeys() } +
            source?.tables?.get("samples").orEmpty().map { "s:${it.getString("id")}" })
        val duplicates=mutableMapOf<String,HistoryReading>()
        val eligible=rows.filter { r ->
            val key=r.sensorSerial to r.timestamp
            val before=existing[key] ?: r.cgmSampleId?.let(byId::get) ?: seen[key]
            when {
                key in deleted || r.blockKeys().any(blocks::contains) -> { skipped++; false }
                before!=null -> {
                    if (before.value==r.value && before.rawValue==r.rawValue &&
                        before.cgmSampleId==r.cgmSampleId && before.parameterVersionId==r.parameterVersionId &&
                        before.timestamp==r.timestamp && before.wearSessionId==r.wearSessionId && before.probeQrId==r.probeQrId) {
                        repeats++
                        if (r.cgmSampleId!=null && byId[r.cgmSampleId]==before)
                            duplicates[r.cgmSampleId]=before
                    } else conflicts++
                    false
                }
                r.cgmSampleId!=null && !seenIds.add(r.cgmSampleId) -> { conflicts++; false }
                else -> { seen[key]=r; true }
            }
        }
        val accepted=if (source==null || (eligible.isEmpty() && duplicates.isEmpty())) eligible
            else WearBackup.merge(store,source,eligible,deleted,blocks,duplicates)
        conflicts += eligible.size-accepted.size
        if (accepted.isNotEmpty()) {
            check(dao.insertAllIgnoring(accepted).all { it!=-1L })
            onInserted(accepted)
            val addedIds=accepted.mapNotNullTo(hashSetOf()) { it.cgmSampleId }
            val revisions=source?.revisions.orEmpty().filter { it.sampleId in addedIds }
            if (revisions.isNotEmpty()) wear.log(revisions)
            val owners=BackupDisplay(accepted,displays)
            val safe=accepted.mapNotNull { owners.owner(it) }
            if (safe.isNotEmpty()) {
                val unambiguous = safe.groupBy { it.sensorSerial }.flatMap { (serial,values) ->
                    val times=wear.uniqueMinutes(serial,values.minOf { it.timestamp },values.maxOf { it.timestamp }+59999).toSet()
                    values.filter { it.timestamp in times }
                }
                room.readingDisplayDao().sealAll(unambiguous)
            }
        }
        WearRestoreReport(accepted.size,repeats,conflicts,skipped,accepted.count { it.wearSessionId==null },
            accepted.maxByOrNull { it.timestamp }?.sensorSerial)
    }
}
