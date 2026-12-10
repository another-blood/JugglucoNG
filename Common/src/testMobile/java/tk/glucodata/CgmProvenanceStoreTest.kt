package tk.glucodata

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, manifest = Config.NONE)
class CgmProvenanceStoreTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val start = 1_790_000_000_000L
    private fun acquisition(wear: String = "wear-a", qr: String? = "factory-a", family: String = "anytime",
        coefficient: Double = 1.19, startMs: Long = start) = CgmAcquisitionContext(family, "AA:BB:CC:DD:EE:FF",
        "transmitter_ble_address", setOf("$family:transmitter", "$family:alias"), wear, startMs,
        qr, qr?.let { "FACTORY" }, startMs + 10_000, "MODEL:v1", JSONObject().put("k0", coefficient))
    private fun sample(time: Long = start + 60_000, value: Float = 100f, rewrite: Boolean = false) =
        CgmAcquiredSample(time, 1, "raw-fingerprint-1", value, 90f, rewrite)
    private fun database() = CgmProvenanceStore(context, "provenance-test-${UUID.randomUUID()}.db")

    @Test fun twoWearsKeepOneDeviceAndNeverReuseThePreviousParameterVersion() {
        for (family in listOf("anytime", "sibionics")) database().use { store ->
            val first = store.capture(acquisition(family = family), listOf(sample())).values.single()
            val laterStart = start + 15 * 86400_000L
            val second = store.capture(acquisition("wear-b", "factory-b", family, startMs = laterStart),
                listOf(sample(laterStart + 60_000))).values.single()
            assertEquals(first.deviceId, second.deviceId)
            assertNotEquals(first.wearId, second.wearId)
            assertNotEquals(first.qrId, second.qrId)
            assertNotEquals(first.parameterVersionId, second.parameterVersionId)
            assertEquals(first, store.binding("$family:alias", start + 60_000, 100f, 90f))
            assertEquals(laterStart, store.entity("wears", first.wearId)!!.getLong("end_ms"))
        }
    }

    @Test fun correctingQrOnlyChangesFutureSamplesUntilExplicitSameWearRecompute() = database().use { store ->
        val first = store.capture(acquisition(), listOf(sample())).values.single()
        val newConfig = acquisition(qr = "factory-corrected", coefficient = 1.23)
        val future = store.capture(newConfig, listOf(sample(start + 120_000).copy(index = 2, rawFingerprint = "raw-2"))).values.single()
        assertEquals(first.wearId, future.wearId)
        assertNotEquals(first.parameterVersionId, future.parameterVersionId)
        assertEquals(first, store.binding("anytime:alias", start + 60_000, 100f, 90f))
        assertTrue(store.hasForeignWear("anytime:alias", "different-wear", listOf(start + 60_000)))
        assertFalse(store.hasForeignWear("anytime:alias", first.wearId!!, listOf(start + 60_000)))
        assertTrue(store.capture(newConfig, listOf(sample(value = 110f))).isEmpty())
        val corrected = store.capture(newConfig, listOf(sample(value = 110f, rewrite = true))).values.single()
        assertEquals(first.sampleId, corrected.sampleId)
        assertEquals(future.parameterVersionId, corrected.parameterVersionId)
        assertEquals(start + 60_000, store.entity("samples", corrected.sampleId)!!.getLong("timestamp_ms"))
        store.readableDatabase.rawQuery("SELECT parameter_id,value_mgdl FROM sample_revisions", null).use {
            assertTrue(it.moveToFirst()); assertEquals(first.parameterVersionId, it.getString(0)); assertEquals(100f, it.getFloat(1))
            assertEquals(1, it.count)
        }
        store.capture(newConfig, listOf(sample(value = 110f, rewrite = true)))
        store.readableDatabase.rawQuery("SELECT COUNT(*) FROM sample_revisions", null).use { it.moveToFirst(); assertEquals(1, it.getInt(0)) }
    }

    @Test fun differentWearOrRawInputsCannotStealAnExistingSample() = database().use { store ->
        val first = store.capture(acquisition(), listOf(sample())).values.single()
        assertTrue(store.capture(acquisition("wear-b", "factory-b", startMs = start - 10_000), listOf(sample(value = 200f, rewrite = true))).isEmpty())
        assertTrue(store.capture(acquisition(), listOf(sample(rewrite = true).copy(rawFingerprint = "different-original-input"))).isEmpty())
        assertEquals(first, store.binding("anytime:alias", start + 60_000, 100f, 90f))
    }

    @Test fun unknownWearDoesNotAcquireTodaysQrOrParametersAndCanOnlyBeBoundAfterProof() = database().use { store ->
        val unknown = acquisition().copy(driverWearId = null, wearStartMs = null)
        assertTrue(store.capture(unknown, listOf(sample())).isEmpty())
        val saved = store.binding("anytime:alias", start + 60_000)!!
        assertNull(saved.wearId); assertNull(saved.parameterVersionId); assertNull(saved.qrId)
        val proved = store.capture(acquisition(), listOf(sample())).values.single()
        assertEquals(saved.sampleId, proved.sampleId)
        assertNotNull(proved.parameterVersionId)
    }

    @Test fun futureWearCannotConsumeAnEarlierSampleAndSameFactoryQrStillHasSeparateWearVersions() = database().use { store ->
        val first = store.capture(acquisition(), listOf(sample())).values.single()
        val next = start + 15 * 86400_000L
        assertTrue(store.capture(acquisition("wear-b", startMs = next), listOf(sample())).isEmpty())
        val second = store.capture(acquisition("wear-b", startMs = next), listOf(sample(next + 60_000))).values.single()
        assertEquals(first.qrId, second.qrId)
        assertNotEquals(first.parameterVersionId, second.parameterVersionId)
    }

    @Test fun immutableCatalogAndForeignKeysRejectWrongWearVersionAndTimestampEdits() = database().use { store ->
        val first = store.capture(acquisition(), listOf(sample())).values.single()
        val second = store.capture(acquisition("wear-b", startMs = start + 86400_000),
            listOf(sample(start + 86460_000))).values.single()
        fun denied(sql: String, vararg arguments: Any) {
            try { store.writableDatabase.execSQL(sql, arguments); fail("must reject: $sql") }
            catch (_: SQLiteConstraintException) { }
        }
        denied("UPDATE samples SET timestamp_ms=timestamp_ms+3600000 WHERE id=?", first.sampleId)
        denied("UPDATE parameter_versions SET parameters_json='{}' WHERE id=?", first.parameterVersionId!!)
        denied("UPDATE samples SET wear_id=? WHERE id=?", second.wearId!!, first.sampleId)
        denied("UPDATE samples SET parameter_id=? WHERE id=?", second.parameterVersionId!!, first.sampleId)
        assertEquals(first, store.binding("anytime:alias", start + 60_000, 100f, 90f))
    }

    @Test fun appRestartRetainsAllBindingsWithoutReadingCurrentQrSettings() {
        val name = "restart-${UUID.randomUUID()}.db"
        val binding = CgmProvenanceStore(context, name).use { it.capture(acquisition(), listOf(sample())).values.single() }
        CgmProvenanceStore(context, name).use { store ->
            assertEquals(binding, store.binding("anytime:alias", start + 60_000, 100f, 90f))
            assertEquals(1.19, JSONObject(store.entity("parameter_versions", binding.parameterVersionId)!!.getString("parameters_json")).getDouble("k0"), 0.0)
        }
    }

    @Test fun learningTheRealTransmitterIdentityRetainsTheSameDeviceAndWear() = database().use { store ->
        val provisional = acquisition().copy(deviceKey = "registered:anytime:transmitter", identityBasis = "registered_source")
        val first = store.capture(provisional, listOf(sample())).values.single()
        val learned = store.capture(acquisition(), listOf(sample(start + 120_000).copy(index = 2, rawFingerprint = "raw-2"))).values.single()
        assertEquals(first.deviceId, learned.deviceId); assertEquals(first.wearId, learned.wearId)
        assertEquals("transmitter_ble_address", store.entity("devices", first.deviceId)!!.getString("identity_basis"))
    }

    @Test fun aLargeHistoryPageIsBatchedAndDuplicateReceptionKeepsSampleIdsAndEpochs() = database().use { store ->
        val page = (0 until 1500).map { n -> CgmAcquiredSample(start + n * 60_000L, n, "raw-$n", 100f + n % 10, 90f) }
        val began = System.nanoTime()
        val first = store.capture(acquisition(), page)
        val duplicate = store.capture(acquisition(), page)
        assertEquals(1500, first.size); assertEquals(first, duplicate)
        store.readableDatabase.rawQuery("SELECT COUNT(*),MIN(timestamp_ms),MAX(timestamp_ms) FROM samples", null).use {
            it.moveToFirst(); assertEquals(1500, it.getInt(0)); assertEquals(start, it.getLong(1)); assertEquals(page.last().timestampMs, it.getLong(2))
        }
        println("Offline SQLite capture plus duplicate page: 1500 samples in ${(System.nanoTime() - began) / 1_000_000} ms; not a phone BLE timing guarantee")
    }

    @Test fun twoCgmFamiliesOnTheSameTimestampRemainSeparate() = database().use { store ->
        val anytime = store.capture(acquisition(), listOf(sample())).values.single()
        val sibionics = store.capture(acquisition("sibionics-wear", family = "sibionics"), listOf(sample(value = 200f))).values.single()
        assertNotEquals(anytime.deviceId, sibionics.deviceId); assertNotEquals(anytime.sampleId, sibionics.sampleId)
        assertEquals(anytime, store.binding("anytime:alias", start + 60_000, 100f, 90f))
        assertEquals(sibionics, store.binding("sibionics:alias", start + 60_000, 200f, 90f))
    }
}
