package tk.glucodata

import android.app.Application
import androidx.health.connect.client.records.BloodGlucoseRecord
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.BloodGlucose
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, manifest = Config.NONE)
class HealthConnectSourcesTest {
    private val context get() = RuntimeEnvironment.getApplication()
    @Before fun reset() { context.deleteDatabase("health-connect-sources.db") }
    private fun record(alias: String, time: Long) = BloodGlucoseRecord(Instant.ofEpochMilli(time), null,
        Metadata.unknownRecordingMethod("juggluco-ng:glucose:$alias:${time / 1000}", 1), BloodGlucose.milligramsPerDeciliter(200.0), 1, 0, 0)

    @Test fun reusableCgmIndexUsesStoredSampleBindingsAndNeverTodaysWearClock() {
        val serial = "ANY:AABBCCDDEEFF"
        val record = record(serial, 110_000)
        val stored = tk.glucodata.data.HistoryReading(timestamp = 110_000, sensorSerial = serial,
            value = 200f, rawValue = 190f, rate = null, cgmDeviceId = "device-a", wearSessionId = "actual-wear-a",
            parameterVersionId = "version-a", cgmSampleId = "sample-a")
        val store = HealthConnectSources(context) { _, rows -> HealthConnectSources.explicitWearBindings(rows, listOf(stored)) }
        val source = store.register(serial, manufacturer = "Yuwell", model = "CT4")
        store.observeWear(source, 100_000, "legacy-time-candidate")
        store.index(source, listOf(record), true)
        assertEquals("actual-wear-a", store.lookup(record.metadata.clientRecordId!!)!!.wearId)
        assertEquals("explicit_sample", store.lookup(record.metadata.clientRecordId!!)!!.wearBasis)
        store.observeWear(source, 105_000, "newer-time-candidate")
        store.index(source, listOf(record), false)
        assertEquals("actual-wear-a", store.lookup(record.metadata.clientRecordId!!)!!.wearId)
        assertEquals(110_000L, store.lookup(record.metadata.clientRecordId!!)!!.epochMs)
        assertTrue(HealthConnectSources.explicitWearBindings(listOf(record), listOf(stored.copy(wearSessionId = null))).isEmpty())
        assertTrue(HealthConnectSources.explicitWearBindings(listOf(record), listOf(stored.copy(value = 201f))).isEmpty())
        assertTrue(HealthConnectSources.explicitWearBindings(listOf(record), listOf(stored, stored.copy(sensorSerial = "old-alias"))).isEmpty())
        store.close()
    }

