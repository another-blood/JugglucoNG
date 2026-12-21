package tk.glucodata

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

internal data class CgmInput(val id: String, val time: Long, val index: Int, val fingerprint: String, val payload: String?)

/** Acquisition evidence, separate from device aliases and from the glucose values themselves. */
data class CgmSampleBinding(
    val sampleId: String,
    val deviceId: String,
    val wearId: String?,
    val qrId: String?,
    val parameterVersionId: String?,
    val allowHistoryRewrite: Boolean,
)

data class CgmAcquisitionContext(
    val family: String,
    val deviceKey: String,
    val identityBasis: String,
    val aliases: Set<String>,
    val driverWearId: String?,
    val wearStartMs: Long?,
    val qr: String?,
    val qrType: String?,
    val qrEnteredAtMs: Long?,
    val algorithm: String,
    val parameters: JSONObject,
)

data class CgmAcquiredSample(
    val timestampMs: Long,
    val index: Int,
    val rawFingerprint: String,
    val valueMgdl: Float? = null,
    val rawMgdl: Float? = null,
    val allowHistoryRewrite: Boolean = false,
    /** Immutable, driver-specific inputs. Never included in the public export. */
    val replayInput: String? = null,
)

/** Immutable write envelope: an async Room writer must not re-read the current configuration. */
data class CgmComputedReading(val timestampMs: Long, val valueMgdl: Float, val rawMgdl: Float,
    val rate: Float? = null, val binding: CgmSampleBinding? = null, val storageSensorId: String? = null)

data class CgmSampleEvidence(val acquisition: CgmAcquisitionContext, val sample: CgmAcquiredSample)

/**
 * Shared with Wear (which has no Room). Foreign keys protect the identity catalog;
 * Room keeps nullable references to this catalog. No timestamp-only legacy inference.
 */
