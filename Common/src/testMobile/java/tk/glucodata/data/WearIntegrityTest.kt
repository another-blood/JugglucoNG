package tk.glucodata.data

import android.app.Application
import android.net.Uri
import androidx.room.Room
import androidx.room.withTransaction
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
import tk.glucodata.drivers.mq.*
import tk.glucodata.data.journal.*
import java.io.File
import java.util.UUID

// The production refresh fans out to native audio and watch services after commit.
@org.robolectric.annotation.Implements(value=UiRefreshBus::class, isInAndroidSdk=false)
class WearTestRefresh {
    companion object {
        @JvmStatic @org.robolectric.annotation.Implementation fun requestDataRefresh() = Unit
        @JvmStatic @org.robolectric.annotation.Implementation fun requestStatusRefresh() = Unit
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34],application=Application::class,manifest=Config.NONE,shadows=[WearTestRefresh::class])
@ConscryptMode(ConscryptMode.Mode.OFF)
class WearIntegrityTest {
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

    @Test fun unrelatedCloudStartMustNotBlockEveryLiveBurst() {
        val id = "review-mq"
        MQRegistry.applyBootstrapConfig(ctx,id,MQBootstrapConfig(snapshotId="stale",sensorStartAtMs=start,restoredKValue=1.9f))
        assertTrue(MQWearRecovery.waiting(ctx,id))
        val actual=start+86400000L
        val decisions=(3..32).map { MQWearRecovery.observe(ctx,id,it,actual+it*MQConstants.DEFAULT_READING_INTERVAL_MINUTES*60000L) }
        assertTrue("decisions="+decisions.groupingBy { it }.eachCount()+" pending="+MQWearRecovery.waiting(ctx,id),
            decisions.any { it==MQWearRecovery.Decision.CONTINUE } && !MQWearRecovery.waiting(ctx,id))
    }

    @Test fun rejectedSnapshotCannotRearmOrSeedLocalSession() {
        val id="stale-cloud"
        val snapshot=MQBootstrapConfig(snapshotId="stale",sensorStartAtMs=start,restoredKValue=2f,sensitivity=2.3f)
        MQRegistry.applyBootstrapConfig(ctx,id,snapshot)
        val actual=start+86400000L
        val frame=byteArrayOf(MQConstants.BG_RECORD_MARKER.toByte(),19,0,11,0,88)
        assertEquals(MQWearRecovery.Decision.WAIT,MQWearRecovery.observe(ctx,id,19,actual+3420000,frame))
        assertEquals(MQWearRecovery.Decision.WAIT,MQWearRecovery.observe(ctx,id,19,actual+3420000))
        assertEquals(MQWearRecovery.Decision.ADOPT,MQWearRecovery.observe(ctx,id,20,actual+3600000))
        MQRegistry.applyBootstrapConfig(ctx,id,snapshot)
        assertFalse(MQWearRecovery.waiting(ctx,id))
        assertEquals(19,MQWearRecovery.verifiedBurst(ctx,id).single().packetIndex)
        assertNull(MQRegistry.loadSnapshotId(ctx,id))
        assertEquals(0f,MQRegistry.loadKValue(ctx,id))
        assertEquals(0f,MQRegistry.loadSensitivity(ctx,id))
        assertEquals(actual,MQRegistry.loadSensorStartAt(ctx,id))
    }

