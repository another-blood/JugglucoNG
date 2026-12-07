package tk.glucodata.drivers.sibionics

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tk.glucodata.data.HistoryDatabase
import tk.glucodata.data.HistoryReading
import tk.glucodata.data.HistoryRepository
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],application=Application::class,manifest=Config.NONE)
class SibionicsProbeWearIsolationTest {
    private val variant=SibionicsConstants.Variant.SIBIONICS2
    private val oldStart=1_700_000_000_000L
    private val newStart=oldStart+15*86400_000L
    private fun sources(start:Long):List<SibionicsSourceSample> = javaClass.getResourceAsStream("/sibionics_exact_v116a_startup.csv")!!
        .bufferedReader().useLines { lines -> lines.drop(1).take(120).map { line ->
            val f=line.split(',');val index=f[0].toInt()
            SibionicsSourceSample(index,start+index*60_000L,f[1].toFloat(),f[2].toFloat(),1000f,variant.ordinal)
        }.toList() }

    @Test fun onlyCurrentJournalIsRebuiltAndOldProbeRoomRowsAndArchiveRemainByteIdentical(): Unit =runBlocking {
        val directory=Files.createTempDirectory("sibionics-wear-isolation").toFile()
        val db=Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(),HistoryDatabase::class.java).allowMainThreadQueries().build()
        try {
            val old=sources(oldStart);val current=sources(newStart);val id="same-reused-transmitter"
            val dao=db.historyDao();val repository=HistoryRepository(db)
            dao.insertAll(old.map { row(id,it.timestampMs,110f,100f) }+
                current.map { row(id,it.timestampMs,130f,120f) }+
                current.map { row("other-transmitter",it.timestampMs,160f,150f) })
            val held=dao.getSensorReadingsInTimeRange(id,oldStart,newStart)
            val file=File(directory,"samples.dat");var journal=SibionicsSampleJournal(file)
            journal.appendAll(old);val bytes=file.readBytes();journal.archiveBeforeRestart()
            journal.appendAll(current);journal=SibionicsSampleJournal(file)
            val scope=SibionicsRebuildScope(newStart,newStart..Long.MAX_VALUE)
            assertTrue(scope.accepts(journal.snapshot(),variant));assertFalse(scope.accepts(old,variant))
            val result=SibionicsAlgorithmRebuilder.rebuild(id,journal.snapshot(),SibionicsAlgorithmSelection.STOCK,
                variant,"0316015A",1.73f,true) { _,_->error("stock QR replay must not apply display calibration again") }
            assertTrue(result.readings.isNotEmpty())
            val rewritten=result.readings.map { row(id,it.sampleMs,it.glucoseMgdl,it.rawMgdl) }
            assertTrue(repository.storeReadingsReplacingSensorBuckets(id,rewritten,60_000L))
            assertEquals(held,dao.getSensorReadingsInTimeRange(id,oldStart,newStart))
            assertEquals(current.size,dao.getSensorReadingsInTimeRange("other-transmitter",newStart,Long.MAX_VALUE).size)
            assertTrue(dao.getSensorReadingsInTimeRange("other-transmitter",newStart,Long.MAX_VALUE).all { it.value==160f })
            assertTrue(dao.getSensorReadingsInTimeRange(id,newStart,Long.MAX_VALUE).any { it.value!=130f })
            val archive=directory.listFiles()!!.single { it.name.startsWith("samples.dat.wear-") }
            assertArrayEquals(bytes,archive.readBytes())
        } finally { db.close();directory.deleteRecursively() }
    }

    @Test fun mixedOldNewWrongVariantAndUnknownWearInputsCannotPassTheRewriteBoundary() {
        val current=sources(newStart);val scope=SibionicsRebuildScope(newStart)
        assertTrue(scope.accepts(current,variant))
        assertFalse(scope.accepts(current+sourcedOld(),variant))
        assertFalse(scope.accepts(current.map { it.copy(variantId=SibionicsConstants.Variant.CHINESE.ordinal) },variant))
        assertFalse(SibionicsRebuildScope(0).accepts(current,variant))
        assertFalse(SibionicsRebuildScope(newStart,newStart until current.last().timestampMs).accepts(current,variant))
        assertFalse(scope.accepts(current.reversed(),variant))
    }
    private fun row(id:String,time:Long,value:Float,raw:Float)=HistoryReading(timestamp=time,sensorSerial=id,value=value,rawValue=raw,rate=null)
    private fun sourcedOld()=sources(oldStart).last()
}
