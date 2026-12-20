package tk.glucodata.data

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import tk.glucodata.*
import tk.glucodata.drivers.anytime.*
import tk.glucodata.drivers.sibionics.*
import tk.glucodata.drivers.mq.*
import tk.glucodata.drivers.aidex.AiDexProvenance
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class WearHistoryTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private lateinit var db: HistoryDatabase
    private lateinit var catalog: CgmProvenanceStore
    private lateinit var repo: WearHistoryRepository
    private val start = 1791509400005L
    private val serial = "ANY:test"
    private val testDb = UUID.randomUUID().toString()

    @Before fun open() {
        db = Room.inMemoryDatabaseBuilder(ctx, HistoryDatabase::class.java).allowMainThreadQueries().build()
        catalog = CgmProvenanceStore(ctx, testDb)
        repo = WearHistoryRepository(ctx, db, catalog)
    }
    @After fun close() {
        db.close()
        catalog.close()
        ctx.deleteDatabase(testDb)
    }
    private suspend fun ingest(a: CgmAcquisitionContext, samples: List<CgmAcquiredSample>) {
        val bindings = catalog.capture(a, samples)
        db.historyDao().insertAll(samples.mapNotNull { s ->
            val value = s.valueMgdl ?: return@mapNotNull null
            CgmHistoryProvenance.row(a.aliases.first(), CgmComputedReading(s.timestampMs, value,
                s.rawMgdl!!, binding = bindings.getValue(s.timestampMs)))
        })
    }

    private suspend fun ct4(gap: Int = -1, corrupt: Int = -1): WearGroup {
        val family = AnytimeConstants.resolveFamily("SN8760000835")
        val qr = AnytimeQr.parse("AB1191B")!!
        val raw = (0..33).map { AnytimeRawRecord(0, it, 0.08f, 15.75f, 31.7f, byteArrayOf()) }
        fun samples(q: AnytimeQrCalibration?) = AnytimeAlgorithm.replayCt4History(raw, q, family).map { r ->
            val n = r.glucoseId
            val input = raw[n]
            CgmAcquiredSample(start + n * 180000L, n,
                if (n == corrupt) "broken" else AnytimeProvenance.rawFingerprint(n,input.iwNa,input.ibNa,input.temperatureC),
                r.mgdl.takeIf { n >= 20 }, r.rawMgdl.takeIf { n >= 20 }, replayInput = AnytimeProvenance.encode(input))
        }
        fun owner(q: AnytimeQrCalibration?) = AnytimeProvenance.context(ctx, serial, start, true, q, family, "MODEL",0,0,0)
        ingest(owner(null), samples(null).dropLast(1).filterNot { it.index == gap })
        AnytimeWearStore.bindQr(ctx,serial,qr.rawQr,start)
        ingest(owner(qr), samples(qr).takeLast(1))
        return repo.groups().single()
    }

    @Test fun ct4PreviewIsReadOnlyCommitIsScopedAndIdempotent() = runBlocking {
        val g = ct4()
        val before = repo.page(g,0)
        val target = repo.details(g).versions.single { it.qrId != null }
        assertTrue(target.confirmed)
        val minute = before.last().timestamp / 60000 * 60000
        val foreign = ReadingDisplay(minute, "other", 99f, 0, 0, start)
        db.readingDisplayDao().sealAll(listOf(foreign))
        db.historyDao().insert(HistoryReading(timestamp = minute + 1, sensorSerial = serial, value = 100f, rawValue = 99f,rate = null))
        val unknown = repo.groups().single { it.wear == null }
        val legacy = repo.page(unknown,0)
        val next = start + 16L * 86400000
        val other = AnytimeProvenance.context(ctx, serial, next,true,null,AnytimeConstants.resolveFamily("SN87"),"MODEL",0,0,0)
            .copy(driverWearId = UUID.randomUUID().toString())
        ingest(other, listOf(CgmAcquiredSample(next,0,"new",121f,120f)))
        val second = repo.groups().single { it.wear == other.driverWearId }
        val untouched = repo.page(second,0)
        assertTrue(runCatching { repo.preview(second, target.id) }.exceptionOrNull() is ReplayUnavailable)
        assertTrue(runCatching { repo.preview(unknown, target.id) }.exceptionOrNull() is ReplayUnavailable)
        val plan = repo.preview(g,target.id)
        assertTrue(plan.changes.any { it.before.value != it.after.value })
        assertEquals(before, repo.page(g,0))
        assertEquals(plan.changes.size, repo.apply(plan))
        assertEquals(plan.changes.size, repo.details(g).changes.size)
        assertEquals(before.map { Triple(it.id,it.timestamp,it.firstStoredAt) },repo.page(g,0).map { Triple(it.id,it.timestamp,it.firstStoredAt) })
        assertTrue(repo.preview(g,target.id).changes.isEmpty())
        assertEquals(legacy,repo.page(unknown,0))
        assertEquals(untouched,repo.page(second,0))
        assertEquals(listOf(foreign),db.readingDisplayDao().getAllSince(0))
        assertTrue(runCatching { repo.apply(plan) }.exceptionOrNull() is ReplayUnavailable)
        assertEquals(2,repo.details(g).versions.size)
    }

    @Test fun stalePreviewAndTransactionFailureLeaveNoPartialRevisions() = runBlocking {
        val g = ct4()
        val plan = repo.preview(g,repo.details(g).versions.first().id)
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER stop_update BEFORE UPDATE ON history_readings BEGIN SELECT RAISE(ABORT,'stop'); END")
        assertTrue(runCatching { repo.apply(plan) }.isFailure)
        assertTrue(repo.details(g).changes.isEmpty())
        assertEquals(plan.originals,repo.page(g,0).reversed())
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER stop_update")
        db.wearHistoryDao().updateRows(listOf(plan.originals.last().copy(value = 108f)))
        assertTrue(runCatching { repo.apply(plan) }.exceptionOrNull() is ReplayUnavailable)
        assertTrue(repo.details(g).changes.isEmpty())
    }

    @Test fun incompleteWarmupCannotSeedAnOfflineFilter() = runBlocking {
        val g = ct4(gap = 7)
        assertTrue(runCatching { repo.preview(g, repo.details(g).versions.first().id) }.exceptionOrNull() is ReplayUnavailable)
    }

    @Test fun damagedInputCannotSeedAnOfflineFilter() = runBlocking {
        val g = ct4(corrupt = 13)
        assertTrue(runCatching { repo.preview(g, repo.details(g).versions.first().id) }.exceptionOrNull() is ReplayUnavailable)
    }

    @Test fun sibionicsReplaysTheRecordedVariantAndSensitivity() = runBlocking {
        val variant = SibionicsConstants.Variant.SIBIONICS2
        fun owner(s: Float) = SibionicsProvenance.context(ctx,"SIBI:test",start,true,variant,null,s,true,SibionicsAlgorithmSelection.STOCK,0)
        val samples = (1..90).map { i ->
            val r = SibionicsSourceSample(i,start + i*60000L,8f,34f,1000f,variant.ordinal)
            CgmAcquiredSample(r.timestampMs,i,SibionicsProvenance.rawFingerprint(r),140f,144f,replayInput = SibionicsProvenance.encode(r))
        }
        ingest(owner(1.44f),samples.dropLast(1))
        ingest(owner(1.52f),samples.takeLast(1))
        val g = repo.groups().single()
        val version = repo.details(g).versions.first()
        val plan = repo.preview(g,version.id)
        assertTrue(plan.changes.isNotEmpty())
        assertEquals(plan.changes.size,repo.apply(plan))
        assertTrue(repo.preview(g,version.id).changes.isEmpty())
    }

    @Test fun stockCalibratedNeedsEvidenceThatNoFingersticksWereApplied() {
        val config = org.json.JSONObject().put("algorithm_revision","sibionics-rebuild-v6")
        val v = WearParameters("v",null,null,null,null,"V116A:STOCK_CALIBRATED",config,start)
        assertFalse(v.supported)
        config.put("active_references",0)
        assertTrue(v.supported)
        config.put("active_references",1)
        assertFalse(v.supported)
    }

    @Test fun delayedOldWearCannotClaimALaterWearOrUseItsParameters() = runBlocking {
        val first = AiDexProvenance.session("X-ABCDEF123456",start,"1")!!
        val next = AiDexProvenance.session("X-ABCDEF123456",start+86400000,"1")!!
        ingest(next,listOf(AiDexProvenance.frame(next,start+86520000)!!.sample(111f,110f)))
        ingest(first,listOf(AiDexProvenance.frame(first,start+60000)!!.sample(112f,111f)))
        assertEquals(start+86400000,repo.details(repo.groups().last()).end)
        assertTrue(catalog.capture(first,listOf(AiDexProvenance.frame(first,start+86460000)!!.sample(116f,115f))).isEmpty())
    }

    @Test fun aidexUsesDeviceStartAndOnlyOffersFirmwareOutputForViewing() = runBlocking {
        val a = AiDexProvenance.session("X-ABCDEF123456",start,"2.3")!!
        assertEquals(a.driverWearId,AiDexProvenance.session("ABCDEF123456",start,"2.4")!!.driverWearId)
        assertNotEquals(a.driverWearId,AiDexProvenance.session("X-ABCDEF123456",start+86400000,"2.3")!!.driverWearId)
        assertNull(AiDexProvenance.frame(null,start))
        assertNull(AiDexProvenance.frame(a,start+123))
        val f = AiDexProvenance.frame(a,start+60000)!!
        ingest(a,listOf(f.sample(112f,111f)))
        val g = repo.groups().single()
        val v = repo.details(g).versions.single()
        assertFalse(v.supported)
        assertTrue(runCatching { repo.preview(g,v.id) }.exceptionOrNull() is ReplayUnavailable)
    }

    @Test fun catalogUpgradeKeepsOldBindingsButNeverFabricatesInputs() = runBlocking {
        val g = ct4()
        val previous = repo.page(g,0)
        val old = catalog.inputs(g.device!!,g.wear!!)
        catalog.writableDatabase.execSQL("DROP TABLE replay_inputs")
        catalog.writableDatabase.version = 1
        catalog.close()
        catalog = CgmProvenanceStore(ctx,testDb)
        repo = WearHistoryRepository(ctx,db,catalog)
        assertEquals(old.map { it.copy(payload = null) },catalog.inputs(g.device,g.wear))
        assertEquals(previous,repo.page(g,0))
        assertTrue(runCatching { repo.preview(g,repo.details(g).versions.first().id) }.exceptionOrNull() is ReplayUnavailable)
    }

    @Test fun sameMinuteDifferentSerialAndAmbiguousMinuteKeepTheirDisplay() = runBlocking {
        val g = ct4()
        val target = repo.details(g).versions.single { it.qrId != null }
        val preview = repo.preview(g,target.id)
        val minutes = preview.changes.take(3).map { it.before.timestamp / 60000 * 60000 }
        val displays = minutes.mapIndexed { i, minute -> ReadingDisplay(minute, if (i == 1) "foreign" else serial, 100f,0,0,start) }
        db.readingDisplayDao().sealAll(displays)
        db.historyDao().insert(HistoryReading(timestamp = minutes.last()+1, sensorSerial=serial, value=100f,rawValue=90f,rate=null))
        repo.apply(preview)
        assertEquals(displays.drop(1).toSet(),db.readingDisplayDao().getAllSince(0).toSet())
    }

    @Test fun mqResetSeparatesPatchAndQuarantinesStaleSeed() = runBlocking {
        val id = "MQ-test"
        MQRegistry.saveQrContent(ctx,id,"seed")
        MQRegistry.saveSensitivity(ctx,id,1.23f)
        fun frame(i:Int, anchor:Long=start): CgmLiveInput {
            val r = MQAlgorithm.calculateResult(1,60.0,i.toDouble(),15.0,12.0,1.9,0.0,2.0,12.0,1.0)
            return MQProvenance.input(ctx,id,anchor,start+i*180000L,r,1,12,1f,1.23f,false,60.0,12.0,1.9,2.0,0.0)!!
        }
        val f = frame(20)
        assertNotNull(f.acquisition.driverWearId)
        assertEquals(f.acquisition.driverWearId,frame(21).acquisition.driverWearId)
        assertNull(frame(21,start-86400000L).acquisition.driverWearId)
        ingest(f.acquisition,listOf(f.sample(105f,111f),frame(21).sample(105f,112f)))
        MQRegistry.clearRuntimeState(ctx,id,true)
        assertNotEquals(f.acquisition.driverWearId,frame(21).acquisition.driverWearId)
        assertNull(MQRegistry.loadQrContent(ctx,id))
        MQRegistry.applyBootstrapConfig(ctx,id,MQBootstrapConfig(snapshotId = "old",sensitivity = 1.23f))
        assertTrue(MQRegistry.loadLocalResetPending(ctx,id))
        assertNotEquals(1.23f,MQRegistry.loadSensitivity(ctx,id))
        val g = repo.groups().single()
        val plan = repo.preview(g, repo.details(g).versions.single().id)
        assertTrue(plan.changes.isNotEmpty())
        assertTrue(plan.changes.all { it.before.rawValue == it.after.rawValue })
    }
}