    @Test fun candidateMustNotChangeConfirmedSeedWhenQrOnlyLookupArrives() {
        val id="review-seed"
        val q1="qr-first"
        val q2="qr-next"
        MQRegistry.applyBootstrapConfig(ctx,id,MQBootstrapConfig(snapshotId="confirmed",sensorStartAtMs=start,
            sensitivity=1.91f, qrSeedFingerprint=CgmProvenanceStore.digest(q1)),q1)
        assertEquals(MQWearRecovery.Decision.ADOPT,MQWearRecovery.observe(ctx,id,20,start+3600000))
        assertEquals(1.91f,MQRegistry.loadSensitivity(ctx,id))
        MQRegistry.applyBootstrapConfig(ctx,id,MQBootstrapConfig(snapshotId="candidate",sensorStartAtMs=start+86400000L))
        MQRegistry.applyBootstrapConfig(ctx,id,MQBootstrapConfig(sensitivity=2.45f,qrSeedFingerprint=CgmProvenanceStore.digest(q2)),q2)
        assertTrue(MQWearRecovery.waiting(ctx,id))
        assertEquals(q1,MQRegistry.loadQrContent(ctx,id))
        assertEquals("seed changed while confirmed QR and pending state were unchanged",1.91f,MQRegistry.loadSensitivity(ctx,id))
    }

    @Test fun rangeThenFullBackupShouldRestoreWarmup() = runBlocking {
        database().use { db -> catalog().use { store ->
            val id=store.capture(acquisition(),listOf(raw(start,null,0))).getValue(start).sampleId
            val a=row(store)
            val rows=listOf(a)
            val partial=WearBackup.parse(WearBackup.snapshot(ctx,db,store,rows,a.timestamp,Long.MAX_VALUE),rows)
            val full=WearBackup.parse(WearBackup.snapshot(ctx,db,store,rows,0,Long.MAX_VALUE),rows)
            assertEquals(1,partial.tables.getValue("samples").size)
            assertEquals(2,full.tables.getValue("samples").size)
            catalog().use { target ->
                assertEquals(1,WearRestore.merge(db,target,partial,rows,emptyList(),emptyList()).added)
                val result=WearRestore.merge(db,target,full,rows,emptyList(),emptyList())
                assertEquals(1,db.historyDao().getCount())
                assertNotNull("Full backup has warmup but destination still lacks it after range import. repeated="+result.repeated,target.entity("samples",id))
            }
        } }
    }

    @Test fun reusedAliasMustNotEraseUnrelatedWarmup() = runBlocking {
        database().use { db -> catalog().use { store ->
            val old = store.capture(acquisition(),listOf(raw(start,null,0))).getValue(start)
            val other = row(store,acquisition("second",start+86400000L).copy(deviceKey="device-B",aliases=setOf(serial)),
                raw(start+86400000L+181234L,126f,2))
            assertNotEquals(other.cgmDeviceId,old.deviceId)
            assertNotNull(store.entity("samples",old.sampleId))
            db.historyDao().insert(other)
            WearRemoval.erase(ctx,db,store,listOf(serial))
            assertNotNull("Deleting B removed A's warm-up sample despite distinct device keys",store.entity("samples",old.sampleId))
        } }
    }

    @Test fun liveArrivalBetweenEraseAndDrainMustNotLeaveDanglingRow() = runBlocking {
        database().use { db -> catalog().use { store ->
            val a=row(store)
            db.historyDao().insert(a)
            WearRemoval.erase(ctx,db,store,listOf(serial),defer=true)
            val late=row(store,acquisition(),raw(start+361234L,122f,2))
            HistoryRepository(db).storeReadings(listOf(late))
            WearRemoval.drain(ctx,db,store)
            HistoryRepository(db).storeReadings(listOf(late))
            val remaining=db.historyDao().getReadingsSince(0)
            val result=runCatching { WearBackup.snapshot(ctx,db,store,remaining,0,Long.MAX_VALUE) }
            assertTrue("Room rows="+remaining.size+" samplePresent="+(store.entity("samples",late.cgmSampleId)!=null)+
                " snapshotError="+result.exceptionOrNull(),remaining.isEmpty() && result.isSuccess)
            val fresh=row(store,acquisition("fresh",start+86400000L),raw(start+86400000L+181234L))
            HistoryRepository(db).storeReadings(listOf(fresh))
            assertEquals("fresh",db.historyDao().getReadingsSince(0).single().wearSessionId)
        } }
    }

