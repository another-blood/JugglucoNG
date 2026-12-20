package tk.glucodata.drivers.anytime

import android.content.Context
import org.json.JSONObject
import tk.glucodata.CgmAcquisitionContext
import tk.glucodata.CgmProvenanceStore

internal object AnytimeProvenance {
    fun context(context: Context, serial: String, startMs: Long, verified: Boolean,
        qr: AnytimeQrCalibration?, family: AnytimeConstants.FamilyEntry,
        algorithm: String, calibrationFingerprint: Long, referenceValue: Int, referenceIndex: Int): CgmAcquisitionContext {
        val record = AnytimeRegistry.findRecord(context, serial)
        val address = record?.address?.takeIf(String::isNotBlank)
        val aliases = setOfNotNull(serial, record?.sensorId, record?.address).filter(String::isNotBlank).toSet()
        val parameters = JSONObject().put("algorithm_revision", "anytime-reference-v1")
            .put("auto_input_path", if (algorithm == "NATIVE") "transmitter_computed_firmware_parameters_unknown" else "local_algorithm")
            .put("qr_ownership_confirmed", qr != null && AnytimeWearStore.matched(context, serial) &&
                AnytimeWearStore.hash(qr.rawQr) == context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).getString("anytime_wear_qr_hash_$serial", null))
            .put("device_prefix", family.prefix)
            .put("active_references", tk.glucodata.CalibrationAccess.activeReferencesSince(serial, startMs))
            .put("family", family.family.name).put("qr_format", qr?.format?.name ?: "DEFAULT")
            .put("k", qr?.takeIf { it.hasAlgorithmCalibration }?.k ?: JSONObject.NULL)
            .put("r", qr?.takeIf { it.hasAlgorithmCalibration }?.r ?: JSONObject.NULL)
            .put("effective_mk4_k0", if (family.family == AnytimeConstants.Family.CT4) AnytimeAlgorithm.effectiveModelK0(qr) else JSONObject.NULL)
            .put("effective_linear_k", qr?.takeIf { it.hasAlgorithmCalibration }?.k ?: 0.30f)
            .put("effective_linear_r", qr?.takeIf { it.hasAlgorithmCalibration }?.r ?: 50f)
            .put("voltage_mode", qr?.voltageFlag ?: 0)
            .put("uses_default_parameters", qr?.hasAlgorithmCalibration != true)
            .put("manual_calibration_fingerprint", calibrationFingerprint.toString())
            .put("reference_bg_mgdl_times10", referenceValue).put("reference_glucose_id", referenceIndex)
        return CgmAcquisitionContext("anytime", address?.uppercase() ?: "registered:${record?.sensorId ?: serial}",
            if (address != null) "transmitter_ble_address" else "registered_source", aliases,
            if (verified && startMs > 0) AnytimeWearStore.session(context, serial) else null,
            startMs.takeIf { verified && it > 0 }, qr?.rawQr, qr?.format?.name,
            AnytimeWearStore.qrAt(context, serial).takeIf { it > 0 }, algorithm, parameters)
    }

    fun encode(record: AnytimeRawRecord) = with(record) {
        "${ibNa.toRawBits()},${iwNa.toRawBits()},${temperatureC.toRawBits()}"
    }

    fun rawFingerprint(index: Int, iw: Float, ib: Float, temperature: Float): String =
        CgmProvenanceStore.digest("$index:${iw.toRawBits()}:${ib.toRawBits()}:${temperature.toRawBits()}")
}
