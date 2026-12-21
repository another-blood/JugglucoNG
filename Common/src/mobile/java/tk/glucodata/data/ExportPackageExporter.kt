package tk.glucodata.data

import android.content.Context
import kotlinx.coroutines.runBlocking
import tk.glucodata.data.food.FoodDetailsBackup
import tk.glucodata.data.food.FoodLibrary
import tk.glucodata.data.food.FoodLibraryDatabase
import android.net.Uri
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import tk.glucodata.BuildConfig
import tk.glucodata.GlucoseReadingSource
import tk.glucodata.CgmProvenance
import kotlinx.coroutines.sync.withLock
import tk.glucodata.data.calibration.CalibrationDatabase
import tk.glucodata.data.calibration.CalibrationEntity
import tk.glucodata.data.calibration.CalibrationManager
import tk.glucodata.data.journal.JournalRestore
import tk.glucodata.data.journal.JournalMerge
import tk.glucodata.data.journal.JournalEntryEntity
import tk.glucodata.data.journal.CloneJournalIdentity
import tk.glucodata.data.journal.JournalFoodEntity
import tk.glucodata.data.journal.JournalInsulinPresetEntity
import tk.glucodata.data.journal.JournalPendingDeleteEntity
import tk.glucodata.drivers.sibionics.SibionicsSourceJournalBackup
import java.io.File
import tk.glucodata.drivers.aidex.native.ble.AiDexBleManager
import tk.glucodata.drivers.aidex.AiDexSourceJournalBackup
import tk.glucodata.drivers.aidex.AiDexSampleJournal
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit

object ExportPackageExporter {
    internal const val SCHEMA = "tk.glucodata.export-package"
    private const val SCHEMA_VERSION = 3

    data class ExportRequest(
        val includeSettings: Boolean,
        val includeHistory: Boolean,
        val includeCalibrations: Boolean,
        val historyDays: Long?,
        val compression: ExportCompression = ExportCompression.GZIP
    ) {
        val hasSelection: Boolean
            get() = includeSettings || includeHistory || includeCalibrations

        val isSettingsOnly: Boolean
            get() = includeSettings && !includeHistory && !includeCalibrations
    }

    data class ExportSummary(
        val settingsIncluded: Boolean,
        val historyReadings: Int,
        val journalEntries: Int,
        val journalFoods: Int,
        val insulinPresets: Int,
        val calibrations: Int
    )

    data class CachedExport(
        val file: File,
        val fileName: String,
        val mimeType: String
    )

    data class ImportSummary(
        val settingsImported: Boolean,
        val historyReadings: Int,
        val journalEntries: Int,
        val journalFoods: Int,
        val insulinPresets: Int,
        val calibrations: Int,
        val restartRequired: Boolean,
        // Serial to display on the dashboard for the imported glucose (may be a
        // synthetic "imported"/"__imported_csv__" id when the file had no serial).
        val historyDisplaySerial: String? = null,
        val report: String? = null
    )

    data class BackupValidationSummary(
        val settingsIncluded: Boolean,
        val historyReadings: Int,
        val journalEntries: Int,
        val journalFoods: Int,
        val insulinPresets: Int,
        val calibrations: Int,
        val canResume: Boolean = false,
        val unlabelledCalibrations: Int = 0,
    )

    /** Applies only to incoming calibration points. Glucose history is always mg/dL. */
    enum class LegacyCalibrationUnit(val storage: Int?) { MMOL(1), MGDL(0), SKIP(null) }

    enum class ImportFileType {
        SETTINGS,
        EXPORT_PACKAGE,
        OTHER
    }

    // Result of importing only the glucose/history section.
    data class HistoryOnlyImport(
        val readings: Int,
        val displaySerial: String?,
        val report: String? = null
    )

    private data class HistoryImportSummary(
        val readings: Int = 0,
        val journal: JournalMerge = JournalMerge(),
        val matched: Boolean = false,
        val journalEntries: Int = 0,
        val journalFoods: Int = 0,
        val insulinPresets: Int = 0,
        val displaySerial: String? = null,
        val report: String? = null
    )

    suspend fun exportToUri(
        context: Context,
        uri: Uri,
        request: ExportRequest
    ): Result<ExportSummary> {
        val appContext = context.applicationContext
        return withContext(Dispatchers.IO) {
            runCatching {
                require(request.hasSelection) { "No export content selected" }
                val (payload, summary) = buildPayload(appContext, request)
                val outputStream = appContext.contentResolver.openOutputStream(uri)
                    ?: error("Could not open export destination")
                ExportPackageCodec.writeJson(
                    output = outputStream,
                    payload = payload,
                    compression = request.compression
                )
                summary
            }
        }
    }

    suspend fun isExportPackage(context: Context, uri: Uri): Boolean {
        val appContext = context.applicationContext
        return withContext(Dispatchers.IO) {
            runCatching {
                readSchema(appContext, uri) == SCHEMA
            }.getOrDefault(false)
        }
    }

    suspend fun detectImportFileType(context: Context, uri: Uri): ImportFileType {
        val appContext = context.applicationContext
        return withContext(Dispatchers.IO) {
            runCatching {
                classifyPayload(JSONObject().put("schema", readSchema(appContext, uri)))
            }.getOrDefault(ImportFileType.OTHER)
        }
    }

    internal fun classifyPayload(payload: JSONObject): ImportFileType {
        return when (payload.optString("schema")) {
            SettingsExporter.SCHEMA -> ImportFileType.SETTINGS
            SCHEMA -> ImportFileType.EXPORT_PACKAGE
            else -> ImportFileType.OTHER
        }
    }

    suspend fun validateBackup(context: Context, uri: Uri): Result<BackupValidationSummary> {
        val appContext = context.applicationContext
        return withContext(Dispatchers.IO) {
            runCatching {
                val payload=readPayload(appContext,uri)
                val checked=validateBackupPayload(payload)
                checked.copy(canResume=HistoryRestoreTask.canFinish(appContext,payload))
            }
        }
    }

    internal fun validateBackupPayload(payload: JSONObject): BackupValidationSummary {
        return when (classifyPayload(payload)) {
            ImportFileType.SETTINGS -> {
                val settings = SettingsExporter.validatePayload(payload)
                BackupValidationSummary(
                    settingsIncluded = true,
                    historyReadings = 0,
                    journalEntries = settings.journalEntries,
                    journalFoods = settings.journalFoods,
                    insulinPresets = settings.journalInsulinPresets,
                    calibrations = 0
                )
            }
            ImportFileType.EXPORT_PACKAGE -> validateExportPackagePayload(payload)
            ImportFileType.OTHER -> error("Unsupported backup file")
        }
    }