    @Test fun singleDeletedValueMustStayOutOfBackup() = runBlocking {
        database().use { db -> catalog().use { store ->
            val a=row(store)
            val b=row(store,acquisition(),raw(start+361234L,122f,2))
            db.historyDao().insertAll(listOf(a,b))
            // Simulate the legacy deletion transaction before v36 introduced sample blocks.
            db.withTransaction {
                db.historyDao().insertDeletedReadings(listOf(DeletedHistoryReading(a.timestamp,serial,start+601234L)))
                assertEquals(1,db.historyDao().deleteReadingsAtTimestamp(listOf(serial),a.timestamp))
            }
            val visible=db.historyDao().getReadingsSince(0)
            assertEquals(1,visible.size)
            val backup=WearBackup.snapshot(ctx,db,store,visible,0,Long.MAX_VALUE)
            val found=backup.getJSONArray("samples").objects().filter { it.getString("id")==a.cgmSampleId }
            val payloads=backup.getJSONArray("replay_inputs").objects().count { it.getString("sample_id")==a.cgmSampleId }
            assertTrue("deleted samples="+found.size+" deleted replay_inputs="+payloads+" sample="+found.firstOrNull(),
                found.isEmpty() && payloads==0)
        } }
    }

    @Test fun swappedSerialsOnSameTimestampShouldBeRejected() = runBlocking {
        database().use { db -> catalog().use { source ->
            val a=row(source)
            val b=row(source,acquisition("other").copy(deviceKey="device-B",aliases=setOf("B")),
                raw(a.timestamp,149f)).copy(sensorSerial="B")
            val snapshot=WearBackup.snapshot(ctx,db,source,listOf(a,b),0,Long.MAX_VALUE)
            val swapped=listOf(a.copy(sensorSerial="B"),b.copy(sensorSerial=serial))
            catalog().use { target ->
                val catalog=runCatching { WearBackup.parse(snapshot,swapped) }.getOrNull()
                val accepted=if(catalog==null) 0 else WearRestore.merge(db,target,catalog,swapped,emptyList(),emptyList()).added
                assertEquals("Swapped sensor labels accepted into clean Room DB",0,accepted)
            }
        } }
    }

    @Test fun singleDeletedSampleInActualExport() = runBlocking {
        initContext()
        val db=HistoryDatabase.getInstance(ctx)
        val store=CgmProvenance.store(ctx)
        val a=row(store)
        val b=row(store,acquisition(),raw(start+361234L,122f,2))
        db.historyDao().insertAll(listOf(a,b))
        assertEquals(1,HistoryRepository(db,ctx).deleteReading(a.timestamp,serial)?.removedCount)
        assertEquals(listOf("s:"+a.cgmSampleId),db.wearHistoryDao().removedSamples())
        HistoryRepository(db,ctx).storeReadings(listOf(a.copy(sensorSerial="alias")))
        assertEquals(listOf(b.cgmSampleId),db.historyDao().getReadingsSince(0).map { it.cgmSampleId })
        val f=File(ctx.cacheDir,"single.gz")
        ExportPackageExporter.exportToUri(ctx,Uri.fromFile(f),ExportPackageExporter.ExportRequest(false,true,false,null)).getOrThrow()
        val root=JSONObject(f.inputStream().use(ExportPackageCodec::readUtf8))
        val h=root.getJSONObject("history")
        val catalog=h.getJSONObject("wearCatalog")
        val found=catalog.getJSONArray("samples").objects().firstOrNull { it.getString("id")==a.cgmSampleId }
        val payloads=catalog.getJSONArray("replay_inputs").objects().count { it.getString("sample_id")==a.cgmSampleId }
        assertEquals(1,ExportPackageExporter.validateBackupPayload(root).historyReadings)
        assertEquals(1,h.getJSONArray("deletedReadings").length())
        assertTrue("Deleted sample exported with inputCount="+payloads+" value="+found?.opt("value_mgdl")+" raw="+found?.opt("raw_mgdl"),
            found==null && payloads==0)
    }

