package tk.glucodata.data

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FilterOutputStream

/** Access under wearMaintenance. Only the preflighted history section is resumable.
 * Never persist settings credentials, a content URI, or a permission to edit current sensors.
 * An interrupted import can safely repeat both append-only transactions. */
internal object HistoryRestoreTask {
    private fun path(context: Context) = File(context.noBackupFilesDir, "wear-restore-v1.json.gz")
    fun pending(context: Context) = path(context).isFile

    // Only the digest and phase survive a clean import. Never store the settings,
    // calibration values or source URI in a receipt. Older tasks without a receipt
    // always use the conservative history-only path.
    private fun receipt(c: Context)=c.getSharedPreferences("wear_restore_receipt",Context.MODE_PRIVATE)

    private suspend fun digest(payload: JSONObject): String {
        val digest=java.security.MessageDigest.getInstance("SHA-256")
        val sink=object: java.io.OutputStream() {
            override fun write(b: Int) = digest.update(b.toByte())
            override fun write(bytes: ByteArray, off: Int, len: Int) = digest.update(bytes,off,len)
        }
        ExportPackageCodec.writeJson(sink,payload,ExportCompression.NONE)
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun clearReceipt(c: Context) { check(receipt(c).edit().clear().commit()) }
    fun settingsDone(c: Context) = receipt(c).getBoolean("settings",false)
    fun markSettingsDone(c: Context) { check(receipt(c).edit().putBoolean("settings",true).commit()) }

    suspend fun canFinish(c: Context, payload: JSONObject): Boolean {
        val saved=receipt(c)
        val token=saved.getString("token",null) ?: return false
        val history=payload.optJSONObject("history") ?: return false
        if (digest(payload)!=token) return false
        val db=HistoryDatabase.getInstance(c)
        if (WearRestore.protectRuntime(c) || db.wearHistoryDao().pending().isNotEmpty() ||
            tk.glucodata.data.calibration.CalibrationDatabase.getInstance(c).calibrationDao().getAllSync().isNotEmpty()) return false
        // The normal merge also checks each row for conflicts before applying the remaining sections.
        return db.historyDao().getCount()==history.getJSONArray("readings").length() &&
            db.journalDao().getEntries().size==history.getJSONArray("journalEntries").length() &&
            db.historyDao().getDeletedReadingsSince(0).size==(history.optJSONArray("deletedReadings")?.length() ?: 0)
    }

    suspend fun stage(context: Context, version: Int, history: JSONObject,
              clean: Boolean = false, full: JSONObject? = null, continuing: Boolean = false, source: JSONObject? = full) {
        check(!pending(context))
        if (!continuing) {
            clearReceipt(context)
            if (clean && full!=null) check(receipt(context).edit().putString("token",digest(full)).commit())
        }
        val task = JSONObject().put("schema",ExportPackageExporter.SCHEMA).put("schemaVersion",version)
            .put("sections",JSONArray().put("history")).put("history",history)
        // Keep only the original selector evidence for a crash during a history-only restore.
        source?.optJSONObject("settings")?.optJSONObject("sharedPreferences")?.optJSONObject("AiDexNativePrefs")
            ?.optJSONObject("values")?.let { values ->
                val modes = JSONObject()
                values.keys().asSequence().filter { it.startsWith("algorithm") }.forEach { modes.put(it, values.get(it)) }
                task.put("aidexModes", modes)
            }
        val file = AtomicFile(path(context))
        val output = file.startWrite()
        try {
            val stream = object : FilterOutputStream(output) {
                override fun write(bytes: ByteArray, off: Int, len: Int) = out.write(bytes,off,len)
                override fun close() = flush()
            }
            ExportPackageCodec.writeJson(stream,task,ExportCompression.GZIP)
            file.finishWrite(output)
            check(pending(context))
        } catch (e: Throwable) {
            file.failWrite(output)
            throw e
        }
    }

    suspend fun read(context: Context): JSONObject {
        val root = AtomicFile(path(context)).openRead().use { ExportPackageCodec.readJson(it) }
        require(root.getString("schema")==ExportPackageExporter.SCHEMA)
        ExportPackageExporter.validateBackupPayload(root)
        root.optJSONObject("aidexModes")?.let {
            root.put("settings", JSONObject().put("sharedPreferences",
                JSONObject().put("AiDexNativePrefs", JSONObject().put("values", it))))
        }
        return root
    }

    fun complete(context: Context) {
        AtomicFile(path(context)).delete()
        check(!pending(context))
    }
}