    private fun validateExportPackagePayload(payload: JSONObject): BackupValidationSummary {
        val schemaVersion = payload.optInt("schemaVersion", 0)
        require(schemaVersion in 1..SCHEMA_VERSION) {
            "Unsupported export package version: $schemaVersion"
        }
        val sections = payload.optJSONArray("sections") ?: if (schemaVersion == 1 && !payload.has("sections")) {
            JSONArray(listOf("settings", "history", "calibrations").filter { payload.has(it) })
        } else error("Backup section list is missing")
        val sectionNames = buildSet {
            for (index in 0 until sections.length()) add(sections.getString(index))
        }
        require(sectionNames.isNotEmpty()) { "Backup contains no restorable sections" }
        val supported = setOf("settings", "history", "calibrations")
        require(sectionNames.all { it in supported }) {
            "Backup contains an unsupported section"
        }
        sectionNames.forEach { section ->
            require(payload.optJSONObject(section) != null) { "Backup section is missing: $section" }
        }

        payload.optJSONObject("settings")?.let { settings ->
            SettingsExporter.validatePayload(settings, requireJournalData = false)
        }
        val history = payload.optJSONObject("history")
        val readings = history?.requiredArray("readings").toHistoryReadings(schemaVersion>=3)
        val journalEntries = history?.requiredArray("journalEntries").toJournalEntries()
        val insulinPresets = history?.requiredArray("journalInsulinPresets").toInsulinPresets()
        val foods = history?.requiredArray("journalFoods").toFoods()
        // Both tombstone arrays arrived after the first packages shipped; the importer
        // treats them as optional, so validation must too or every older export fails.
        val deletedReadings = history?.optJSONArray("deletedReadings").toDeletedReadings()
        val pendingDeletes = history?.optJSONArray("pendingJournalDeletes").toPendingJournalDeletes()
        if (history != null) {
            if (schemaVersion >= 3) {
                require(history.getString("storedUnit")=="mg/dL")
                require(sectionNames==supported.filter { payload.has(it) }.toSet())
                val catalog = history.getJSONObject("wearCatalog")
                WearBackup.parse(catalog, readings)
                val counts=catalog.getJSONObject("counts")
                for (key in listOf("journalEntries","journalInsulinPresets","journalFoods","deletedReadings","pendingJournalDeletes")) {
                    require(history.getJSONArray(key).length()==counts.getInt(key)) { "备份记录数不符 · $key" }
                }
                val display = history.getJSONArray("recordedDisplays").objects().map(WearRestore::decodeDisplay)
                require(display.size == catalog.getJSONObject("counts").getInt("displays"))
                val owners = BackupDisplay(readings,display)
                require(readings.mapNotNull(owners::owner).size == display.size)
                for (row in history.getJSONArray("readings").objects())
                    for (field in listOf("cgmDeviceId","wearSessionId","probeQrId","parameterVersionId","cgmSampleId"))
                        require(row.has(field))
            }
            requireFullyParsed("history readings", history.getJSONArray("readings"), readings.size)
            requireFullyParsed("journal entries", history.getJSONArray("journalEntries"), journalEntries.size)
            requireFullyParsed(
                "insulin presets",
                history.getJSONArray("journalInsulinPresets"),
                insulinPresets.size
            )
            requireFullyParsed("food presets", history.getJSONArray("journalFoods"), foods.size)
            history.optJSONArray("deletedReadings")?.let { source ->
                requireFullyParsed("deleted history readings", source, deletedReadings.size)
            }
            history.optJSONArray("pendingJournalDeletes")?.let { source ->
                requireFullyParsed("pending Nightscout deletes", source, pendingDeletes.size)
            }
            validateSensorSourceJournals(history.optJSONObject("sensorSourceJournals"))
        }

        val calibrationsSection = payload.optJSONObject("calibrations")
        val calibrations = calibrationsSection?.requiredArray("calibrations").toCalibrationEntities()
        if (calibrationsSection != null) {
            requireFullyParsed(
                "calibrations",
                calibrationsSection.getJSONArray("calibrations"),
                calibrations.size
            )
            calibrationsSection.optJSONArray("sensorEnablement")?.let { states ->
                val validStates = (0 until states.length()).count { index ->
                    states.optJSONObject(index)?.optString("sensorId")?.isNotBlank() == true
                }
                requireFullyParsed("calibration sensor settings", states, validStates)
            }
        }

        return BackupValidationSummary(
            settingsIncluded = payload.optJSONObject("settings") != null,
            historyReadings = readings.size,
            journalEntries = journalEntries.size,
            journalFoods = foods.size,
            insulinPresets = insulinPresets.size,
            calibrations = calibrations.size,
            unlabelledCalibrations = calibrations.count { it.valueUnit == -1 },
        )
    }

    private fun JSONObject.requiredArray(name: String): JSONArray =
        optJSONArray(name) ?: error("Backup field is missing: $name")

    private fun requireFullyParsed(label: String, source: JSONArray, parsedCount: Int) {
        require(parsedCount == source.length()) {
            "$label contains ${source.length() - parsedCount} invalid record(s)"
        }
    }

    suspend fun importFromJson(
        context: Context, uri: Uri, legacyUnit: LegacyCalibrationUnit? = null,
    ): Result<ImportSummary> {
        val appContext = context.applicationContext
        return withContext(Dispatchers.IO) {
            runCatching {
                val payload = readPayload(appContext, uri)
                require(payload.optString("schema") == SCHEMA) { "Unsupported export package" }
                val schemaVersion = payload.optInt("schemaVersion", 0)
                require(schemaVersion in 1..SCHEMA_VERSION) {
                    "Unsupported export package version: $schemaVersion"
                }

                validateExportPackagePayload(payload)
                wearMaintenance.withLock {
                    resumeHistoryLocked(appContext)
                    importPackageLocked(appContext,payload,schemaVersion,legacyUnit)
                }
            }
        }
    }

    private suspend fun importPackageLocked(
        context: Context, payload: JSONObject, version: Int, legacyUnit: LegacyCalibrationUnit?,
    ): ImportSummary {
        val retry=HistoryRestoreTask.canFinish(context,payload)
        val protect=protectedDestination(context)
        val unlabelled = payload.optJSONObject("calibrations")?.optJSONArray("calibrations")
            .toCalibrationEntities().count { it.valueUnit == -1 }
        // A restore does not know the sender's display unit. Decide before staging any
        // history, without editing the payload used for interrupted-restore matching.
        require(unlabelled == 0 || legacyUnit != null || (protect && !retry)) {
            "请先确认旧备份中未标注的校准单位，或跳过这些校准点。"
        }
        val history=payload.optJSONObject("history")
        val summary=history?.let {
            // Keep the original receipt until ALL user-requested sections finish.
            // A retry must never re-enqueue a remote deletion or replay a live driver.
            importHistoryLocked(context,it,version,protect,payload,retry)
        } ?: HistoryImportSummary()
        val canContinue=retry && summary.matched && summary.readings==0 && summary.journalEntries==0 &&
            HistoryRestoreTask.canFinish(context,payload)
        val guarded=(protect && !canContinue) || WearRestore.protectRuntime(context) ||
            (history!=null && (!summary.matched ||
                HistoryDatabase.getInstance(context).historyDao().getCount()!=history.getJSONArray("readings").length() ||
                CalibrationDatabase.getInstance(context).calibrationDao().getAllSync().isNotEmpty()))
        if (canContinue) restoreBoundaries(context,history!!,version)
        val settings=payload.optJSONObject("settings")?.takeUnless {
            guarded || (canContinue && HistoryRestoreTask.settingsDone(context))
        }?.let {
            val applied=SettingsExporter.importPayload(context,it).getOrThrow()
            if (history!=null && !applied.protectedSettings) HistoryRestoreTask.markSettingsDone(context)
            applied.takeUnless { it.protectedSettings }
        }
        // Old v1 AiDex packages distinguish the requested selector from the
        // applied one. Only carry an inactive sensor's request, never live state.
        if (version == 1 && guarded && !WearRestore.protectRuntime(context) && activeAiDexWriters().isEmpty()) {
            val requests = payload.optJSONObject("settings")?.optJSONObject("sharedPreferences")
                ?.optJSONObject("AiDexNativePrefs")?.optJSONObject("values")
            val prefs = context.getSharedPreferences("AiDexNativePrefs", Context.MODE_PRIVATE)
            requests?.keys()?.asSequence()?.filter { it.startsWith("algorithmMode_X-") }?.forEach { key ->
                val value = requests.getJSONObject(key).optInt("value", -1)
                if (value in listOf(0,8,9) && prefs.contains(key)) prefs.edit().putInt(key,value).apply()
            }
        }
        val calibrationCount=payload.optJSONObject("calibrations")?.let {
            importCalibrationSection(context,it,guarded || WearRestore.protectRuntime(context),
                if (history!=null) summary.journal.entryIds else null, legacyUnit)
        } ?: 0
        if (history!=null && (!protect || retry)) HistoryRestoreTask.clearReceipt(context)
        val status=when {
            guarded -> "保留本机设置和活动校准"
            unlabelled > 0 && legacyUnit == LegacyCalibrationUnit.SKIP -> "已跳过 $unlabelled 条未标注单位的校准点"
            canContinue -> "已续完同一备份，校准新增 $calibrationCount"
            else -> null
        }
        return ImportSummary(settings!=null,summary.readings,summary.journalEntries,summary.journalFoods,
            summary.insulinPresets,calibrationCount,settings!=null,summary.displaySerial,
            listOfNotNull(summary.report,status).joinToString(" · ").ifBlank { null })
    }

