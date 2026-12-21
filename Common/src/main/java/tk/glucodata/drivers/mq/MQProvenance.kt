package tk.glucodata.drivers.mq

import android.content.Context
import org.json.JSONObject
import tk.glucodata.CgmAcquisitionContext
import tk.glucodata.CgmLiveInput
import tk.glucodata.CgmProvenanceStore
import kotlin.math.abs

/** A QR lookup supplies parameters. Only a confirmed protocol cycle changes the wear. */
internal object MQProvenance {
    fun fingerprint(index: Int, current: Int) = CgmProvenanceStore.digest("mq:$index:$current")

    fun input(context: Context, serial: String, start: Long, time: Long, result: MQAlgorithm.Result,
        algorithm: Int, packages: Int, multiplier: Float, sensitivity: Float, revision: Boolean,
        initMinutes: Double, previous: Double, seedK: Double, seedB: Double, reference: Double): CgmLiveInput? {
        val record = MQRegistry.findRecord(context, serial)
        if (record?.isFollower == true) return null
        val key = MQVendorIdentity.mac(record?.address) ?: MQVendorIdentity.bleId(record?.displayName)
        val packet = result.packetIndex
        val interval = MQConstants.DEFAULT_READING_INTERVAL_MINUTES * 60_000L
        val origin = MQSessionTiming.estimateStartMs(time, packet, MQConstants.DEFAULT_READING_INTERVAL_MINUTES)
        val verified = start > 0 && origin != null && abs(start - origin) <= 2 * interval &&
            time >= start && time - start <= MQProfileResolver.resolve().ratedLifetimeMs()
        val wear = if (verified) MQWearRecovery.verifiedWear(context,serial,start) else null
        if (wear != null) tk.glucodata.WearCalibrationBoundary.begin(context, serial, MQWearRecovery.confirmedStart(context,serial))
        val qr = if (wear != null) MQRegistry.appliedQr(context, serial, sensitivity) else null
        val config = JSONObject().put("algorithm_revision", "mq-v1").put("algorithm_version", algorithm)
            .put("packages", packages).put("multiplier", multiplier).put("sensitivity", sensitivity)
            .put("k", result.kValue).put("b", result.bValue)
            .put("parameter_source", when {
                reference > 0 && revision -> "local_reference"
                qr != null -> "vendor_qr_seed"
                else -> "runtime_coefficients"
            }).put("qr_ownership_confirmed", false)
        val acquisition = CgmAcquisitionContext("mq", key ?: "registered:$serial",
            if (key == null) "registered_source" else "transmitter_identity", setOfNotNull(serial, record?.sensorId),
            wear, wear?.let { MQWearRecovery.confirmedStart(context,serial) }, qr, qr?.let { "VENDOR_SEED" }, MQRegistry.qrEnteredAt(context, serial),
            "GLUTEC", config)
        val payload = JSONObject().put("current", result.sampleCurrent.toInt()).put("init", initMinutes)
            .put("state_hash", CgmProvenanceStore.digest("$packet:$initMinutes:$previous"))
            .put("previous", previous).put("seed_k", seedK).put("seed_b", seedB).put("reference", reference)
        return CgmLiveInput(acquisition, time / 1000 * 1000, packet, fingerprint(packet, result.sampleCurrent.toInt()),
            payload.toString(), revision && wear != null)
    }
}
