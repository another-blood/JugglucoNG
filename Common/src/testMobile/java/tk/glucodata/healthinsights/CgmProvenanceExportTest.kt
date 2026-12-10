package tk.glucodata.healthinsights

import android.app.Application
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tk.glucodata.*
import tk.glucodata.data.CgmHistoryProvenance
import tk.glucodata.data.HistoryReading
import java.nio.file.Files
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, manifest = Config.NONE)
class CgmProvenanceExportTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val start = 1_790_000_000_000L
    private val serial = "ANY:AABBCCDDEEFF"
    private fun acquisition(qr: String? = "private-factory-QR-A", k: Double = 1.19) = CgmAcquisitionContext("anytime",
        "AA:BB:CC:DD:EE:FF", "transmitter_ble_address", setOf(serial), "wear-a", start,
        qr, qr?.let { "FACTORY" }, start, "MODEL-v1", JSONObject().put("effective_k0", k))
    private fun document(): JSONObject {
        val row = HealthCanonical.base("test-record", "blood_glucose", HealthCanonical.time(Instant.ofEpochMilli(start + 60_000),
            Instant.ofEpochMilli(start + 60_000), null), "juggluco", Instant.now())
        row.getJSONObject("attributes").put("channel_provenance", HealthGlucoseAudit.channelContract(
            HealthConnectSources.Source(serial, "source", "Yuwell", "CT4")))
        return row
    }

    private fun assertPackagedSourceSchemaAccepts(row: JSONObject) {
        val schema = context.assets.open("health-insights/record.schema.json").bufferedReader().use { JSONObject(it.readText()) }
            .getJSONObject("properties").getJSONObject("source")
        assertFalse(schema.getBoolean("additionalProperties"))
        val fields = schema.getJSONObject("properties")
        val source = row.getJSONObject("source")
        source.keys().forEach { key ->
            assertTrue("APK schema must declare emitted source field $key", fields.has(key))
            val field = fields.getJSONObject(key)
            if (field.has("enum")) {
                val choices = field.getJSONArray("enum")
                assertTrue("APK schema enum must accept $key", (0 until choices.length()).any { choices.get(it) == source.get(key) })
                return@forEach
            }
            val type = field.get("type")
            val expected = if (source.isNull(key)) "null" else "string"
            assertTrue("APK source type must accept $key=$expected", if (type is String) type == expected
                else (type as org.json.JSONArray).toString().contains("\"$expected\""))
        }
    }

    @Test fun legacyHistoryCannotGainTodaysWearOrQrEvenIfItsTimeFallsInsideThatWear() {
        val aliases = HealthInsightStore(context)
        try {
            CgmProvenance.store(context).capture(acquisition(), listOf(CgmAcquiredSample(start + 60_000, 1, "raw", 100f, 90f)))
            val legacy = HistoryReading(timestamp = start + 60_000, sensorSerial = serial, value = 100f, rawValue = 90f, rate = null)
            val document = document(); CgmProvenanceExport(context, aliases).annotate(document, legacy)
            val source = document.getJSONObject("source")
            for (field in listOf("device_alias", "wear_session_alias", "probe_qr_alias", "parameter_version_alias", "sample_alias")) assertTrue(source.isNull(field))
            assertTrue(document.getJSONObject("attributes").getJSONObject("channel_provenance").isNull("historical_calibration_parameters"))
            assertEquals(start + 60_000, document.getJSONObject("time").getLong("start_epoch_ms"))
        } finally { aliases.close(); CgmProvenance.close(context) }
    }

    @Test fun oldVersionIsExportedByReferenceAfterQrChangesEvenWhenItsValueIsIdentical() {
        val aliases = HealthInsightStore(context); val folder = Files.createTempDirectory("cgm-catalog").toFile()
        try {
            val store = CgmProvenance.store(context)
            val first = store.capture(acquisition(), listOf(CgmAcquiredSample(start + 60_000, 1, "raw", 100f, 90f))).values.single()
            val saved = CgmHistoryProvenance.row(serial, CgmComputedReading(start + 60_000, 100f, 90f, binding = first))
            store.capture(acquisition("private-factory-QR-B", 1.25), listOf(CgmAcquiredSample(start + 60_000, 1, "raw", 100f, 90f, true)))
            val exporter = CgmProvenanceExport(context, aliases); val row = document()
            exporter.annotate(row, saved); assertPackagedSourceSchemaAccepts(row); exporter.writeCatalog(folder)
            val source = row.getJSONObject("source")
            assertEquals(aliases.alias("juggluco", "parameter_version", first.parameterVersionId!!), source.getString("parameter_version_alias"))
            assertEquals(1.19, row.getJSONObject("attributes").getJSONObject("channel_provenance")
                .getJSONObject("historical_calibration_parameters").getDouble("effective_k0"), 0.0)
            val parameters = JSONObject(folder.resolve("cgm-parameter-versions.jsonl").readText().trim())
            val wear = JSONObject(folder.resolve("cgm-wears.jsonl").readText().trim())
            val qr = JSONObject(folder.resolve("cgm-probe-qrs.jsonl").readText().trim())
            val device = JSONObject(folder.resolve("cgm-devices.jsonl").readText().trim())
            assertEquals(source.getString("parameter_version_alias"), parameters.getString("parameter_version_alias"))
            assertEquals(parameters.getString("wear_session_alias"), wear.getString("wear_session_alias"))
            assertEquals(parameters.getString("probe_qr_alias"), qr.getString("probe_qr_alias"))
            assertEquals(wear.getString("device_alias"), device.getString("device_alias"))
            val catalog = folder.listFiles()!!.joinToString("\n") { it.readText() }
            assertFalse(catalog.contains("private-factory-QR")); assertFalse(catalog.contains("AA:BB:CC:DD:EE:FF"))
            assertEquals(1, folder.resolve("cgm-parameter-versions.jsonl").readLines().size)
        } finally { folder.deleteRecursively(); aliases.close(); CgmProvenance.close(context) }
    }

    @Test fun confirmedDefaultParametersHaveAKnownVersionAndNoPretendFactoryQr() {
        val aliases = HealthInsightStore(context)
        try {
            val binding = CgmProvenance.store(context).capture(acquisition(null, 1.13),
                listOf(CgmAcquiredSample(start + 60_000, 1, "raw", 100f, 90f))).values.single()
            val row = document()
            CgmProvenanceExport(context, aliases).annotate(row, CgmHistoryProvenance.row(serial,
                CgmComputedReading(start + 60_000, 100f, 90f, binding = binding)))
            assertFalse(row.getJSONObject("source").isNull("parameter_version_alias"))
            assertTrue(row.getJSONObject("source").isNull("probe_qr_alias"))
            assertPackagedSourceSchemaAccepts(row)
            assertEquals("explicit_sample_binding", row.getJSONObject("attributes").getString("cgm_provenance_status"))
            assertFalse(row.getJSONObject("quality").getJSONArray("flags").toString().contains("historical_algorithm_configuration_unknown"))
        } finally { aliases.close(); CgmProvenance.close(context) }
    }

    @Test fun missingCatalogAfterAnImportRemainsUnknownInsteadOfUsingCurrentSettings() {
        val aliases = HealthInsightStore(context)
        try {
            val missing = HistoryReading(timestamp = start + 60_000, sensorSerial = serial, value = 100f, rawValue = 90f,
                rate = null, cgmDeviceId = "missing-device", wearSessionId = "missing-wear", parameterVersionId = "missing-version")
            val row = document(); CgmProvenanceExport(context, aliases).annotate(row, missing)
            assertTrue(row.getJSONObject("source").isNull("parameter_version_alias"))
            assertTrue(row.getJSONObject("source").isNull("wear_session_alias"))
            assertEquals("unknown_legacy_or_unavailable", row.getJSONObject("attributes").getString("cgm_provenance_status"))
        } finally { aliases.close(); CgmProvenance.close(context) }
    }
}
