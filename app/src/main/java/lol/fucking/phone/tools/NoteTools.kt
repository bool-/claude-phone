package lol.fucking.phone.tools

import android.content.Context
import lol.fucking.phone.core.LockAccess
import lol.fucking.phone.core.ToolContext
import lol.fucking.phone.core.ToolResult
import lol.fucking.phone.core.ToolSpec
import lol.fucking.phone.notes.Note
import lol.fucking.phone.notes.NoteStore
import org.json.JSONObject

// Notes live only on this phone (no Google Keep: it has no API for personal accounts).

private val LIST_SUFFIX = Regex("\\s+list$", RegexOption.IGNORE_CASE)
private val LIST_PREFIX = Regex("^(my|the)\\s+", RegexOption.IGNORE_CASE)

/** "My Shopping List" -> "shopping". */
private fun listKey(raw: String?): String? =
    raw?.trim()?.replace(LIST_PREFIX, "")?.replace(LIST_SUFFIX, "")?.trim()?.lowercase()?.ifEmpty { null }

/** The stored list name that best matches what the user said, or null. */
private fun matchList(notes: List<Note>, spoken: String): String? {
    val key = listKey(spoken) ?: return null
    val names = notes.mapNotNull { it.list }.distinct()
    return names.firstOrNull { it == key }
        ?: names.map { it to Fuzzy.score(key, it) }.filter { it.second >= 70 }.maxByOrNull { it.second }?.first
}

private fun noteLine(context: Context, n: Note): String {
    val where = n.list?.let { "$it list, " }.orEmpty()
    return "#${n.id} ($where${TimeFmt.ago(context, n.createdAt)}): ${n.text}"
}

/** Notes whose text (or list name) contains every word of [query], best first. */
private fun searchNotes(notes: List<Note>, query: String): List<Note> {
    val words = Fuzzy.normalize(query).split(' ').filter { it.isNotEmpty() }
    if (words.isEmpty()) return emptyList()
    return notes.mapNotNull { n ->
        val hay = Fuzzy.normalize(n.text + " " + (n.list ?: ""))
        val tokens = hay.split(' ')
        val hits = words.count { w -> tokens.any { it.startsWith(w) } || (w.length >= 4 && hay.contains(w)) }
        if (hits == words.size) n to hits else null
    }.sortedWith(compareByDescending<Pair<Note, Int>> { it.second }.thenByDescending { it.first.createdAt })
        .map { it.first }
}

internal class TakeNoteTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "take_note",
        description = "Saves a note on the phone (\"note that the spare key is under the mat\", \"remember I " +
            "parked on level 3\"). For list items (\"add milk to my shopping list\") give the list name; " +
            "save each item as its own note. Notes stay on this phone only. Instant: confirm in a few words.",
        inputSchema = Schema.obj(
            "text" to Schema.string("The note, in the user's words, cleaned of filler."),
            "list" to Schema.string("List name if the user named one (\"shopping\", \"packing\"), without the word list."),
            required = listOf("text"),
        ),
    )

    override fun chipFor(input: JSONObject): String =
        listKey(input.str("list"))?.let { "Adding to $it list" } ?: "Saving note"

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val text = input.requireStr("text")
        if (text.length > 4000) throw BadInput("\"text\" is too long.")
        val store = NoteStore(ctx.context)
        val existing = store.all()
        val list = input.str("list")?.let { matchList(existing, it) ?: listKey(it) }
        store.add(text, list)
        return if (list != null) {
            val count = existing.count { it.list == list } + 1
            ok("Added to your $list list ($count item${if (count == 1) "" else "s"}).", "Added to $list")
        } else {
            ok("Note saved.", "Note saved")
        }
    }
}

internal class ListNotesTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "list_notes",
        description = "Reads the notes saved on the phone, newest first, or one list (\"what's on my " +
            "shopping list?\"). Each line starts with its #id, for delete_note. Read them naturally: " +
            "for a list, just the items.",
        inputSchema = Schema.obj(
            "list" to Schema.string("Only this list."),
            "limit" to Schema.integer("How many, default 10.", 1, 30),
        ),
    )
    override val lockAccess = LockAccess.PERSONAL

    override fun chipFor(input: JSONObject): String =
        listKey(input.str("list"))?.let { "Checking your $it list…" } ?: "Checking your notes…"

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val context = ctx.context
        val notes = NoteStore(context).all().sortedByDescending { it.createdAt }
        val limit = (input.int("limit") ?: 10).coerceIn(1, 30)
        val spokenList = input.str("list")
        if (spokenList != null) {
            val list = matchList(notes, spokenList)
                ?: return ok("There's no ${listKey(spokenList) ?: spokenList} list.${listsText(notes)}", "No such list")
            val items = notes.filter { it.list == list }
            val shown = items.take(limit)
            val header = "${items.size} item${if (items.size == 1) "" else "s"} on the $list list" +
                (if (items.size > shown.size) ", newest ${shown.size}:" else ":")
            return ok((listOf(header) + shown.map { noteLine(context, it) }).joinToString("\n"), "$list list")
        }
        if (notes.isEmpty()) return ok("There are no notes saved.", "No notes")
        val shown = notes.take(limit)
        val header = "${notes.size} note${if (notes.size == 1) "" else "s"}" +
            (if (notes.size > shown.size) ", newest ${shown.size}:" else ":")
        val lists = listsText(notes)
        return ok((listOf(header) + shown.map { noteLine(context, it) }).joinToString("\n") + lists, "Read ${shown.size} notes")
    }

    private fun listsText(notes: List<Note>): String {
        val lists = notes.mapNotNull { it.list }.groupingBy { it }.eachCount()
        if (lists.isEmpty()) return ""
        return "\nLists: " + lists.entries.joinToString { "${it.key} (${it.value})" } + "."
    }
}

