package tk.glucodata.drivers.mq

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import tk.glucodata.CgmProvenance
import java.util.UUID
import kotlin.math.abs

/** A cloud snapshot is a candidate, not proof that the physical patch changed. */
internal object MQWearRecovery {
    private const val STEP = MQConstants.DEFAULT_READING_INTERVAL_MINUTES * 60_000L
    private const val TOLERANCE = 2 * STEP
    private fun prefs(c: Context) = c.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
    private fun pending(id: String) = "mq_candidate_$id"
    private fun confirmed(id: String) = "mq_confirmed_start_$id"

    private fun origin(c: Context, id: String): Long {
        val p = prefs(c)
        val saved = p.getLong(confirmed(id), 0L)
        if (saved > 0) return saved
        val wear = p.getString("mq_wear_$id", null)
        val archived = wear?.let { CgmProvenance.safely(c) { db -> db.entity("wears", it)?.getLong("start_ms") } }
        val start = archived ?: MQRegistry.loadSensorStartAt(c, id)
        if (wear != null && start > 0) check(p.edit().putLong(confirmed(id), start).commit())
        return start
    }

    @Synchronized fun verifiedWear(c: Context, id: String, start: Long): String? {
        val p = prefs(c)
        val saved = origin(c, id)
        if (saved > 0 && abs(saved - start) > TOLERANCE) return null
        val wear = p.getString("mq_wear_$id", null) ?: UUID.randomUUID().toString()
        if (!p.contains(confirmed(id)) || !p.contains("mq_wear_$id")) {
            check(p.edit().putString("mq_wear_$id", wear)
                .putLong(confirmed(id), saved.takeIf { it > 0 } ?: start).commit())
        }
        return wear
    }

    fun confirmedStart(c: Context, id: String) = origin(c,id)
    fun generation(c: Context, id: String) = prefs(c).getLong("mq_epoch_$id", 0)
    data class Request(val id: String, val epoch: Long, val wear: String?, val snapshot: String?) {
        fun current(c: Context): Boolean = this == request(c,id)
    }
    fun request(c: Context,id: String) = Request(id,generation(c,id),prefs(c).getString("mq_wear_$id",null),
        MQRegistry.loadSnapshotId(c,id))

    fun rejected(c: Context,id: String) = prefs(c).contains("mq_rejected_start_$id")
    fun waiting(c: Context, id: String) = prefs(c).contains(pending(id))

    /** Called before changing the QR or any state used by the live calculator. */
    @Synchronized fun stage(c: Context, id: String, cfg: MQBootstrapConfig, qr: String?): Boolean {
        val p = prefs(c)
        val previous = p.getString(pending(id),null)?.let { JSONObject(it) }
        if (cfg.snapshotId == null && cfg.sensorStartAtMs == null) {
            if (previous==null) return false
            // A detached QR lookup cannot identify a patch. Only enrich the exact
            // candidate that already carried this QR, never the live coefficients.
            if (!qr.isNullOrBlank() && previous.optString("qr")==qr &&
                cfg.qrSeedFingerprint==tk.glucodata.CgmProvenanceStore.digest(qr) &&
                cfg.sensitivity?.let { it.isFinite() && it>0f }==true) {
                previous.put("seed",cfg.qrSeedFingerprint).put("sensitivity",cfg.sensitivity)
                cfg.algorithmVersion?.let { previous.put("algorithm",it) }
                cfg.packages?.let { previous.put("packages",it) }
                cfg.multiplier?.let { previous.put("multiplier",it) }
                check(p.edit().putString(pending(id),previous.toString())
                    .putLong("mq_epoch_$id",generation(c,id)+1).commit())
            }
            return true
        }
        if (MQRegistry.loadLocalResetPending(c,id)) return true
        val start = cfg.sensorStartAtMs?.takeIf { it > 0 } ?: return true
        val old = origin(c, id)
        if (old > 0 && start < old - TOLERANCE) return true
        if (p.getLong("mq_rejected_start_$id",0L)==start) return true
        if (old > 0 && abs(start - old) <= TOLERANCE && p.contains("mq_wear_$id")) {
            if (previous!=null) return true
            if (!qr.isNullOrBlank() && cfg.qrSeedFingerprint==tk.glucodata.CgmProvenanceStore.digest(qr) &&
                cfg.sensitivity?.let { it.isFinite() && it > 0f }==true && qr!=MQRegistry.loadQrContent(c,id)) {
                MQRegistry.saveQrContent(c,id,qr)
                check(p.edit().putFloat(MQConstants.PREF_SENSITIVITY_PREFIX+id,cfg.sensitivity)
                    .putString("mq_applied_qr_$id",cfg.qrSeedFingerprint)
                    .putLong("mq_epoch_$id",generation(c,id)+1).commit())
            }
            // Preserve locally advanced K/B and cursor even if the server rotated its snapshot ID.
            if (cfg.snapshotId != null && cfg.snapshotId != MQRegistry.loadSnapshotId(c,id)) {
                check(p.edit().putString(MQConstants.PREF_SNAPSHOT_ID_PREFIX + id, cfg.snapshotId)
                    .putLong("mq_epoch_$id", generation(c,id)+1).commit())
            }
            return true
        }
        val proposal = JSONObject().put("start", start).put("snapshot", cfg.snapshotId)
            .put("k",cfg.restoredKValue).put("b",cfg.restoredBValue).put("last",cfg.restoredLastProcessed)
            .put("packet",cfg.restoredPacketIndex).put("sensitivity",cfg.sensitivity)
            .put("algorithm",cfg.algorithmVersion).put("packages",cfg.packages)
            .put("multiplier",cfg.multiplier).put("seed",cfg.qrSeedFingerprint).put("qr",qr)
        if (previous != null && previous.getLong("start") >= start) return true
        val editor = p.edit().putString(pending(id),proposal.toString())
            .putLong("mq_epoch_$id",generation(c,id)+1)
        check(editor.commit())
        return true
    }

