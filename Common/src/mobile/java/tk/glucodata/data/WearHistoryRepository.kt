package tk.glucodata.data

import android.content.Context
import androidx.room.withTransaction
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import tk.glucodata.CgmProvenance
import tk.glucodata.CgmProvenanceStore
import tk.glucodata.GlucoseReadingSource

internal data class WearDetails(
    val family: String?, val start: Long?, val end: Long?,
    val versions: List<WearParameters>, val changes: List<WearRevision>,
    val conflict: Boolean = false, val revisionCount: Int = 0,
)

internal data class WearChange(val before: HistoryReading, val after: HistoryReading)
internal data class WearPlan(
    val group: WearGroup, val version: String, val originals: List<HistoryReading>,
    val changes: List<WearChange>, val skipped: Int,
)

/** Room owns the effective local version. The separate acquisition catalog stays immutable on replay. */
internal class WearHistoryRepository(
    private val context: Context,
    private val db: HistoryDatabase = HistoryDatabase.getInstance(context),
    private val catalog: CgmProvenanceStore = CgmProvenance.store(context),
) {
    private val dao = db.wearHistoryDao()
    suspend fun groups() = dao.groups()
    suspend fun remove(group: WearGroup) = WearRemoval.erase(context,db,catalog,listOf(group.serial),group)
    suspend fun pending() = dao.pending().isNotEmpty() || HistoryRestoreTask.pending(context)
    suspend fun retryCleanup() = wearMaintenance.withLock {
        WearRemoval.drain(context,db,catalog)
        ExportPackageExporter.resumeHistoryLocked(context)
    }

    fun families(groups: List<WearGroup>) = groups.mapNotNull { it.device }.distinct().mapNotNull { id ->
        catalog.entity("devices", id)?.getString("family")?.let { id to it }
    }.toMap()
    suspend fun page(group: WearGroup, page: Int) =
        dao.page(group.device, group.wear, group.serial, PAGE_SIZE, page * PAGE_SIZE)

    suspend fun details(group: WearGroup): WearDetails {
        val device = catalog.entity("devices", group.device)
        val family = device?.getString("family")
        val wear = group.wear
        val entry = catalog.entity("wears", wear)
        if (family == null || wear == null || entry == null || entry.getString("device_id") != group.device)
            return WearDetails(family, null, null, emptyList(), emptyList())
        val versions = catalog.versions(wear).mapNotNull { id ->
            val v = catalog.entity("parameter_versions", id) ?: return@mapNotNull null
            if (v.getString("wear_id") != wear) return@mapNotNull null
            val qrId = v.optString("qr_id").takeUnless { v.isNull("qr_id") }
            val qr = catalog.entity("probe_qrs", qrId)
            if (qrId != null && qr?.getString("family") != family) return@mapNotNull null
            val config = runCatching { JSONObject(v.getString("parameters_json")) }.getOrNull() ?: return@mapNotNull null
            WearParameters(id, qrId, qr?.getString("kind"), qr?.getString("fingerprint"),
                qr?.optLong("entered_at")?.takeIf { it > 0 }, v.getString("algorithm"), config, v.getLong("created_at"))
        }
        return WearDetails(family, entry.getLong("start_ms"), entry.optLong("end_ms").takeIf { it > 0 },
            versions, dao.revisions(wear, 20), catalog.hasWindowConflict(wear), dao.revisionCount(wear))
    }

    suspend fun preview(group: WearGroup, versionId: String): WearPlan {
        if (pending()) throw ReplayUnavailable("请先完成历史恢复或清理")
        val details = details(group)
        if (details.conflict) throw ReplayUnavailable("周期边界有冲突，已暂停重算，原始记录保留")
        val start = details.start ?: throw ReplayUnavailable("历史归属未确认，只能查看")
        val wear = requireNotNull(group.wear)
        val device = requireNotNull(group.device)
        val versions = details.versions.associateBy { it.id }
        val target = versions[versionId] ?: throw ReplayUnavailable("找不到本周期使用过的参数版本")
        val inputs = catalog.inputs(device, wear)
        if (dao.blocked(inputs.map { "s:${it.id}" }).isNotEmpty())
            throw ReplayUnavailable("本周期有已删除的采样，无法完整重放，已保留原值")
        if (inputs.any { it.time < start || it.time >= (details.end ?: Long.MAX_VALUE) })
            throw ReplayUnavailable("采样跨越周期边界，无法安全重算")
        val rows = dao.readings(device, wear)
        val samples = inputs.associateBy { it.id }
        val values = WearReplay(context, catalog).run(requireNotNull(details.family), wear, start, inputs, target)
        // Pre-v2 Anytime did not count active fingerstick anchors. Accept an old
        // value only if its own archived version reproduces it without any anchors.
        val unverified = rows.mapNotNull { versions[it.parameterVersionId] }.distinctBy { it.id }
            .filter { details.family == "anytime" && !it.config.has("active_references") }
        val legacy = mutableMapOf<Long, ReplayValue>()
        val byVersion = rows.groupBy { it.parameterVersionId }
        unverified.forEach { old ->
            val original = runCatching {
                WearReplay(context, catalog).run("anytime", wear, start, inputs, old)
            }.getOrDefault(emptyMap())
            byVersion[old.id].orEmpty().forEach { row -> original[row.timestamp]?.let { legacy[row.id] = it } }
        }
        val duplicate = rows.groupingBy { it.cgmSampleId }.eachCount()
        var eligible = 0
        val changes = rows.mapNotNull { row ->
            val prior = versions[row.parameterVersionId] ?: return@mapNotNull null
            val result = values[row.timestamp] ?: return@mapNotNull null
            val raw = result.raw ?: row.rawValue
            if (details.family == "anytime" && !prior.config.has("active_references")) {
                val original = legacy[row.id] ?: return@mapNotNull null
                if (original.value != row.value || original.raw != row.rawValue) return@mapNotNull null
            }
            if (row.source != GlucoseReadingSource.SENSOR || samples[row.cgmSampleId]?.time != row.timestamp ||
                duplicate[row.cgmSampleId] != 1 || prior.qrId != row.probeQrId || !prior.supported ||
                prior.config.optString("algorithm_revision") != target.config.optString("algorithm_revision") ||
                prior.config.optString("variant") != target.config.optString("variant") ||
                prior.config.optString("family") != target.config.optString("family") ||
                row.value <= 0f || !row.value.isFinite() || !row.rawValue.isFinite() || !result.value.isFinite() || result.value <= 0 ||
                !raw.isFinite()) return@mapNotNull null
            eligible++
            val updated = row.copy(value = result.value, rawValue = raw, parameterVersionId = target.id,
                probeQrId = target.qrId, rate = if (row.value == result.value) row.rate else null)
            if (row == updated) null else WearChange(row, updated)
        }
        if (eligible == 0) throw ReplayUnavailable("没有通过归属和算法校验的有效采样，保留原值")
        return WearPlan(group, versionId, rows, changes, rows.size - eligible)
    }

    suspend fun apply(plan: WearPlan): Int = wearMaintenance.withLock { applyLocked(plan) }

    private suspend fun applyLocked(plan: WearPlan): Int {
        if (plan.changes.isEmpty()) return 0
        val stale = "记录已变化，请重新预览"
        val verified = preview(plan.group, plan.version)
        if (plan != verified) throw ReplayUnavailable(stale)
        val group = plan.group
        val wear = requireNotNull(group.wear)
        val now = System.currentTimeMillis()
        return db.withTransaction {
            if (dao.readings(requireNotNull(group.device), wear) != verified.originals) throw ReplayUnavailable(stale)
            val changes = verified.changes
            for ((serial, items) in changes.groupBy { it.before.sensorSerial }) {
                items.chunked(500).forEach { page ->
                    if (db.historyDao().getDeletedTimestampsForSensor(serial, page.map { it.before.timestamp }).isNotEmpty())
                        throw ReplayUnavailable(stale)
                }
                // A display minute belongs to a single winning lane. Never invalidate another
                // sensor, an unaffected lane or a minute shared with an ambiguous legacy row.
                val first = items.first().before.timestamp / 60000 * 60000
                val last = items.last().before.timestamp / 60000 * 60000 + 59999
                val unique = dao.uniqueMinutes(serial, first, last).toSet()
                for (raw in listOf(false, true)) {
                    items.filter { (a,b) -> if (raw) a.rawValue != b.rawValue else a.value != b.value }
                        .map { it.before.timestamp / 60000 * 60000 }.filter { it in unique }.chunked(500).forEach {
                            dao.invalidateDisplay(serial, it, raw)
                            if (!raw) dao.invalidateUncertainty(serial, it)
                        }
                }
            }
            dao.log(changes.map { (a,b) -> WearRevision(wearId = wear, sampleId = requireNotNull(a.cgmSampleId),
                revisedAt = now, oldVersion = requireNotNull(a.parameterVersionId), newVersion = plan.version,
                oldValue = a.value, oldRaw = a.rawValue, newValue = b.value, newRaw = b.rawValue) })
            dao.updateRows(changes.map { it.after }).also { if (it != changes.size) throw ReplayUnavailable(stale) }
        }
    }

    companion object { const val PAGE_SIZE = 100 }
}