    /**
     * Import only the glucose/history section from an export package, ignoring
     * settings and calibrations. Returns the number of imported glucose readings,
     * or null when the package contains no history section at all.
     */
    suspend fun importHistoryFromPackage(context: Context, uri: Uri): Result<HistoryOnlyImport?> {
        val appContext = context.applicationContext
        return withContext(Dispatchers.IO) {
            runCatching {
                val payload = readPayload(appContext, uri)
                require(payload.optString("schema") == SCHEMA) { "Unsupported export package" }
                val schemaVersion = payload.optInt("schemaVersion", 0)
                require(schemaVersion in 1..SCHEMA_VERSION) {
                    "Unsupported export package version: $schemaVersion"
                }
                val history = payload.optJSONObject("history") ?: return@runCatching null
                validateExportPackagePayload(payload)
                val summary = wearMaintenance.withLock {
                    resumeHistoryLocked(appContext)
                    importHistoryLocked(appContext,history,schemaVersion,protectedDestination(appContext), source = payload)
                }
                HistoryOnlyImport(summary.readings,summary.displaySerial,summary.report)
            }
        }
    }

    suspend fun writeToCache(
        context: Context,
        request: ExportRequest
    ): Result<CachedExport> {
        val appContext = context.applicationContext
        return withContext(Dispatchers.IO) {
            runCatching {
                require(request.hasSelection) { "No export content selected" }
                val (payload, _) = buildPayload(appContext, request)
                val exportDir = File(appContext.cacheDir, "exports").apply { mkdirs() }
                exportDir.listFiles()
                    ?.filter { it.isFile && it.name.startsWith("Juggluco_") }
                    ?.forEach { it.delete() }

                val fileName = suggestedFileName(request)
                val file = File(exportDir, fileName)
                ExportPackageCodec.writeJson(
                    output = file.outputStream(),
                    payload = payload,
                    compression = request.compression
                )
                CachedExport(
                    file = file,
                    fileName = fileName,
                    mimeType = mimeTypeFor(request)
                )
            }
        }
    }

    fun mimeTypeFor(request: ExportRequest): String = request.compression.mimeType

    fun suggestedFileName(request: ExportRequest): String {
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(System.currentTimeMillis())
        val label = when {
            request.includeSettings && request.includeHistory && request.includeCalibrations -> "Everything"
            request.includeSettings && !request.includeHistory && !request.includeCalibrations -> "Settings"
            request.includeHistory && !request.includeSettings && !request.includeCalibrations -> "Data"
            request.includeCalibrations && !request.includeSettings && !request.includeHistory -> "Calibrations"
            else -> "Package"
        }
        return "Juggluco_${label}_$date${request.compression.fileSuffix}"
    }

    fun suggestedReadableReportFileName(): String {
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(System.currentTimeMillis())
        return "Juggluco_Report_$date.txt"
    }

    private suspend fun buildPayload(
        context: Context,
        request: ExportRequest
    ): Pair<JSONObject, ExportSummary> {
        if (request.isSettingsOnly) {
            return SettingsExporter.buildExportPayload(context) to ExportSummary(
                settingsIncluded = true,
                historyReadings = 0,
                journalEntries = 0,
                journalFoods = 0,
                insulinPresets = 0,
                calibrations = 0
            )
        }

        val sections = JSONArray()
        val root = JSONObject()
            .put("schema", SCHEMA)
            .put("schemaVersion", SCHEMA_VERSION)
            .put("createdAtEpochMillis", System.currentTimeMillis())
            .put("containsSensitiveData", request.includeSettings || request.includeHistory)
            .put("containsHealthData", request.includeHistory || request.includeCalibrations)
            .put("app", buildAppInfo(context))

        if (request.includeSettings) {
            sections.put("settings")
            val settings=SettingsExporter.buildExportPayload(context,includeJournalData=false)
            // An active filter, BLE registry or raw cache is never a portable session.
            // The scoped history section stores the evidence used for offline replay.
            SettingsExporter.excludeLiveState(settings,request.includeHistory && request.historyDays==null)
            root.put("settings",settings)
        }

        val historySummary = if (request.includeHistory) {
            sections.put("history")
            val (history, summary) = buildHistorySection(context, request.historyDays)
            root.put("history", history)
            summary
        } else {
            HistorySummary()
        }

        val calibrationCount = if (request.includeCalibrations) {
            sections.put("calibrations")
            val (calibrations, count) = buildCalibrationSection(context)
            root.put("calibrations", calibrations)
            count
        } else {
            0
        }

        root.put("sections", sections)

        return root to ExportSummary(
            settingsIncluded = request.includeSettings,
            historyReadings = historySummary.readings,
            journalEntries = historySummary.journalEntries,
            journalFoods = historySummary.journalFoods,
            insulinPresets = historySummary.insulinPresets,
            calibrations = calibrationCount
        )
    }

    private fun buildAppInfo(context: Context): JSONObject {
        return JSONObject()
            .put("packageName", context.packageName)
            .put("versionName", BuildConfig.VERSION_NAME)
            .put("versionCode", BuildConfig.VERSION_CODE)
            .put("locale", Locale.getDefault().toLanguageTag())
    }

    private data class HistorySummary(
        val readings: Int = 0,
        val journalEntries: Int = 0,
        val journalFoods: Int = 0,
        val insulinPresets: Int = 0
    )

    private suspend fun buildHistorySection(
        context: Context,
        historyDays: Long?
    ): Pair<JSONObject, HistorySummary> {
        val database = HistoryDatabase.getInstance(context)
        val endMillis = System.currentTimeMillis()
        val startMillis = historyDays
            ?.let { endMillis - TimeUnit.DAYS.toMillis(it.coerceAtLeast(1L)) }
            ?: 0L
        val snapshot = wearMaintenance.withLock {
            database.withTransaction {
                check(!HistoryRestoreTask.pending(context)) { "上次历史恢复尚未完成" }
                check(database.wearHistoryDao().pending().isEmpty()) { "上次清理未完成，暂缓备份" }
                val first = ReadingDisplay.minuteOf(startMillis)
                val all = database.historyDao().getReadingsSince(first)
                val rows = all.filter { it.timestamp >= startMillis }
                val displays = BackupDisplay(all,database.readingDisplayDao().getAllSince(first))
                val catalog = WearBackup.snapshot(context,database,CgmProvenance.store(context),rows,startMillis,
                    maxOf(endMillis,rows.maxOfOrNull { it.timestamp } ?: endMillis))
                Triple(rows,displays,catalog) to database.historyDao().getDeletedReadingsSince(0)
            }
        }
        val (readings,displays,catalog) = snapshot.first
        val recorded = readings.mapNotNull(displays::owner).map(WearRestore::encodeDisplay)
        catalog.getJSONObject("counts").put("displays",recorded.size)
        val deletedReadings = snapshot.second.filter { it.deletedAt >= startMillis }
        val journalEntries = if (startMillis > 0L) {
            database.journalDao().getEntriesBetween(startMillis, endMillis)
        } else {
            database.journalDao().getEntries()
        }
        val insulinPresets = database.journalDao().getInsulinPresets()
        val (foods, details) = FoodLibrary(database.journalDao(), FoodLibraryDatabase.getInstance(context).foodDetailsDao()).snapshot()
        val pendingJournalDeletes = database.journalDao().getPendingNightscoutDeletes()
            .filter { it.deletedAt >= startMillis }

        // Non-destructive software calibration (issue #130): the stored values stay
        // raw mg/dL; each reading additionally carries the calibrated mg/dL that live
        // outputs (Nightscout/xDrip/screen) would show, when a calibration applies.
        val isMmol = tk.glucodata.Applic.unit == 1
        val viewModeOf = ExportCalibration.viewModeResolver()
        // Readings whose displayed value was recorded export that value rather
        // than a fresh recomputation — see ReadingDisplay.
        val freeze = runCatching { CalibrationManager.shouldFreezeDisplayedValues() }.getOrDefault(false)
        val sealedOf: (HistoryReading) -> Float? = { reading ->
            if (freeze) displays.sealed(reading,viewModeOf(reading.sensorSerial),endMillis) else null
        }

        catalog.getJSONObject("counts").put("journalEntries",journalEntries.size)
            .put("journalInsulinPresets",insulinPresets.size).put("journalFoods",foods.size)
            .put("deletedReadings",deletedReadings.size).put("pendingJournalDeletes",pendingJournalDeletes.size)
        return JSONObject()
            .put("rangeStartEpochMillis", if (startMillis > 0L) startMillis else JSONObject.NULL)
            .put("rangeEndEpochMillis", endMillis)
            .put("storedUnit", "mg/dL")
            .put("wearCatalog", catalog)
            .put("journalFoodDetails", FoodDetailsBackup.toJson(details))
            .put("recordedDisplays", JSONArray(recorded))
            .put(
                "readings",
                StreamedJsonArray { emit ->
                    readings.forEach { emit(it.toJson(isMmol, viewModeOf, sealedOf)) }
                }
            )
            .put(
                "journalEntries",
                JSONArray().also { array ->
                    journalEntries.forEach { array.put(it.toJson()) }
                }
            )
            .put(
                "journalInsulinPresets",
                JSONArray().also { array ->
                    insulinPresets.forEach { array.put(it.toJson()) }
                }
            )
            .put(
                "journalFoods",
                JSONArray().also { array ->
                    foods.forEach { array.put(it.toJson()) }
                }
            )
            .put(
                "deletedReadings",
                StreamedJsonArray { emit -> deletedReadings.forEach { emit(it.toJson()) } }
            )
            .put(
                "pendingJournalDeletes",
                JSONArray().also { array ->
                    pendingJournalDeletes.forEach { array.put(it.toJson()) }
                }
            )
            // A limited export must not include a whole raw journal from outside its window.
            .put("sensorSourceJournals", if (historyDays==null) buildSensorSourceJournals(context,snapshot.second) else JSONObject()) to HistorySummary(
            readings = readings.size,
            journalEntries = journalEntries.size,
            journalFoods = foods.size,
            insulinPresets = insulinPresets.size
        )
    }