    @Test fun v1SourceIndexMigrationRetainsLegacyIdsEpochsAndCandidateMetadataButDoesNotClaimProbeOwnership() {
        val file = context.getDatabasePath("health-connect-sources.db"); file.parentFile!!.mkdirs()
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("CREATE TABLE sources(serial TEXT PRIMARY KEY, uid TEXT NOT NULL UNIQUE, manufacturer TEXT, model TEXT, published TEXT)")
            db.execSQL("CREATE TABLE aliases(alias TEXT PRIMARY KEY, serial TEXT NOT NULL)")
            db.execSQL("CREATE TABLE wears(id TEXT PRIMARY KEY, serial TEXT NOT NULL, start_ms INTEGER NOT NULL)")
            db.execSQL("CREATE TABLE records(record_id TEXT PRIMARY KEY, serial TEXT NOT NULL, wear_id TEXT, epoch_ms INTEGER NOT NULL, uploaded INTEGER NOT NULL DEFAULT 0, health_id TEXT)")
            db.execSQL("INSERT INTO sources VALUES('tx','original-source-id','Sibionics','GS1-P2',NULL)")
            db.execSQL("INSERT INTO aliases VALUES('tx','tx')")
            db.execSQL("INSERT INTO wears VALUES('candidate-wear','tx',100000)")
            db.execSQL("INSERT INTO records VALUES('original-record-id','tx','candidate-wear',110321,1,'original-health-id')")
            db.version = 1
        }
        HealthConnectSources(context).use { store ->
            val original = store.lookup("original-health-id")!!
            assertEquals("original-record-id", original.recordId); assertEquals("original-source-id", original.source.uid)
            assertEquals(110_321L, original.epochMs); assertTrue(original.uploaded); assertNull(original.wearId)
            assertEquals("candidate-wear", store.wearAt("tx", 110_321L))
            assertEquals("legacy_time_index", original.wearBasis)
        }
    }

    @Test fun orderReconnectAndMainSelectionCannotChangeSourceIds() {
        var store = HealthConnectSources(context)
        val a = store.register("tx-a", manufacturer = "Yuwell", model = "CT4")
        val b = store.register("tx-b", manufacturer = "Sibionics", model = "GS1-P2")
        assertNotEquals(a.uid, b.uid)
        store.close(); store = HealthConnectSources(context)
        assertEquals(b, store.register("tx-b"))
        assertEquals(a, store.register("tx-a"))
        assertEquals(a, store.find(a.shortId)); assertEquals(b, store.find(b.uid))
        assertEquals("Yuwell", a.device.manufacturer)
        assertEquals("CT4 · ${a.shortId}", a.device.model)
        store.close()
    }
    @Test fun reusableTransmitterKeepsIdentityButDifferentWearsAndOldRecordsRemainDistinct() {
        var store = HealthConnectSources(context)
        val source = store.register("tx")
        store.observeWear(source, 100_000, "wear-a")
        val old = record("tx", 110_000)
        store.index(source, listOf(old), true)
        store.observeWear(source, 300_000, "wear-b")
        val fresh = record("tx", 310_000)
        store.index(source, listOf(fresh, old), false)
        assertEquals("wear-a", store.lookup(old.metadata.clientRecordId!!)!!.wearId)
        assertEquals("wear-b", store.lookup(fresh.metadata.clientRecordId!!)!!.wearId)
        assertNull(store.wearAt("tx", 10_000))
        store.close(); store = HealthConnectSources(context)
        assertEquals(source.uid, store.register("tx").uid)
        assertEquals("wear-a", store.lookup(old.metadata.clientRecordId!!)!!.wearId)
        store.close()
    }
    @Test fun sameTimeReadingsMapToTheirOwnSensorAndFailedUploadIsNotMarkedDone() {
        val store = HealthConnectSources(context)
        val a = store.register("a"); val b = store.register("b")
        val ra = record("a", 110_000); val rb = record("b", 110_000)
        store.index(a, listOf(ra), false); store.index(b, listOf(rb), true)
        assertEquals(a.uid, store.find(ra.metadata.clientRecordId!!)!!.uid)
        assertEquals(b.uid, store.find(rb.metadata.clientRecordId!!)!!.uid)
        assertFalse(store.lookup(ra.metadata.clientRecordId!!)!!.uploaded)
        store.index(a, listOf(ra), true)
        assertTrue(store.lookup(ra.metadata.clientRecordId!!)!!.uploaded)
        assertEquals(110_000L, store.lookup(ra.metadata.clientRecordId!!)!!.epochMs)
        store.close()
    }
    @Test fun metadataReplayRequiresCompletionAndUnknownDataDoesNotEraseKnownDevice() {
        val store = HealthConnectSources(context)
        val unknown = store.register("tx")
        assertTrue(store.needsReplay(unknown))
        store.markPublished(unknown); assertFalse(store.needsReplay(unknown))
        val known = store.register("tx", manufacturer = "Yuwell", model = "CT4")
        assertEquals(unknown.uid, known.uid); assertTrue(store.needsReplay(known))
        store.markPublished(known); assertFalse(store.needsReplay(store.register("tx")))
        store.close()
    }
    @Test fun learningCanonicalAliasRetainsIdentityAndLegacyRecordId() {
        val store = HealthConnectSources(context)
        val short = store.register("short")
        val row = record("short", 110_000)
        store.index(short, listOf(row), true)
        val full = store.register("canonical", alias = "short", manufacturer = "Yuwell")
        assertEquals(short.uid, full.uid)
        assertEquals("canonical", store.lookup(row.metadata.clientRecordId!!)!!.source.serial)
        assertEquals(full, store.find(row.metadata.clientRecordId!!))
        assertEquals(1, store.all().size)
        store.close()
    }
    @Test fun clockRefinementAndParameterUpdatesDoNotCreateAnotherWear() {
        val store = HealthConnectSources(context)
        val source = store.register("tx")
        store.observeWear(source, 100_000)
        val first = store.wearAt("tx", 200_000)
        store.observeWear(source, 110_000)
        val parametersUpdated = store.register("tx", model = "GS1-P2")
        assertEquals(first, store.wearAt(parametersUpdated.serial, 200_000))
        assertEquals(source.uid, parametersUpdated.uid)
        store.close()
    }
    @Test fun providerRecordIdsResolveAndSurviveRetriesButMalformedResponsesAreNotGuessed() {
        val store = HealthConnectSources(context)
        val source = store.register("tx")
        val first = record("tx", 110_000); val second = record("tx", 120_000)
        store.index(source, listOf(first, second), true, listOf("health-uuid-1", "health-uuid-2"))
        assertEquals(first.metadata.clientRecordId, store.lookup("health-uuid-1")!!.recordId)
        assertEquals(120_000L, store.lookup("health-uuid-2")!!.epochMs)
        store.index(source, listOf(first, second), false)
        assertFalse(store.lookup("health-uuid-1")!!.uploaded)
        store.index(source, listOf(first, second), true, listOf("unexpected-single-id"))
        assertNull(store.lookup("unexpected-single-id"))
        assertEquals(source, store.find("health-uuid-1"))
        store.close()
    }
    @Test fun archivedAnytimeClockAloneDoesNotAssignAnUnboundLegacyRecordToAProbe() {
        val id = "ANY:source-archive-test"
        val prefs = context.getSharedPreferences("tk.glucodata_preferences", 0)
        prefs.edit().clear().commit()
        val old = tk.glucodata.drivers.anytime.AnytimeWearStore.session(context, id)
        tk.glucodata.drivers.anytime.AnytimeRegistry.saveTimelineStartAt(context, id, 100_000L)
        val fresh = tk.glucodata.drivers.anytime.AnytimeWearStore.rollover(context, id, false)
        val store = HealthConnectSources(context)
        val source = store.register(id, manufacturer = "Yuwell", model = "CT4")
        val resolved = HealthConnectSources.resolve(context, store, id)
        store.observeDriverWear(context, resolved, 100_000L) // Retained native shell's OLD clock.
        assertEquals(source.uid, resolved.uid)
        assertEquals(old, store.wearAt(id, 110_000L))
        assertNotEquals(fresh, store.wearAt(id, 110_000L))
        val record = record(id, 110_000L)
        store.index(source, listOf(record), false)
        assertNull(store.lookup(record.metadata.clientRecordId!!)!!.wearId)
        assertEquals("unknown", store.lookup(record.metadata.clientRecordId!!)!!.wearBasis)
        assertEquals(110_000L, store.lookup(record.metadata.clientRecordId!!)!!.epochMs)
        assertEquals(0L, tk.glucodata.drivers.anytime.AnytimeRegistry.loadTimelineStartAt(context, id))
        store.close()
    }
}
