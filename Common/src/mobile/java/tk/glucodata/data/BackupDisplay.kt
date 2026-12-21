package tk.glucodata.data

/** A frozen display is the winner of a minute, never a value for all sensors in it. */
internal class BackupDisplay(readings: List<HistoryReading>, displays: List<ReadingDisplay>) {
    private fun HistoryReading.key() = sensorSerial to ReadingDisplay.minuteOf(timestamp)
    private val unique = readings.groupingBy { it.key() }.eachCount()
    private val owners = displays.filter { it.isUsable }.associateBy { it.sensorSerial to it.timestamp }
    fun owner(row: HistoryReading): ReadingDisplay? = owners[row.key()]?.takeIf { unique[row.key()] == 1 }
    fun sealed(row: HistoryReading, mode: Int, now: Long): Float? = owner(row)?.takeIf {
        it.isSealedAt(now, ReadingDisplay.sealGraceMs()) && (it.viewMode in listOf(1,3)) == (mode in listOf(1,3))
    }?.displayMgdl
}
