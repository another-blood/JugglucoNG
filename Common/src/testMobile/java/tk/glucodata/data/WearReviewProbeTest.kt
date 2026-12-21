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
import tk.glucodata.drivers.mq.*
import tk.glucodata.drivers.aidex.AiDexProvenance
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class WearReviewProbeTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val start = 1791509400000L
    private val device = "ANY:REVIEW"
    private fun row() = HistoryReading(timestamp = start, sensorSerial = device, value = 125f, rawValue = 110f, rate = null,
        cgmDeviceId = "d1",wearSessionId = "w1",probeQrId = "q1",parameterVersionId = "p2",cgmSampleId = "s1")
    private fun fixture(block: suspend (HistoryDatabase) -> Unit): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ctx,HistoryDatabase::class.java).allowMainThreadQueries().build()
        try { db.historyDao().insert(row()); block(db) } finally { db.close() }
    }
    @Test fun importingAnOldBackupMustKeepALocallyRecalculatedReading() = fixture { db ->
        val dao = db.historyDao()
        val before = dao.getLatestReadingForSensor(device)!!
        val backup = HistoryReading(timestamp=start,sensorSerial=device,value=102f,rawValue=92f,rate=null)
        dao.insertAll(ExportPackageExporter.preserveImportedHistoryProvenance(listOf(backup), mapOf((device to start) to before)))
        assertEquals(before,dao.getLatestReadingForSensor(device))
    }
    @Test fun cloudStartChangeCannotBindTwoPatchesToOneWear() {
        val id="22BB33CC44DD"
        val end=start+16L*86400000
        fun envelope(time:Long): CgmLiveInput {
            val r=MQAlgorithm.calculateResult(1,60.0,20.0,15.0,12.0,1.9,0.0,2.0,12.0,1.0)
            return MQProvenance.input(ctx,id,MQRegistry.loadSensorStartAt(ctx,id),time+3600000,r,1,12,1f,1.23f,false,60.0,12.0,1.9,2.0,0.0)!!
        }
        MQRegistry.applyBootstrapConfig(ctx,id,MQBootstrapConfig(snapshotId="old",sensorStartAtMs=start,restoredKValue=1.9f))
        assertTrue(MQRegistry.loadSensorStartAt(ctx,id)<=0)
        assertEquals(MQWearRecovery.Decision.ADOPT,MQWearRecovery.observe(ctx,id,20,start+3600000))
        val first=envelope(start)
        val stale=MQWearRecovery.request(ctx,id)
        assertTrue(stale.current(ctx))
        MQRegistry.applyBootstrapConfig(ctx,id,MQBootstrapConfig(snapshotId="rotated",sensorStartAtMs=start+1000,restoredKValue=9f))
        assertFalse(stale.current(ctx))
        assertEquals(first.acquisition.driverWearId,envelope(start).acquisition.driverWearId)
        assertEquals(1.9f,MQRegistry.loadKValue(ctx,id))
        MQRegistry.applyBootstrapConfig(ctx,id,MQBootstrapConfig(snapshotId="new",sensorStartAtMs=end,restoredKValue=2.1f))
        assertEquals(start,MQRegistry.loadSensorStartAt(ctx,id))
        assertNull(envelope(end).acquisition.driverWearId)
        assertEquals(MQWearRecovery.Decision.WAIT,MQWearRecovery.observe(ctx,id,19,end+3420000,
            byteArrayOf(MQConstants.BG_RECORD_MARKER.toByte(),19,0,11,0,88)))
        assertEquals(MQWearRecovery.Decision.WAIT,MQWearRecovery.observe(ctx,id,19,end+3420000))
        assertEquals(1.9f,MQRegistry.loadKValue(ctx,id))
        assertEquals(MQWearRecovery.Decision.ADOPT,MQWearRecovery.observe(ctx,id,20,end+3600000))
        assertEquals(19,MQWearRecovery.verifiedBurst(ctx,id).single().packetIndex)
        MQWearRecovery.finishBurst(ctx,id,20)
        assertTrue(MQWearRecovery.verifiedBurst(ctx,id).isEmpty())
        val next=envelope(end)
        assertNotNull(next.acquisition.driverWearId)
        MQRegistry.applyBootstrapConfig(ctx,id,MQBootstrapConfig(snapshotId="old",sensorStartAtMs=start,restoredKValue=1.9f))
        assertEquals(2.1f,MQRegistry.loadKValue(ctx,id))
        assertEquals("new",MQRegistry.loadSnapshotId(ctx,id))
        val store=CgmProvenanceStore(ctx,UUID.randomUUID().toString())
        try {
            val a=store.capture(first.acquisition,listOf(first.sample(105f,110f)))[first.time]!!
            val b=store.capture(next.acquisition,listOf(next.sample(115f,120f)))[next.time]!!
            assertTrue("changed start, equal non-null wear = "+(a.wearId==b.wearId),b.wearId==null || a.wearId!=b.wearId)
        } finally { store.close() }
    }
    @Test fun lateMiddleWearMustCloseEarliestWindow() {
        val store=CgmProvenanceStore(ctx,UUID.randomUUID().toString())
        try {
            val a=AiDexProvenance.session("X-ABCDEF123456",start,"2")!!
            for (i in listOf(0,2,1)) {
                val current=AiDexProvenance.session("X-ABCDEF123456",start+86400000L*i,"2")!!
                val input=AiDexProvenance.frame(current,start+86400000L*i+60000)!!
                store.capture(current,listOf(input.sample(101f,99f)))
            }
            assertEquals(start+86400000L,store.entity("wears",a.driverWearId)!!.getLong("end_ms"))
        } finally { store.close() }
    }
    @Test fun deleteAllHistoryMustAlsoRemoveRevisions() = fixture { db ->
        val dao = db.wearHistoryDao()
        dao.log(listOf(WearRevision(wearId="w1",sampleId="s1",revisedAt=start+1000,oldVersion="p1",newVersion="p2",oldValue=102f,oldRaw=92f,newValue=125f,newRaw=110f)))
        HistoryRepository(db).deleteAllHistoryForSensor(device)
        assertNull(db.historyDao().getLatestReadingForSensor(device))
        assertEquals("revisions left",0,dao.revisions("w1",20).size)
    }
}
