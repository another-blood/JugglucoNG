package tk.glucodata.healthinsights

import android.content.Context
import org.json.JSONObject
import tk.glucodata.CgmProvenance
import tk.glucodata.data.HistoryReading
import java.io.File

/** Export only the immutable references carried by the row, never today's driver settings. */
internal class CgmProvenanceExport(private val context: Context, private val aliases: HealthInsightStore) {
    private val entities = linkedMapOf<Pair<String, String>, JSONObject?>()
    private fun entity(table: String, id: String?): JSONObject? = id?.let {
        entities.getOrPut(table to it) { CgmProvenance.safely(context) { store -> store.entity(table, it) } }
    }
    private fun alias(kind: String, id: String?): Any = id?.let { aliases.alias("juggluco", kind, it) } ?: JSONObject.NULL

    fun wearStart(reading: HistoryReading): Long? = entity("wears", reading.wearSessionId)?.getLong("start_ms")

    fun annotate(row: JSONObject, reading: HistoryReading) {
        val device = entity("devices", reading.cgmDeviceId)
        val wear = entity("wears", reading.wearSessionId)?.takeIf { device != null && it.getString("device_id") == reading.cgmDeviceId }
        val parameter = entity("parameter_versions", reading.parameterVersionId)?.takeIf {
            wear != null && it.getString("wear_id") == reading.wearSessionId && (if (it.isNull("qr_id")) null else it.getString("qr_id")) == reading.probeQrId
        }
        val qr = parameter?.let { entity("probe_qrs", reading.probeQrId) }
        val sample = entity("samples", reading.cgmSampleId)?.takeIf {
            device != null && it.getString("device_id") == reading.cgmDeviceId &&
                (if (it.isNull("wear_id")) null else it.getString("wear_id")) == reading.wearSessionId
        }
        row.getJSONObject("source").put("device_alias", alias("device", device?.getString("id")))
            .put("wear_session_alias", alias("wear_session", wear?.getString("id")))
            .put("probe_qr_alias", alias("probe_qr", qr?.getString("id")))
            .put("parameter_version_alias", alias("parameter_version", parameter?.getString("id")))
            .put("sample_alias", alias("sample", sample?.getString("id")))
        row.getJSONObject("attributes").put("cgm_provenance_status", when {
            parameter != null && sample != null -> "explicit_sample_binding"
            wear != null -> "explicit_wear_parameters_unknown"
            else -> "unknown_legacy_or_unavailable"
        })
        val contract = row.getJSONObject("attributes").getJSONObject("channel_provenance")
        if (parameter != null) {
            val parameters = JSONObject(parameter.getString("parameters_json"))
            if (qr != null && !parameters.optBoolean("qr_ownership_confirmed", false)) {
                row.getJSONObject("quality").getJSONArray("flags").put("qr_ownership_unconfirmed")
            }
            contract.put("historical_algorithm_version", parameter.getString("algorithm"))
                .put("historical_calibration_parameters", JSONObject(parameter.getString("parameters_json")))
                .put("configuration_evidence", "immutable parameter version referenced by this stored sample; not current settings")
        } else row.getJSONObject("quality").getJSONArray("flags").put("historical_algorithm_configuration_unknown")
        if (wear == null) row.getJSONObject("quality").getJSONArray("flags").put("historical_wear_unknown")
    }

    fun writeCatalog(folder: File) {
        // annotate()/wearStart() resolved all references. Only selected glucose rows' catalog is exported.
        val files = mapOf("devices" to "cgm-devices.jsonl", "wears" to "cgm-wears.jsonl",
            "probe_qrs" to "cgm-probe-qrs.jsonl", "parameter_versions" to "cgm-parameter-versions.jsonl", "samples" to "cgm-samples.jsonl")
        files.forEach { (table, file) -> File(folder, file).bufferedWriter().use { writer ->
            entities.filterKeys { it.first == table }.values.filterNotNull().forEach { entity ->
                val out = when (table) {
                    "devices" -> JSONObject().put("device_alias", alias("device", entity.getString("id")))
                        .put("manufacturer_family", entity.getString("family")).put("identity_basis", entity.getString("identity_basis"))
                    "wears" -> JSONObject().put("wear_session_alias", alias("wear_session", entity.getString("id")))
                        .put("device_alias", alias("device", entity.getString("device_id")))
                        .put("start_epoch_ms", entity.getLong("start_ms")).put("end_epoch_ms", entity.get("end_ms"))
                        .put("evidence", entity.getString("evidence"))
                    "probe_qrs" -> JSONObject().put("probe_qr_alias", alias("probe_qr", entity.getString("id")))
                        .put("type", entity.getString("kind")).put("short_fingerprint", entity.getString("fingerprint").take(12))
                        .put("first_entered_epoch_ms", entity.get("entered_at"))
                    "parameter_versions" -> JSONObject().put("parameter_version_alias", alias("parameter_version", entity.getString("id")))
                        .put("wear_session_alias", alias("wear_session", entity.getString("wear_id")))
                        .put("probe_qr_alias", alias("probe_qr", if (entity.isNull("qr_id")) null else entity.getString("qr_id")))
                        .put("algorithm", entity.getString("algorithm")).put("parameters", JSONObject(entity.getString("parameters_json")))
                        .put("recorded_at_epoch_ms", entity.getLong("created_at"))
                    else -> JSONObject().put("sample_alias", alias("sample", entity.getString("id")))
                        .put("device_alias", alias("device", entity.getString("device_id")))
                        .put("wear_session_alias", alias("wear_session", if (entity.isNull("wear_id")) null else entity.getString("wear_id")))
                        .put("sample_index", entity.getLong("sample_index")).put("original_epoch_ms", entity.getLong("timestamp_ms"))
                }
                writer.write(out.toString()); writer.newLine()
            }
        } }
    }
}
