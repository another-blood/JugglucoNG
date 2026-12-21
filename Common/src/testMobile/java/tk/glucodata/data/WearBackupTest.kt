package tk.glucodata.data

import android.app.Application
import android.net.Uri
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import tk.glucodata.*
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34],application=Application::class,manifest=Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class WearBackupTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val start = 1700000040000L
    private val serial = "ANY:alpha"
    private fun database() = Room.inMemoryDatabaseBuilder(ctx,HistoryDatabase::class.java).allowMainThreadQueries().build()
    private inline fun <R> HistoryDatabase.use(block: (HistoryDatabase)->R): R = try { block(this) } finally { close() }
    private fun catalog() = CgmProvenanceStore(ctx,UUID.randomUUID().toString())
    private fun acquisition(wear: String="first", at: Long=start, qr: String="qr1") =
        CgmAcquisitionContext("anytime","device-A","transmitter_ble_address",setOf(serial,"alias"),wear,at,
            qr,"FACTORY",at,"MODEL",JSONObject().put("k",1.16))
    private fun raw(at: Long=start+181234, value: Float?=110f, index: Int=1) =
        CgmAcquiredSample(at,index,"fingerprint-$index",value,value?.minus(5),replayInput="test-$index")
    private fun row(store: CgmProvenanceStore,a: CgmAcquisitionContext=acquisition(),r: CgmAcquiredSample=raw()): HistoryReading {
        val binding=store.capture(a,listOf(r)).getValue(r.timestampMs)
        return CgmHistoryProvenance.row(serial,CgmComputedReading(r.timestampMs,r.valueMgdl!!,r.rawMgdl!!,binding=binding))
    }

    @Test fun noSameMinuteLeakAcrossSensorsLanesOrAmbiguousSamples() = catalog().use { store ->
        val a=row(store)
        val b=a.copy(sensorSerial="SIBI:B",timestamp=a.timestamp+1500)
        val frozen=ReadingDisplay(ReadingDisplay.minuteOf(a.timestamp),serial,121f,2,12L,start)
        val display=BackupDisplay(listOf(a,b),listOf(frozen))
        assertEquals(121f,display.sealed(a,0,Long.MAX_VALUE))
        assertNull(display.sealed(a,1,Long.MAX_VALUE))
        assertNull(display.sealed(a,2,a.timestamp))
        assertNull(display.sealed(b,0,Long.MAX_VALUE))
        assertNull(BackupDisplay(listOf(a,a.copy(timestamp=a.timestamp+1)),listOf(frozen)).owner(a))
    }

    @Test fun v3RoundTripPreservesOriginalInputsSeparateFromTheEffectiveVersion() = runBlocking {
        database().use { db -> catalog().use { source ->
            source.capture(acquisition(),listOf(raw(start,null,0)))
            val old=row(source)
            source.capture(acquisition(),listOf(raw(start+500000L,122f,3)))
            val next=row(source,acquisition(qr="qr2"),raw(start+360044,130f,2))
            val effective=old.copy(value=118f,parameterVersionId=next.parameterVersionId,probeQrId=next.probeQrId)
            db.historyDao().insertAll(listOf(effective,next))
            db.wearHistoryDao().log(listOf(WearRevision(wearId="first",sampleId=old.cgmSampleId!!,
                revisedAt=start+400000,oldVersion=old.parameterVersionId!!,newVersion=next.parameterVersionId!!,
                oldValue=110f,newValue=118f,oldRaw=105f,newRaw=105f)))
            val rows=db.historyDao().getReadingsSince(0)
            val snapshot=WearBackup.snapshot(ctx,db,source,rows,0,Long.MAX_VALUE)
            val catalog=WearBackup.parse(JSONObject(snapshot.toString()),rows)
            val display=ReadingDisplay(ReadingDisplay.minuteOf(old.timestamp),serial,113f,0,99,start)
            database().use { dst -> catalog().use { target ->
                val report=WearRestore.merge(dst,target,catalog,rows,emptyList(),listOf(display))
                assertEquals(2,report.added)
                assertEquals(rows,dst.historyDao().getReadingsSince(0))
                assertEquals(listOf(display),dst.readingDisplayDao().getAllSince(0))
                assertEquals(4,target.inputs(old.cgmDeviceId!!,"first").size)
                assertEquals("test-0",target.inputs(old.cgmDeviceId,"first").first().payload)
                assertEquals(old.parameterVersionId,target.binding(serial,old.timestamp)?.parameterVersionId)
                assertEquals(next.parameterVersionId,dst.historyDao().getReadingsSince(0).first().parameterVersionId)
                assertEquals(2,WearRestore.merge(dst,target,catalog,rows,emptyList(),emptyList()).repeated)
                assertEquals(1,dst.wearHistoryDao().revisionCount("first"))
                assertEquals(2,target.versions("first").size)
                assertEquals(1,WearRestore.merge(dst,target,null,listOf(old.copy(value=80f)),emptyList(),emptyList()).conflicts)
                assertEquals(rows,dst.historyDao().getReadingsSince(0))
            } }
            val damaged=JSONObject(snapshot.toString())
            damaged.getJSONArray("parameter_versions").getJSONObject(0).put("parameters_json","{}")
            assertTrue(runCatching { WearBackup.parse(damaged,rows) }.isFailure)
            val limited=WearBackup.snapshot(ctx,db,source,listOf(next),next.timestamp,next.timestamp)
            assertEquals(1,limited.getJSONArray("samples").length())
            assertEquals(1,limited.getJSONArray("replay_inputs").length())
        } }
    }

    @Test fun legacyRowsDoNotAcquireCurrentParametersOrReviveDeletedRecords() = runBlocking {
        database().use { db -> catalog().use { store ->
            val current=row(store)
            db.historyDao().insert(current)
            val before=db.historyDao().getLatestReadingForSensor(serial)!!
            val incoming=HistoryReading(timestamp=current.timestamp,sensorSerial=serial,value=105f,rawValue=100f,rate=null)
            val gone=incoming.copy(timestamp=start)
            val unknown=incoming.copy(timestamp=start+1)
            db.historyDao().insertDeletedReadings(listOf(DeletedHistoryReading(start,serial,start+9)))
            val report=WearRestore.merge(db,store,null,listOf(incoming,gone,unknown),emptyList(),emptyList())
            assertEquals(1,report.deleted)
            assertEquals(1,report.conflicts)
            assertEquals(1,report.unknown)
            assertEquals(before,db.historyDao().getLatestReadingForSensor(serial))
            assertNull(db.historyDao().getReadingsSince(0).first().wearSessionId)
            assertEquals(0,WearRestore.merge(db,store,null,listOf(unknown),emptyList(),emptyList()).added)
        } }
    }

    @Test fun removalResumesAndDoesNotEraseAnotherWearUsingTheSameQr() = runBlocking {
        database().use { db -> catalog().use { store ->
            val first=row(store)
            val secondStart=start+16*86400000L
            val second=row(store,acquisition("next",secondStart),raw(secondStart+180000))
            val unknown=HistoryReading(timestamp=start,sensorSerial=serial,value=80f,rawValue=78f,rate=null)
            db.historyDao().insertAll(listOf(first,second,unknown))
            val group=db.wearHistoryDao().groups().single { it.wear=="first" }
            val backup=WearBackup.parse(WearBackup.snapshot(ctx,db,store,listOf(first),0,Long.MAX_VALUE),listOf(first))
            WearRemoval.erase(ctx,db,store,listOf(serial),group,defer=true)
            assertEquals(1,db.wearHistoryDao().pending().size)
            assertEquals(2,db.historyDao().getCount())
            WearRemoval.drain(ctx,db,store)
            WearRemoval.drain(ctx,db,store)
            assertTrue(db.wearHistoryDao().pending().isEmpty())
            assertNull(store.entity("samples",first.cgmSampleId))
            assertNull(store.entity("parameter_versions",first.parameterVersionId))
            assertNotNull(store.entity("probe_qrs",second.probeQrId))
            assertNotNull(store.entity("samples",second.cgmSampleId))
            assertEquals("next",db.historyDao().getLatestReadingForSensor(serial)?.wearSessionId)
            assertTrue(store.capture(acquisition(),listOf(raw())).isEmpty())
            assertEquals(1,WearRestore.merge(db,store,backup,listOf(first),emptyList(),emptyList()).deleted)
            val active=db.wearHistoryDao().groups().single { it.wear=="next" }
            assertTrue(runCatching { WearRemoval.erase(ctx,db,store,listOf(serial),active) }.isFailure)
            assertEquals(2,db.historyDao().getCount())
            WearRemoval.erase(ctx,db,store,listOf(serial))
            assertNull(store.entity("probe_qrs",second.probeQrId))
            assertEquals(0,db.historyDao().getCount())
        } }
    }

    @Test fun changedAliasAndRepeatedRecoveryResolveOnlyStableDeviceIdentity() = runBlocking {
        database().use { db -> catalog().use { source -> catalog().use { local ->
            val old=row(source)
            val after=start+500000L
            val current=row(local,acquisition("local",after),raw(after+180000))
            db.historyDao().insert(current)
            val backup=WearBackup.parse(WearBackup.snapshot(ctx,db,source,listOf(old),0,Long.MAX_VALUE),listOf(old))
            val result=WearRestore.merge(db,local,backup,listOf(old),emptyList(),emptyList())
            assertEquals(1,result.added)
            assertEquals(current.cgmDeviceId,db.historyDao().getReadingsSince(0).first().cgmDeviceId)
            assertEquals(current.cgmDeviceId,local.entity("wears","first")!!.getString("device_id"))
            assertEquals(after,local.entity("wears","first")!!.getLong("end_ms"))
        } } }
    }

    @Test fun wholeWipeIncludesPreviousAliasesButKeepsUnknownRowsAndNewPointers() = runBlocking {
        database().use { db -> catalog().use { store ->
            val reading=row(store).copy(sensorSerial="alias")
            val legacy=HistoryReading(timestamp=start,sensorSerial="alias",value=85f,rawValue=74f,rate=null)
            db.historyDao().insertAll(listOf(reading,legacy))
            val prefs=ctx.getSharedPreferences("tk.glucodata_preferences",0)
            prefs.edit().putString("anytime_wear_id_old","first").putString("sibionics_wear_id_new","other").commit()
            WearRemoval.erase(ctx,db,store,listOf(serial))
            assertEquals(start,db.historyDao().getReadingsSince(0).single().timestamp)
            assertFalse(prefs.contains("anytime_wear_id_old"))
            assertEquals("other",prefs.getString("sibionics_wear_id_new",null))
            assertNull(store.entity("samples",reading.cgmSampleId))
        } }
    }

    @Test fun equalStartAndLateConflictNeverMoveSamplesOrAuthorizeReplay() {
        catalog().use { store ->
            val original=row(store)
            assertTrue(store.capture(acquisition("ambiguous"),listOf(raw(start+220000))).isEmpty())
            assertTrue(store.hasWindowConflict("first"))
            assertEquals("first",store.binding(serial,original.timestamp)?.wearId)
        }
    }

    @Test fun longRemovalTaskCanBeResumedWithoutFetchingTheWholeColumn() = runBlocking {
        database().use { db -> catalog().use { store ->
            val task=JSONObject("""{"wears":[],"samples":[],"folders":[],"times":[],"whole":false}""")
                .put("padding","a".repeat(2100000))
            db.wearHistoryDao().enqueue(WearCleanup("large",task.toString()))
            WearRemoval.drain(ctx,db,store)
            assertTrue(db.wearHistoryDao().pending().isEmpty())
        } }
    }

    @Test fun overlappingAndGapRowsKeepTheirAnonymousSourceWithEitherSensorSelected() = runBlocking {
        database().use { db -> catalog().use { store ->
            fun reading(offset: Long,id: String) = HistoryReading(timestamp=start+offset,sensorSerial=id,
                value=120f,rawValue=100f,rate=null)
            val known=listOf(reading(0,"A"),reading(180000,"A"),reading(0,"B"),reading(180000,"B"))
            val anonymous=listOf(reading(2000,"unknown"),reading(60000,"imported"),
                reading(120000,HistoryRepository.IMPORTED_SENSOR_SERIAL))
            db.historyDao().insertAll(known)
            assertEquals(3,WearRestore.merge(db,store,null,anonymous,emptyList(),emptyList()).added)
            val original=db.historyDao().getReadingsSince(0)
            for (selected in listOf("A","B")) {
                assertTrue(HistoryDisplayMerge.mergeReadings(original,selected).isNotEmpty())
                assertEquals(3,WearRestore.merge(db,store,null,anonymous,emptyList(),emptyList()).repeated)
                assertEquals(original,db.historyDao().getReadingsSince(0))
            }
            assertEquals(3,original.count { HistoryRepository.isImportedHistorySerial(it.sensorSerial) })
        } }
    }

    // The app caches its Room singletons across Robolectric test methods.
    // Only create/drop this test's isolated in-memory instances. Never touch a real database.
    private val saved = mutableListOf<Pair<java.lang.reflect.Field,Any?>>()
    private val dbs = mutableListOf<androidx.room.RoomDatabase>()
    private fun initContext() {
        val calibration = tk.glucodata.data.calibration.CalibrationDatabase::class.java
        for (db in listOf(database(), Room.inMemoryDatabaseBuilder(ctx,calibration).allowMainThreadQueries().build())) {
            val field=db.javaClass.superclass!!.getDeclaredField("INSTANCE").apply { isAccessible=true }
            saved.add(field to field.get(null))
            field.set(null,db)
            dbs.add(db)
        }
        ctx.getSharedPreferences("wear_calibration_boundaries",0).edit().clear().commit()
        ctx.getSharedPreferences("calibration_prefs",0).edit().putBoolean("calibration_sensor_enablement_migrated",true).commit()
        tk.glucodata.data.calibration.CalibrationManager.init(ctx)
    }
    @After fun releaseDbs() {
        saved.forEach { (f,v) -> f.set(null,v) }
        dbs.forEach { it.close() }
    }
    @Test fun actualGzipHistoryCodecAndPreflight() = runBlocking {
        initContext()
        ctx.getSharedPreferences("calibration_prefs",0).edit().putBoolean("calibration_sensor_enablement_migrated",true).commit()
        tk.glucodata.data.calibration.CalibrationManager.init(ctx)
        val db=HistoryDatabase.getInstance(ctx)
        val store=CgmProvenance.store(ctx)
        val original=row(store)
        val other=row(store,acquisition("other").copy(deviceKey="device-B",aliases=setOf("B")),
            raw(original.timestamp+200,149f)).copy(sensorSerial="B")
        db.historyDao().insertAll(listOf(original,other))
        val display=ReadingDisplay(ReadingDisplay.minuteOf(original.timestamp),serial,128f,0,123,start)
        db.readingDisplayDao().sealAll(listOf(display))
        val file=File(ctx.cacheDir,"roundtrip.gz")
        val uri=Uri.fromFile(file)
        ExportPackageExporter.exportToUri(ctx,uri,ExportPackageExporter.ExportRequest(false,true,false,null)).getOrThrow()
        val root=JSONObject(file.inputStream().use(ExportPackageCodec::readUtf8))
        assertEquals(3,root.getInt("schemaVersion"))
        assertEquals(2,ExportPackageExporter.validateBackupPayload(root).historyReadings)
        val encoded=root.getJSONObject("history").getJSONArray("readings").objects().associateBy { it.getString("sensorSerial") }
        assertEquals(128.0,encoded.getValue(serial).getDouble("calibratedValueMgDl"),0.01)
        assertTrue(encoded.getValue("B").isNull("calibratedValueMgDl"))
        assertEquals(original.cgmSampleId,root.getJSONObject("history").getJSONArray("readings").getJSONObject(0).getString("cgmSampleId"))
        db.historyDao().deleteForSensor(serial)
        db.historyDao().deleteForSensor("B")
        db.readingDisplayDao().deleteForSensors(listOf(serial))
        // Simulate Room not committing after the catalog commit, then a restart.
        HistoryRestoreTask.stage(ctx,3,root.getJSONObject("history"))
        assertTrue(HistoryRestoreTask.pending(ctx))
        ExportPackageExporter.resumeHistoryLocked(ctx)
        assertFalse(HistoryRestoreTask.pending(ctx))
        assertEquals(2,db.historyDao().getCount())
        assertEquals(listOf(display),db.readingDisplayDao().getAllSince(0))
        assertEquals(0,ExportPackageExporter.importHistoryFromPackage(ctx,uri).getOrThrow()!!.readings)
        assertEquals(other.cgmDeviceId,db.historyDao().getLatestReadingForSensor("B")!!.cgmDeviceId)
        assertEquals(original.timestamp,db.historyDao().getLatestReadingForSensor(serial)!!.timestamp)
        assertEquals(original.cgmSampleId,db.historyDao().getLatestReadingForSensor(serial)!!.cgmSampleId)
        for (version in 1..2) {
            val legacy=JSONObject(root.toString()).put("schemaVersion",version)
            val history=legacy.getJSONObject("history")
            history.remove("wearCatalog")
            history.remove("recordedDisplays")
            history.remove("deletedReadings")
            history.remove("pendingJournalDeletes")
            val values=history.getJSONArray("readings")
            values.getJSONObject(0).put("valueMgDl",80)
            values.getJSONObject(1).put("sensorSerial","legacy-$version")
            file.writeText(legacy.toString())
            assertEquals(1,ExportPackageExporter.importHistoryFromPackage(ctx,uri).getOrThrow()!!.readings)
            assertEquals(0,ExportPackageExporter.importHistoryFromPackage(ctx,uri).getOrThrow()!!.readings)
            assertNull(db.historyDao().getLatestReadingForSensor("legacy-$version")!!.wearSessionId)
            assertEquals(original.value,db.historyDao().getLatestReadingForSensor(serial)!!.value)
        }
        root.getJSONObject("history").getJSONObject("wearCatalog").remove("samples")
        assertTrue(runCatching { ExportPackageExporter.validateBackupPayload(root) }.isFailure)
    }
}