class CgmProvenanceStore(context: Context, name: String = "cgm-provenance.db") :
    SQLiteOpenHelper(context, name, null, 3) {
    init { setWriteAheadLoggingEnabled(true) }
    override fun onConfigure(db: SQLiteDatabase) { db.setForeignKeyConstraintsEnabled(true) }
    private fun createInputs(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS replay_inputs(sample_id TEXT PRIMARY KEY NOT NULL REFERENCES samples(id), payload TEXT NOT NULL)")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS immutable_replay BEFORE UPDATE ON replay_inputs BEGIN SELECT RAISE(ABORT,'immutable replay input'); END")
    }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE devices(id TEXT PRIMARY KEY NOT NULL, family TEXT NOT NULL, stable_key TEXT NOT NULL, identity_basis TEXT NOT NULL, created_at INTEGER NOT NULL, UNIQUE(family,stable_key))")
        db.execSQL("CREATE TABLE aliases(alias TEXT PRIMARY KEY NOT NULL, device_id TEXT NOT NULL REFERENCES devices(id))")
        db.execSQL("CREATE TABLE wears(id TEXT PRIMARY KEY NOT NULL, device_id TEXT NOT NULL REFERENCES devices(id), driver_key TEXT NOT NULL, start_ms INTEGER NOT NULL, end_ms INTEGER, evidence TEXT NOT NULL, UNIQUE(device_id,driver_key), UNIQUE(id,device_id))")
        db.execSQL("CREATE TABLE probe_qrs(id TEXT PRIMARY KEY NOT NULL, family TEXT NOT NULL, content TEXT NOT NULL, kind TEXT NOT NULL, fingerprint TEXT NOT NULL, entered_at INTEGER)")
        db.execSQL("CREATE TABLE parameter_versions(id TEXT PRIMARY KEY NOT NULL, wear_id TEXT NOT NULL REFERENCES wears(id), qr_id TEXT REFERENCES probe_qrs(id), algorithm TEXT NOT NULL, parameters_json TEXT NOT NULL, created_at INTEGER NOT NULL, UNIQUE(id,wear_id))")
        db.execSQL("CREATE TABLE samples(id TEXT PRIMARY KEY NOT NULL, device_id TEXT NOT NULL REFERENCES devices(id), wear_id TEXT REFERENCES wears(id), timestamp_ms INTEGER NOT NULL, sample_index INTEGER NOT NULL, raw_fingerprint TEXT NOT NULL, qr_id TEXT REFERENCES probe_qrs(id), parameter_id TEXT REFERENCES parameter_versions(id), value_mgdl REAL, raw_mgdl REAL, allow_rewrite INTEGER NOT NULL DEFAULT 0, FOREIGN KEY(wear_id,device_id) REFERENCES wears(id,device_id), FOREIGN KEY(parameter_id,wear_id) REFERENCES parameter_versions(id,wear_id))")
        db.execSQL("CREATE TABLE sample_aliases(alias TEXT NOT NULL, timestamp_ms INTEGER NOT NULL, sample_id TEXT NOT NULL REFERENCES samples(id), PRIMARY KEY(alias,timestamp_ms))")
        db.execSQL("CREATE TABLE sample_revisions(id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, sample_id TEXT NOT NULL REFERENCES samples(id), parameter_id TEXT REFERENCES parameter_versions(id), value_mgdl REAL, raw_mgdl REAL, revised_at INTEGER NOT NULL, reason TEXT NOT NULL)")
        createInputs(db)
        db.execSQL("CREATE INDEX samples_wear_time ON samples(wear_id,timestamp_ms)")
        db.execSQL("CREATE INDEX samples_device_time ON samples(device_id,timestamp_ms)")
        db.execSQL("CREATE TRIGGER immutable_parameters BEFORE UPDATE ON parameter_versions BEGIN SELECT RAISE(ABORT,'immutable parameter version'); END")
        db.execSQL("CREATE TRIGGER immutable_qr BEFORE UPDATE ON probe_qrs BEGIN SELECT RAISE(ABORT,'immutable probe QR'); END")
        db.execSQL("CREATE TRIGGER immutable_wear_origin BEFORE UPDATE OF device_id,driver_key,start_ms ON wears BEGIN SELECT RAISE(ABORT,'immutable wear origin'); END")
        db.execSQL("CREATE TRIGGER immutable_sample_origin BEFORE UPDATE OF device_id,timestamp_ms,sample_index,raw_fingerprint ON samples BEGIN SELECT RAISE(ABORT,'immutable sample origin'); END")
        db.execSQL("CREATE TRIGGER immutable_sample_wear BEFORE UPDATE OF wear_id ON samples WHEN OLD.wear_id IS NOT NULL AND OLD.wear_id IS NOT NEW.wear_id BEGIN SELECT RAISE(ABORT,'sample wear already known'); END")
        WearWindows.install(db)
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createInputs(db)
        if (oldVersion < 3) WearWindows.install(db)
    }

    fun hasWindowConflict(wear: String) = WearWindows.conflict(readableDatabase, wear)

    private fun scalar(db: SQLiteDatabase, sql: String, vararg args: String): String? =
        db.rawQuery(sql, args).use { if (it.moveToFirst()) it.getString(0) else null }

    /** The caller must have passed its manufacturer's live/session validation. */
    @Synchronized
    fun capture(acquisition: CgmAcquisitionContext, samples: List<CgmAcquiredSample>): Map<Long, CgmSampleBinding> {
        if (samples.isEmpty() || acquisition.aliases.isEmpty()) return emptyMap()
        require(acquisition.family.isNotBlank() && acquisition.deviceKey.isNotBlank())
        val db = writableDatabase
        if (acquisition.driverWearId?.let { scalar(db, "SELECT id FROM forgotten_wears WHERE id=?", it) } != null)
            return emptyMap()
        val now = System.currentTimeMillis()
        val result = LinkedHashMap<Long, CgmSampleBinding>()
        db.beginTransaction()
        try {
            val aliasCandidates = acquisition.aliases.mapNotNull { scalar(db,
                "SELECT d.id FROM aliases a JOIN devices d ON d.id=a.device_id WHERE a.alias=? AND d.family=? AND d.identity_basis='registered_source'",
                it, acquisition.family) }.distinct()
            val promoted = aliasCandidates.singleOrNull()?.takeIf { acquisition.identityBasis != "registered_source" }?.also { id ->
                if (scalar(db, "SELECT id FROM devices WHERE family=? AND stable_key=?", acquisition.family, acquisition.deviceKey) == null) {
                    db.update("devices", ContentValues().apply { put("stable_key", acquisition.deviceKey); put("identity_basis", acquisition.identityBasis) }, "id=?", arrayOf(id))
                }
            }
            val device = scalar(db, "SELECT id FROM devices WHERE family=? AND stable_key=?", acquisition.family, acquisition.deviceKey)
                ?: promoted
                ?: UUID.randomUUID().toString().also { id -> db.insertOrThrow("devices", null, ContentValues().apply {
                    put("id", id); put("family", acquisition.family); put("stable_key", acquisition.deviceKey)
                    put("identity_basis", acquisition.identityBasis); put("created_at", now)
                }) }
            acquisition.aliases.filter(String::isNotBlank).forEach { alias ->
                // Alias learning affects future acquisition only, never old sample bindings.
                db.insertWithOnConflict("aliases", null, ContentValues().apply {
                    put("alias", alias); put("device_id", device)
                }, SQLiteDatabase.CONFLICT_REPLACE)
            }
            val start = acquisition.wearStartMs?.takeIf { it > 0L }
            val wear = if (start != null && acquisition.driverWearId != null) {
                scalar(db, "SELECT id FROM wears WHERE device_id=? AND driver_key=?", device, acquisition.driverWearId)
                    ?: acquisition.driverWearId.also { id ->
                        // A later proven physical wear closes earlier open ones. QR changes do not.
                        db.insertOrThrow("wears", null, ContentValues().apply {
                            put("id", id); put("device_id", device); put("driver_key", acquisition.driverWearId)
                            put("start_ms", start)
                            put("evidence", "driver_live_session")
                        })
                        WearWindows.closeOverlaps(db, device)
                    }
            } else null
            if (wear != null && scalar(db, "SELECT id FROM wears WHERE device_id=? AND id<>? AND start_ms=?",
                    device, wear, start.toString()) != null) {
                db.setTransactionSuccessful()
                return emptyMap()
            }
            val qr = acquisition.qr?.takeIf { it.isNotBlank() }?.takeIf { wear != null }?.let { raw ->
                digest("${acquisition.family}\u0000$raw").also { id ->
                    db.insertWithOnConflict("probe_qrs", null, ContentValues().apply {
                        put("id", id); put("family", acquisition.family); put("content", raw)
                        put("kind", acquisition.qrType ?: "unknown"); put("fingerprint", digest(raw))
                        put("entered_at", acquisition.qrEnteredAtMs)
                    }, SQLiteDatabase.CONFLICT_IGNORE)
                }
            }
            val parameters = canonicalJson(acquisition.parameters)
            val version = wear?.takeIf { samples.any { it.valueMgdl?.isFinite() == true && it.rawMgdl?.isFinite() == true } }?.let { digest("$it\u0000$qr\u0000${acquisition.algorithm}\u0000$parameters") }?.also { id ->
                db.insertWithOnConflict("parameter_versions", null, ContentValues().apply {
                    put("id", id); put("wear_id", wear); put("qr_id", qr); put("algorithm", acquisition.algorithm)
                    put("parameters_json", parameters); put("created_at", now)
                }, SQLiteDatabase.CONFLICT_IGNORE)
            }
            // Load the page once. BLE history pages must not perform several lookups per input.
            data class Stored(val binding: CgmSampleBinding, val index: Int, val fingerprint: String, val value: Float?, val raw: Float?)
            val previousByTime = mutableMapOf<Long, MutableMap<String, Stored>>()
            val low = samples.minOf { it.timestampMs }.toString()
            val high = samples.maxOf { it.timestampMs }.toString()
            fun load(sql: String, args: Array<String>) {
                db.rawQuery(sql, args).use { c -> while (c.moveToNext()) {
                    fun text(name: String) = c.getString(c.getColumnIndexOrThrow(name))
                    fun number(name: String): Float? = c.getColumnIndexOrThrow(name).let { if (c.isNull(it)) null else c.getFloat(it) }
                    val binding = CgmSampleBinding(text("id"), text("device_id"), text("wear_id"), text("qr_id"), text("parameter_id"),
                        c.getInt(c.getColumnIndexOrThrow("allow_rewrite")) != 0)
                    previousByTime.getOrPut(c.getLong(c.getColumnIndexOrThrow("timestamp_ms"))) { linkedMapOf() }[binding.sampleId] =
                        Stored(binding, c.getInt(c.getColumnIndexOrThrow("sample_index")), text("raw_fingerprint"), number("value_mgdl"), number("raw_mgdl"))
                } }
            }
            load("SELECT * FROM samples WHERE device_id=? AND timestamp_ms BETWEEN ? AND ?", arrayOf(device, low, high))
            val marks = acquisition.aliases.joinToString(",") { "?" }
            load("SELECT s.* FROM sample_aliases a JOIN samples s ON s.id=a.sample_id WHERE a.alias IN ($marks) AND a.timestamp_ms BETWEEN ? AND ?",
                (acquisition.aliases.toList() + listOf(low, high)).toTypedArray())
            val unsafeRevision = wear != null && samples.any { it.allowHistoryRewrite } && hasWindowConflict(wear)
            val wearWindow = wear?.let { id -> db.rawQuery("SELECT start_ms,end_ms FROM wears WHERE id=?", arrayOf(id)).use {
                if (!it.moveToFirst()) null else it.getLong(0) to if (it.isNull(1)) Long.MAX_VALUE else it.getLong(1)
            } }
            for (sample in samples) {
                if (sample.timestampMs <= 0 || sample.index < 0) continue
                if (sample.allowHistoryRewrite && unsafeRevision) continue
                if (wearWindow != null && (sample.timestampMs < wearWindow.first || sample.timestampMs >= wearWindow.second)) continue
                val previousRows = previousByTime[sample.timestampMs].orEmpty()
                if (previousRows.size > 1) continue
                val old = previousRows.values.singleOrNull()
                val previous = old?.binding?.sampleId
                val previousWear = old?.binding?.wearId
                if (old != null && (old.binding.deviceId != device || (previousWear != null && previousWear != wear) ||
                        old.index != sample.index || old.fingerprint != sample.rawFingerprint)) continue
                val id = previous ?: UUID.randomUUID().toString()
                val computed = sample.valueMgdl?.isFinite() == true && sample.rawMgdl?.isFinite() == true && wear != null
                val previousVersion = old?.binding?.parameterVersionId
                // A raw-only reception or duplicate cannot erase a completed calculation.
                val updateCalculation = computed && (previousVersion == null || sample.allowHistoryRewrite)
                if (previous == null) db.insertOrThrow("samples", null, ContentValues().apply {
                    put("id", id); put("device_id", device); put("wear_id", wear); put("timestamp_ms", sample.timestampMs)
                    put("sample_index", sample.index); put("raw_fingerprint", sample.rawFingerprint)
                })
                else if (previousWear == null && wear != null) db.update("samples", ContentValues().apply { put("wear_id", wear) }, "id=?", arrayOf(id))
                if (sample.replayInput != null) {
                    db.execSQL("INSERT OR IGNORE INTO replay_inputs(sample_id,payload) VALUES(?,?)", arrayOf(id, sample.replayInput))
                }
                if (updateCalculation) {
                    val previousValue = old?.value
                    val previousRawValue = old?.raw
                    if (previousVersion != null && (previousVersion != version || previousValue != sample.valueMgdl || previousRawValue != sample.rawMgdl)) db.execSQL("INSERT INTO sample_revisions(sample_id,parameter_id,value_mgdl,raw_mgdl,revised_at,reason) SELECT id,parameter_id,value_mgdl,raw_mgdl,?,? FROM samples WHERE id=?",
                        arrayOf<Any>(now, "confirmed_same_wear_recompute", id))
                    db.update("samples", ContentValues().apply {
                        put("qr_id", qr); put("parameter_id", version); put("value_mgdl", sample.valueMgdl)
                        put("raw_mgdl", sample.rawMgdl); put("allow_rewrite", if (sample.allowHistoryRewrite) 1 else 0)
                    }, "id=?", arrayOf(id))
                }
                acquisition.aliases.forEach { alias -> db.insertWithOnConflict("sample_aliases", null, ContentValues().apply {
                    put("alias", alias); put("timestamp_ms", sample.timestampMs); put("sample_id", id)
                }, SQLiteDatabase.CONFLICT_IGNORE) }
                val currentBinding = if (updateCalculation) CgmSampleBinding(id, device, wear, qr, version, sample.allowHistoryRewrite)
                    else old?.binding?.copy(wearId = wear ?: previousWear, allowHistoryRewrite = false) ?: CgmSampleBinding(id, device, wear, null, null, false)
                val savedValue = if (updateCalculation) sample.valueMgdl else old?.value
                val savedRaw = if (updateCalculation) sample.rawMgdl else old?.raw
                previousByTime.getOrPut(sample.timestampMs) { linkedMapOf() }[id] = Stored(currentBinding, sample.index, sample.rawFingerprint, savedValue, savedRaw)
                if ((sample.valueMgdl == null || savedValue != null && kotlin.math.abs(savedValue - sample.valueMgdl) <= 0.001f) &&
                    (sample.rawMgdl == null || savedRaw != null && kotlin.math.abs(savedRaw - sample.rawMgdl) <= 0.001f)) result[sample.timestampMs] = currentBinding
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return result
    }

    @Synchronized
    fun binding(alias: String, timestamp: Long, value: Float? = null, raw: Float? = null): CgmSampleBinding? =
        readableDatabase.rawQuery("SELECT s.id,s.device_id,s.wear_id,s.qr_id,s.parameter_id,s.allow_rewrite,s.value_mgdl,s.raw_mgdl FROM samples s JOIN sample_aliases a ON a.sample_id=s.id WHERE a.alias=? AND a.timestamp_ms=?", arrayOf(alias, timestamp.toString())).use { c ->
            if (!c.moveToFirst()) return@use null
            if (value != null && (c.isNull(6) || kotlin.math.abs(c.getFloat(6) - value) > 0.001f)) return@use null
            if (raw != null && (c.isNull(7) || kotlin.math.abs(c.getFloat(7) - raw) > 0.001f)) return@use null
            CgmSampleBinding(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4), false)
        }

    @Synchronized fun ownsAlias(alias: String): Boolean = scalar(readableDatabase, "SELECT device_id FROM aliases WHERE alias=?", alias) != null

    /** Read by exact device and wear. Do not scan an alias across different patches. */
    internal fun inputs(device: String, wear: String): List<CgmInput> = readableDatabase.rawQuery(
        """SELECT s.id,s.timestamp_ms,s.sample_index,s.raw_fingerprint,i.payload
           FROM samples s LEFT JOIN replay_inputs i ON s.id=i.sample_id
           WHERE s.device_id=? AND s.wear_id=? ORDER BY s.timestamp_ms""",
        arrayOf(device, wear)
    ).use { c -> buildList {
        while (c.moveToNext()) add(CgmInput(c.getString(0),c.getLong(1),c.getInt(2),c.getString(3),c.getString(4)))
    } }

    internal fun sampleAliases(wear: String): Set<String> = readableDatabase.rawQuery(
        """SELECT DISTINCT a.alias FROM samples s JOIN sample_aliases a ON s.id=a.sample_id
           WHERE s.wear_id=?""", arrayOf(wear)
    ).use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }

    internal fun versions(wear: String): List<String> = readableDatabase.rawQuery(
        """SELECT id FROM parameter_versions WHERE wear_id=? AND id IN (
           SELECT parameter_id FROM samples WHERE wear_id=?
           UNION SELECT r.parameter_id FROM sample_revisions r JOIN samples s ON r.sample_id=s.id WHERE s.wear_id=?
        ) ORDER BY created_at DESC, rowid DESC""", arrayOf(wear, wear, wear)
    ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }

    /** Explicit foreign-wear evidence must also block replay into the live calculator. */
    @Synchronized fun hasForeignWear(alias: String, expectedWear: String, timestamps: List<Long>): Boolean =
        timestamps.distinct().chunked(500).any { page ->
            val marks = page.joinToString(",") { "?" }
            readableDatabase.rawQuery("SELECT 1 FROM sample_aliases a JOIN samples s ON s.id=a.sample_id WHERE a.alias=? AND a.timestamp_ms IN ($marks) AND s.wear_id IS NOT NULL AND s.wear_id<>? LIMIT 1",
                (listOf(alias) + page.map(Long::toString) + expectedWear).toTypedArray()).use { it.moveToFirst() }
        }

    /** Only explicit references are resolved. No lookup by an arbitrary historical timestamp. */
    @Synchronized fun entity(table: String, id: String?): JSONObject? {
        if (id == null || table !in setOf("devices", "wears", "probe_qrs", "parameter_versions", "samples")) return null
        return readableDatabase.rawQuery("SELECT * FROM $table WHERE id=?", arrayOf(id)).use { c ->
            if (!c.moveToFirst()) null else JSONObject().apply {
                c.columnNames.forEachIndexed { i, name -> put(name, when {
                    c.isNull(i) -> JSONObject.NULL
                    c.getType(i) == android.database.Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
                    c.getType(i) == android.database.Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
                    else -> c.getString(i)
                }) }
            }
        }
    }

    companion object {
        fun digest(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        private fun canonicalJson(value: JSONObject): String = JSONObject().apply {
            value.keys().asSequence().toList().sorted().forEach { put(it, value.get(it)) }
        }.toString()
    }
}

