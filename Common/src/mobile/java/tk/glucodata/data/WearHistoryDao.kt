package tk.glucodata.data

import androidx.room.*

/** One audit row per changed reading, committed in the very same transaction as the correction. */
@Entity(tableName = "wear_revisions", indices = [Index(value = ["wearId", "revisedAt"])])
data class WearRevision(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val wearId: String, val sampleId: String, val revisedAt: Long,
    val oldVersion: String, val newVersion: String,
    val oldValue: Float, val oldRaw: Float, val newValue: Float, val newRaw: Float,
)

@Entity(tableName = "wear_cleanup")
data class WearCleanup(@PrimaryKey val id: String, val targets: String)

/** Stable IDs only. A new probe on the same transmitter always has a different wear key. */
@Entity(tableName = "wear_blocks")
data class WearBlock(@PrimaryKey val target: String)

internal fun HistoryReading.blockKeys() = listOfNotNull(
    wearSessionId?.let { "w:$it" }, cgmSampleId?.let { "s:$it" }
)

internal suspend fun WearHistoryDao.blocked(keys: Collection<String>) =
    keys.distinct().chunked(500).flatMap { blockedPage(it) }.toHashSet()

data class WearGroup(
    val device: String?, val wear: String?, val serial: String, val count: Int,
    val firstMs: Long, val lastMs: Long, val versions: Int,
)

@Dao
interface WearHistoryDao {
    @Query("DELETE FROM wear_blocks WHERE target IN (:keys)")
    suspend fun unblock(keys: List<String>)

    @Query("INSERT OR IGNORE INTO wear_blocks(target) SELECT 's:' || cgmSampleId FROM history_readings WHERE cgmSampleId IS NOT NULL")
    suspend fun blockAllStoredSamples()

    @Query("DELETE FROM wear_revisions")
    suspend fun clearRevisions()

    @Query("""SELECT EXISTS(SELECT 1 FROM history_readings WHERE cgmDeviceId IS NOT NULL
        OR cgmSampleId IS NOT NULL OR wearSessionId IS NOT NULL OR parameterVersionId IS NOT NULL
        OR probeQrId IS NOT NULL OR sensorSerial LIKE 'ANY:%' OR sensorSerial LIKE 'SIBI:%')
        OR EXISTS(SELECT 1 FROM wear_revisions) OR EXISTS(SELECT 1 FROM wear_blocks)
        OR EXISTS(SELECT 1 FROM wear_cleanup)""")
    suspend fun hasProtectedHistory(): Boolean

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun block(keys: List<WearBlock>)

    @Query("SELECT target FROM wear_blocks WHERE target LIKE 's:%'")
    suspend fun removedSamples(): List<String>

    @Query("SELECT target FROM wear_blocks WHERE target IN (:keys)")
    suspend fun blockedPage(keys: List<String>): List<String>

    @Query("SELECT * FROM history_readings WHERE wearSessionId IN (:wears)")
    suspend fun byWear(wears: List<String>): List<HistoryReading>


    @Query("SELECT * FROM wear_revisions WHERE sampleId IN (:ids) ORDER BY id")
    suspend fun revisionsFor(ids: List<String>): List<WearRevision>

    @Query("SELECT * FROM history_readings WHERE cgmSampleId IN (:ids)")
    suspend fun bySample(ids: List<String>): List<HistoryReading>

    @Query("DELETE FROM wear_revisions WHERE sampleId IN (:ids)")
    suspend fun deleteRevisions(ids: List<String>)

    @Query("DELETE FROM wear_revisions WHERE wearId=:id")
    suspend fun deleteWearRevisions(id: String)

    @Query("DELETE FROM history_readings WHERE id IN (:ids)")
    suspend fun remove(ids: List<Long>)

    @Query("SELECT COUNT(*) FROM wear_revisions WHERE wearId=:id")
    suspend fun revisionCount(id: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun enqueue(task: WearCleanup)

    // A multi-year deletion can exceed Android's CursorWindow. List keys only and
    // fetch the frozen JSON in bounded character segments when actually draining.
    @Query("SELECT id FROM wear_cleanup ORDER BY rowid")
    suspend fun pending(): List<String>

    @Query("SELECT substr(targets,:offset,100000) FROM wear_cleanup WHERE id=:id")
    suspend fun segment(id: String, offset: Int): String?

    @Query("SELECT * FROM history_readings WHERE cgmDeviceId=:device")
    suspend fun byDevice(device: String): List<HistoryReading>

    @Query("DELETE FROM wear_cleanup WHERE id=:id")
    suspend fun complete(id: String)

    @Query("SELECT * FROM history_readings WHERE sensorSerial IN (:names)")
    suspend fun bySerial(names: List<String>): List<HistoryReading>

    // Proven wears survive alias renames. A legacy source remains a separate, read-only group.
    @Query("""SELECT cgmDeviceId AS device,wearSessionId AS wear,MIN(sensorSerial) AS serial,
        COUNT(*) AS count,MIN(timestamp) AS firstMs,MAX(timestamp) AS lastMs,
        COUNT(DISTINCT parameterVersionId) AS versions FROM history_readings
        GROUP BY cgmDeviceId,wearSessionId,CASE WHEN wearSessionId IS NULL OR cgmDeviceId IS NULL THEN sensorSerial END
        ORDER BY lastMs DESC""")
    suspend fun groups(): List<WearGroup>

    @Query("""SELECT * FROM history_readings WHERE cgmDeviceId IS :device AND wearSessionId IS :wear
        AND ((:device IS NOT NULL AND :wear IS NOT NULL) OR sensorSerial=:serial)
        ORDER BY timestamp DESC, id DESC LIMIT :limit OFFSET :offset""")
    suspend fun page(device: String?, wear: String?, serial: String, limit: Int, offset: Int): List<HistoryReading>

    @Query("SELECT * FROM history_readings WHERE cgmDeviceId=:device AND wearSessionId=:wear ORDER BY timestamp,id")
    suspend fun readings(device: String, wear: String): List<HistoryReading>

    @Update suspend fun updateRows(rows: List<HistoryReading>): Int

    @Query("""SELECT (timestamp / 60000)*60000 FROM history_readings WHERE sensorSerial=:serial
        AND timestamp BETWEEN :first AND :last GROUP BY timestamp / 60000 HAVING COUNT(*)=1""")
    suspend fun uniqueMinutes(serial: String, first: Long, last: Long): List<Long>

    @Insert suspend fun log(rows: List<WearRevision>)

    @Query("SELECT * FROM wear_revisions WHERE wearId=:wear ORDER BY id DESC LIMIT :limit")
    suspend fun revisions(wear: String, limit: Int): List<WearRevision>

    @Query("DELETE FROM reading_uncertainty WHERE sensorSerial=:serial AND timestamp IN (:minutes)")
    suspend fun invalidateUncertainty(serial: String, minutes: List<Long>)

    @Query("""DELETE FROM reading_display WHERE sensorSerial=:serial AND timestamp IN (:minutes)
        AND ((viewMode IN (1,3))=:raw)""")
    suspend fun invalidateDisplay(serial: String, minutes: List<Long>, raw: Boolean)
}
