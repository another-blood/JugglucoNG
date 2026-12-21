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

    fun stage(context: Context, version: Int, history: JSONObject) {
        check(!pending(context))
        val task = JSONObject().put("schema",ExportPackageExporter.SCHEMA).put("schemaVersion",version)
            .put("sections",JSONArray().put("history")).put("history",history)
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

    fun read(context: Context): JSONObject {
        val root = JSONObject(AtomicFile(path(context)).openRead().use(ExportPackageCodec::readUtf8))
        require(root.getString("schema")==ExportPackageExporter.SCHEMA)
        ExportPackageExporter.validateBackupPayload(root)
        return root
    }

    fun complete(context: Context) {
        AtomicFile(path(context)).delete()
        check(!pending(context))
    }
}
