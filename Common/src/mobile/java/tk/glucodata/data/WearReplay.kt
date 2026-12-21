package tk.glucodata.data

import android.content.Context
import org.json.JSONObject
import tk.glucodata.CgmInput
import tk.glucodata.CgmProvenanceStore
import tk.glucodata.drivers.anytime.*
import tk.glucodata.drivers.sibionics.*
import tk.glucodata.drivers.mq.*
import java.io.File
import java.util.UUID

internal data class WearParameters(
    val id: String, val qrId: String?, val qrKind: String?, val qrHash: String?, val qrEntered: Long?,
    val algorithm: String, val config: JSONObject, val recorded: Long,
) {
    val confirmed get() = qrId == null || config.optBoolean("qr_ownership_confirmed")
    val supported get() = when (config.optString("algorithm_revision")) {
        "anytime-reference-v1" -> algorithm in setOf("MODEL", "NATIVE_PORT", "LINEAR") &&
            config.optString("family") !in setOf("CT5", "UNKNOWN") &&
            config.optInt("reference_bg_mgdl_times10", 0) == 0 && config.optInt("active_references", 0) == 0
        "sibionics-rebuild-v6" -> algorithm.substringAfter(':').removeSuffix("_CALIBRATED") in
            setOf("STOCK", "STATE_MODEL", "BALANCED_TRACKER", "RESPONSIVE_ESTIMATOR") &&
            (!algorithm.endsWith("_CALIBRATED") || config.optInt("active_references", -1) == 0)
        "mq-v1" -> algorithm == "GLUTEC"
        else -> false
    }
}

internal data class ReplayValue(val value: Float, val raw: Float?)
internal class ReplayUnavailable(val reason: String) : Exception(reason)

/** An isolated replay never reads today's QR, touches a BLE connection or trains a live filter. */
internal class WearReplay(private val context: Context, private val catalog: CgmProvenanceStore) {
    fun run(family: String, wear: String, start: Long, inputs: List<CgmInput>, version: WearParameters): Map<Long, ReplayValue> {
        if (inputs.isEmpty()) throw ReplayUnavailable("没有可核对的原始采样")
        if (!version.supported) throw ReplayUnavailable("该版本依赖设备固件或未归档的校准状态，无法安全重算")
        if (inputs.zipWithNext().any { (a,b) -> b.time <= a.time || b.index <= a.index })
            throw ReplayUnavailable("采样序号重复或时间顺序不明确")
        return when (family) {
            "anytime" -> anytime(wear, start, inputs, version)
            "sibionics" -> sibionics(wear, start, inputs, version)
            "mq" -> mq(inputs, version)
            else -> throw ReplayUnavailable("设备只提供计算结果，缺少原始算法输入")
        }
    }

    private fun missing(): Nothing = throw ReplayUnavailable("原始采样不完整或指纹不一致，已保留原值")

