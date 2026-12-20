package tk.glucodata.drivers.aidex

import org.json.JSONObject
import tk.glucodata.CgmAcquisitionContext
import tk.glucodata.CgmLiveInput
import tk.glucodata.CgmProvenanceStore
import java.util.UUID

/** The firmware supplies glucose and session start, never a recoverable local K/R model. */
internal object AiDexProvenance {
    fun session(serial: String, start: Long, firmware: String): CgmAcquisitionContext? {
        if (start <= 0 || serial.isBlank()) return null
        val key = AiDexSerialIdentity.bareSerial(serial)
        val id = UUID.nameUUIDFromBytes("aidex/$key/$start".toByteArray()).toString()
        return CgmAcquisitionContext("aidex", key, "device_serial", setOf(serial, "X-$key"),
            id, start, null, null, null, "FIRMWARE", JSONObject()
                .put("parameter_source", "firmware_parameters_unknown")
                .put("firmware_version", firmware.takeIf { it.isNotBlank() } ?: JSONObject.NULL)
                .put("algorithm_revision", "aidex-device-output-v1"))
    }

    fun frame(acquisition: CgmAcquisitionContext?, time: Long): CgmLiveInput? {
        val start = acquisition?.wearStartMs ?: return null
        val elapsed = time - start
        if (elapsed < 0 || elapsed % 60_000 != 0L || elapsed / 60_000 > 65535) return null
        val offset = (elapsed / 60_000).toInt()
        return CgmLiveInput(acquisition, time, offset, CgmProvenanceStore.digest("aidex:$start:$offset"))
    }
}