    /** Journal paths use the full AiDEX id, Room may contain its short alias. */
    internal fun excludedAiDexMinutes(
        filesDir: File, markers: List<DeletedHistoryReading>,
    ): Map<String, Set<Long>> {
        val result = mutableMapOf<String, MutableSet<Long>>()
        for ((serial, rows) in markers.groupBy { it.sensorSerial }) {
            val alias = serial.trim().uppercase(Locale.ROOT)
            if (alias.isBlank() || ':' in alias) continue
            val id = if (alias.startsWith("X-")) alias else "X-$alias"
            val path = AiDexSourceJournalBackup.file(filesDir, id).relativeTo(filesDir).invariantSeparatorsPath
            rows.mapTo(result.getOrPut(path) { hashSetOf() }) { it.timestamp / 60_000L }
        }
        return result
    }

    private fun buildSensorSourceJournals(context: Context, deleted: List<DeletedHistoryReading>): JSONObject {
        val result = JSONObject()
        val excluded=mutableMapOf<String,MutableSet<Long>>()
        val prefs=context.getSharedPreferences("tk.glucodata_preferences",0)
        for ((serial,rows) in deleted.groupBy { it.sensorSerial }) {
            val aliases=listOfNotNull(serial,serial.removePrefix("SIBI:"),prefs.getString("sibionics_journal_key_$serial",null))
            for (alias in aliases) {
                val folder=tk.glucodata.CgmProvenanceStore.digest(alias).take(24)
                excluded.getOrPut(folder) { hashSetOf() }.addAll(rows.map { it.timestamp })
            }
        }
        // The native source journal may also contain samples that have since been deleted.
        val removed = excludedAiDexMinutes(context.filesDir, deleted)
        AiDexSourceJournalBackup.collect(context.filesDir).forEach { (relativePath, bytes) ->
            val filtered = AiDexSampleJournal.withoutMinutes(bytes, removed[relativePath].orEmpty())
            if (filtered.isNotEmpty()) result.put(relativePath, JSONObject()
                .put("byteCount", filtered.size)
                .put("base64", android.util.Base64.encodeToString(filtered, android.util.Base64.NO_WRAP)))
        }
        SibionicsSourceJournalBackup.collect(context.filesDir).forEach { (relativePath, file) ->
            val bytes=tk.glucodata.drivers.sibionics.SibionicsSampleJournal(file)
                .backupBytes(excluded[file.parentFile?.name].orEmpty()) ?: return@forEach
            result.put(
                relativePath,
                JSONObject()
                    .put("byteCount", bytes.size)
                    .put("base64", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
            )
        }
        return result
    }

    /** Isolated legacy journals can never seed the live BLE calculator. */
    private fun importSensorSourceJournals(context: Context, journals: JSONObject?): Int {
        if (journals == null) return 0
        var imported = 0
        val names = journals.keys()
        while (names.hasNext()) {
            val relativePath = names.next()
            val entry = journals.optJSONObject(relativePath) ?: continue
            val encoded = entry.optString("base64").takeIf { it.isNotBlank() } ?: continue
            val bytes = android.util.Base64.decode(encoded, android.util.Base64.DEFAULT)
            require(SibionicsSourceJournalBackup.isJournalPath(relativePath) || AiDexSourceJournalBackup.isJournalPath(relativePath))
            if (AiDexSourceJournalBackup.isJournalPath(relativePath)) continue // handled under driver ownership
            // Never import another probe's index into the live journal. WearReplay consults
            // these archives only by exact device, timestamp, index and raw fingerprint.
            val path=File(context.filesDir,relativePath)
            val hash=java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                .take(12).joinToString("") { "%02x".format(it) }
            val archive=File(path.parentFile,path.name+".wear-backup-"+hash)
            if (!archive.exists()) {
                val file=android.util.AtomicFile(archive)
                val out=file.startWrite()
                try {
                    out.write(bytes)
                    file.finishWrite(out)
                } catch (error: Throwable) {
                    file.failWrite(out)
                    throw error
                }
                imported++
            }
        }
        return imported
    }

    private fun validateSensorSourceJournals(journals: JSONObject?) {
        if (journals == null) return
        val names = journals.keys()
        while (names.hasNext()) {
            val relativePath = names.next()
            require(SibionicsSourceJournalBackup.isJournalPath(relativePath) || AiDexSourceJournalBackup.isJournalPath(relativePath)) {
                "Backup contains an unsupported sensor journal: $relativePath"
            }
            val entry = journals.optJSONObject(relativePath)
                ?: error("Invalid sensor journal entry: $relativePath")
            val encoded = entry.optString("base64")
            require(encoded.isNotBlank()) { "Sensor journal data is missing: $relativePath" }
            val bytes=android.util.Base64.decode(encoded, android.util.Base64.DEFAULT)
            if (AiDexSourceJournalBackup.isJournalPath(relativePath)) AiDexSampleJournal.decode(bytes)
            if (entry.has("byteCount")) require(entry.getLong("byteCount")==bytes.size.toLong())
        }
    }

    private suspend fun buildCalibrationSection(context: Context): Pair<JSONObject, Int> {
        CalibrationManager.init(context)
        CalibrationManager.getCachedCalibrations()
        val rows = CalibrationDatabase.getInstance(context)
            .calibrationDao()
            .getAllSync()
            .sortedByDescending { it.timestamp }
        val currentSensorId = CalibrationManager.getResolvedCurrentSensorId()

        return JSONObject()
            .put("version", 2)
            .put("createdAtEpochMillis", System.currentTimeMillis())
            .put(
                "rawEnabled",
                CalibrationManager.isEnabledForMode(isRawMode = true, sensorIdOverride = currentSensorId)
            )
            .put(
                "autoEnabled",
                CalibrationManager.isEnabledForMode(isRawMode = false, sensorIdOverride = currentSensorId)
            )
            .put(
                "sensorEnablement",
                JSONArray().also { array ->
                    CalibrationManager.getSensorEnablementSnapshot().forEach { state ->
                        array.put(
                            JSONObject()
                                .put("sensorId", state.sensorId)
                                .put("rawEnabled", state.rawEnabled)
                                .put("autoEnabled", state.autoEnabled)
                        )
                    }
                }
            )
            .put("hideInitialWhenCalibrated", CalibrationManager.hideInitialWhenCalibrated.value)
            .put("applyToPast", CalibrationManager.applyToPast.value)
            .put("lockPastHistory", CalibrationManager.lockPastHistory.value)
            .put("keepDisabledHistory", CalibrationManager.keepDisabledHistory.value)
            .put("overwriteSensorValues", CalibrationManager.overwriteSensorValues.value)
            .put("visualContinuity", CalibrationManager.visualContinuity.value)
            .put("calibrateFromJournal", CalibrationManager.calibrateFromJournal.value)
            .put("weightMode", CalibrationManager.getWeightMode().storageValue)
            .put("rawAlgorithm", CalibrationManager.getAlgorithmForMode(isRawMode = true).storageValue)
            .put("autoAlgorithm", CalibrationManager.getAlgorithmForMode(isRawMode = false).storageValue)
            .put(
                "calibrations",
                JSONArray().also { array ->
                    rows.forEach { array.put(it.toJson()) }
                }
            ) to rows.size
    }

    internal suspend fun protectedDestination(context: Context): Boolean {
        val db = HistoryDatabase.getInstance(context)
        return WearRestore.protectRuntime(context) || db.historyDao().getCount()>0 ||
            db.historyDao().getDeletedReadingsSince(0).isNotEmpty() || db.wearHistoryDao().pending().isNotEmpty() ||
            db.journalDao().hasEntries() || HistoryRestoreTask.pending(context) ||
            CalibrationDatabase.getInstance(context).calibrationDao().getAllSync().isNotEmpty()
    }

    private fun activeAiDexWriters() = tk.glucodata.SensorBluetooth.mygatts()
        .filterIsInstance<AiDexBleManager>().sortedBy { it.SerialNumber }

    /** Only mutation holds writer locks; preflight/model fitting never blocks live storage. */
    private fun <T> withAiDexHistoryWriters(sensorIds: Set<String>, work: (List<AiDexBleManager>) -> T): T {
        val drivers = activeAiDexWriters().filter { it.SerialNumber.uppercase(Locale.ROOT) in sensorIds }
        fun locked(index: Int): T = if (index == drivers.size) work(drivers)
            else drivers[index].withHistoryImportLock { locked(index + 1) }
        return locked(0)
    }

    private suspend fun mergeWithAiDex(
        context: Context, history: JSONObject, readings: List<HistoryReading>,
        catalog: WearBackup.Catalog?, deleted: List<DeletedHistoryReading>, displays: List<ReadingDisplay>,
        source: JSONObject?, stage: () -> Unit,
    ): WearRestoreReport {
        val database = HistoryDatabase.getInstance(context)
        val drivers = activeAiDexWriters()
        val payload = source ?: JSONObject().put("history", history)
        val removed = if ((history.optJSONObject("sensorSourceJournals")?.length() ?: 0) > 0) {
            excludedAiDexMinutes(context.filesDir, database.historyDao().getDeletedReadingsSince(0) + deleted)
        } else emptyMap()
        val plan = AiDexHistoryImport.prepare(context, payload, readings.groupingBy { it.sensorSerial }.eachCount(), drivers, removed)
        if (plan.sensorIds.isEmpty()) {
            stage()
            return WearRestore.merge(database, CgmProvenance.store(context), catalog, readings, deleted, displays)
        }
        // Bound v3 values and their version chains are immutable. Only the legacy
        // managed algorithm (v1/v2) can normalize a conflicting incoming minute.
        if (catalog != null) plan.requireMatchingModes()
        readings.forEach(plan::validate)
        plan.rebuildConflicts()
        val normalized = readings.map { row -> row to plan.normalized(row) }
        val merged = normalized.map { (row, rebuilt) -> if (rebuilt == null) row else row.copy(
            value = rebuilt.glucoseMgDl, rawValue = rebuilt.source.rawMgDl.takeIf { it.isFinite() } ?: 0f,
            rate = rebuilt.rateMgDlPerMinute.takeIf { it.isFinite() },
        ) }
        val journals = history.optJSONObject("sensorSourceJournals")
        val originals = plan.sensorIds.mapNotNull { id ->
            val path = AiDexSourceJournalBackup.file(context.filesDir, id).relativeTo(context.filesDir).invariantSeparatorsPath
            val encoded = journals?.optJSONObject(path)?.optString("base64") ?: return@mapNotNull null
            val bytes = android.util.Base64.decode(encoded, android.util.Base64.DEFAULT)
            path to AiDexSampleJournal.withoutMinutes(bytes, removed[path].orEmpty())
        }
        return withAiDexHistoryWriters(plan.sensorIds) { current ->
            drivers.filter { it.SerialNumber.uppercase(Locale.ROOT) in plan.sensorIds }.forEach { old ->
                check(current.any { it === old }) { "AiDex sensor changed during import" }
            }
            plan.establishOwnership(current) {
                originals.forEach { (path, bytes) -> AiDexSourceJournalBackup.restore(context.filesDir, path, bytes) }
            }
            plan.checkOwnership(current)
            stage()
            runBlocking {
                WearRestore.merge(database, CgmProvenance.store(context), catalog, merged, deleted, displays) { accepted ->
                    val keys = accepted.mapTo(hashSetOf()) { it.sensorSerial to it.timestamp }
                    val rebuiltRows = normalized.filter { it.second != null && (it.first.sensorSerial to it.first.timestamp) in keys }
                    val uncertainty = database.readingUncertaintyDao()
                    rebuiltRows.groupBy { it.first.sensorSerial }.forEach { (serial, rows) ->
                        rows.map { it.first.timestamp / 60_000L * 60_000L }.distinct().chunked(500)
                            .forEach { uncertainty.deleteForSensorMinutes(serial, it) }
                    }
                    uncertainty.insertAll(rebuiltRows.mapNotNull { (row, rebuilt) -> rebuilt!!.uncertainty?.let { estimate ->
                        ReadingUncertainty(row.sensorSerial, row.timestamp / 60_000L * 60_000L,
                            estimate.lower90Mmol * tk.glucodata.drivers.aidex.adaptive2.AiDexAdaptiveV2.MGDL_PER_MMOL,
                            estimate.upper90Mmol * tk.glucodata.drivers.aidex.adaptive2.AiDexAdaptiveV2.MGDL_PER_MMOL,
                            0.9f, estimate.confidence, estimate.artifactProbability).takeIf { it.isUsable }
                    } })
                }
            }
        }
    }

    private suspend fun importHistoryLocked(
        context: Context, history: JSONObject, version: Int, protect: Boolean,
        full: JSONObject?=null, retry: Boolean=false, source: JSONObject? = full
    ): HistoryImportSummary {
        check(HistoryDatabase.getInstance(context).wearHistoryDao().pending().isEmpty()) { "清理尚未完成" }
        return restoreLocked(context,history,version,protect,source) {
            runBlocking {
                HistoryRestoreTask.stage(context,version,history,clean=full!=null && !protect,full=full,
                    continuing=retry || protect, source=source)
            }
        }.also { HistoryRestoreTask.complete(context) }
    }

    internal suspend fun resumeHistoryLocked(context: Context) {
        if (!HistoryRestoreTask.pending(context)) return
        val task=HistoryRestoreTask.read(context)
        restoreLocked(context,task.getJSONObject("history"),task.getInt("schemaVersion"),true,task) {}
        HistoryRestoreTask.complete(context)
    }

    private suspend fun restoreBoundaries(context: Context,history: JSONObject,version: Int) {
        if (version<3 || WearRestore.protectRuntime(context)) return
        val store=CgmProvenance.store(context)
        val dao=HistoryDatabase.getInstance(context).wearHistoryDao()
        val incoming=history.getJSONArray("readings").objects().mapNotNullTo(hashSetOf()) { it.ref("cgmSampleId") }
        incoming.chunked(500).flatMap { dao.bySample(it) }.filter { it.wearSessionId!=null }
            .distinctBy { it.sensorSerial to it.wearSessionId }.forEach { row ->
                val wear=store.entity("wears",row.wearSessionId)
                if (wear!=null && wear.ref("device_id")==row.cgmDeviceId && !store.hasWindowConflict(row.wearSessionId!!))
                    tk.glucodata.WearCalibrationBoundary.begin(context,row.sensorSerial,wear.getLong("start_ms"))
            }
    }

    private suspend fun restoreLocked(
        context: Context, history: JSONObject, version: Int, protect: Boolean, source: JSONObject?, stage: () -> Unit
    ): HistoryImportSummary {
        val database = HistoryDatabase.getInstance(context)
        val readings = history.getJSONArray("readings").toHistoryReadings(version>=3)
        val catalog = if (version>=3) WearBackup.parse(history.getJSONObject("wearCatalog"),readings) else null
        val displays = if (version>=3) history.getJSONArray("recordedDisplays").objects().map(WearRestore::decodeDisplay) else emptyList()
        val entries = history.optJSONArray("journalEntries").toJournalEntries()
        val insulinPresets = history.optJSONArray("journalInsulinPresets").toInsulinPresets()
        val foods = history.optJSONArray("journalFoods").toFoods()
        val deletedReadings = history.optJSONArray("deletedReadings").toDeletedReadings()
        val pendingJournalDeletes = history.optJSONArray("pendingJournalDeletes").toPendingJournalDeletes()

        val details = FoodDetailsBackup.fromJson(history.optJSONArray("journalFoodDetails"))
        val report = mergeWithAiDex(context,history,readings,catalog,deletedReadings,displays,source,stage)
        if (!protect && !WearRestore.protectRuntime(context) && report.added>0 && catalog!=null &&
            report.conflicts==0 && report.deleted==0) restoreBoundaries(context,history,version)
        val journal = database.journalDao()
        val merged=database.withTransaction { JournalRestore.merge(journal,entries,foods,insulinPresets) }
        if (details.isNotEmpty()) FoodLibrary(journal, FoodLibraryDatabase.getInstance(context).foodDetailsDao())
            .mergeDetails(merged.foodIds, details)
        if (merged.entries>0) tk.glucodata.NightscoutUploadWake.afterJournalChange()
        if (!protect && pendingJournalDeletes.isNotEmpty()) {
            for (tombstone in pendingJournalDeletes) {
                database.journalDao().enqueuePendingNightscoutDelete(tombstone)
            }
            tk.glucodata.NightscoutUploadWake.afterJournalChange()
        }
        // Never mix a prior wear's journal with a running sensor's packet index.
        if (!protect && !WearRestore.protectRuntime(context))
            importSensorSourceJournals(context,history.optJSONObject("sensorSourceJournals"))
        val inputSummary = if (catalog==null) "" else {
            val inputs = catalog.tables.getValue("replay_inputs").mapTo(hashSetOf()) { it.getString("sample_id") }
            val groups = catalog.tables.getValue("samples").filter { !it.isNull("wear_id") }.groupBy { it.getString("wear_id") }
            val complete = groups.values.count { samples -> samples.all { it.getString("id") in inputs } }
            val store=CgmProvenance.store(context)
            val local=groups.count { (id,samples) ->
                val device=store.entity("wears",id)?.ref("device_id") ?: return@count false
                val available=store.inputs(device,id).filter { it.payload!=null }.mapTo(hashSetOf()) { it.id }
                samples.all { it.getString("id") in available }
            }
            " · 采样输入齐全（包内 $complete，本机 $local，共 ${groups.size} 个周期），重算前仍需预览"
        }
        return HistoryImportSummary(
            readings = report.added, journal = merged,
            matched = report.conflicts==0 && report.deleted==0 && merged.conflicts==0,
            journalEntries = merged.entries, journalFoods = merged.foods,
            insulinPresets = merged.presets, displaySerial = report.latest,
            report = report.label()+" · "+merged.label()+inputSummary
        )
    }

    private suspend fun importCalibrationSection(
        context: Context, calibrations: JSONObject, preserveActive: Boolean, journalIds: Map<Long,Long>?,
        legacyUnit: LegacyCalibrationUnit?,
    ): Int {
        CalibrationManager.init(context)
        val dao = CalibrationDatabase.getInstance(context).calibrationDao()
        val known = dao.getAllSync().mapTo(hashSetOf()) { Triple(it.sensorId,it.timestamp,it.isRawMode) }
        if (preserveActive) return 0
        val incoming = calibrations.optJSONArray("calibrations").toCalibrationEntities()
        val rows = incoming.mapNotNull { stored ->
            val point = if (stored.valueUnit != -1) stored
                else stored.copy(valueUnit = legacyUnit?.storage ?: return@mapNotNull null)
            if (!known.add(Triple(point.sensorId,point.timestamp,point.isRawMode))) return@mapNotNull null
            val entry=point.journalEntryId ?: return@mapNotNull point
            // Never silently attach a fingerstick to a different local entry.
            point.copy(journalEntryId=journalIds?.get(entry) ?: return@mapNotNull null)
        }
        if (rows.isNotEmpty()) dao.insertAll(rows)
        if (incoming.isNotEmpty() && rows.isEmpty()) return 0

        val sensorEnablement = calibrations.optJSONArray("sensorEnablement")
        if (sensorEnablement != null) {
            for (index in 0 until sensorEnablement.length()) {
                val state = sensorEnablement.optJSONObject(index) ?: continue
                val sensorId = state.optString("sensorId", "").takeIf { it.isNotBlank() } ?: continue
                CalibrationManager.setEnabledForMode(
                    isRawMode = true,
                    enabled = state.optBoolean("rawEnabled", true),
                    sensorIdOverride = sensorId
                )
                CalibrationManager.setEnabledForMode(
                    isRawMode = false,
                    enabled = state.optBoolean("autoEnabled", true),
                    sensorIdOverride = sensorId
                )
            }
        } else {
            val currentSensorId = CalibrationManager.getResolvedCurrentSensorId()
            if (currentSensorId.isNotBlank()) {
                CalibrationManager.setEnabledForMode(
                    isRawMode = true,
                    enabled = calibrations.optBoolean(
                        "rawEnabled",
                        CalibrationManager.isEnabledForMode(true, currentSensorId)
                    ),
                    sensorIdOverride = currentSensorId
                )
                CalibrationManager.setEnabledForMode(
                    isRawMode = false,
                    enabled = calibrations.optBoolean(
                        "autoEnabled",
                        CalibrationManager.isEnabledForMode(false, currentSensorId)
                    ),
                    sensorIdOverride = currentSensorId
                )
            }
        }
        CalibrationManager.setHideInitialWhenCalibrated(
            calibrations.optBoolean(
                "hideInitialWhenCalibrated",
                CalibrationManager.hideInitialWhenCalibrated.value
            )
        )
        CalibrationManager.setApplyToPast(
            calibrations.optBoolean("applyToPast", CalibrationManager.applyToPast.value)
        )
        CalibrationManager.setLockPastHistory(
            calibrations.optBoolean("lockPastHistory", CalibrationManager.lockPastHistory.value)
        )
        CalibrationManager.setKeepDisabledHistory(
            calibrations.optBoolean("keepDisabledHistory", CalibrationManager.keepDisabledHistory.value)
        )
        CalibrationManager.setOverwriteSensorValues(
            calibrations.optBoolean("overwriteSensorValues", CalibrationManager.overwriteSensorValues.value)
        )
        CalibrationManager.setVisualContinuity(
            calibrations.optBoolean("visualContinuity", CalibrationManager.visualContinuity.value)
        )
        CalibrationManager.setCalibrateFromJournal(
            calibrations.optBoolean("calibrateFromJournal", CalibrationManager.calibrateFromJournal.value)
        )
        CalibrationManager.setWeightMode(
            CalibrationManager.CalibrationWeightMode.fromStorage(
                calibrations.optString("weightMode", "")
            )
        )
        CalibrationManager.setAlgorithmForMode(
            isRawMode = true,
            algorithm = CalibrationManager.CalibrationAlgorithm.fromStorage(
                calibrations.optString("rawAlgorithm", "")
            )
        )
        CalibrationManager.setAlgorithmForMode(
            isRawMode = false,
            algorithm = CalibrationManager.CalibrationAlgorithm.fromStorage(
                calibrations.optString("autoAlgorithm", "")
            )
        )
        CalibrationManager.loadCalibrations()
        return rows.size
    }

    private fun HistoryReading.toJson(
        isMmol: Boolean,
        viewModeOf: (String?) -> Int,
        sealedOf: (HistoryReading) -> Float?
    ): JSONObject {
        val calibratedMgDl = ExportCalibration.calibratedMgDl(
            autoMgDl = value,
            rawMgDl = rawValue,
            timestamp = timestamp,
            sensorId = sensorSerial,
            viewMode = viewModeOf(sensorSerial),
            isMmol = isMmol,
            sealedMgDl = sealedOf(this)
        )
        return JSONObject()
            .put("timestamp", timestamp)
            .put("sensorSerial", sensorSerial)
            .nullable("cgmDeviceId",cgmDeviceId)
            .nullable("wearSessionId",wearSessionId)
            .nullable("probeQrId",probeQrId)
            .nullable("parameterVersionId",parameterVersionId)
            .nullable("cgmSampleId",cgmSampleId)
            .put("valueMgDl", value.toDouble())
            .put("rawValueMgDl", rawValue.toDouble())
            .put("calibratedValueMgDl", calibratedMgDl?.toDouble() ?: JSONObject.NULL)
            .put("rate", rate?.toDouble() ?: JSONObject.NULL)
            .put("source", source)
            .put("firstStoredAt", firstStoredAt)
    }

    private fun JournalEntryEntity.toJson(): JSONObject {
        return JSONObject()
            .put("id", id)
            .put("timestamp", timestamp)
            .put("sensorSerial", sensorSerial ?: JSONObject.NULL)
            .put("entryType", entryType)
            .put("title", title)
            .put("note", note ?: JSONObject.NULL)
            .put("amount", amount?.toDouble() ?: JSONObject.NULL)
            .put("glucoseValueMgDl", glucoseValueMgDl?.toDouble() ?: JSONObject.NULL)
            .put("durationMinutes", durationMinutes ?: JSONObject.NULL)
            .put("intensity", intensity ?: JSONObject.NULL)
            .put("insulinPresetId", insulinPresetId ?: JSONObject.NULL)
            .put("foodId", foodId ?: JSONObject.NULL)
            .put("proteinGrams", proteinGrams?.toDouble() ?: JSONObject.NULL)
            .put("fatGrams", fatGrams?.toDouble() ?: JSONObject.NULL)
            .put("source", source)
            .put("originSource", originSource ?: JSONObject.NULL)
            .put("sourceRecordId", sourceRecordId ?: JSONObject.NULL)
            .put("recoveryId", recoveryId ?: JSONObject.NULL)
            .put("createdAt", createdAt)
            .put("updatedAt", updatedAt)
            .put("nsUploadedAt", nsUploadedAt ?: JSONObject.NULL)
            .put("nsRemoteId", nsRemoteId ?: JSONObject.NULL)
            .put("insulinCurveJsonSnapshot", insulinCurveJsonSnapshot ?: JSONObject.NULL)
            .put("insulinCurveProfileId", insulinCurveProfileId ?: JSONObject.NULL)
            .put("insulinCurveModelVersion", insulinCurveModelVersion ?: JSONObject.NULL)
            .put("insulinCurveEvidence", insulinCurveEvidence ?: JSONObject.NULL)
            .put("insulinBodyWeightKg", insulinBodyWeightKg?.toDouble() ?: JSONObject.NULL)
            .put("insulinCurveWasApproximated", insulinCurveWasApproximated)
    }

    private fun JournalInsulinPresetEntity.toJson(): JSONObject {
        return JSONObject()
            .put("id", id)
            .put("displayName", displayName)
            .put("onsetMinutes", onsetMinutes)
            .put("durationMinutes", durationMinutes)
            .put("accentColor", accentColor)
            .put("curveJson", curveJson)
            .put("isBuiltIn", isBuiltIn)
            .put("isArchived", isArchived)
            .put("countsTowardIob", countsTowardIob)
            .put("useForCalculation", useForCalculation)
            .put("sortOrder", sortOrder)
            .put("curveProfileId", curveProfileId ?: JSONObject.NULL)
            .put("curveModelVersion", curveModelVersion)
            .put("curveEvidence", curveEvidence)
    }

    private fun JournalFoodEntity.toJson(): JSONObject {
        return JSONObject()
            .put("id", id)
            .put("displayName", displayName)
            .put("carbsGrams", carbsGrams.toDouble())
            .put("proteinGrams", proteinGrams?.toDouble() ?: JSONObject.NULL)
            .put("fatGrams", fatGrams?.toDouble() ?: JSONObject.NULL)
            .put("absorptionMinutes", absorptionMinutes)
            .put("accentColor", accentColor)
            .put("isBuiltIn", isBuiltIn)
            .put("isArchived", isArchived)
            .put("sortOrder", sortOrder)
            .put("createdAt", createdAt)
            .put("updatedAt", updatedAt)
    }

    private fun CalibrationEntity.toJson(): JSONObject {
        return JSONObject()
            .put("timestamp", timestamp)
            .put("sensorId", sensorId)
            .put("sensorValue", sensorValue.toDouble())
            .put("sensorValueRaw", sensorValueRaw.toDouble())
            .put("sensorValueStock", sensorValueStock.toDouble())
            .put("userValue", userValue.toDouble())
            .put("isEnabled", isEnabled)
            .put("isRawMode", isRawMode)
            .put("valueUnit", valueUnit)
            .put("journalEntryId", journalEntryId ?: JSONObject.NULL)
    }

    private fun DeletedHistoryReading.toJson(): JSONObject {
        return JSONObject()
            .put("timestamp", timestamp)
            .put("sensorSerial", sensorSerial)
            .put("deletedAt", deletedAt)
    }

    private fun JournalPendingDeleteEntity.toJson(): JSONObject {
        return JSONObject()
            .put("entryId", entryId)
            .put("nsRemoteId", nsRemoteId)
            .put("deletedAt", deletedAt)
            .put("attempts", attempts)
            .put("lastAttemptAt", lastAttemptAt)
    }

    internal fun JSONArray?.toHistoryReadings(verifiedFormat: Boolean = false): List<HistoryReading> {
        if (this == null) return emptyList()
        return buildList {
            for (index in 0 until length()) {
                val item = optJSONObject(index) ?: continue
                val timestamp = item.optLong("timestamp", 0L)
                val sensorSerial = item.optString("sensorSerial", "").ifBlank { "imported" }
                val value = item.optDouble("valueMgDl", 0.0).toFloat()
                val rawValue = item.optDouble("rawValueMgDl", 0.0).toFloat()
                if (verifiedFormat) {
                    require(!item.isNull("sensorSerial") && item.getString("sensorSerial").isNotBlank())
                    require(item.getDouble("valueMgDl").isFinite() && item.getDouble("rawValueMgDl").isFinite())
                    require(timestamp>0L && (value>0f || rawValue>0f))
                } else if (timestamp <= 0L || value <= 0f) continue
                add(
                    HistoryReading(
                        timestamp = timestamp,
                        sensorSerial = sensorSerial,
                        value = value,
                        rawValue = rawValue,
                        cgmDeviceId = if (verifiedFormat) item.ref("cgmDeviceId") else null,
                        wearSessionId = if (verifiedFormat) item.ref("wearSessionId") else null,
                        probeQrId = if (verifiedFormat) item.ref("probeQrId") else null,
                        parameterVersionId = if (verifiedFormat) item.ref("parameterVersionId") else null,
                        cgmSampleId = if (verifiedFormat) item.ref("cgmSampleId") else null,
                        rate = item.optNullableFloat("rate"),
                        source = item.optString("source", GlucoseReadingSource.SENSOR)
                            .ifBlank { GlucoseReadingSource.SENSOR },
                        firstStoredAt = item.optLong("firstStoredAt", System.currentTimeMillis())
                            .takeIf { it > 0L } ?: System.currentTimeMillis(),
                    )
                )
            }
        }
    }

    internal fun preserveImportedHistoryProvenance(
        incoming: List<HistoryReading>,
        existingByKey: Map<Pair<String, Long>, HistoryReading>,
    ): List<HistoryReading> = incoming.map { reading ->
        existingByKey[reading.sensorSerial to reading.timestamp] ?: reading
    }

    private fun JSONArray?.toJournalEntries(): List<JournalEntryEntity> {
        if (this == null) return emptyList()
        return buildList {
            for (index in 0 until length()) {
                val item = optJSONObject(index) ?: continue
                val timestamp = item.optLong("timestamp", 0L)
                if (timestamp <= 0L) continue
                add(
                    JournalEntryEntity(
                        id = item.optLong("id", 0L),
                        timestamp = timestamp,
                        sensorSerial = item.optNullableString("sensorSerial"),
                        entryType = item.getString("entryType"),
                        title = item.getString("title"),
                        note = item.optNullableString("note"),
                        amount = item.optNullableFloat("amount"),
                        glucoseValueMgDl = item.optNullableFloat("glucoseValueMgDl"),
                        durationMinutes = item.optNullableInt("durationMinutes"),
                        intensity = item.optNullableString("intensity"),
                        insulinPresetId = item.optNullableLong("insulinPresetId"),
                        foodId = item.optNullableLong("foodId"),
                        proteinGrams = item.optNullableFloat("proteinGrams"),
                        fatGrams = item.optNullableFloat("fatGrams"),
                        source = item.optString("source", "import"),
                        originSource = item.optNullableString("originSource"),
                        sourceRecordId = item.optNullableString("sourceRecordId"),
                        recoveryId = CloneJournalIdentity.normalizeRecoveryId(
                            item.optNullableString("recoveryId")
                        ),
                        createdAt = item.optLong("createdAt", timestamp),
                        updatedAt = item.optLong("updatedAt", timestamp),
                        nsUploadedAt = item.optNullableLong("nsUploadedAt"),
                        nsRemoteId = item.optNullableString("nsRemoteId"),
                        insulinCurveJsonSnapshot = item.optNullableString("insulinCurveJsonSnapshot"),
                        insulinCurveProfileId = item.optNullableString("insulinCurveProfileId"),
                        insulinCurveModelVersion = item.optNullableInt("insulinCurveModelVersion"),
                        insulinCurveEvidence = item.optNullableString("insulinCurveEvidence"),
                        insulinBodyWeightKg = item.optNullableFloat("insulinBodyWeightKg"),
                        insulinCurveWasApproximated = item.optBoolean(
                            "insulinCurveWasApproximated",
                            false
                        )
                    )
                )
            }
        }
    }

    private fun JSONArray?.toInsulinPresets(): List<JournalInsulinPresetEntity> {
        if (this == null) return emptyList()
        return buildList {
            for (index in 0 until length()) {
                val item = optJSONObject(index) ?: continue
                add(
                    JournalInsulinPresetEntity(
                        id = item.optLong("id", 0L),
                        displayName = item.getString("displayName"),
                        onsetMinutes = item.getInt("onsetMinutes"),
                        durationMinutes = item.getInt("durationMinutes"),
                        accentColor = item.getInt("accentColor"),
                        curveJson = item.optString("curveJson", ""),
                        isBuiltIn = item.optBoolean("isBuiltIn", false),
                        isArchived = item.optBoolean("isArchived", false),
                        countsTowardIob = item.optBoolean("countsTowardIob", true),
                        sortOrder = item.optInt("sortOrder", index),
                        useForCalculation = item.optBoolean(
                            "useForCalculation",
                            !(item.optBoolean("isBuiltIn", false) &&
                                item.optInt("sortOrder", index) in setOf(1, 10))
                        ),
                        curveProfileId = item.optNullableString("curveProfileId"),
                        curveModelVersion = item.optInt("curveModelVersion", 0),
                        curveEvidence = item.optString("curveEvidence", "unverified")
                    )
                )
            }
        }
    }

    private fun JSONArray?.toFoods(): List<JournalFoodEntity> {
        if (this == null) return emptyList()
        return buildList {
            for (index in 0 until length()) {
                val item = optJSONObject(index) ?: continue
                add(
                    JournalFoodEntity(
                        id = item.optLong("id", 0L),
                        displayName = item.getString("displayName"),
                        carbsGrams = item.optDouble("carbsGrams", 0.0).toFloat(),
                        proteinGrams = item.optNullableFloat("proteinGrams"),
                        fatGrams = item.optNullableFloat("fatGrams"),
                        absorptionMinutes = item.optInt("absorptionMinutes", 90),
                        accentColor = item.optInt("accentColor", 0xFF5F7D4B.toInt()),
                        isBuiltIn = item.optBoolean("isBuiltIn", false),
                        isArchived = item.optBoolean("isArchived", false),
                        sortOrder = item.optInt("sortOrder", index),
                        createdAt = item.optLong("createdAt", System.currentTimeMillis()),
                        updatedAt = item.optLong("updatedAt", System.currentTimeMillis())
                    )
                )
            }
        }
    }

    private fun JSONArray?.toCalibrationEntities(): List<CalibrationEntity> {
        if (this == null) return emptyList()
        return buildList {
            for (index in 0 until length()) {
                val item = optJSONObject(index) ?: continue
                val timestamp = item.optLong("timestamp", 0L)
                if (timestamp <= 0L) continue
                add(
                    CalibrationEntity(
                        timestamp = timestamp,
                        sensorId = item.optString("sensorId", ""),
                        sensorValue = item.optDouble("sensorValue", 0.0).toFloat(),
                        sensorValueRaw = item.optDouble("sensorValueRaw", 0.0).toFloat(),
                        sensorValueStock = item.optDouble("sensorValueStock", 0.0).toFloat(),
                        userValue = item.optDouble("userValue", 0.0).toFloat(),
                        isEnabled = item.optBoolean("isEnabled", true),
                        isRawMode = item.optBoolean("isRawMode", false),
                        valueUnit = item.optInt("valueUnit", -1).also { require(it in -1..1) },
                        journalEntryId = item.optNullableLong("journalEntryId")
                    )
                )
            }
        }
    }

    private fun JSONArray?.toDeletedReadings(): List<DeletedHistoryReading> {
        if (this == null) return emptyList()
        return buildList {
            for (index in 0 until length()) {
                val item = optJSONObject(index) ?: continue
                val timestamp = item.optLong("timestamp", 0L)
                val sensorSerial = item.optString("sensorSerial", "")
                if (timestamp <= 0L || sensorSerial.isBlank()) continue
                add(
                    DeletedHistoryReading(
                        timestamp = timestamp,
                        sensorSerial = sensorSerial,
                        deletedAt = item.optLong("deletedAt", timestamp)
                    )
                )
            }
        }
    }

    private fun JSONArray?.toPendingJournalDeletes(): List<JournalPendingDeleteEntity> {
        if (this == null) return emptyList()
        return buildList {
            for (index in 0 until length()) {
                val item = optJSONObject(index) ?: continue
                val entryId = item.optLong("entryId", 0L)
                val remoteId = item.optString("nsRemoteId", "")
                if (entryId <= 0L || remoteId.isBlank()) continue
                add(
                    JournalPendingDeleteEntity(
                        entryId = entryId,
                        nsRemoteId = remoteId,
                        deletedAt = item.optLong("deletedAt", System.currentTimeMillis()),
                        attempts = item.optInt("attempts", 0),
                        lastAttemptAt = item.optLong("lastAttemptAt", 0L)
                    )
                )
            }
        }
    }

    private fun JSONObject.optNullableString(name: String): String? {
        return if (isNull(name) || !has(name)) null else optString(name)
    }

    private fun JSONObject.optNullableFloat(name: String): Float? {
        return if (isNull(name) || !has(name)) null else optDouble(name).toFloat()
    }

    private fun JSONObject.optNullableInt(name: String): Int? {
        return if (isNull(name) || !has(name)) null else optInt(name)
    }

    private fun JSONObject.optNullableLong(name: String): Long? {
        return if (isNull(name) || !has(name)) null else optLong(name)
    }

    private fun readSchema(context: Context, uri: Uri) =
        context.contentResolver.openInputStream(uri)?.use(ExportPackageCodec::readSchema)

    private suspend fun readPayload(context: Context, uri: Uri): JSONObject {
        val inputStream = context.contentResolver.openInputStream(uri)
            ?: error("Could not open import source")
        return inputStream.use { ExportPackageCodec.readJson(it) }
    }
}
