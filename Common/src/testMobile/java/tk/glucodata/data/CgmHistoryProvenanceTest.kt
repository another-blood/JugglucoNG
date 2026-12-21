package tk.glucodata.data

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tk.glucodata.*
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, manifest = Config.NONE)
class CgmHistoryProvenanceTest {
    private val start = 1_790_000_000_000L
    private fun row(time: Long, value: Float = 100f, serial: String = "ANY:AA:BB:CC:DD:EE:FF") =
        HistoryReading(timestamp = time, sensorSerial = serial, value = value, rawValue = 90f, rate = 0.1234f, firstStoredAt = 1234L)
    private fun acquisition(serial: String, wear: String = "wear-a", qr: String? = "qr-a", coefficient: Double = 1.19) =
        CgmAcquisitionContext(if (serial.startsWith("ANY:")) "anytime" else "sibionics", serial,
            "registered_source", setOf(serial), "$serial/$wear", start, qr, "FACTORY", start, "MODEL-v1", JSONObject().put("k0", coefficient))
    private fun evidence(store: CgmProvenanceStore, serial: String, time: Long, value: Float = 110f,
        wear: String = "wear-a", qr: String? = "qr-a", rewrite: Boolean = false): CgmComputedReading {
        val binding = store.capture(acquisition(serial, wear, qr),
            listOf(CgmAcquiredSample(time, 1, "original-raw", value, 90f, rewrite)))[time]
        return CgmComputedReading(time, value, 90f, binding = binding)
    }
    private fun fixture(test: suspend (HistoryDatabase, HistoryRepository, CgmProvenanceStore) -> Unit): Unit = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(context, HistoryDatabase::class.java).allowMainThreadQueries().build()
        val store = CgmProvenanceStore(context, "history-provenance-${UUID.randomUUID()}.db")
        try { test(db, HistoryRepository(db), store) } finally { db.close(); store.close() }
    }

    @Test fun updatingCurrentQrDoesNotReclassifyOrRewriteLegacyValuesForEitherDriver() = fixture { db, repo, store ->
        for (serial in listOf("ANY:AA:BB:CC:DD:EE:FF", "SIBI:P225043JMV")) {
            val time = start + 60_000
            db.historyDao().insert(row(time, serial = serial))
            val before = db.historyDao().getLatestReadingForSensor(serial)!!
            val offered = evidence(store, serial, time, qr = "new-current-qr")
            val actual = repo.prepareCgmReadings(serial, listOf(offered)).single()
            assertEquals(before.timestamp, actual.timestampMs); assertEquals(before.value, actual.valueMgdl)
            assertNull(actual.binding)
            assertTrue(repo.storeReadingsReplacingSensorBuckets(serial, listOf(CgmHistoryProvenance.row(serial, offered)), 60_000))
            assertEquals(before, db.historyDao().getLatestReadingForSensor(serial))
        }
    }

    @Test fun confirmedSameWearRevisionChangesValuesButKeepsIdsEpochAndFirstArrival() = fixture { db, repo, store ->
        val serial = "SIBI:P225043JMV"; val time = start + 60_000
        db.historyDao().insert(row(time, serial = serial))
        val before = db.historyDao().getLatestReadingForSensor(serial)!!
        val revised = evidence(store, serial, time, rewrite = true)
        val actual = repo.prepareCgmReadings(serial, listOf(revised)).single()
        assertEquals(110f, actual.valueMgdl); assertNotNull(actual.binding)
        assertTrue(repo.storeReadingsReplacingSensorBuckets(serial, listOf(CgmHistoryProvenance.row(serial, actual)), 60_000,
            authorizedCgmRevisions = setOf(actual.binding!!.sampleId)))
        val after = db.historyDao().getLatestReadingForSensor(serial)!!
        assertEquals(before.id, after.id); assertEquals(before.timestamp, after.timestamp)
        assertEquals(before.firstStoredAt, after.firstStoredAt); assertEquals(110f, after.value)
        assertEquals(revised.binding!!.wearId, after.wearSessionId)
    }

    @Test fun asyncQueuedSampleKeepsItsOriginalVersionEvenWhenTheNewVersionGivesTheSameValue() = fixture { db, repo, store ->
        val serial = "ANY:AA:BB:CC:DD:EE:FF"; val time = start + 60_000
        val queued = evidence(store, serial, time, value = 100f, qr = "factory-a")
        val changed = evidence(store, serial, time, value = 100f, qr = "factory-b", rewrite = true)
        assertNotEquals(queued.binding!!.parameterVersionId, changed.binding!!.parameterVersionId)
        repo.storeReadingsReplacingSensorBuckets(serial, listOf(CgmHistoryProvenance.row(serial, queued)), 60_000)
        val stored = db.historyDao().getLatestReadingForSensor(serial)!!
        assertEquals(queued.binding.parameterVersionId, stored.parameterVersionId)
        assertEquals(queued.binding.qrId, stored.probeQrId)
    }

    @Test fun anotherWearOrAnUnknownNativeResyncCannotReplaceAKnownBinding() = fixture { db, repo, store ->
        val serial = "ANY:AA:BB:CC:DD:EE:FF"; val time = start + 60_000
        val first = evidence(store, serial, time)
        repo.storeReadingsReplacingSensorBuckets(serial, listOf(CgmHistoryProvenance.row(serial, first)), 60_000)
        val original = db.historyDao().getLatestReadingForSensor(serial)!!
        repo.storeReadingsReplacingSensorBuckets(serial, listOf(row(time, 250f)), 60_000)
        assertEquals(original, db.historyDao().getLatestReadingForSensor(serial))
        val foreign = CgmHistoryProvenance.row(serial, first).copy(value = 300f, wearSessionId = "different-wear")
        repo.storeReadingsReplacingSensorBuckets(serial, listOf(foreign), 60_000, authorizedCgmRevisions = setOf(first.binding!!.sampleId))
        assertEquals(original, db.historyDao().getLatestReadingForSensor(serial))
    }

    @Test fun alignedSubMinuteHistoryIsNotMovedToAnIncomingRoundedTimestamp() = fixture { db, repo, store ->
        val serial = "ANY:AA:BB:CC:DD:EE:FF"; val aligned = start / 60_000 * 60_000 + 65_321
        val rounded = aligned / 60_000 * 60_000
        db.historyDao().insert(row(aligned))
        val before = db.historyDao().getLatestReadingForSensor(serial)!!
        val incoming = evidence(store, serial, rounded, rewrite = true)
        val prepared = repo.prepareCgmReadings(serial, listOf(incoming)).single()
        assertEquals(aligned, prepared.timestampMs); assertEquals(before.value, prepared.valueMgdl)
        repo.storeReadingsReplacingSensorBuckets(serial, listOf(CgmHistoryProvenance.row(serial, incoming)), 60_000,
            authorizedCgmRevisions = setOf(incoming.binding!!.sampleId))
        assertEquals(before, db.historyDao().getLatestReadingForSensor(serial))
        assertEquals(1, db.historyDao().getCount())
    }

    @Test fun twoDriversSameMinuteAndHistoricalWearRemainIsolatedAcrossExplicitRevision() = fixture { db, repo, store ->
        val time = start + 60_000
        val oldTime = time - 15 * 86400_000
        db.historyDao().insertAll(listOf(row(oldTime), row(time), row(time, 160f, "SIBI:P225043XYZ")))
        val before = db.historyDao().getReadingsBetween(oldTime, time)
        val revised = evidence(store, "ANY:AA:BB:CC:DD:EE:FF", time, rewrite = true)
        val actual = repo.prepareCgmReadings("ANY:AA:BB:CC:DD:EE:FF", listOf(revised))
        repo.storeReadingsReplacingSensorBuckets("ANY:AA:BB:CC:DD:EE:FF", actual.map { CgmHistoryProvenance.row("ANY:AA:BB:CC:DD:EE:FF", it) }, 60_000,
            authorizedCgmRevisions = setOf(revised.binding!!.sampleId))
        val after = db.historyDao().getReadingsBetween(oldTime, time)
        assertEquals(before.filter { it.timestamp == oldTime || it.sensorSerial == "SIBI:P225043XYZ" },
            after.filter { it.timestamp == oldTime || it.sensorSerial == "SIBI:P225043XYZ" })
        assertEquals(before.map { it.id }, after.map { it.id })
    }

    @Test fun confirmedPartialRewriteOnlyReleasesChangedLanesOfAcceptedSamples() = fixture { db, repo, _ ->
        val serial = "SIBI:P225043JMV"
        val samples = (0..6).map { index ->
            row(start + index * 60_000L, serial = serial).copy(
                cgmSampleId = "sample-$index", cgmDeviceId = "device", wearSessionId = "wear",
                parameterVersionId = "prior",
            )
        }
        val displays = samples.mapIndexed { i, source ->
            ReadingDisplay(ReadingDisplay.minuteOf(source.timestamp), if (i == 6) "other" else serial,
                151f, if (i in 3..4) 1 else 0, 1L, start)
        }
        db.historyDao().insertAll(samples)
        db.readingDisplayDao().sealAll(displays)
        val offered = samples.mapIndexedNotNull { i, source ->
            when (i) {
                0, 3, 6 -> source.copy(value = 119f)
                1 -> null
                2 -> source.copy(wearSessionId = "other", value = 200f)
                4 -> source.copy(rawValue = 103f)
                else -> source
            }?.copy(parameterVersionId = "after")
        }
        assertTrue(repo.storeReadingsReplacingSensorBuckets(serial, offered, 60_000L,
            authorizedCgmRevisions = offered.mapNotNull { it.cgmSampleId }.toSet()))
        val remaining = db.readingDisplayDao().getBetween(0, Long.MAX_VALUE)
        assertEquals(displays.filterIndexed { i, _ -> i != 0 && i != 4 }.toSet(), remaining.toSet())
    }

    @Test fun blockedWearCannotReachTheNativeMirrorThroughAnUntombstonedTimestamp() = fixture { db, repo, store ->
        val serial = "ANY:AA:BB:CC:DD:EE:FF"
        val late = evidence(store, serial, start + 60_123)
        val wear = requireNotNull(late.binding?.wearId)
        db.wearHistoryDao().block(listOf(WearBlock("w:$wear")))
        assertTrue(repo.prepareCgmReadings(serial, listOf(late)).isEmpty())
        assertEquals(0, db.historyDao().getCount())
    }
}
