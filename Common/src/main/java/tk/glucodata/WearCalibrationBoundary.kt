package tk.glucodata

import android.content.Context

/** Shared identity boundary only; manufacturers still decide what proves a new probe. */
object WearCalibrationBoundary {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("wear_calibration_boundaries", Context.MODE_PRIVATE)
    @Synchronized fun begin(ctx: Context, id: String, startMs: Long) {
        if (startMs <= 0L) return
        val p = prefs(ctx)
        val starts = p.getString(id, "").orEmpty().split(',').mapNotNull(String::toLongOrNull)
        if (startMs in starts) return
        check(p.edit().putString(id, (starts + startMs).distinct().sorted().joinToString(",")).commit())
        CalibrationAccess.notifyExternalCalibrationPipelineChanged()
    }

    /** Historical calibrations remain usable for their historical wear, never for a later one. */
    fun starts(ctx: Context?, id: String): List<Long> =
        ctx?.let { prefs(it).getString(id, "") }.orEmpty().split(',').mapNotNull(String::toLongOrNull).sorted()

    fun window(ctx: Context?, id: String, sampleMs: Long): LongRange? = window(starts(ctx,id), sampleMs)

    fun window(starts: List<Long>, sampleMs: Long): LongRange? {
        if (starts.isEmpty()) return null
        val index = starts.binarySearch(sampleMs).let { if (it < 0) -it - 2 else it }
        val start = starts.getOrNull(index) ?: 0L
        val end = starts.getOrNull(index + 1) ?: Long.MAX_VALUE
        return start until end
    }
}
