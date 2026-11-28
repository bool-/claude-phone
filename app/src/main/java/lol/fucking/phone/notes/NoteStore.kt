package lol.fucking.phone.notes

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** One note. [list] groups notes into named lists ("shopping"), null for plain notes. */
data class Note(val id: Int, val text: String, val list: String?, val createdAt: Long)

/**
 * Notes kept on the phone only (Google Keep has no API for personal accounts): a small JSON file in
 * the app's private files dir, written atomically. All access goes through one process-wide lock.
 */
class NoteStore(context: Context) {
    private val file = AtomicFile(File(context.applicationContext.filesDir, "notes.json"))

    fun all(): List<Note> = synchronized(LOCK) { load().notes }

    fun add(text: String, list: String?): Note = synchronized(LOCK) {
        val data = load()
        val note = Note(data.nextId, text, list, System.currentTimeMillis())
        save(Data(data.nextId + 1, data.notes + note))
        note
    }

    /** Deletes the notes with [ids]; returns the ones removed. */
    fun delete(ids: Set<Int>): List<Note> = synchronized(LOCK) {
        val data = load()
        val (gone, kept) = data.notes.partition { it.id in ids }
        if (gone.isNotEmpty()) save(Data(data.nextId, kept))
        gone
    }

    private data class Data(val nextId: Int, val notes: List<Note>)

    private fun load(): Data {
        if (!file.baseFile.exists()) return Data(1, emptyList())
        return try {
            val json = JSONObject(String(file.readFully(), Charsets.UTF_8))
            val arr = json.optJSONArray("notes") ?: JSONArray()
            val notes = (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val text = o.optString("text").ifEmpty { return@mapNotNull null }
                Note(o.optInt("id"), text, o.optString("list").ifEmpty { null }, o.optLong("created"))
            }
            Data(json.optInt("next_id", (notes.maxOfOrNull { it.id } ?: 0) + 1), notes)
        } catch (e: Exception) {
            Data(1, emptyList())
        }
    }

    private fun save(data: Data) {
        val arr = JSONArray()
        data.notes.forEach { n ->
            arr.put(JSONObject().put("id", n.id).put("text", n.text).put("created", n.createdAt).apply {
                if (n.list != null) put("list", n.list)
            })
        }
        val bytes = JSONObject().put("next_id", data.nextId).put("notes", arr).toString().toByteArray(Charsets.UTF_8)
        val out = file.startWrite()
        try {
            out.write(bytes)
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
    }

    private companion object {
        val LOCK = Any()
    }
}
