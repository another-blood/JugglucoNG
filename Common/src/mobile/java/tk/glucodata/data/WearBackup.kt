package tk.glucodata.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.room.withTransaction
import org.json.JSONArray
import org.json.JSONObject
import tk.glucodata.CgmProvenanceStore
import tk.glucodata.WearWindows

internal fun JSONArray.objects() = List(length()) { getJSONObject(it) }
internal fun JSONObject.ref(key: String): String? = if (isNull(key)) null else getString(key).also { require(it.isNotBlank()) }
internal fun JSONObject.nullable(key: String, value: Any?) = put(key, value ?: JSONObject.NULL)

/** A private v3 package contains a closed graph. Analysis ZIPs use a separate, de-identified codec. */
internal object WearBackup {
    // Only these names are allowed into SQL. No schema or SQL fragments come from an imported file.
    private val columns = mapOf(
        "devices" to "id family stable_key identity_basis created_at",
        "aliases" to "alias device_id",
        "wears" to "id device_id driver_key start_ms end_ms evidence",
        "probe_qrs" to "id family content kind fingerprint entered_at",
        "parameter_versions" to "id wear_id qr_id algorithm parameters_json created_at",
        "samples" to "id device_id wear_id timestamp_ms sample_index raw_fingerprint qr_id parameter_id value_mgdl raw_mgdl",
        "sample_aliases" to "alias timestamp_ms sample_id",
        "replay_inputs" to "sample_id payload",
        "sample_revisions" to "sample_id parameter_id value_mgdl raw_mgdl revised_at reason",
    ).mapValues { it.value.split(' ') }

    private fun SQLiteDatabase.select(table: String, field: String, ids: Collection<String>): List<JSONObject> {
        val names = columns.getValue(table)
        return ids.distinct().chunked(500).flatMap { page ->
            val sql = "SELECT ${names.joinToString()} FROM $table WHERE $field IN (${page.joinToString { "?" }}) ORDER BY rowid"
            rawQuery(sql,page.toTypedArray()).use { c -> buildList {
                while (c.moveToNext()) add(JSONObject().apply {
                    names.forEachIndexed { i, k ->
                        put(k, when (c.getType(i)) {
                            Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
                            Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
                            Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
                            else -> c.getString(i)
                        })
                    }
                })
            } }
        }
    }

    private fun revision(r: WearRevision) = JSONObject()
        .put("wear",r.wearId).put("sample",r.sampleId).put("at",r.revisedAt)
        .put("from",r.oldVersion).put("to",r.newVersion)
        .put("old",r.oldValue.toDouble()).put("rawBefore",r.oldRaw.toDouble())
        .put("new",r.newValue.toDouble()).put("rawAfter",r.newRaw.toDouble())

    private fun parseRevision(r: JSONObject) = WearRevision(
        wearId=r.getString("wear"), sampleId=r.getString("sample"), revisedAt=r.getLong("at"),
        oldVersion=r.getString("from"), newVersion=r.getString("to"), oldValue=r.getDouble("old").toFloat(),
        oldRaw=r.getDouble("rawBefore").toFloat(), newValue=r.getDouble("new").toFloat(), newRaw=r.getDouble("rawAfter").toFloat())

