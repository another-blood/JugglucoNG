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

data class WearGroup(
    val device: String?, val wear: String?, val serial: String, val count: Int,
    val firstMs: Long, val lastMs: Long, val versions: Int,
)

@Dao
interface WearHistoryDao {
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
