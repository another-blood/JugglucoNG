package tk.glucodata.data

import android.content.Context
import androidx.room.withTransaction
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import tk.glucodata.CgmProvenance
import tk.glucodata.CgmProvenanceStore
import tk.glucodata.drivers.sibionics.SibionicsSampleJournal
import java.io.File
import java.util.UUID

/** Room commits a value-free outbox entry atomically with the user's explicit removal.
 * The remaining stores are independently retryable. Disconnect/rollover never enqueue a task. */
internal object WearRemoval {
    private val worker = CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private fun JSONArray.strings() = List(length()) { getString(it) }.toSet()
    private fun prefs(c: Context) = c.getSharedPreferences("tk.glucodata_preferences",Context.MODE_PRIVATE)

    @JvmStatic fun resume(context: Context) {
        worker.launch {
            runCatching {
                val db = HistoryDatabase.getInstance(context)
                wearMaintenance.withLock {
                    drain(context,db,CgmProvenance.store(context))
                    ExportPackageExporter.resumeHistoryLocked(context)
                }
            }.onFailure { android.util.Log.e("WearRemoval","Cleanup remains pending",it) }
        }
    }

    fun request(context: Context, names: List<String>) {
        worker.launch {
            runCatching {
                erase(context,HistoryDatabase.getInstance(context),CgmProvenance.store(context),names)
                tk.glucodata.UiRefreshBus.requestDataRefresh()
            }.onFailure {
                android.util.Log.e("WearRemoval","Deletion failed",it)
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(context,"本地清理未完成，请到佩戴历史重试",android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private data class Selection(val device: String?, val rows: List<HistoryReading>, val hidden: Set<String>)
    private suspend fun deviceRows(dao: WearHistoryDao, store: CgmProvenanceStore?,
                                   names: List<String>): Selection {
        val direct=dao.bySerial(names)
        val dbDevices=direct.mapNotNullTo(hashSetOf()) { it.cgmDeviceId }
        if (store!=null) for (name in names) store.readableDatabase.rawQuery(
            "SELECT device_id FROM aliases WHERE alias=?", arrayOf(name)).use { c ->
            if (c.moveToFirst()) dbDevices.add(c.getString(0))
        }
        check(dbDevices.size<=1) { "别名关联多个设备，请改为按已确认的周期删除" }
        val device=dbDevices.singleOrNull()
        if (device==null) return Selection(null,direct,emptySet())
        val rows=(direct+dao.byDevice(device)).distinctBy { it.id }
        val hidden=mutableSetOf<String>()
        if (store!=null) {
            val visible=dao.groups().mapNotNullTo(hashSetOf()) { it.wear }
            store.readableDatabase.rawQuery(
                "SELECT DISTINCT wear_id FROM samples WHERE device_id=? AND wear_id IS NOT NULL",
                arrayOf(device)
            ).use { cursor ->
                while (cursor.moveToNext()) cursor.getString(0).takeUnless(visible::contains)?.let(hidden::add)
            }
        }
        return Selection(device,rows,hidden)
    }

    suspend fun preview(context: Context,names: List<String>): String {
        val db=HistoryDatabase.getInstance(context)
        val selection=db.withTransaction { deviceRows(db.wearHistoryDao(),CgmProvenance.store(context),names) }
        val rows=selection.rows
        val wears=rows.mapNotNull { it.wearSessionId }.distinct()
        val unknown=rows.count { it.wearSessionId==null }
        return "本机共 ${rows.size} 条血糖，涉及 ${wears.size} 个佩戴周期，另有 ${selection.hidden.size} 个仅含采样的周期。包含 $unknown 条该来源下归属未知的记录。云端和已导出的备份会保留。"
    }

    suspend fun erase(context: Context?, db: HistoryDatabase, store: CgmProvenanceStore?,
                      names: List<String>, group: WearGroup? = null, defer: Boolean = false) =
        wearMaintenance.withLock {
            val dao=db.wearHistoryDao()
            if (store!=null && context!=null) {
                drain(context,db,store)
                ExportPackageExporter.resumeHistoryLocked(context)
            }
            val whole=group==null
            val selected=group?.wear
            if (group!=null) {
                val wear=requireNotNull(store?.entity("wears",selected))
                require(group.device!=null && group.device==wear.ref("device_id") && !wear.isNull("end_ms") &&
                    wear.getLong("end_ms")<=System.currentTimeMillis() && !store.hasWindowConflict(requireNotNull(selected)))
                check(context!=null && prefs(context).all.none { (k,v) -> v==selected && (
                    k.startsWith("mq_wear_") || k.startsWith("anytime_wear_id_") || k.startsWith("sibionics_wear_id_")) })
            }
            db.withTransaction {
                val targets=names.toSet()
                val selection = if (group==null) deviceRows(dao,store,names) else
                    Selection(group.device,dao.readings(requireNotNull(group.device),requireNotNull(selected)),emptySet())
                val rows = selection.rows
                if (group!=null) check(rows.size==group.count && rows.last().timestamp==group.lastMs)
                val serials = (names+rows.map { it.sensorSerial }).toMutableSet()
                val wears = rows.mapNotNullTo(hashSetOf()) { it.wearSessionId }
                val sampleIds=rows.mapNotNullTo(hashSetOf()) { it.cgmSampleId }
                val remaining=dao.groups().filter { it.wear in wears && it.count>rows.count { row -> row.wearSessionId==it.wear && row.cgmDeviceId==it.device } }
                wears.removeAll(remaining.mapNotNull { it.wear }.toSet())
                val markers = rows.mapTo(hashSetOf()) { it.sensorSerial to it.timestamp }
                val aliases=mutableSetOf<String>()
                if (store!=null) {
                    val sql=store.readableDatabase
                    wears.addAll(selection.hidden)
                    for (wear in wears) {
                        aliases.addAll(store.sampleAliases(wear))
                        sql.rawQuery("""SELECT s.id,s.timestamp_ms,a.alias FROM samples s LEFT JOIN sample_aliases a
                            ON a.sample_id=s.id WHERE s.wear_id=?""",arrayOf(wear)).use { c ->
                            while (c.moveToNext()) {
                                sampleIds.add(c.getString(0))
                                if (!c.isNull(2)) markers.add(c.getString(2) to c.getLong(1))
                            }
                        }
                    }
                    if (whole && selection.device!=null) for (serial in names) sql.rawQuery("""SELECT s.id,s.timestamp_ms FROM samples s
                        JOIN sample_aliases a ON a.sample_id=s.id WHERE a.alias=? AND s.wear_id IS NULL AND s.device_id=?""",arrayOf(serial,selection.device)).use { c ->
                        while (c.moveToNext()) { sampleIds.add(c.getString(0)); markers.add(serial to c.getLong(1)) }
                    }
                }
                val now=System.currentTimeMillis()
                rows.map { it.id }.chunked(500).forEach { dao.remove(it) }
                // Rows can be shared by old aliases. Do not erase another surviving reference.
                sampleIds.toList().chunked(500).forEach { page ->
                    sampleIds.removeAll(dao.bySample(page).mapNotNull { it.cgmSampleId }.toSet())
                }
                markers.groupBy({ it.first },{ it.second }).forEach { (serial,times) ->
                    times.chunked(500).forEach { page ->
                        val retained=db.historyDao().getSensorReadingsAtTimestamps(serial,page).mapTo(hashSetOf()) { it.timestamp }
                        db.historyDao().insertDeletedReadings(page.filterNot(retained::contains).map { DeletedHistoryReading(it,serial,now) })
                    }
                }
                dao.block(wears.map { WearBlock("w:$it") } + sampleIds.map { WearBlock("s:$it") })
                sampleIds.toList().chunked(500).forEach { dao.deleteRevisions(it) }
                wears.forEach { dao.deleteWearRevisions(it) }
                if (whole) {
                    db.readingDisplayDao().deleteForSensors(names)
                    db.readingUncertaintyDao().deleteForSensors(names)
                }
                for ((serial,items) in rows.groupBy { it.sensorSerial }) {
                    if (whole && serial in targets) continue
                    items.map { it.timestamp }.chunked(500).forEach { times ->
                        dao.invalidateUncertainty(serial,times)
                        val minutes=times.map(ReadingDisplay::minuteOf).distinct()
                        val keep=db.historyDao().getExistingMinuteTimestampsForSensor(serial,minutes).toSet()
                        val clear=minutes.filterNot(keep::contains)
                        for (raw in listOf(false,true)) dao.invalidateDisplay(serial,clear,raw)
                        dao.invalidateUncertainty(serial,clear)
                    }
                }
                if (store!=null && context!=null) {
                    serials.addAll(aliases)
                    val files=serials.flatMap { listOfNotNull(it,prefs(context).getString("sibionics_journal_key_$it",null)) }
                        .map { CgmProvenanceStore.digest(it).take(24) }.distinct()
                    val spec = JSONObject().put("samples",JSONArray(sampleIds)).put("wears",JSONArray(wears))
                        .put("serials",JSONArray(serials)).put("folders",JSONArray(files))
                        .put("times",JSONArray(markers.map { it.second }.distinct())).put("whole",whole)
                    dao.enqueue(WearCleanup(UUID.randomUUID().toString(),spec.toString()))
                }
            }
            if (!defer && context!=null && store!=null) drain(context,db,store)
        }

    suspend fun drain(context: Context, db: HistoryDatabase, store: CgmProvenanceStore) {
        val dao=db.wearHistoryDao()
        for (task in dao.pending()) {
            val buffer=StringBuilder()
            var offset=1
            while (true) {
                val part=checkNotNull(dao.segment(task,offset))
                buffer.append(part)
                val length=part.codePointCount(0,part.length)
                if (length<100000) break
                offset+=length
            }
            val spec=JSONObject(buffer.toString())
            val wears=spec.getJSONArray("wears").strings()
            val ids=spec.getJSONArray("samples").strings()
            // Upgrade pending v35 tasks too. Commit the fence before removing any catalog evidence.
            db.withTransaction {
                dao.block(wears.map { WearBlock("w:$it") } + ids.map { WearBlock("s:$it") })
                val late=wears.chunked(500).flatMap { dao.byWear(it) }
                late.chunked(500).forEach { page ->
                    dao.remove(page.map { it.id })
                    db.historyDao().insertDeletedReadings(page.map {
                        DeletedHistoryReading(it.timestamp,it.sensorSerial,System.currentTimeMillis())
                    })
                }
                for ((serial,rows) in late.groupBy { it.sensorSerial }) {
                    rows.chunked(400).forEach { part ->
                        val minutes=part.map { ReadingDisplay.minuteOf(it.timestamp) }.distinct()
                        val keep=db.historyDao().getExistingMinuteTimestampsForSensor(serial,minutes).toSet()
                        val clear=minutes.filterNot(keep::contains)
                        for (raw in listOf(false,true)) dao.invalidateDisplay(serial,clear,raw)
                        dao.invalidateUncertainty(serial,part.map { it.timestamp }+clear)
                    }
                }
                if (late.isNotEmpty()) wears.forEach { dao.deleteWearRevisions(it) }
            }
            val folders=spec.getJSONArray("folders").strings()
            val times=spec.getJSONArray("times").let { arr -> List(arr.length()) { arr.getLong(it) }.toSet() }
            val p=prefs(context)
            val edit=p.edit()
            if (spec.getBoolean("whole")) for ((key,value) in p.all) {
                if (value is String && value in wears && (key.startsWith("anytime_wear_id_") ||
                    key.startsWith("sibionics_wear_id_") || key.startsWith("mq_wear_"))) edit.remove(key)
            }
            for (key in p.all.keys) if (wears.any { key.startsWith("anytime_archive_${it}_") ||
                    key.startsWith("anytime_qr_revision_${it}_") || key.startsWith("sibionics_archive_${it}_") ||
                    key=="mq_archive_$it" }) edit.remove(key)
            check(edit.commit())
            for (folder in folders) {
                require(folder.matches(Regex("[a-f0-9]{24}")))
                val dir=File(context.filesDir,"sibionics-managed/$folder")
                for (file in dir.listFiles().orEmpty()) {
                    val archived=file.name.startsWith("source-samples-v1.bin.wear-")
                    if (!file.isFile || !(archived || spec.getBoolean("whole") && file.name=="source-samples-v1.bin")) continue
                    val samples=SibionicsSampleJournal(file).readOnlySnapshot()
                    if (samples.isNotEmpty() && samples.all { it.timestampMs in times }) check(file.delete())
                }
            }
            synchronized(store) {
                val sql=store.writableDatabase
                sql.beginTransaction()
                try {
                    val parameters=mutableSetOf<String>()
                    // Cover late BLE inputs received after the Room transaction but before
                    // this drain. A new wear on the same transmitter has a different key.
                    val late=mutableSetOf<String>()
                    for (wear in wears) {
                        sql.execSQL("INSERT OR IGNORE INTO forgotten_wears VALUES(?)",arrayOf(wear))
                        sql.rawQuery("SELECT id FROM samples WHERE wear_id=?",arrayOf(wear)).use { c ->
                            while(c.moveToNext()) late.add(c.getString(0))
                        }
                        sql.rawQuery("SELECT id FROM parameter_versions WHERE wear_id=?",arrayOf(wear)).use { c ->
                            while(c.moveToNext()) parameters.add(c.getString(0))
                        }
                    }
                    for (page in (ids+late).chunked(400)) {
                        val marks=page.joinToString { "?" }
                        val args=page.toTypedArray()
                        sql.execSQL("INSERT OR IGNORE INTO forgotten_samples SELECT id FROM samples WHERE id IN ($marks)",args)
                        for (table in listOf("sample_revisions","sample_aliases","replay_inputs"))
                            sql.delete(table,"sample_id IN ($marks)",args)
                        sql.delete("samples","id IN ($marks)",args)
                    }
                    val qrs=mutableSetOf<String>()
                    for (id in parameters) {
                        store.entity("parameter_versions",id)?.ref("qr_id")?.let(qrs::add)
                        sql.delete("parameter_versions","id=? AND NOT EXISTS (SELECT 1 FROM samples WHERE parameter_id=?) AND NOT EXISTS (SELECT 1 FROM sample_revisions WHERE parameter_id=?)",arrayOf(id,id,id))
                    }
                    for (id in qrs) sql.delete("probe_qrs","id=? AND NOT EXISTS (SELECT 1 FROM parameter_versions WHERE qr_id=?) AND NOT EXISTS (SELECT 1 FROM samples WHERE qr_id=?)",arrayOf(id,id,id))
                    for (id in wears) sql.delete("wears","id=? AND NOT EXISTS (SELECT 1 FROM samples WHERE wear_id=?)",arrayOf(id,id))
                    sql.setTransactionSuccessful()
                } finally { sql.endTransaction() }
            }
            dao.complete(task)
        }
    }
}