    suspend fun snapshot(context: Context, room: HistoryDatabase, store: CgmProvenanceStore,
                         readings: List<HistoryReading>, since: Long, through: Long): JSONObject {
        val ids = readings.mapNotNull { it.cgmSampleId }.distinct()
        val changes = ids.chunked(500).flatMap { room.wearHistoryDao().revisionsFor(it) }
        val wearIds = readings.mapNotNull { it.wearSessionId }.toSet()
        val deleted=room.historyDao().getDeletedReadingsSince(0).mapTo(hashSetOf()) { it.sensorSerial to it.timestamp }
        val excluded=room.wearHistoryDao().removedSamples().mapTo(hashSetOf()) { it.removePrefix("s:") }
        val tables = linkedMapOf<String,List<JSONObject>>()
        val db = store.readableDatabase
        // A single SQLite snapshot includes warm-up samples which have no Room glucose row.
        db.beginTransactionNonExclusive()
        try {
            val devices = readings.mapNotNull { it.cgmDeviceId }.toSet()
            tables["devices"] = db.select("devices","id",devices)
            tables["aliases"] = db.select("aliases","device_id",devices)
            tables["wears"] = db.select("wears","id",wearIds)
            val timed = db.select("samples","wear_id",wearIds).filter { it.getLong("timestamp_ms") in since..through }
            val candidates = (timed + db.select("samples","id",readings.filter { it.wearSessionId == null }
                .mapNotNull { it.cgmSampleId })).distinctBy { it.getString("id") }
            val aliases=db.select("sample_aliases","sample_id",candidates.map { it.getString("id") })
            // Older installations only have (alias, epoch) tombstones. Warm-up inputs have
            // no main row either, so absence of a rendered value is not evidence of deletion.
            val visible=ids.toHashSet()
            for (a in aliases) if ((a.getString("alias") to a.getLong("timestamp_ms")) in deleted &&
                a.getString("sample_id") !in visible) excluded.add(a.getString("sample_id"))
            val samples=candidates.filterNot { it.getString("id") in excluded }
            tables["samples"] = samples
            tables["sample_aliases"]=aliases.filterNot { it.getString("sample_id") in excluded }
            val keys = samples.map { it.getString("id") }
            for (name in listOf("replay_inputs","sample_revisions"))
                tables[name] = db.select(name,"sample_id",keys)
            val versions = readings.mapNotNull { it.parameterVersionId } +
                changes.flatMap { listOf(it.oldVersion,it.newVersion) } +
                (samples + tables.getValue("sample_revisions")).mapNotNull { it.ref("parameter_id") }
            tables["parameter_versions"] = db.select("parameter_versions","id",versions)
            tables["probe_qrs"] = db.select("probe_qrs","id",
                (samples + tables.getValue("parameter_versions")).mapNotNull { it.ref("qr_id") })
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        val replay = WearReplay(context,store)
        val families = tables.getValue("devices").associate { it.getString("id") to it.getString("family") }
        val captured = tables.getValue("replay_inputs").mapTo(hashSetOf()) { it.getString("sample_id") }
        val missing = tables.getValue("samples").filter { it.getString("id") !in captured }.groupBy { it.ref("wear_id") }
        if (missing.isNotEmpty()) {
            val recovered = tables.getValue("wears").flatMap { wear ->
                val id = wear.getString("id")
                val device = wear.getString("device_id")
                val wanted = missing[id].orEmpty().mapTo(hashSetOf()) { it.getString("id") }
                if (wanted.isEmpty()) emptyList() else replay.archivedInputs(families.getValue(device),id,
                    store.inputs(device,id).filter { it.id in wanted }).map { (key,payload) ->
                    JSONObject().put("sample_id",key).put("payload",payload)
                }
            }
            tables["replay_inputs"] = tables.getValue("replay_inputs") + recovered
        }
        tables["wear_revisions"] = changes.map(::revision)
        val result = JSONObject().put("catalogVersion",3).put("roomVersion",HISTORY_DATABASE_VERSION)
        val counts = JSONObject().put("readings",readings.size)
        tables.forEach { (name,rows) -> result.put(name,JSONArray(rows)); counts.put(name,rows.size) }
        result.put("counts",counts)
        parse(result,readings)
        return result
    }

    internal class Catalog(val tables: Map<String,List<JSONObject>>, val revisions: List<WearRevision>,
                           val explicit: Set<String>)

    fun parse(source: JSONObject, rows: List<HistoryReading>): Catalog {
        require(source.getInt("catalogVersion")==3 && source.getInt("roomVersion")>0)
        val counts = source.getJSONObject("counts")
        require(counts.getInt("readings")==rows.size)
        val tables = (columns.keys + "wear_revisions").associateWith { name ->
            source.getJSONArray(name).objects().also { records ->
                require(counts.getInt(name)==records.size) { "备份记录数不符 · $name" }
                for (r in records) for (key in columns[name].orEmpty()) require(r.has(key))
            }
        }
        fun indexed(name: String) = tables.getValue(name).let { list ->
            list.associateBy { requireNotNull(it.ref("id")) }.also { require(it.size==list.size) }
        }
        val devices = indexed("devices")
        val wears = indexed("wears")
        val qrs = indexed("probe_qrs")
        val versions = indexed("parameter_versions")
        val samples = indexed("samples")
        require(devices.values.map { requireNotNull(it.ref("family")) to requireNotNull(it.ref("stable_key")) }
            .distinct().size == devices.size)
        require(wears.values.map { it.ref("device_id") to requireNotNull(it.ref("driver_key")) }
            .distinct().size == wears.size)
        require(wears.values.map { it.ref("device_id") to it.getLong("start_ms") }.distinct().size == wears.size)
        val deviceIds = rows.mapNotNull { it.cgmDeviceId }.toSet()
        require(devices.keys == deviceIds && wears.keys == rows.mapNotNull { it.wearSessionId }.toSet())
        for (a in tables.getValue("aliases")) require(a.ref("device_id") in deviceIds && a.ref("alias")!=null)
        for (w in wears.values) require(w.ref("device_id") in deviceIds && w.getLong("start_ms")>0 &&
            (w.isNull("end_ms") || w.getLong("end_ms")>w.getLong("start_ms")))
        for ((key,q) in qrs) {
            val raw = q.getString("content")
            require(q.getString("fingerprint")==CgmProvenanceStore.digest(raw))
            require(key==CgmProvenanceStore.digest(q.getString("family")+"\u0000"+raw))
        }
        for ((key,v) in versions) {
            val wear = requireNotNull(v.ref("wear_id"))
            val device = wears.getValue(wear).getString("device_id")
            val qr = v.ref("qr_id")
            if (qr != null) require(qrs.getValue(qr).getString("family")==devices.getValue(device).getString("family"))
            val config = v.getString("parameters_json")
            JSONObject(config)
            require(key==CgmProvenanceStore.digest("$wear\u0000$qr\u0000${v.getString("algorithm")}\u0000$config"))
        }
        fun verify(wear: String?, device: String?, version: String?, qr: String?) {
            if (wear!=null) require(wears.getValue(wear).ref("device_id")==device)
            if (version!=null) require(versions.getValue(version).ref("wear_id")==wear && versions.getValue(version).ref("qr_id")==qr)
            else require(qr==null)
        }
        val explicit = rows.mapNotNull { it.cgmSampleId }.toSet()
        for ((id,sample) in samples) {
            val wear = sample.ref("wear_id")
            require(sample.ref("device_id") in deviceIds && (wear!=null || id in explicit))
            require(sample.getLong("timestamp_ms")>0 && sample.getInt("sample_index")>=0 && sample.ref("raw_fingerprint")!=null)
            verify(wear,sample.ref("device_id"),sample.ref("parameter_id"),sample.ref("qr_id"))
        }
        for (r in rows) {
            require(r.value.isFinite() && r.rawValue.isFinite() && r.rate?.isFinite()!=false)
            verify(r.wearSessionId,r.cgmDeviceId,r.parameterVersionId,r.probeQrId)
            if (r.cgmSampleId==null) { require(r.cgmDeviceId==null && r.wearSessionId==null); continue }
            val s = samples.getValue(r.cgmSampleId)
            require(s.ref("device_id")==r.cgmDeviceId && s.ref("wear_id")==r.wearSessionId && s.getLong("timestamp_ms")==r.timestamp)
        }
        require(tables.getValue("sample_aliases").map { it.getString("alias") to it.getLong("timestamp_ms") }
            .distinct().size==tables.getValue("sample_aliases").size)
        for (a in tables.getValue("sample_aliases")) require(a.ref("alias")!=null &&
            a.getLong("timestamp_ms")==samples.getValue(a.getString("sample_id")).getLong("timestamp_ms"))
        // Current aliases may be reused. Only exact historical ownership at the sample
        // instant can contradict a serial. An old alias absent from that map stays unknown.
        val atTime=tables.getValue("sample_aliases").associate {
            (it.getString("alias") to it.getLong("timestamp_ms")) to it.getString("sample_id")
        }
        for (row in rows) if (row.cgmSampleId!=null) {
            val owner=atTime[row.sensorSerial to row.timestamp]
            require(owner==null || owner==row.cgmSampleId) { "采样与同一时刻的传感器来源冲突" }
        }
        val inputs = hashSetOf<String>()
        for (i in tables.getValue("replay_inputs")) require(i.ref("sample_id") in samples &&
            inputs.add(i.getString("sample_id")) && i.ref("payload")!=null)
        for (r in tables.getValue("sample_revisions")) {
            val wear = samples.getValue(r.getString("sample_id")).ref("wear_id")
            r.ref("parameter_id")?.let { require(versions.getValue(it).ref("wear_id")==wear) }
        }
        val revisions = tables.getValue("wear_revisions").map(::parseRevision)
        for (r in revisions) require(r.sampleId in explicit && samples.getValue(r.sampleId).ref("wear_id")==r.wearId &&
            versions.getValue(r.oldVersion).ref("wear_id")==r.wearId && versions.getValue(r.newVersion).ref("wear_id")==r.wearId)
        return Catalog(tables,revisions,explicit)
    }

    /** Merge append-only evidence first. A retried Room commit reuses identical immutable records.
     * An interrupted operation cannot grant rewrite permission or change an existing sample. */
    fun merge(store: CgmProvenanceStore, catalog: Catalog, eligible: List<HistoryReading>,
              blocked: Set<Pair<String,Long>>, blockedKeys: Set<String>,
              duplicates: Map<String,HistoryReading>): List<HistoryReading> = synchronized(store) {
        val db = store.writableDatabase
        val tables = catalog.tables
        db.beginTransaction()
        try {
            fun rows(name: String) = tables.getValue(name)
            fun scalar(sql: String,vararg args: String) = db.rawQuery(sql,args).use { c -> if (c.moveToFirst()) c.getString(0) else null }
            fun insert(table: String, row: JSONObject, map: Map<String,String> = emptyMap()) {
                val values = ContentValues()
                for (k in columns.getValue(table)) {
                    if (row.isNull(k)) values.putNull(k)
                    else values.put(k,map[k] ?: row.getString(k))
                }
                if (table=="samples") values.put("allow_rewrite",0)
                db.insertOrThrow(table,null,values)
            }
            val devices = mutableMapOf<String,String>()
            val badDevices = hashSetOf<String>()
            for (d in rows("devices")) {
                val id=d.getString("id")
                val local=scalar("SELECT id FROM devices WHERE family=? AND stable_key=?",d.getString("family"),d.getString("stable_key"))
                val occupied=scalar("SELECT id FROM devices WHERE id=?",id)
                if (occupied!=null && local!=id) badDevices.add(id)
                else devices[id]=local ?: id
            }
            val removed = db.selectForgotten("forgotten_wears")
            val forgottenSamples = db.selectForgotten("forgotten_samples")
            val rejected = removed.toMutableSet()
            for (w in rows("wears")) {
                val id=w.getString("id")
                val device=devices[w.getString("device_id")] ?: continue
                val existing=store.entity("wears",id)
                if (existing!=null && (existing.ref("device_id")!=device || existing.ref("driver_key")!=w.ref("driver_key") ||
                        existing.getLong("start_ms")!=w.getLong("start_ms"))) rejected.add(id)
                if (scalar("SELECT id FROM wears WHERE device_id=? AND id<>? AND (driver_key=? OR start_ms=?)",
                    device,id,w.getString("driver_key"),w.getString("start_ms"))!=null) rejected.add(id)
            }
            val old = db.select("samples","id",rows("samples").map { it.getString("id") }).associateBy { it.getString("id") }
            val existingTimes = db.select("samples","device_id",devices.values).associateBy { it.getString("device_id") to it.getLong("timestamp_ms") }
            val bad = forgottenSamples.toMutableSet()
            val aliases = rows("sample_aliases").groupBy { it.getString("sample_id") }
            val keys = db.select("sample_aliases","alias",rows("sample_aliases").map { it.getString("alias") })
                .associate { (it.getString("alias") to it.getLong("timestamp_ms")) to it.getString("sample_id") }
            for (s in rows("samples")) {
                val id = s.getString("id")
                val device=devices[s.getString("device_id")] ?: continue
                val time=s.getLong("timestamp_ms")
                val local=old[id]
                if ("s:$id" in blockedKeys || "w:${s.ref("wear_id")}" in blockedKeys ||
                    existingTimes[device to time]?.getString("id")?.let { it!=id }==true ||
                    aliases[id].orEmpty().any { a ->
                        val key = a.getString("alias") to time
                        key in blocked || keys[key]?.let { it!=id }==true
                    } || local!=null && (local.getString("device_id")!=device || local.getLong("timestamp_ms")!=time ||
                        local.ref("wear_id")!=s.ref("wear_id") || local.ref("raw_fingerprint")!=s.ref("raw_fingerprint") ||
                        local.getInt("sample_index")!=s.getInt("sample_index"))) bad.add(id)
            }
            val owners = db.select("aliases","alias",eligible.map { it.sensorSerial })
                .associate { it.getString("alias") to it.getString("device_id") }
            val accepted = eligible.filter { it.cgmDeviceId !in badDevices &&
                (it.cgmDeviceId==null || owners[it.sensorSerial]==null || owners[it.sensorSerial]==devices[it.cgmDeviceId]) && it.wearSessionId !in rejected &&
                it.cgmSampleId !in bad }.map { it.copy(cgmDeviceId=it.cgmDeviceId?.let(devices::getValue)) }
            // Identical, already local samples may anchor missing evidence. They never
            // authorize modifying a reading, a revision, an existing input or a parameter.
            val anchors=rows("samples").mapNotNull { s ->
                val id=s.getString("id")
                val local=duplicates[id] ?: return@mapNotNull null
                val device=s.getString("device_id")
                local.takeIf { id in old && id !in bad && device !in badDevices &&
                    it.cgmDeviceId==devices[device] && it.wearSessionId==s.ref("wear_id") &&
                    it.wearSessionId !in rejected && it.timestamp==s.getLong("timestamp_ms") }
            }
            val keep = accepted.mapNotNull { it.cgmSampleId }.toSet()
            val wears = (accepted+anchors).mapNotNull { it.wearSessionId }.toSet()
            val used = (accepted+anchors).mapNotNull { it.cgmDeviceId }.toSet()
            val samples = rows("samples").filter { s ->
                val id=s.getString("id")
                id !in bad && id !in old && (id in keep || (s.ref("wear_id") in wears &&
                    id !in catalog.explicit))
            }
            val newIds = samples.mapTo(hashSetOf()) { it.getString("id") }
            val revisions=rows("sample_revisions").filter { it.getString("sample_id") in newIds }
            val versions=(samples+revisions).mapNotNull { it.ref("parameter_id") }.toMutableSet()
            versions.addAll(accepted.mapNotNull { it.parameterVersionId })
            for (r in catalog.revisions) if (r.sampleId in keep) { versions.add(r.oldVersion); versions.add(r.newVersion) }
            val parameters=rows("parameter_versions").filter { it.ref("id") in versions }
            val qrs=parameters.mapNotNull { it.ref("qr_id") }.toSet()
            for (d in rows("devices")) {
                val id=d.getString("id")
                if (devices[id] in used && store.entity("devices",devices.getValue(id))==null) insert("devices",d)
            }
            for (a in rows("aliases")) {
                val device=devices[a.getString("device_id")] ?: continue
                if (device in used && scalar("SELECT alias FROM aliases WHERE alias=?",a.getString("alias"))==null)
                    insert("aliases",a,mapOf("device_id" to device))
            }
            for (w in rows("wears")) if (w.ref("id") in wears && store.entity("wears",w.ref("id"))==null)
                insert("wears",w,mapOf("device_id" to devices.getValue(w.getString("device_id"))))
            for (q in rows("probe_qrs")) if (q.ref("id") in qrs && store.entity("probe_qrs",q.ref("id"))==null) insert("probe_qrs",q)
            val known = db.select("parameter_versions","id",versions).mapTo(hashSetOf()) { it.getString("id") }
            for (v in parameters) if (v.getString("id") !in known) insert("parameter_versions",v)
            for (s in samples) insert("samples",s,mapOf("device_id" to devices.getValue(s.getString("device_id"))))
            for (r in rows("sample_aliases")) if (r.getString("sample_id") in newIds) insert("sample_aliases",r)
            val repairable=old.filter { (id,s) -> id !in bad && s.ref("wear_id") in wears &&
                (id !in catalog.explicit || id in keep || id in duplicates) }.keys
            val knownInputs=db.select("replay_inputs","sample_id",repairable).mapTo(hashSetOf()) { it.getString("sample_id") }
            for (r in rows("replay_inputs")) {
                val id=r.getString("sample_id")
                if (id in newIds || (id in repairable && id !in knownInputs)) insert("replay_inputs",r)
            }
            for (r in revisions) insert("sample_revisions",r)
            for (id in used) WearWindows.closeOverlaps(db,id)
            db.setTransactionSuccessful()
            accepted
        } finally { db.endTransaction() }
    }

    private fun SQLiteDatabase.selectForgotten(table: String) =
        rawQuery("SELECT id FROM $table",null).use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }
}
