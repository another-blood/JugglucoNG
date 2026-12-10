package tk.glucodata

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tk.glucodata.drivers.anytime.*
import tk.glucodata.drivers.sibionics.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, manifest = Config.NONE)
class CgmDriverProvenanceTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val start = 1_790_000_000_000L
    private val id = "ANY:AA:BB:CC:DD:EE:FF"
    private val family get() = AnytimeConstants.resolveFamily("SN8760000835")
    private fun anytime(qr: AnytimeQrCalibration?, verified: Boolean = true) =
        AnytimeProvenance.context(context, id, start, verified, qr, family, "MODEL", 10, 0, 0)

    @Test fun anytimeDefaultsAreExplicitAndQrDoesNotEstablishAnUnverifiedWear() {
        AnytimeRegistry.ensureSensorRecord(context, id, "AA:BB:CC:DD:EE:FF", "CT4")
        val defaults = anytime(null)
        assertEquals(1.13, defaults.parameters.getDouble("effective_mk4_k0"), 0.0001)
        assertEquals(0.30, defaults.parameters.getDouble("effective_linear_k"), 0.0001)
        assertTrue(defaults.parameters.getBoolean("uses_default_parameters")); assertNull(defaults.qr)
        val code = AnytimeQr.parse("AB34567")!!
        val unverified = anytime(code, false)
        assertNull(unverified.driverWearId); assertNull(unverified.wearStartMs)
    }

    @Test fun anytimeQrVersionsKeepTheWearButPhysicalRolloverInvalidatesThePreviousQr() {
        AnytimeRegistry.ensureSensorRecord(context, id, "AA:BB:CC:DD:EE:FF", "CT4")
        val a = AnytimeQr.parse("a61061B")!!; val b = AnytimeQr.parse("AB34567")!!
        AnytimeWearStore.bindQr(context, id, a.rawQr, start)
        val before = anytime(a)
        AnytimeWearStore.bindQr(context, id, b.rawQr, start)
        val changed = anytime(b)
        assertEquals(before.driverWearId, changed.driverWearId)
        assertEquals(a.rawQr, before.qr); assertEquals(b.rawQr, changed.qr)
        assertEquals(a.k.toDouble(), before.parameters.getDouble("effective_mk4_k0"), 0.0)
        AnytimeWearStore.rollover(context, id, false)
        val next = anytime(null)
        assertNotEquals(before.driverWearId, next.driverWearId)
        assertFalse(AnytimeWearStore.matched(context, id)); assertNull(next.qr)
        assertEquals(start, before.wearStartMs)
    }

    @Test fun sibionicsLearningPackagingIdentityRetainsWearClockAndJournalUntilLiveProof() {
        val ble = "P225043JMV"
        val old = SibionicsRegistry.ensureSensorRecord(context, ble, "AA:BB:CC:DD:EE:FF", ble, SibionicsConstants.Variant.SIBIONICS2)
        val wear = SibionicsRegistry.wearSessionId(context, old.sensorId)
        val journal = SibionicsRegistry.journalStorageKey(context, old.sensorId)
        SibionicsRegistry.saveStartTimeMs(context, old.sensorId, start)
        SibionicsRegistry.saveAlgorithmCheckpoint(context, old.sensorId, 700, byteArrayOf(1, 2))
        val qr = "\u001D0106972831641476112602081727080710LT46260201C\u001D21EU2VCZUQPSHD5Q"
        val learned = SibionicsRegistry.ensureSensorRecord(context, qr, null, null, old.variant, bleNameOverride = ble)
        assertNotEquals(old.sensorId, learned.sensorId)
        assertEquals(wear, SibionicsRegistry.wearSessionId(context, learned.sensorId))
        assertEquals(start, SibionicsRegistry.currentProbeStartMs(context, learned.sensorId))
        assertEquals(journal, SibionicsRegistry.journalStorageKey(context, learned.sensorId))
        assertArrayEquals(byteArrayOf(1, 2), SibionicsRegistry.loadAlgorithmState(context, learned.sensorId))
        assertNull(SibionicsRegistry.loadProbeCode(context, learned.sensorId))
        val pending = SibionicsRegistry.pendingProbeQr(context, learned.sensorId)!!
        assertFalse(SibionicsRegistry.probeChanged(context, learned.sensorId))
        assertTrue(SibionicsRegistry.activatePendingProbeQr(context, learned.sensorId, start, pending.confirmedAtMs + 60_000))
        assertEquals(wear, SibionicsRegistry.wearSessionId(context, learned.sensorId))
        assertNull(SibionicsRegistry.loadAlgorithmState(context, learned.sensorId))
    }

    @Test fun validatedGs1PrintedSerialCanBeAdoptedButBareConnectionSerialStillCannotBeEntered() {
        val record = SibionicsRegistry.ensureSensorRecord(context, "P225043JMV", null, "P225043JMV", SibionicsConstants.Variant.SIBIONICS2)
        val printed = "P2260201675KKW78"
        assertNull(SibionicsRegistry.decodeProbeQr(printed))
        val label = "\u001D0106972831641476112602081727080710LT46260201C\u001D21$printed"
        val entered = start + 700 * 60_000
        SibionicsRegistry.saveStartTimeMs(context, record.sensorId, start)
        assertTrue(SibionicsRegistry.stageCurrentProbeQr(context, record.sensorId, label, start, entered))
        assertTrue(SibionicsRegistry.activatePendingProbeQr(context, record.sensorId, start, entered + 60_000))
        assertEquals(printed, SibionicsRegistry.loadProbeCode(context, record.sensorId))
        assertEquals(1.73f, SibionicsProbeCalibration.sensitivity(printed)!!, 0.0f)
    }

    @Test fun newSibionicsProbeCannotInheritSensitivityEncodedInTheOldPrintedShortCode() {
        val label = "\u001D0106972831641476112602081727080710LT46260201C\u001D21P2260201675KKW78"
        val record = SibionicsRegistry.ensureSensorRecord(context, label, "AA:BB:CC:DD:EE:FF", null, SibionicsConstants.Variant.SIBIONICS2)
        assertEquals(1.73f, SibionicsRegistry.automaticProbeSensitivity(context, record.sensorId, record.shortCode, record.variant,
            SibionicsRegistry.loadProbeCode(context, record.sensorId)), 0.0001f)
        assertEquals(1.73f, SibionicsSensitivity.tryDecode(record.shortCode)!!, 0.0001f)
        SibionicsRegistry.archiveProbe(context, record.sensorId, true)
        assertTrue(SibionicsRegistry.legacyProbeCalibrationInvalidated(context, record.sensorId))
        assertNull(SibionicsRegistry.loadProbeCode(context, record.sensorId))
        assertEquals(1.44f, SibionicsRegistry.automaticProbeSensitivity(context, record.sensorId, record.shortCode, record.variant, null), 0.0001f)
        assertEquals(record.shortCode, SibionicsRegistry.loadShortCode(context, record.sensorId)) // pairing identity is retained
        SibionicsRegistry.saveAlgorithmCheckpoint(context, record.sensorId, 10, byteArrayOf(9))
        assertTrue(SibionicsRegistry.persistCurrentProbeQr(context, record.sensorId, "EU2VCZUQPSHD5Q"))
        assertNull(SibionicsRegistry.loadAlgorithmState(context, record.sensorId))
        assertTrue(SibionicsRegistry.probeRebuildPending(context, record.sensorId))
        assertTrue(SibionicsRegistry.persistCurrentProbeQr(context, record.sensorId, "145TUMXYK4S46V"))
        assertFalse(SibionicsRegistry.legacyProbeCalibrationInvalidated(context, record.sensorId))
        assertEquals(1.75f, SibionicsRegistry.automaticProbeSensitivity(context, record.sensorId, record.shortCode, record.variant,
            SibionicsRegistry.loadProbeCode(context, record.sensorId)), 0.0001f)
    }

    @Test fun sibionicsRuntimeSnapshotUsesActualManualCoefficientNotNewSavedQr() {
        val record = SibionicsRegistry.ensureSensorRecord(context, "P225043JMV", "AA:BB:CC:DD:EE:FF", "P225043JMV", SibionicsConstants.Variant.SIBIONICS2)
        val snapshot = SibionicsProvenance.context(context, record.sensorId, start, true, record.variant,
            "EU2VCZUQPSHD5Q", 1.50f, true, SibionicsAlgorithmSelection.STOCK, 10)
        assertTrue(snapshot.parameters.getBoolean("manual_override"))
        assertEquals(1.5, snapshot.parameters.getDouble("effective_initial_sensitivity"), 0.0)
        assertEquals(1.73, snapshot.parameters.getDouble("factory_sensitivity"), 0.0001)
        val previousWear = snapshot.driverWearId
        SibionicsRegistry.archiveProbe(context, record.sensorId, true)
        val next = SibionicsProvenance.context(context, record.sensorId, start + 15 * 86400_000, true, record.variant,
            null, 1.44f, false, SibionicsAlgorithmSelection.STOCK, 0)
        assertNotEquals(previousWear, next.driverWearId)
        assertNull(next.qr); assertTrue(next.parameters.getBoolean("uses_default_parameters"))
        assertEquals("EU2VCZUQPSHD5Q", snapshot.qr)
    }
}
