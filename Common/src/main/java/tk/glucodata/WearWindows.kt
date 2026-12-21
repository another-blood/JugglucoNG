package tk.glucodata

import android.database.sqlite.SQLiteDatabase

/** All ranges use the original epoch, [start, end). Shrink overlaps, never extend gaps. */
internal object WearWindows {
    fun install(db: SQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS wears_by_start ON wears(device_id,start_ms)")
        db.execSQL("CREATE TABLE IF NOT EXISTS forgotten_wears(id TEXT PRIMARY KEY NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS forgotten_samples(id TEXT PRIMARY KEY NOT NULL)")
        closeOverlaps(db)
    }

    fun closeOverlaps(db: SQLiteDatabase, device: String? = null) {
        val scope = if (device == null) "" else " AND device_id=?"
        db.execSQL("""UPDATE wears SET end_ms=(
            SELECT MIN(n.start_ms) FROM wears n
            WHERE n.device_id=wears.device_id AND n.start_ms>wears.start_ms)
            WHERE EXISTS(SELECT 1 FROM wears n WHERE n.device_id=wears.device_id
                AND n.start_ms>wears.start_ms AND (wears.end_ms IS NULL OR n.start_ms<wears.end_ms))
            AND NOT EXISTS(SELECT 1 FROM wears n WHERE n.device_id=wears.device_id
                GROUP BY n.start_ms HAVING COUNT(*)>1) $scope""", listOfNotNull(device).toTypedArray())
    }

    fun conflict(db: SQLiteDatabase, id: String): Boolean = db.rawQuery("""
        SELECT 1 FROM wears w WHERE w.id=? AND (w.start_ms<=0 OR w.end_ms<=w.start_ms OR
            EXISTS(SELECT 1 FROM wears n WHERE n.device_id=w.device_id AND n.id<>w.id AND
              (w.end_ms IS NULL OR n.start_ms<w.end_ms) AND (n.end_ms IS NULL OR w.start_ms<n.end_ms)) OR
            EXISTS(SELECT 1 FROM samples s WHERE s.wear_id=w.id AND
              (s.timestamp_ms<w.start_ms OR s.timestamp_ms>=w.end_ms)))""", arrayOf(id)).use { it.moveToFirst() }
}