internal class SearchNotesTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "search_notes",
        description = "Finds saved notes by words in them (\"what's the garage code?\", \"where did I " +
            "park?\"). Give the key words, not the whole question. Each line starts with its #id.",
        inputSchema = Schema.obj(
            "query" to Schema.string("Key words to look for, e.g. \"garage code\"."),
            "limit" to Schema.integer("How many, default 5.", 1, 20),
            required = listOf("query"),
        ),
    )
    override val lockAccess = LockAccess.PERSONAL

    override fun chipFor(input: JSONObject) = "Searching your notes…"

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val query = input.requireStr("query")
        val limit = (input.int("limit") ?: 5).coerceIn(1, 20)
        val notes = NoteStore(ctx.context).all()
        if (notes.isEmpty()) return ok("There are no notes saved.", "No notes")
        val hits = searchNotes(notes, query)
        if (hits.isEmpty()) return ok("No note mentions \"$query\".", "No matching notes")
        val shown = hits.take(limit)
        val header = "${hits.size} note${if (hits.size == 1) "" else "s"} match \"$query\":"
        return ok((listOf(header) + shown.map { noteLine(ctx.context, it) }).joinToString("\n"), "Found ${hits.size}")
    }
}

internal class DeleteNoteTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "delete_note",
        description = "Deletes saved notes: by #id (from list_notes or search_notes), by words in the " +
            "note (\"delete the note about the garage code\", \"take milk off my shopping list\"), or a " +
            "whole list with all set (\"clear my shopping list\"). If words match several notes this " +
            "returns them: ask which. Confirm out loud before clearing a whole list. Can't be undone.",
        inputSchema = Schema.obj(
            "id" to Schema.integer("The note's #id."),
            "query" to Schema.string("Words in the note to delete."),
            "list" to Schema.string("Only look in this list (or the list to clear)."),
            "all" to Schema.boolean("True with list to delete every item on that list."),
        ),
    )
    override val lockAccess = LockAccess.PERSONAL

    override fun chipFor(input: JSONObject): String =
        if (input.bool("all") == true) "Clearing ${listKey(input.str("list")) ?: "list"}" else "Deleting note"

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val store = NoteStore(ctx.context)
        val notes = store.all()
        val id = input.int("id")
        val query = input.str("query")
        val spokenList = input.str("list")
        val list = spokenList?.let { matchList(notes, it) }
        if (spokenList != null && list == null) return ok("There's no ${listKey(spokenList) ?: spokenList} list.", "No such list")

        val targets: List<Note> = when {
            id != null -> notes.filter { it.id == id }.ifEmpty { return fail("There's no note #$id.", "No such note") }
            input.bool("all") == true && list != null -> notes.filter { it.list == list }
            query != null -> {
                val pool = if (list != null) notes.filter { it.list == list } else notes
                val hits = searchNotes(pool, query)
                when {
                    hits.isEmpty() -> return ok("No note mentions \"$query\".", "No matching note")
                    hits.size > 1 && Fuzzy.normalize(hits[0].text) != Fuzzy.normalize(query) -> return fail(
                        "Several notes match \"$query\":\n" + hits.take(5).joinToString("\n") { noteLine(ctx.context, it) } +
                            "\nAsk the user which one, then call again with its id.",
                        "Which note?",
                    )
                    else -> listOf(hits[0])
                }
            }
            else -> throw BadInput("Give id, query, or list with all.")
        }
        val gone = store.delete(targets.map { it.id }.toSet())
        return when {
            gone.isEmpty() -> fail("Nothing was deleted.", "Not deleted")
            input.bool("all") == true && list != null -> ok("Cleared the $list list (${gone.size} item${if (gone.size == 1) "" else "s"}).", "Cleared $list")
            gone[0].list != null -> ok("Took \"${gone[0].text}\" off the ${gone[0].list} list.", "Removed from ${gone[0].list}")
            else -> ok("Deleted the note \"${gone[0].text.take(80)}\".", "Note deleted")
        }
    }
}
