package tk.glucodata.healthinsights

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import tk.glucodata.BuildConfig
import tk.glucodata.HealthConnectSources
import tk.glucodata.data.HistoryDatabase
import java.io.File
import java.io.BufferedWriter
import java.time.Instant
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.security.MessageDigest

internal object HealthInsightExport {
    suspend fun create(context: Context, coordinator: HealthInsightCoordinator, database: HistoryDatabase? = null, selection: HealthExportSelection = HealthExportSelection(),
        resolveSource: (Context, HealthConnectSources, String) -> HealthConnectSources.Source = { ctx, store, serial -> HealthConnectSources.resolve(ctx, store, serial) }): File {
        val build: suspend () -> File = { snapshot(context, coordinator, database, selection, resolveSource) }
        return if (selection.includeHealth) coordinator.afterRefreshSnapshot(build) else build()
    }
    private suspend fun snapshot(context: Context, coordinator: HealthInsightCoordinator, database: HistoryDatabase?, selection: HealthExportSelection, resolveSource: (Context, HealthConnectSources, String) -> HealthConnectSources.Source): File =
        withContext(Dispatchers.IO) {
            val cutoff = Instant.now()
            val folder = File(context.cacheDir, "health-export-${UUID.randomUUID()}").apply { check(mkdirs()) }
            val output = File(context.cacheDir, "juggluco-${if (selection.includeHealth) "health" else "cgm"}-export-${cutoff.toEpochMilli()}-${UUID.randomUUID().toString().take(8)}.zip")
            val sourceStore = HealthConnectSources(context)
            val sourceCatalog = mutableMapOf<String, HealthConnectSources.Source>()
            try {
                var samsungCount = 0; var hcCount = 0
                val activeSource = coordinator.source()
                val caches = if(selection.includeHealth) coordinator.cachedStores() else emptyList()
                File(folder, "samsung-records.jsonl").bufferedWriter().use { samsung ->
                    File(folder, "health-connect-records.jsonl").bufferedWriter().use { hc ->
                        File(folder, "series.jsonl").bufferedWriter().use { series ->
                            File(folder, "relations.jsonl").bufferedWriter().use { relations ->
                                caches.forEach { (source, cache) ->
                                    val count = cache.snapshot(if(source == HealthDataSource.SAMSUNG) samsung else hc, series, relations)
                                    if(source == HealthDataSource.SAMSUNG) samsungCount = count else hcCount = count
                                }
                            }
                        }
                    }
                }
                val states = caches.flatMap { (source,cache) -> cache.states().onEach { it.put("active_source",source == activeSource) } }
                val db = database ?: HistoryDatabase.getInstance(context)
                var glucoseCount = 0; var journalCount = 0
                var min = Long.MAX_VALUE; var max = 0L
                // Separate source snapshot validated against concurrent Room commits; no writer transaction.
                StableHistoryRead.run(db) {
                    glucoseCount = 0; journalCount = 0; min = Long.MAX_VALUE; max = 0L
                    sourceCatalog.clear()
                    val cgmProvenance = CgmProvenanceExport(context, coordinator.store)
                    val wearCatalog = mutableMapOf<String, List<Pair<String, Long>>>()
                    fun wears(source: HealthConnectSources.Source) = wearCatalog.getOrPut(source.serial) { sourceStore.knownWears(source.serial) }
                    selection.sensors.sorted().forEach { serial -> sourceCatalog[serial] = resolveSource(context, sourceStore, serial) }
                    val reviewFlags = mutableMapOf<Long, List<String>>()
                    val previous = mutableMapOf<String, tk.glucodata.data.HistoryReading>()
                    var auditTime = -1L; var auditSerial = ""
                    while (true) {
                        val page = db.historyDao().healthExportTimePage(auditTime, auditSerial, cutoff.toEpochMilli(), 1000)
                        if (page.isEmpty()) break
                        for (reading in page) {
                            auditTime = reading.timestamp; auditSerial = reading.sensorSerial
                            if (!selection.accepts(reading.sensorSerial)) continue
                            val source = sourceCatalog.getOrPut(reading.sensorSerial) { resolveSource(context, sourceStore, reading.sensorSerial) }
                            val wearStart = cgmProvenance.wearStart(reading)
                            val flags = HealthGlucoseAudit.flags(reading, previous[reading.sensorSerial], wearStart)
                            if (flags.isNotEmpty()) reviewFlags[reading.id] = flags
                            previous[reading.sensorSerial] = reading
                        }
                    }
                    File(folder, "recorded-display.jsonl").bufferedWriter().use { displayWriter ->
                        File(folder, "uncertainty.jsonl").bufferedWriter().use { uncertaintyWriter ->
                            File(folder, "glucose.jsonl").bufferedWriter().use { writer ->
                                File(folder, "journal.jsonl").bufferedWriter().use { journal ->
                                    var after = 0L
                                    while (true) {
                                        val page = db.historyDao().healthExportPage(after, cutoff.toEpochMilli(), 1000)
                                        if (page.isEmpty()) break
                                        for (reading in page) {
                                            after = reading.id
                                            if (!selection.accepts(reading.sensorSerial)) continue
                                            val sensor = sourceCatalog.getOrPut(reading.sensorSerial) { resolveSource(context, sourceStore, reading.sensorSerial) }
                                            val stamp = Instant.ofEpochMilli(reading.timestamp)
                                            val id = coordinator.store.alias("juggluco", "blood_glucose", "${reading.sensorSerial}:${reading.timestamp}")
                                            val row = HealthCanonical.base(id, "blood_glucose", HealthCanonical.time(stamp, stamp, null), "juggluco", cutoff)
                                            row.put("granularity", "point")
                                            row.getJSONObject("source").put("app_id", BuildConfig.APPLICATION_ID).put("sensor_alias", coordinator.store.alias("juggluco", "sensor", reading.sensorSerial)).put("method", reading.source)
                                            row.getJSONObject("source").put("source_uid_alias", coordinator.store.alias("juggluco", "source_uid", sensor.uid))
                                                .put("local_lookup_id", sensor.shortId)
                                                .put("wear_session_alias", JSONObject.NULL)
                                            row.getJSONObject("metrics").put("glucose", HealthCanonical.metric(reading.value, "mg/dL")).put("device_glucose", HealthCanonical.metric(reading.rawValue, "mg/dL"))
                                            row.getJSONObject("attributes").put("glucose_policy", "stored_auto_and_raw_mgdl_v1").put("display_calibration_applied", false).put("channel_semantics", "stored Auto value and separate raw lane; not an extra conversion or manual time correction")
                                            row.getJSONObject("attributes").put("channel_provenance", HealthGlucoseAudit.channelContract(sensor))
                                                .put("quality_review_policy", HealthGlucoseAudit.POLICY).put("timestamp_precision", "millisecond_storage")
                                            val flags = row.getJSONObject("quality").getJSONArray("flags")
                                            reviewFlags[reading.id].orEmpty().forEach(flags::put)
                                            cgmProvenance.annotate(row, reading)
                                            reading.rate?.let { row.getJSONObject("metrics").put("rate", HealthCanonical.metric(it, "mg/dL/min")) }
                                            row.getJSONObject("quality").put("normalization", "complete")
                                            writer.line(row); glucoseCount++; min = minOf(min, reading.timestamp); max = maxOf(max, reading.timestamp)
                                        }
                                    }
                                    var displayAfter = -1L
                                    while (true) {
                                        val page = db.readingDisplayDao().getRecoveryPage(displayAfter, 1000)
                                        if (page.isEmpty()) break
                                        val links = db.historyDao().healthDisplayLinks(displayAfter, page.last().timestamp, cutoff.toEpochMilli()).associateBy { it.minuteMs }
                                        for (display in page) {
                                            displayAfter = display.timestamp
                                            if (!selection.accepts(display.sensorSerial) || display.timestamp > cutoff.toEpochMilli()) continue
                                            sourceCatalog.getOrPut(display.sensorSerial) { resolveSource(context, sourceStore, display.sensorSerial) }
                                            val link = links[display.timestamp]?.takeIf { it.serial == display.sensorSerial }
                                            val sample = link?.sampleMs?.takeIf { link.candidateCount == 1 }
                                            displayWriter.line(JSONObject().put("timestamp_epoch_ms", display.timestamp)
                                                .put("sensor_alias", coordinator.store.alias("juggluco", "sensor", display.sensorSerial))
                                                .put("display_mgdl", display.displayMgdl).put("view_mode", display.viewMode)
                                                .put("calibration_fingerprint", display.calibrationFingerprint).put("recorded_at_epoch_ms", display.recordedAt)
                                                .put("timestamp_precision", "minute_bucket").put("timestamp_semantics", "start of presented minute; not a rewritten sampling instant")
                                                .put("source_record_id", sample?.let { coordinator.store.alias("juggluco", "blood_glucose", "${display.sensorSerial}:$it") } ?: JSONObject.NULL)
                                                .put("source_timestamp_epoch_ms", sample ?: JSONObject.NULL).put("source_timestamp_precision", if (sample == null) JSONObject.NULL else "millisecond_storage")
                                                .put("association_candidate_count", link?.candidateCount ?: 0)
                                                .put("association_basis", if (sample != null) "unique_stored_sensor_sample_in_same_minute" else if ((link?.candidateCount ?: 0) > 1) "ambiguous_same_minute" else "no_stored_sample_in_same_minute"))
                                        }
                                    }
                                    var uncertaintyAfter = -1L; var uncertaintySensor = ""
                                    while (true) {
                                        val page = db.readingUncertaintyDao().getRecoveryPage(uncertaintyAfter, uncertaintySensor, 1000)
                                        if (page.isEmpty()) break
                                        for (value in page) {
                                            uncertaintyAfter = value.timestamp; uncertaintySensor = value.sensorSerial
                                            if (!selection.accepts(value.sensorSerial) || value.timestamp > cutoff.toEpochMilli()) continue
                                            sourceCatalog.getOrPut(value.sensorSerial) { resolveSource(context, sourceStore, value.sensorSerial) }
                                            uncertaintyWriter.line(JSONObject().put("timestamp_epoch_ms", value.timestamp)
                                                .put("sensor_alias", coordinator.store.alias("juggluco", "sensor", value.sensorSerial))
                                                .put("lower_mgdl", value.lowerMgdl).put("upper_mgdl", value.upperMgdl).put("interval_mass", value.intervalMass)
                                                .put("confidence", value.confidence ?: JSONObject.NULL).put("artifact_probability", value.artifactProbability ?: JSONObject.NULL))
                                        }
                                    }
                                    var journalAfter = 0L
                                    while (selection.includeHealth) {
                                        val page = db.journalDao().getRecoveryEntriesPage(journalAfter, 1000)
                                        if (page.isEmpty()) break
                                        for (entry in page) {
                                            journalAfter = entry.id
                                            if (entry.createdAt > cutoff.toEpochMilli()) continue
                                            val id = coordinator.store.alias("juggluco", "journal", entry.recoveryId ?: entry.id.toString())
                                            val end = Instant.ofEpochMilli(entry.timestamp + (entry.durationMinutes ?: 0) * 60_000L)
                                            val row = HealthCanonical.base(id, "journal_${entry.entryType}", HealthCanonical.time(Instant.ofEpochMilli(entry.timestamp), end, null), "juggluco", cutoff)
                                            row.getJSONObject("source").put("app_id", BuildConfig.APPLICATION_ID).put("method", entry.originSource ?: entry.source)
                                            row.getJSONObject("attributes").put("title", entry.title).put("note", entry.note ?: JSONObject.NULL).put("amount", entry.amount ?: JSONObject.NULL).put("entry_type", entry.entryType)
                                                .put("duration_minutes", entry.durationMinutes ?: JSONObject.NULL).put("intensity", entry.intensity ?: JSONObject.NULL)
                                                .put("protein_grams", entry.proteinGrams ?: JSONObject.NULL).put("fat_grams", entry.fatGrams ?: JSONObject.NULL)
                                                .put("insulin_curve_snapshot", entry.insulinCurveJsonSnapshot ?: JSONObject.NULL)
                                            entry.glucoseValueMgDl?.let { row.getJSONObject("metrics").put("glucose", HealthCanonical.metric(it, "mg/dL")) }
                                            val journalFields = journalFields(entry)
                                            for (key in listOf("sensorSerial", "sourceRecordId", "recoveryId", "nsRemoteId")) {
                                                val raw = journalFields.optString(key)
                                                if (raw.isNotEmpty() && raw != "null") journalFields.put(key, coordinator.store.alias("juggluco", key, raw))
                                            }
                                            row.getJSONObject("attributes").put("journal_fields", journalFields)
                                            journal.line(row); journalCount++
                                        }
                                    }
                                }
                            }
                        }
                    }
                    cgmProvenance.writeCatalog(folder)
                }
                File(folder, "glucose-sources.jsonl").bufferedWriter().use { writer -> sourceCatalog.toSortedMap().forEach { (serial, source) ->
                    writer.line(HealthGlucoseAudit.sourceEntry(coordinator.store, serial, source, sourceStore.knownWears(source.serial)))
                } }
                val partial = states.filter { it.optBoolean("active_source") }.any { it.optString("status") !in setOf("success", "association_permission") || !it.isNull("deletion_history_gap") }
                val manifest = JSONObject().put("schema_version", "0.5.0").put("exported_at_utc", cutoff.toString()).put("cutoff_epoch_ms", cutoff.toEpochMilli())
                    .put("quality_review_policy", HealthGlucoseAudit.policy())
                    .put("display_link_policy", "unique same stored sensor + minute bucket; original sample timestamp retained; ambiguous/missing linkage remains null; not an independently captured historical measurement ID")
                    .put("health_source", JSONObject().put("selected_provider", activeSource.provider).put("selection_policy", "only selected provider refreshed; timeline/analysis uses selected provider only; export retains both provider caches in separate streams, never merge or sum mirrored platform data"))
                    .put("scope", if (selection.includeHealth) "all_valid_local_records_all_sensors_all_channels_both_health_source_caches_and_journal" else "selected_cgm_all_local_history_all_channels")
                    .put("selection", JSONObject().put("mode", selection.scope.name).put("health_and_journal_included", selection.includeHealth)
                        .put("sensor_aliases", JSONArray(sourceCatalog.keys.map { coordinator.store.alias("juggluco", "sensor", it) })))
                    .put("source_snapshots", if (selection.includeHealth) "Separate health-provider cache locks, then Room pages validated by a dedicated read-only data_version connection; concurrent changes retry; no cross-database atomicity claimed" else "Only selected CGM: Room pages validated by a dedicated read-only data_version connection; concurrent changes retry; Both health providers and journal excluded")
                    .put("counts", JSONObject().put("blood_glucose", glucoseCount).put("samsung_health", samsungCount).put("health_connect", hcCount).put("journal", journalCount))
                    .put("partial_refresh", partial).put("health_sync", JSONArray(states)).put("health_connect_sync", JSONArray(states.filter { it.optString("provider") == "health_connect" })).put("samsung_sync", JSONArray(states.filter { it.optString("provider") == "samsung_health" })).put("health_read_enabled", coordinator.settings.getBoolean("enabled", false)).put("samsung_read_enabled", activeSource == HealthDataSource.SAMSUNG && coordinator.settings.getBoolean("enabled", false))
                    .put("health_selected_types", JSONArray(if(selection.includeHealth) coordinator.selected().map { it.name } else emptyList<String>()))
                    .put("samsung_selected_types", JSONArray(if (selection.includeHealth && activeSource == HealthDataSource.SAMSUNG) coordinator.selected().map { it.name } else emptyList<String>())).put("timestamps", "absolute UTC instants; original platform offsets retained; CGM offsets unknown are null")
                    .put("unmapped_fields", "Samsung attributes.sdk_fields / HC attributes.health_connect_fields and typed child series; normalization is partial, units are not guessed")
                    .put("coverage", JSONObject().put("glucose_start_epoch_ms", if (min == Long.MAX_VALUE) JSONObject.NULL else min).put("glucose_end_epoch_ms", if (max == 0L) JSONObject.NULL else max)
                        .put("health_connect", if(selection.includeHealth) "Retained authorized read windows only; history permission and deletion gaps are explicit in health_connect_sync; not proof of all platform history" else "Excluded; HC reader not refreshed for this export")
                        .put("samsung", if (selection.includeHealth) "Only previously synchronized scope, not entire Samsung account history" else "Excluded; Samsung SDK not refreshed for this export"))
                File(folder, "manifest.json").writeText(manifest.toString(2))
                val summary = JSONObject().put("glucose_records", glucoseCount).put("samsung_records", samsungCount).put("health_connect_records", hcCount).put("active_health_source", activeSource.provider).put("journal_records", journalCount).put("partial_refresh", partial)
                File(folder, "summary.json").writeText(summary.toString(2))
                File(folder, "summary.md").writeText("血糖 $glucoseCount 条；三星健康 $samsungCount 条；Health Connect $hcCount 条；日志 $journalCount 条。\n\n范围：${if (selection.includeHealth) "全部本地整合数据，包括两种健康来源已缓存数据和日志（分开标注，勿叠加镜像数据）" else "指定的 ${selection.sensors.size} 支 CGM 的全部本地历史；不包含健康平台数据或日志"}。${if (!selection.includeHealth) "本次未刷新健康平台。" else if (partial) "刷新存在失败或跳过，请查 manifest.json。" else "刷新完成。"}时序共现不能说明因果。\n")
                File(folder, "README.txt").writeText("JugglucoNG 健康数据 0.5.0\n先读 manifest.json 的 scope/selection 和 summary.json，确认本包是否仅包含指定 CGM。逐行读取 glucose.jsonl、samsung-records.jsonl、health-connect-records.jsonl、journal.jsonl；再按 parent_record_id/series_id 加载 series.jsonl，按 relations.jsonl 关联睡眠。UTC epoch 是比较依据，勿按手机时区平移记录。每日汇总保留三星的本地日期语义，不伪造采样时刻。选中范围的全部数值及日志已保留，未映射字段不能猜单位。glucose=Room 存储 Auto 通道，device_glucose=Raw 通道；recorded-display.jsonl 另外保留实际记录的显示值及通道，uncertainty.jsonl 保留可信区间。应用的后处理显示校准不重复套用。保留失败状态和已有缓存不代表全账户覆盖。文件可能含个人健康和用户输入日志，分享由用户操作。\n")
                File(folder, "README.txt").appendText("\nglucose-sources.jsonl 给出各血糖来源的目录，按 sensor_alias/source_uid_alias 关联；local_lookup_id 可在本机血糖来源页查询。canonical_sensor_alias 表示解析后的设备名，sensor_alias 保留每个历史存储别名；同一设备可共用 source_uid_alias/local_lookup_id。wear_session_alias 仅表示已知的佩戴周期，null 保持未知，不能按当前探头参数猜旧历史归属。\n")
                for (name in listOf("record.schema.json", "series.schema.json", "field-catalog.json", "capabilities.json")) {
                    context.assets.open("health-insights/$name").use { input -> File(folder, name).outputStream().use { input.copyTo(it) } }
                }
                File(folder, "README.txt").appendText("\nmanifest.health_source.selected_provider 表示当前来源；只刷新此来源。三星与 Health Connect 缓存分开导出，source.provider 标明平台，source.app_id 标明原始应用；其他应用经不同平台镜像的数据不能直接合并或相加。Health Connect 导入不写入血糖表、日志或上传队列，排除已知 Jugg 包的数据。\n")
                File(folder, "README.txt").appendText("\nrecorded-display 的 timestamp_epoch_ms 是分钟桶；source_record_id/source_timestamp_epoch_ms 仅在同一存储别名、同一分钟内唯一匹配时填写。association_basis 明示这是当前历史的关联推导，不是当时保存的采样 ID；缺失或歧义保持 null，UTC 时间不被平移。Raw 的 channel_provenance 区分当前驱动语义和未知历史参数。quality flags 只提示复核，不改值、不自动删除或作医学判断。三星 metrics 的 metric_provenance 给出 SDK 字段、单位文档及转换规则；未映射内容仍保留原始 SDK 属性及 partial。睡眠分别输出记录区间、SDK 会话时长、已识别睡眠阶段／清醒和未知时长，均为设备估计。sync.returned_count 是上次提交的去重记录数，成功但为空不等于缓存为空；覆盖边界不证明连续采样。\n")
                File(folder, "README.txt").appendText("\nCGM 身份模型：source.device_alias / wear_session_alias / probe_qr_alias / parameter_version_alias / sample_alias 只来自采样携带的明确引用。cgm-*.jsonl 是本包所选血糖引用的关联目录，不包含未被这些记录引用的全部原始遥测。二维码只输出类型和短指纹，不输出完整码或蓝牙地址。旧数据没有明确证据时为 null，不按当前二维码或仅凭当前开始时间猜归属。参数版本是计算配置快照；记录的 epoch 和血糖值不因身份导出而改变。\n")
                val inventory = JSONArray()
                ZipOutputStream(output.outputStream().buffered()).use { zip ->
                    for (file in folder.listFiles().orEmpty().filter { it.name != "manifest.json" }.sortedBy { it.name }) {
                        val digest = MessageDigest.getInstance("SHA-256")
                        var lines = 0L
                        zip.putNextEntry(ZipEntry(file.name))
                        file.inputStream().buffered().use { input ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buffer); if (n < 0) break
                                digest.update(buffer, 0, n)
                                if (file.extension == "jsonl") for (i in 0 until n) if (buffer[i] == 10.toByte()) lines++
                                zip.write(buffer, 0, n)
                            }
                        }
                        zip.closeEntry()
                        inventory.put(JSONObject().put("name", file.name).put("bytes", file.length())
                            .put("sha256", digest.digest().joinToString("") { "%02x".format(it) })
                            .apply { if (file.extension == "jsonl") put("records", lines) })
                    }
                    manifest.put("files", inventory)
                    zip.putNextEntry(ZipEntry("manifest.json")); zip.write(manifest.toString(2).toByteArray(Charsets.UTF_8)); zip.closeEntry()
                }
                output
            } catch (ex: Exception) { output.delete(); throw ex }
            finally { sourceStore.close(); folder.deleteRecursively() }
        }
    private fun journalFields(entry: tk.glucodata.data.journal.JournalEntryEntity): JSONObject = JSONObject().apply {
        put("id", JSONObject.wrap(entry.id))
        put("timestamp", JSONObject.wrap(entry.timestamp))
        put("sensorSerial", JSONObject.wrap(entry.sensorSerial))
        put("entryType", JSONObject.wrap(entry.entryType))
        put("title", JSONObject.wrap(entry.title))
        put("note", JSONObject.wrap(entry.note))
        put("amount", JSONObject.wrap(entry.amount))
        put("glucoseValueMgDl", JSONObject.wrap(entry.glucoseValueMgDl))
        put("durationMinutes", JSONObject.wrap(entry.durationMinutes))
        put("intensity", JSONObject.wrap(entry.intensity))
        put("insulinPresetId", JSONObject.wrap(entry.insulinPresetId))
        put("foodId", JSONObject.wrap(entry.foodId))
        put("proteinGrams", JSONObject.wrap(entry.proteinGrams))
        put("fatGrams", JSONObject.wrap(entry.fatGrams))
        put("source", JSONObject.wrap(entry.source))
        put("originSource", JSONObject.wrap(entry.originSource))
        put("sourceRecordId", JSONObject.wrap(entry.sourceRecordId))
        put("recoveryId", JSONObject.wrap(entry.recoveryId))
        put("createdAt", JSONObject.wrap(entry.createdAt))
        put("updatedAt", JSONObject.wrap(entry.updatedAt))
        put("nsUploadedAt", JSONObject.wrap(entry.nsUploadedAt))
        put("nsRemoteId", JSONObject.wrap(entry.nsRemoteId))
        put("insulinCurveJsonSnapshot", JSONObject.wrap(entry.insulinCurveJsonSnapshot))
        put("insulinCurveProfileId", JSONObject.wrap(entry.insulinCurveProfileId))
        put("insulinCurveModelVersion", JSONObject.wrap(entry.insulinCurveModelVersion))
        put("insulinCurveEvidence", JSONObject.wrap(entry.insulinCurveEvidence))
        put("insulinBodyWeightKg", JSONObject.wrap(entry.insulinBodyWeightKg))
        put("insulinCurveWasApproximated", JSONObject.wrap(entry.insulinCurveWasApproximated))
        put("lvUploadedAt", JSONObject.wrap(entry.lvUploadedAt))
    }
    private fun BufferedWriter.line(row: JSONObject) { write(row.toString()); newLine() }
}