/** Catalog failure must not stop glucose acquisition. Missing evidence remains unknown. */
object CgmProvenance {
    private val stores = mutableMapOf<String, CgmProvenanceStore>()
    @Synchronized fun store(context: Context): CgmProvenanceStore = stores.getOrPut(context.getDatabasePath("cgm-provenance.db").absolutePath) {
        CgmProvenanceStore(context.applicationContext ?: context)
    }
    @Synchronized fun close(context: Context) { stores.remove(context.getDatabasePath("cgm-provenance.db").absolutePath)?.close() }
    fun <T> safely(context: Context?, operation: (CgmProvenanceStore) -> T): T? = if (context == null) null else try {
        operation(store(context))
    } catch (ex: Exception) { Log.stack("CgmProvenance", "identity evidence unavailable; values retained", ex); null }

    fun capture(context: Context?, evidence: List<CgmSampleEvidence>): Map<Long, CgmSampleBinding> =
        safely(context) { store -> buildMap {
            evidence.groupBy { e -> listOf(e.acquisition.deviceKey, e.acquisition.driverWearId,
                e.acquisition.algorithm, e.acquisition.qr, e.acquisition.parameters.toString()) }.values.forEach { group ->
                putAll(store.capture(group.first().acquisition, group.map { it.sample }))
            }
        } }.orEmpty()