    private fun legacyAnytime(wear: String): Map<Int, AnytimeRawRecord> {
        val prefs = context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).all
        val keys = prefs.keys.filter { it.startsWith("anytime_archive_${wear}_${AnytimeConstants.PREF_RAW_HISTORY_PREFIX}") ||
            (it.startsWith(AnytimeConstants.PREF_RAW_HISTORY_PREFIX) &&
                prefs["anytime_wear_id_" + it.removePrefix(AnytimeConstants.PREF_RAW_HISTORY_PREFIX)] == wear) }
        val encoded = keys.mapNotNull { prefs[it] as? String }.distinct().singleOrNull() ?: return emptyMap()
        return AnytimeRegistry.decodeRawHistory(encoded).associateBy { it.glucoseId }
    }

    /** v33 had fingerprints and vendor archives, before immutable replay_inputs existed. */
    fun archivedInputs(family: String, wear: String, inputs: List<CgmInput>): Map<String, String> {
        val missing = inputs.filter { it.payload == null }
        if (missing.isEmpty()) return emptyMap()
        return when (family) {
            "anytime" -> {
                val legacy = legacyAnytime(wear)
                missing.mapNotNull { sample ->
                    val r = legacy[sample.index] ?: return@mapNotNull null
                    if (AnytimeProvenance.rawFingerprint(sample.index,r.iwNa,r.ibNa,r.temperatureC) != sample.fingerprint)
                        return@mapNotNull null
                    sample.id to AnytimeProvenance.encode(r)
                }.toMap()
            }
            "sibionics" -> {
                val legacy = journalMatches(wear,missing)
                missing.mapNotNull { sample ->
                    legacy[sample.time]?.let { sample.id to SibionicsProvenance.encode(it) }
                }.toMap()
            }
            else -> emptyMap()
        }
    }

    private fun anytime(wear: String, start: Long, inputs: List<CgmInput>, version: WearParameters): Map<Long, ReplayValue> {
        val p = version.config
        val prefix = p.optString("device_prefix").ifBlank { if (p.optString("family") == "CT4") "SN87" else missing() }
        val family = AnytimeConstants.resolveFamily(prefix)
        if (family.family.name != p.getString("family") || family.family == AnytimeConstants.Family.UNKNOWN) missing()
        val profile = AnytimeProfileResolver.resolve(prefix)
        val interval = profile.readingIntervalMinutes * 60_000L
        val qr = version.qrId?.let { id ->
            val raw = catalog.entity("probe_qrs", id)?.getString("content") ?: missing()
            AnytimeQr.parse(raw) ?: missing()
        }
        if (!version.confirmed || (qr?.voltageFlag ?: 0) != p.getInt("voltage_mode")) missing()
        if (qr?.hasAlgorithmCalibration == true &&
            (qr.k != p.getDouble("k").toFloat() || qr.r != p.getDouble("r").toFloat())) missing()
        if (family.family == AnytimeConstants.Family.CT4 &&
            AnytimeAlgorithm.effectiveModelK0(qr) != p.getDouble("effective_mk4_k0").toFloat()) missing()
        val legacy by lazy { legacyAnytime(wear) }
        val records = inputs.mapIndexed { n, sample ->
            if (sample.index != n || sample.time != start + n * interval) missing()
            val r = sample.payload?.let { text ->
                val fields = text.split(',').map { Float.fromBits(it.toInt()) }
                if (fields.size != 3 || fields.any { !it.isFinite() }) missing()
                AnytimeRawRecord(0, n, fields[0], fields[1], fields[2], byteArrayOf())
            } ?: legacy[n] ?: missing()
            if (AnytimeProvenance.rawFingerprint(n, r.iwNa, r.ibNa, r.temperatureC) != sample.fingerprint) missing()
            r
        }
        val results = if (family.family == AnytimeConstants.Family.CT4) {
            AnytimeAlgorithm.replayCt4History(records, qr, family)
        } else {
            val isolated = "offline-${UUID.randomUUID()}"
            try {
                records.map { r -> AnytimeAlgorithm.compute(r, qr, family, isolated, inputs[r.glucoseId].time,
                    sensorStartTimeMs = start, advanceModelFallback = version.algorithm != "LINEAR") }
            } finally {
                AnytimeAlgorithm.clearNativePortState(isolated)
                AnytimeAlgorithm.clearCalibratorState(isolated)
            }
        }
        return results.filter { it.source.name == version.algorithm && it.errorCode == 0 &&
            it.mgdlTimes10 >= 170 && it.glucoseId >= profile.warmupRecords() && it.rawMgdl.isFinite() }
            .associate { inputs[it.glucoseId].time to ReplayValue(it.mgdl, it.rawMgdl) }
    }

    /** Legacy archive filenames carry no wear key. Only exact original evidence can select a row. */
    private fun journalMatches(wear: String, inputs: List<CgmInput>): Map<Long, SibionicsSourceSample> {
        val wanted = inputs.filter { it.payload == null }.associateBy { it.time }
        if (wanted.isEmpty()) return emptyMap()
        val found = mutableMapOf<Long, SibionicsSourceSample>()
        val prefs = SibionicsRegistry.prefs(context)
        val directories = catalog.sampleAliases(wear).flatMap { id ->
            listOfNotNull(id, prefs.getString("sibionics_journal_key_$id", null))
        }.map { CgmProvenanceStore.digest(it).take(24) }.distinct()
        directories.forEach { name ->
            val dir = File(context.filesDir, "sibionics-managed/$name")
            dir.listFiles().orEmpty().filter { it.isFile &&
                (it.name == "source-samples-v1.bin" || it.name.startsWith("source-samples-v1.bin.wear-")) }.forEach { file ->
                val samples = runCatching { SibionicsSampleJournal(file).readOnlySnapshot() }.getOrDefault(emptyList())
                for (sample in samples) {
                    val input = wanted[sample.timestampMs] ?: continue
                    if (input.index == sample.index && input.fingerprint == SibionicsProvenance.rawFingerprint(sample))
                        found[input.time] = sample
                }
            }
        }
        return found
    }

    private fun sibionics(wear: String, start: Long, inputs: List<CgmInput>, version: WearParameters): Map<Long, ReplayValue> {
        if (!version.confirmed) missing()
        val p = version.config
        val variant = SibionicsConstants.Variant.valueOf(p.getString("variant"))
        val name = if (variant.usesV116AAlgorithm) "V116A" else "V115G"
        if (name != version.algorithm.substringBefore(':')) missing()
        val selection = SibionicsAlgorithmSelection.valueOf(version.algorithm.substringAfter(':'))
        val sensitivity = p.getDouble("effective_initial_sensitivity").toFloat()
        if (!sensitivity.isFinite() || sensitivity <= 0f) missing()
        val journal = journalMatches(wear, inputs)
        val samples = inputs.map { input ->
            val source = input.payload?.let { text ->
                val f = text.split(',').map(String::toInt)
                if (f.size != 4) missing()
                SibionicsSourceSample(input.index, input.time, Float.fromBits(f[0]), Float.fromBits(f[1]), Float.fromBits(f[2]), f[3])
            } ?: journal[input.time] ?: missing()
            if (input.fingerprint != SibionicsProvenance.rawFingerprint(source)) missing()
            source
        }
        if (!SibionicsRebuildScope(start).accepts(samples, variant) ||
            !SibionicsAlgorithmRebuilder.isContiguousFromSensorStart(samples)) missing()
        return SibionicsAlgorithmRebuilder.rebuild("offline-${UUID.randomUUID()}", samples, selection, variant,
            variant.fallbackShortCode, sensitivity, true) { values,_ -> values }.readings
            .associate { it.sampleMs to ReplayValue(it.glucoseMgdl, it.rawMgdl) }
    }

    private fun mq(inputs: List<CgmInput>, version: WearParameters): Map<Long, ReplayValue> {
        val p = version.config
        val k = p.getDouble("k")
        val b = p.getDouble("b")
        if (k <= MQConstants.ALGO_MIN_VALID_K || !k.isFinite() || !b.isFinite()) missing()
        if (inputs.zipWithNext().any { (a, b) -> b.index != a.index + 1 }) missing()
        // Frozen entry state for the first sample; subsequent steps use this replay's own state.
        var previous: Double? = null
        return buildMap {
            for (input in inputs) {
                val raw = JSONObject(input.payload ?: missing())
                val current = raw.getInt("current")
                if (MQProvenance.fingerprint(input.index, current) != input.fingerprint || current <= 0) missing()
                val init = raw.getDouble("init")
                val frozen = raw.getDouble("previous")
                if (raw.getString("state_hash") != CgmProvenanceStore.digest("${input.index}:$init:$frozen")) missing()
                val result = MQAlgorithm.calculateResult(p.getInt("algorithm_version"), init,
                    input.index.toDouble(), current.toDouble(), previous ?: frozen,
                    k, 0.0, b, p.getDouble("packages"), p.getDouble("multiplier"))
                previous = result.reviseCurrent2
                if (result.glucoseTimes10Mmol > 0 && input.index >= MQConstants.ALGO_WARMUP_PACKET_THRESHOLD)
                    put(input.time, ReplayValue(result.mgdlTimes10 / 10f, null))
            }
        }
    }
}