    enum class Decision { CONTINUE, WAIT, ADOPT }

    // Keep the first matching live burst across an ACK and a process restart. It can enter
    // the existing ordered, cursor-deduplicated BLE queue only after the candidate is verified.
    fun verifiedBurst(c: Context, id: String): List<MQBgRecord> {
        val encoded=prefs(c).getString("mq_verified_burst_$id",null) ?: return emptyList()
        val bytes=Base64.decode(encoded,Base64.NO_WRAP)
        return MQParser.parseBgRecords(MQFrame(MQConstants.CMD_NOTIFY_BG_DATA,bytes.size,bytes,bytes))
    }

    fun finishBurst(c: Context,id: String,index: Int) {
        val p=prefs(c)
        if (p.contains("mq_verified_burst_$id") && verifiedBurst(c,id).all { it.packetIndex<=index })
            p.edit().remove("mq_verified_burst_$id").apply()
    }

    /** Called only with the newest packet of a live burst, never during history import. */
    @Synchronized fun observe(c: Context, id: String, index: Int, at: Long, payload: ByteArray? = null): Decision {
        val p = prefs(c)
        val candidate = p.getString(pending(id),null)?.let { JSONObject(it) } ?: return Decision.CONTINUE
        val estimate = MQSessionTiming.estimateStartMs(at,index,MQConstants.DEFAULT_READING_INTERVAL_MINUTES)
            ?: return Decision.WAIT
        val old = origin(c,id)
        val start = candidate.getLong("start")
        val hasWear = p.contains("mq_wear_$id") || old > 0 && abs(start-old)>TOLERANCE
        if (hasWear && abs(old-estimate)<=TOLERANCE) {
            // A newer snapshot alone must not stall the original, still streaming patch.
            candidate.remove("otherIndex")
            candidate.remove("seen")
            val prior=candidate.optInt("oldIndex",-1)
            val elapsed=at-candidate.optLong("oldAt",0)
            if (prior>0 && index>prior && elapsed>=STEP/2 && abs(elapsed-(index-prior)*STEP)<=STEP) {
                check(p.edit().remove(pending(id)).putLong("mq_epoch_$id",generation(c,id)+1).commit())
            } else if (prior!=index) check(p.edit().putString(pending(id),
                candidate.put("oldIndex",index).put("oldAt",at).toString()).commit())
            return Decision.CONTINUE
        }
        val lifetime=MQProfileResolver.resolve().ratedLifetimeMs()
        if (at-estimate>lifetime) return Decision.WAIT
        if (abs(start-estimate)>TOLERANCE || at<start || at-start>lifetime || candidate.optInt("packet",-1)>index) {
            // No adoption on a single outlier, repeated frame or history packet. Two
            // coherent live bursts disprove this cloud candidate. Keep at most one
            // prior burst, and do not reuse a cursor, QR or K/B from either patch.
            val prior=candidate.optInt("otherIndex",-1)
            val elapsed=at-candidate.optLong("otherAt",0)
            if (prior>0 && index>prior && elapsed>=STEP/2 && abs(elapsed-(index-prior)*STEP)<=STEP) {
                val local=JSONObject().put("frame",candidate.optString("otherFrame"))
                return adopt(c,id,local,old,estimate,at,rejected=start)
            }
            if (prior!=index) {
                candidate.remove("seen")
                candidate.remove("frame")
                candidate.put("otherIndex",index).put("otherAt",at)
                    .put("otherFrame",payload?.let { Base64.encodeToString(it,Base64.NO_WRAP) })
                check(p.edit().putString(pending(id),candidate.toString()).commit())
            }
            return Decision.WAIT
        }
        candidate.remove("otherIndex")
        candidate.remove("otherFrame")
        if (hasWear) {
            val prior = candidate.optInt("seen",-1)
            val elapsed = at - candidate.optLong("at",0)
            if (prior < 1 || index <= prior || elapsed < STEP/2 || abs(elapsed-(index-prior)*STEP)>STEP) {
                if (prior != index) check(p.edit().putString(pending(id),
                    candidate.put("seen",index).put("at",at)
                        .put("frame",payload?.let { Base64.encodeToString(it,Base64.NO_WRAP) }).toString()).commit())
                return Decision.WAIT
            }
        }
        return adopt(c,id,candidate,old,start,at)
    }