    fun describe(context: Context?, serial: String, timestamp: Long): String = safely(context) { store ->
        val binding = store.binding(serial, timestamp)
        if (binding?.wearId == null) "采样身份：最近采样尚无明确周期关联；旧历史保留未知"
        else "采样身份：设备 ${binding.deviceId.take(8)} · 周期 ${binding.wearId.take(8)}\n" +
            "驱动采集参数版本：${binding.parameterVersionId?.take(12) ?: "未知"} · 采样 ${binding.sampleId.take(8)}"
    } ?: "采样身份目录暂不可用；已有历史保留"

    fun prepareHistory(context: Context?, serial: String, readings: List<CgmComputedReading>): List<CgmComputedReading> {
        HistorySyncAccess.prepareCgmReadings(serial, readings)?.let { return it }
        if (!Applic.isWearable) return emptyList() // Failed Room lookup is not permission to rewrite.
        if (readings.isEmpty()) return emptyList()
        val startSec = readings.minOf { it.timestampMs } / 60_000L * 60L
        val lookup = runCatching { Natives.getGlucoseHistoryForSensor(serial, startSec) }
        if (lookup.isFailure) return emptyList()
        val native = lookup.getOrNull() ?: LongArray(0)
        val timestamps = (native.indices step 3).map { native[it] }.toSet()
        return CgmNativeHistoryPolicy.prepare(readings, timestamps)
    }
}
