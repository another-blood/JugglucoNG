package tk.glucodata.drivers.sibionics

import android.content.Context
import org.json.JSONObject
import tk.glucodata.CgmAcquisitionContext
import tk.glucodata.CgmProvenanceStore

internal object SibionicsProvenance {
    fun context(context: Context, serial: String, startMs: Long, verified: Boolean,
        variant: SibionicsConstants.Variant, probeCode: String?, sensitivity: Float,
        manual: Boolean, selection: SibionicsAlgorithmSelection, calibrationFingerprint: Long, runtimeShortCode: String? = null): CgmAcquisitionContext {
        val record = SibionicsRegistry.findRecord(context, serial)
        val address = record?.address?.takeIf(String::isNotBlank)
        val transmitter = record?.bleName?.takeIf { SibionicsConstants.isSibionics2TransmitterName(it) }
        val aliases = setOfNotNull(serial, record?.sensorId, record?.bleName?.takeIf { SibionicsConstants.isSibionics2TransmitterName(it) }, record?.legacyNativeName)
            .filter(String::isNotBlank).toSet()
        val short = runtimeShortCode ?: record?.shortCode
        val legacy = SibionicsSensitivity.tryDecode(short).takeUnless { short == variant.fallbackShortCode ||
            SibionicsRegistry.legacyProbeCalibrationInvalidated(context, serial) }
        val factory = SibionicsProbeCalibration.sensitivity(probeCode)
        val confirmedAt = SibionicsRegistry.probeStatusSnapshot(context, serial)?.confirmedAtMs ?: 0L
        return CgmAcquisitionContext("sibionics", transmitter ?: address?.uppercase() ?: "registered:${record?.sensorId ?: serial}",
            if (transmitter != null) "transmitter_ble_name" else if (address != null) "transmitter_ble_address" else "registered_source",
            aliases, if (verified && startMs > 0) SibionicsRegistry.wearSessionId(context, serial) else null,
            startMs.takeIf { verified && it > 0 }, probeCode,
            probeCode?.let { if (it.length == 14) "FACTORY_PROBE" else "GS1_SERIAL" },
            confirmedAt.takeIf { it > 0 },
            "${if (variant.usesV116AAlgorithm) "V116A" else "V115G"}:${selection.name}",
            JSONObject().put("algorithm_revision",
                if (selection.model == SibionicsCustomAlgorithmModel.ADAPTIVE_V2) "sibionics-adaptive-v2-precision-v1"
                else "sibionics-rebuild-v6").put("variant", variant.name)
                .put("active_references", tk.glucodata.CalibrationAccess.activeReferencesSince(serial, startMs))
                .put("effective_initial_sensitivity", sensitivity).put("manual_override", manual)
                .put("factory_sensitivity", SibionicsProbeCalibration.sensitivity(probeCode) ?: JSONObject.NULL)
                .put("uses_default_parameters", !manual && factory == null && legacy == null)
                .put("parameter_source", when { manual -> "manual_override"; factory != null -> "probe_qr"; legacy != null -> "legacy_short_code"; else -> "default" })
                .put("legacy_short_code_sensitivity", legacy ?: JSONObject.NULL)
                .put("qr_ownership_confirmed", probeCode != null && confirmedAt > 0 && !SibionicsRegistry.probeChanged(context, serial))
                .put("manual_calibration_fingerprint", calibrationFingerprint.toString()))
    }

    fun encode(source: SibionicsSourceSample) = with(source) {
        "${rawMmol.toRawBits()},${temperatureC.toRawBits()},${impedance.toRawBits()},$variantId"
    }

    fun rawFingerprint(sample: SibionicsSourceSample): String = CgmProvenanceStore.digest(
        "${sample.index}:${sample.variantId}:${sample.rawMmol.toRawBits()}:${sample.temperatureC.toRawBits()}:${sample.impedance.toRawBits()}")
}