    private fun adopt(c: Context,id: String,candidate: JSONObject,old: Long,start: Long,
                      at: Long,rejected: Long?=null): Decision {
        val p=prefs(c)
        val editor = p.edit()
        if (rejected!=null) editor.putLong("mq_rejected_start_$id",rejected)
        else editor.remove("mq_rejected_start_$id")
        val priorWear = p.getString("mq_wear_$id",null)
        if (priorWear != null) {
            editor.putString("mq_archive_$priorWear",JSONObject().put("start",old)
                .put("qr",MQRegistry.loadQrContent(c,id)).put("k",MQRegistry.loadKValue(c,id).toString())
                .put("b",MQRegistry.loadBValue(c,id).toString())
                .put("sensitivity",MQRegistry.loadSensitivity(c,id).toString()).toString())
        }
        val wear = UUID.randomUUID().toString()
        editor.putString("mq_verified_burst_$id",candidate.optString("frame").ifBlank { null })
            .remove(pending(id)).putLong(confirmed(id),start).putString("mq_wear_$id",wear)
            .putLong("mq_epoch_$id",generation(c,id)+1)
            .putLong(MQConstants.PREF_SENSOR_START_AT_PREFIX+id,start)
            .putLong(MQConstants.PREF_WARMUP_STARTED_AT_PREFIX+id,start)
            .putString(MQConstants.PREF_SNAPSHOT_ID_PREFIX+id,candidate.optString("snapshot").ifBlank { null })
            .putInt(MQConstants.PREF_LAST_PACKET_INDEX_PREFIX+id,candidate.optInt("packet",-1))
            .putInt(MQConstants.PREF_LAST_CLOUD_REPORTED_PACKET_PREFIX+id,-1)
            .putString(MQConstants.PREF_QR_CONTENT_PREFIX+id,candidate.optString("qr").ifBlank { null })
            .putString("mq_applied_qr_$id",candidate.optString("seed").ifBlank { null })
        if (candidate.has("qr")) editor.putLong("mq_entered_$id",at) else editor.remove("mq_entered_$id")
        for ((name,prefix) in mapOf("k" to MQConstants.PREF_K_VALUE_PREFIX, "b" to MQConstants.PREF_B_VALUE_PREFIX,
            "last" to MQConstants.PREF_LAST_PROCESSED_PREFIX,"sensitivity" to MQConstants.PREF_SENSITIVITY_PREFIX,
            "multiplier" to MQConstants.PREF_MULTIPLIER_PREFIX)) {
            if (candidate.has(name)) editor.putFloat(prefix+id,candidate.getDouble(name).toFloat()) else editor.remove(prefix+id)
        }
        for ((name,prefix) in mapOf("algorithm" to MQConstants.PREF_ALGORITHM_VERSION_PREFIX,"packages" to MQConstants.PREF_PACKAGES_PREFIX)) {
            if (candidate.has(name)) editor.putInt(prefix+id,candidate.getInt(name)) else editor.remove(prefix+id)
        }
        check(editor.commit())
        tk.glucodata.WearCalibrationBoundary.begin(c,id,start)
        return Decision.ADOPT
    }
}