    @Test fun completeCopyCanRepairMissingReplayInput() = runBlocking {
        database().use { db -> catalog().use { store ->
            val a=row(store)
            db.historyDao().insert(a)
            val backup=WearBackup.parse(WearBackup.snapshot(ctx,db,store,listOf(a),0,Long.MAX_VALUE),listOf(a))
            assertEquals(1,backup.tables.getValue("replay_inputs").size)
            assertEquals(1,store.writableDatabase.delete("replay_inputs","sample_id=?",arrayOf(a.cgmSampleId!!)))
            val report=WearRestore.merge(db,store,backup,listOf(a),emptyList(),emptyList())
            assertEquals("repeated="+report.repeated+" missing input after importing full copy","test-1",
                store.inputs(a.cgmDeviceId!!,a.wearSessionId!!).single().payload)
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
    private fun legacyHistory()=JSONObject("""{"readings":[],"journalEntries":[],"journalFoods":[],"journalInsulinPresets":[]}""")
    private fun pack(h:JSONObject)=JSONObject("""{"schema":"tk.glucodata.export-package","schemaVersion":2,"sections":["history"]}""").put("history",h)
    private fun file(root:JSONObject): Uri {
        val f=File(ctx.cacheDir,UUID.randomUUID().toString()+".json")
        f.writeText(root.toString())
        return Uri.fromFile(f)
    }

    @Test fun unrelatedLocalJournalIdsMustBeRemapped() = checkJournal(2)
    @Test fun unrelatedLocalJournalIdsMustBeRemappedV3() = checkJournal(3)
    private fun checkJournal(version: Int) = runBlocking {
        initContext()
        val empty=if(version==3) {
            val f=File(ctx.cacheDir,"empty.gz")
            ExportPackageExporter.exportToUri(ctx,Uri.fromFile(f),ExportPackageExporter.ExportRequest(false,true,false,null)).getOrThrow()
            JSONObject(f.inputStream().use(ExportPackageCodec::readUtf8))
        } else null
        suspend fun restore(title:String, ids:List<Long>): ExportPackageExporter.ImportSummary {
            val h=legacyHistory()
            h.getJSONArray("journalFoods").put(JSONObject().put("id",42).put("displayName",title).put("carbsGrams",if(title=="A") 10 else 35))
            ids.forEach { h.getJSONArray("journalEntries").put(JSONObject().put("id",it).put("timestamp",start+it+(if(title=="A") 0 else 1000))
                .put("entryType","food").put("title",title).put("foodId",42).put("recoveryId",CloneJournalIdentity.newRecoveryId())) }
            val root=if(empty==null) pack(h) else JSONObject(empty.toString()).apply {
                val hist=getJSONObject("history")
                for(k in listOf("journalEntries","journalFoods")) {
                    hist.put(k,h.getJSONArray(k))
                    hist.getJSONObject("wearCatalog").getJSONObject("counts").put(k,h.getJSONArray(k).length())
                }
            }
            return ExportPackageExporter.importFromJson(ctx,file(root)).getOrThrow()
        }
        restore("A",listOf(1L))
        val report=restore("B",listOf(1L,2L))
        val dao=HistoryDatabase.getInstance(ctx).journalDao()
        val entries=dao.getEntries()
        val linked=entries.map { it.title+"->"+dao.getFoodById(it.foodId!!)!!.displayName }.sorted()
        assertEquals("B journalEntries="+report.journalEntries+" B journalFoods="+report.journalFoods+" actual="+linked,listOf("A->A","B->B","B->B"),linked)
    }

    @Test fun presetCollisionAndLegacyRetryPreserveExactLinks() = runBlocking {
        initContext()
        fun insulin(title:String):JSONObject {
            val h=legacyHistory()
            h.getJSONArray("journalInsulinPresets").put(JSONObject().put("id",7).put("displayName",title)
                .put("onsetMinutes",10).put("durationMinutes",if(title=="A") 120 else 250).put("accentColor",255))
            h.getJSONArray("journalEntries").put(JSONObject().put("id",9).put("timestamp",start)
                .put("entryType","insulin").put("title",title).put("insulinPresetId",7))
            return pack(h)
        }
        for (title in listOf("A","B","B")) {
            val before=HistoryDatabase.getInstance(ctx).journalDao().getEntries().size
            val report=ExportPackageExporter.importFromJson(ctx,file(insulin(title))).getOrThrow()
            val expected=if (before<2) 1 else 0
            assertEquals(expected,report.insulinPresets)
            assertEquals(expected,report.journalEntries)
        }
        val dao=HistoryDatabase.getInstance(ctx).journalDao()
        val links=dao.getEntries().associate { it.title to dao.getInsulinPresetById(it.insulinPresetId!!)!!.durationMinutes }
        assertEquals(mapOf("A" to 120,"B" to 250),links)
    }

    @Test fun importingPreCorrectionBackupCannotUndoOrDuplicateRevision() = runBlocking {
        database().use { db -> catalog().use { store ->
            val a=row(store)
            val snapshot=WearBackup.parse(WearBackup.snapshot(ctx,db,store,listOf(a),0,Long.MAX_VALUE),listOf(a))
            val corrected=a.copy(value=129.25f,rawValue=101.5f,parameterVersionId="manual-revision")
            db.historyDao().insert(corrected)
            val revision=WearRevision(wearId=a.wearSessionId!!,sampleId=a.cgmSampleId!!,revisedAt=start+200000L,
                oldVersion=a.parameterVersionId!!,newVersion=corrected.parameterVersionId!!,
                oldValue=a.value,oldRaw=a.rawValue,newValue=corrected.value,newRaw=corrected.rawValue)
            db.wearHistoryDao().log(listOf(revision))
            val before=db.historyDao().getReadingsSince(0)
            repeat(2) {
                assertEquals(1,WearRestore.merge(db,store,snapshot,listOf(a),emptyList(),emptyList()).conflicts)
                assertEquals(before,db.historyDao().getReadingsSince(0))
                assertEquals(1,db.wearHistoryDao().revisionCount(a.wearSessionId))
            }
        } }
    }

    @Test fun uninterruptedControl() = checkRestore(false)
    @Test fun interruptedCleanRestoreMustAllowCalibrationToFinishOnRetry() = checkRestore(true)
    @Test fun differentFileCannotResumeCalibration() = checkRestore(true,different=true)
    @Test fun newLocalCalibrationMustWinAfterInterruption() = checkRestore(true,local=true)
    private fun checkRestore(interrupted:Boolean,different:Boolean=false,local:Boolean=false) = runBlocking {
        initContext()
        val db=HistoryDatabase.getInstance(ctx)
        val original=row(CgmProvenance.store(ctx))
        db.historyDao().insert(original)
        val f=File(ctx.cacheDir,"restore.gz")
        ExportPackageExporter.exportToUri(ctx,Uri.fromFile(f),ExportPackageExporter.ExportRequest(false,true,false,null)).getOrThrow()
        val root=JSONObject(f.inputStream().use(ExportPackageCodec::readUtf8))
        root.getJSONArray("sections").put("calibrations")
        root.put("calibrations",JSONObject("""{"sensorEnablement":[],"calibrations":[{"timestamp":1700000250000,"sensorId":"ANY:alpha","sensorValue":110,"userValue":116}]}"""))
        ExportPackageExporter.validateBackupPayload(root)
        db.historyDao().deleteForSensor(serial)
        assertEquals(0,db.historyDao().getCount())
        CgmProvenance.close(ctx)
        ctx.deleteDatabase("cgm-provenance.db") // Robolectric test application only
        assertFalse(ExportPackageExporter.protectedDestination(ctx))
        if (interrupted) {
            HistoryRestoreTask.stage(ctx,3,root.getJSONObject("history"),clean=true,full=root)
            ExportPackageExporter.resumeHistoryLocked(ctx)
            assertFalse(HistoryRestoreTask.pending(ctx))
            if (different) root.getJSONObject("calibrations").getJSONArray("calibrations").getJSONObject(0).put("userValue",155)
            if (local) tk.glucodata.data.calibration.CalibrationDatabase.getInstance(ctx).calibrationDao()
                .insert(tk.glucodata.data.calibration.CalibrationEntity(timestamp=start+3000,sensorId=serial,
                    sensorValue=101f,sensorValueRaw=98f,userValue=105f))
            assertEquals(!different && !local,ExportPackageExporter.validateBackup(ctx,file(root)).getOrThrow().canResume)
        }
        val report=ExportPackageExporter.importFromJson(ctx,file(root), ExportPackageExporter.LegacyCalibrationUnit.MGDL).getOrThrow()
        val boundaries=WearCalibrationBoundary.starts(ctx,serial)
        val points=tk.glucodata.data.calibration.CalibrationDatabase.getInstance(ctx).calibrationDao().getAllSync()
        val expected=when { local -> listOf(105f); different -> emptyList(); else -> listOf(116f) }
        assertEquals(expected,points.map { it.userValue })
        assertEquals(!local && !different,start in boundaries)
        assertEquals(1,db.historyDao().getCount())
        if (local || different) assertEquals(0,report.calibrations)
    }

    @Test fun oldBackupRequiresSourceUnitBeforeWritingAnyRows() = legacyCalibration(1)
    @Test fun skippingUnlabelledPointsKeepsLabelledPoints() = legacyCalibration(null)

    private fun legacyCalibration(unit: Int?) = runBlocking {
        initContext()
        val root = JSONObject("""{"schema":"tk.glucodata.export-package","schemaVersion":2,
            "sections":["history","calibrations"],
            "history":{"readings":[{"timestamp":1700000000000,"sensorSerial":"A","valueMgDl":105,"rawValueMgDl":106}],
            "journalEntries":[],"journalFoods":[],"journalInsulinPresets":[]},
            "calibrations":{"sensorEnablement":[],"calibrations":[
            {"timestamp":1700000001000,"sensorId":"A","sensorValue":5.25,"userValue":6.25},
            {"timestamp":1700000002000,"sensorId":"A","sensorValue":111,"userValue":113,"valueUnit":0}]}}""")
        val uri = file(root)
        assertEquals(1, ExportPackageExporter.validateBackup(ctx, uri).getOrThrow().unlabelledCalibrations)
        assertTrue(ExportPackageExporter.importFromJson(ctx, uri).isFailure)
        val db = HistoryDatabase.getInstance(ctx)
        assertEquals(0, db.historyDao().getCount())
        assertFalse(HistoryRestoreTask.pending(ctx))
        val choice = if (unit == null) ExportPackageExporter.LegacyCalibrationUnit.SKIP
            else ExportPackageExporter.LegacyCalibrationUnit.MMOL
        ExportPackageExporter.importFromJson(ctx, uri, choice).getOrThrow()
        val stored = tk.glucodata.data.calibration.CalibrationDatabase.getInstance(ctx).calibrationDao()
            .getAllSync().sortedBy { it.timestamp }
        assertEquals(if (unit == null) 1 else 2, stored.size)
        assertEquals(0, stored.last().valueUnit)
        assertEquals(113f, stored.last().userValue, 0f)
        if (unit != null) {
            assertEquals(1, stored.first().valueUnit)
            assertEquals(6.25f, stored.first().userValue, 0f)
        }
        assertEquals(105f, db.historyDao().getReadingsSince(0).single().value, 0f)
    }
}
