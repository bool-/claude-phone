package lol.fucking.phone.tools

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Bundle
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Nickname
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.PhoneLookup
import android.provider.Telephony
import android.telecom.TelecomManager
import android.telephony.PhoneNumberUtils
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import lol.fucking.phone.core.LockAccess
import lol.fucking.phone.core.RichCard
import lol.fucking.phone.core.PendingActions
import lol.fucking.phone.core.PendingTexts
import lol.fucking.phone.core.ConvLog
import lol.fucking.phone.settings.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import lol.fucking.phone.core.ToolContext
import lol.fucking.phone.core.ToolResult
import lol.fucking.phone.core.ToolSpec
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.UUID

// ---------------------------------------------------------------------------------------------
// Contacts: lookup and recipient resolution shared by find_contact, call, send_text, read_texts.
// ---------------------------------------------------------------------------------------------

internal val NUMBER_TYPES = listOf("mobile", "home", "work", "main", "other")
private val NUMBER_TYPE_ALIASES = mapOf("cell" to "mobile", "cellphone" to "mobile", "cell_phone" to "mobile",
    "phone" to "mobile", "office" to "work", "business" to "work", "landline" to "home")

internal data class PhoneEntry(val number: String, val type: String, val isDefault: Boolean) {
    val lastFour: String get() = number.filter { it.isDigit() }.takeLast(4)
}

internal data class ContactHit(
    val id: Long,
    val name: String,
    val starred: Boolean,
    val numbers: List<PhoneEntry>,
    val score: Int,
    /** When the user last texted or called them (ms), or 0 if not in the last 30 days. */
    val recentAt: Long = 0L,
)

/** True for input that is a dialable number rather than a name ("555 123 4567", "+44 20...", "*86"). */
internal fun looksLikeNumber(s: String): Boolean {
    val t = s.trim()
    return t.count { it.isDigit() } >= 3 && t.all { it.isDigit() || it.isWhitespace() || it in "+-().#*" }
}

/** Comparable form of a phone number: digits only, last 10 (drops country codes). */
internal fun numberKey(n: String): String {
    val d = n.filter { it.isDigit() }
    return if (d.length > 10) d.takeLast(10) else d
}

internal fun sameNumber(a: String, b: String): Boolean {
    val x = numberKey(a)
    return x.isNotEmpty() && x == numberKey(b)
}

internal fun dialable(n: String): String = n.filter { it.isDigit() || it in "+*#" }

internal fun prettyNumber(n: String): String {
    val country = Locale.getDefault().country.ifEmpty { "US" }
    return runCatching { PhoneNumberUtils.formatNumber(n, country) }.getOrNull() ?: n
}

internal object ContactBook {
    private val PROJECTION = arrayOf(
        Phone.CONTACT_ID, Phone.DISPLAY_NAME_PRIMARY, Phone.NUMBER, Phone.NORMALIZED_NUMBER,
        Phone.TYPE, Phone.LABEL, Phone.IS_SUPER_PRIMARY, Phone.STARRED,
    )
    private val LEADING_FILLER = Regex("^(my|the|to)\\s+", RegexOption.IGNORE_CASE)

    /** Contacts whose name (or saved nickname) matches [rawQuery], best first; identical names merged. */
    fun search(context: Context, rawQuery: String, limit: Int = 5): List<ContactHit> {
        val query = rawQuery.trim().replace(LEADING_FILLER, "")
        if (Fuzzy.normalize(query).isEmpty()) return emptyList()
        val resolver = context.contentResolver
        val nicknames = loadNicknames(resolver)

        class Acc(val name: String) {
            var starred = false
            val numbers = LinkedHashMap<String, PhoneEntry>()
        }
        val contacts = HashMap<Long, Acc>()
        resolver.query(Phone.CONTENT_URI, PROJECTION, null, null, null)?.use { c ->
            val iId = c.getColumnIndexOrThrow(Phone.CONTACT_ID)
            val iName = c.getColumnIndexOrThrow(Phone.DISPLAY_NAME_PRIMARY)
            val iNumber = c.getColumnIndexOrThrow(Phone.NUMBER)
            val iNormalized = c.getColumnIndexOrThrow(Phone.NORMALIZED_NUMBER)
            val iType = c.getColumnIndexOrThrow(Phone.TYPE)
            val iLabel = c.getColumnIndexOrThrow(Phone.LABEL)
            val iDefault = c.getColumnIndexOrThrow(Phone.IS_SUPER_PRIMARY)
            val iStarred = c.getColumnIndexOrThrow(Phone.STARRED)
            while (c.moveToNext()) {
                val name = c.getString(iName)?.trim()?.ifEmpty { null } ?: continue
                val number = c.getString(iNumber)?.trim()?.ifEmpty { null } ?: continue
                val acc = contacts.getOrPut(c.getLong(iId)) { Acc(name) }
                if (c.getInt(iStarred) == 1) acc.starred = true
                val key = numberKey(c.getString(iNormalized) ?: number).ifEmpty { number }
                val entry = PhoneEntry(number, typeLabel(c.getInt(iType), c.getString(iLabel)), c.getInt(iDefault) == 1)
                val previous = acc.numbers[key]
                if (previous == null || (entry.isDefault && !previous.isDefault)) acc.numbers[key] = entry
            }
        }

        val scored = contacts.mapNotNull { (id, acc) ->
            var score = Fuzzy.nameScore(query, acc.name)
            nicknames[id]?.forEach { nick -> score = maxOf(score, Fuzzy.nameScore(query, nick) - 5) }
            if (score < Fuzzy.MIN_SCORE) null
            else ContactHit(id, acc.name, acc.starred, acc.numbers.values.toList(), score)
        }
        // Duplicate cards with the same name (common after account merges) count as one person.
        val merged = scored.groupBy { Fuzzy.normalize(it.name) }.values.map { same ->
            if (same.size == 1) same[0] else {
                val best = same.maxBy { it.score }
                val numbers = LinkedHashMap<String, PhoneEntry>()
                same.flatMap { it.numbers }.forEach { e -> numbers.putIfAbsent(numberKey(e.number).ifEmpty { e.number }, e) }
                best.copy(starred = same.any { it.starred }, numbers = numbers.values.toList())
            }
        }
        // Tie-break by who the user actually talks to: among matches already close to the best one,
        // someone texted or called in the last 30 days gets a MARGIN boost, so "Jamie" means the Jamie
        // they text. A full name ("Jamie Kowalczyk") still wins on its own score.
        val bestRaw = merged.maxOfOrNull { it.score } ?: 0
        val recent = if (merged.size > 1) RecentPeople.lastContacted(context) else emptyMap()
        val ranked = merged.map { hit ->
            val at = hit.numbers.maxOfOrNull { recent[numberKey(it.number)] ?: 0L } ?: 0L
            if (at > 0 && bestRaw - hit.score < Fuzzy.MARGIN) hit.copy(score = hit.score + Fuzzy.MARGIN, recentAt = at)
            else hit.copy(recentAt = at)
        }
        return ranked
            .sortedWith(compareByDescending<ContactHit> { it.score }.thenByDescending { it.starred }.thenBy { it.name.length })
            .take(limit)
    }

    /**
     * True when exactly this number is saved in the contacts. Stricter than [nameForNumber], whose lookup
     * is forgiving (it's for showing a name). False without the contacts permission.
     */
    fun isSaved(context: Context, number: String): Boolean {
        if (number.isBlank() || !context.hasPermission(Manifest.permission.READ_CONTACTS)) return false
        val country = Locale.getDefault().country.ifEmpty { "US" }
        val uri = Uri.withAppendedPath(PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
        return runCatching {
            context.contentResolver.query(uri, arrayOf(PhoneLookup.NUMBER), null, null, null)?.use { c ->
                var saved = false
                while (!saved && c.moveToNext()) {
                    saved = c.getString(0)?.let { PhoneNumberUtils.areSamePhoneNumber(it, number, country) } == true
                }
                saved
            }
        }.getOrNull() == true
    }

    /** Display name for a phone number, or null. Needs READ_CONTACTS (caller checks). */
    fun nameForNumber(context: Context, number: String): String? {
        if (number.isBlank()) return null
        val uri = Uri.withAppendedPath(PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
        return context.contentResolver.query(uri, arrayOf(PhoneLookup.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }

    private fun loadNicknames(resolver: ContentResolver): Map<Long, List<String>> {
        val out = HashMap<Long, MutableList<String>>()
        resolver.query(
            ContactsContract.Data.CONTENT_URI,
            arrayOf(ContactsContract.Data.CONTACT_ID, Nickname.NAME),
            "${ContactsContract.Data.MIMETYPE} = ?",
            arrayOf(Nickname.CONTENT_ITEM_TYPE),
            null,
        )?.use { c ->
            while (c.moveToNext()) {
                val nick = c.getString(1)?.trim()?.ifEmpty { null } ?: continue
                out.getOrPut(c.getLong(0)) { mutableListOf() }.add(nick)
            }
        }
        return out
    }

    private fun typeLabel(type: Int, label: String?): String = when (type) {
        Phone.TYPE_MOBILE -> "mobile"
        Phone.TYPE_HOME -> "home"
        Phone.TYPE_WORK -> "work"
        Phone.TYPE_WORK_MOBILE -> "work mobile"
        Phone.TYPE_MAIN -> "main"
        Phone.TYPE_FAX_HOME, Phone.TYPE_FAX_WORK, Phone.TYPE_OTHER_FAX -> "fax"
        Phone.TYPE_PAGER, Phone.TYPE_WORK_PAGER -> "pager"
        Phone.TYPE_CUSTOM -> label?.trim()?.lowercase()?.ifEmpty { null } ?: "other"
        else -> "other"
    }
}

/** Names in a list, for asking which one: "Mike Torres, Mike Chen or Michael Lee". */
private fun spokenList(items: List<String>): String =
    if (items.size <= 1) items.joinToString() else items.dropLast(1).joinToString(", ") + " or " + items.last()

private fun describeNumbers(numbers: List<PhoneEntry>): String =
    spokenList(numbers.map { "${it.type} ending in ${it.lastFour} (${prettyNumber(it.number)})" })

internal enum class Purpose(val verb: String) { CALL("call"), TEXT("text") }

internal sealed interface Recipient {
    data class Found(val name: String?, val number: String, val type: String?) : Recipient {
        /** "Mike Torres", "Mike Torres, mobile" when the contact has several numbers, or the number. */
        val spoken: String get() = when {
            name != null && type != null -> "$name, $type"
            name != null -> name
            else -> prettyNumber(number)
        }
        val short: String get() = name ?: prettyNumber(number)
    }
    data class Problem(val message: String) : Recipient
}

/** Resolves a spoken name or number to one number, or explains what Claude must ask. */
internal fun resolveRecipient(context: Context, to: String, numberType: String?, purpose: Purpose): Recipient {
    if (looksLikeNumber(to)) {
        val number = dialable(to)
        val name = if (context.hasPermission(Manifest.permission.READ_CONTACTS)) {
            runCatching { ContactBook.nameForNumber(context, number) }.getOrNull()
        } else null
        return Recipient.Found(name, number, null)
    }

    val hits = ContactBook.search(context, to, limit = 6)
    if (hits.isEmpty()) {
        return Recipient.Problem("No contact matches \"$to\". Ask the user to say the name again, or the number.")
    }
    val top = hits[0]
    val rivals = hits.drop(1).filter { top.score - it.score < Fuzzy.MARGIN }
    if (rivals.isNotEmpty() && !(top.score == 100 && rivals.none { it.score == 100 })) {
        val names = (listOf(top) + rivals).take(5).map { it.name }
        return Recipient.Problem(
            "More than one contact matches \"$to\": ${spokenList(names)}. Ask the user which one, " +
                "then ${purpose.verb} again with that full name.",
        )
    }
    if (top.numbers.isEmpty()) return Recipient.Problem("${top.name} has no phone number saved.")

    val wanted = numberType?.lowercase()?.trim()?.let { NUMBER_TYPE_ALIASES[it] ?: it }
    val pool = if (wanted == null) top.numbers else {
        top.numbers.filter { it.type == wanted }.ifEmpty { top.numbers.filter { wanted in it.type } }
    }
    if (pool.isEmpty()) {
        return Recipient.Problem(
            "${top.name} has no $wanted number. Saved numbers: ${describeNumbers(top.numbers)}. Ask the user which one.",
        )
    }
    val mobiles = pool.filter { it.type == "mobile" || it.type == "work mobile" }
    val pick = pool.singleOrNull()
        ?: (if (purpose == Purpose.TEXT) mobiles.singleOrNull() else null)
        ?: pool.firstOrNull { it.isDefault }
        ?: mobiles.singleOrNull()
        ?: return Recipient.Problem(
            "${top.name} has several numbers: ${describeNumbers(pool)}. Ask the user which one " +
                "(say the type or the last digits), then ${purpose.verb} again with number_type or the exact number.",
        )
    return Recipient.Found(top.name, pick.number, if (top.numbers.size > 1) pick.type else null)
}

private fun needsContacts(to: String?): Boolean = to != null && !looksLikeNumber(to)

// ---------------------------------------------------------------------------------------------

internal class FindContactTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "find_contact",
        description = "Looks up people in the phone's contacts by name (forgiving: partial names, " +
            "nicknames like Bob for Robert, small misspellings) and returns up to 5 matches with each " +
            "saved number and its type (mobile, home, work). Use it to answer questions like " +
            "\"what's Mike's number\" or to disambiguate. Do NOT call it before call or send_text: " +
            "those take a name directly and resolve it themselves.",
        inputSchema = Schema.obj(
            "name" to Schema.string("The name as the user said it, e.g. \"Mike\", \"Dr. Patel\", \"Mom\"."),
            required = listOf("name"),
        ),
    )
    override val lockAccess = LockAccess.MESSAGING
    override fun permissionsFor(input: JSONObject) = listOf(Manifest.permission.READ_CONTACTS)
    override fun chipFor(input: JSONObject) = "Looking up ${input.str("name") ?: "contacts"}…"

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val name = input.requireStr("name")
        val hits = ContactBook.search(ctx.context, name, limit = 5)
        if (hits.isEmpty()) return ok("No contacts match \"$name\".", "No match for $name")
        val lines = hits.mapIndexed { i, hit ->
            val numbers = if (hit.numbers.isEmpty()) "no number saved"
            else hit.numbers.joinToString("; ") { "${it.type} ${prettyNumber(it.number)}${if (it.isDefault) " (default)" else ""}" }
            "${i + 1}. ${hit.name}: $numbers${if (hit.recentAt > 0) " (in touch recently)" else ""}"
        }
        val header = if (hits.size == 1) "1 match:" else "${hits.size} matches, best first:"
        // One match: say the next step right where the model reads it, since a text needs the draft
        // card (send_text without confirmed) before any "Send it?".
        val next = if (hits.size == 1) "\nTo text or call them, use send_text or call with this name: those draft the " +
            "text on a card (or place the call) themselves." else ""
        return ok((listOf(header) + lines).joinToString("\n") + next, if (hits.size == 1) hits[0].name else "${hits.size} contacts")
    }
}

internal class CallTool(app: Context) : BaseTool(app) {
    override val lockAccess = LockAccess.MESSAGING

    override val spec = ToolSpec(
        name = "call",
        description = "Places a phone call to a contact (by name) or a phone number. Someone in the " +
            "contacts is called right away. A number that isn't in the contacts is held: nothing is dialed " +
            "until you ask and the user says yes, then you call this again with the same input. If the name " +
            "matches several contacts or the contact has " +
            "several numbers, this returns an error listing them: ask the user which one, then call " +
            "again with the full name and number_type, or the exact number. Works on the lock screen.",
        inputSchema = Schema.obj(
            "to" to Schema.string("Contact name as the user said it (\"Mike\", \"Mom\") or a phone number."),
            "number_type" to Schema.string("Which of the contact's numbers, only if the user said (\"Mike's work phone\").", NUMBER_TYPES),
            "speakerphone" to Schema.boolean("True to start the call on speaker (\"call Mom on speaker\")."),
            required = listOf("to"),
        ),
    )

    override fun permissionsFor(input: JSONObject) = buildList {
        add(Manifest.permission.CALL_PHONE)
        if (needsContacts(input.str("to"))) add(Manifest.permission.READ_CONTACTS)
    }

    override fun chipFor(input: JSONObject): String {
        val to = input.str("to") ?: return "Calling…"
        return "Calling ${if (looksLikeNumber(to)) prettyNumber(to) else to}…"
    }

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val to = input.requireStr("to")
        val numberType = input.choice("number_type", NUMBER_TYPES, NUMBER_TYPE_ALIASES)
        val found = when (val r = resolveRecipient(ctx.context, to, numberType, Purpose.CALL)) {
            is Recipient.Problem -> return fail(r.message, "Which $to?")
            is Recipient.Found -> r
        }
        val speaker = input.bool("speakerphone") == true
        val app = ctx.context.applicationContext
        if (dialsRightAway(app, to, found.number)) return dial(app, found, speaker)

        // A bare number could have come from a message or a web page rather than from the user, so it
        // waits for their yes in a later turn (or a tap on the card), enforced by PendingActions.
        val key = "call ${found.number}${if (speaker) " on speaker" else ""}"
        PendingActions.takeApproved(key)?.let { return it.run() }
        PendingActions.hold(key, listOf("call", "dial")) { dial(app, found, speaker) }
        ConvLog.event("call_held", "to", found.number)
        return ok(
            "Held: ${prettyNumber(found.number)} isn't in the contacts, so nothing is dialed yet. The card shows the " +
                "number with Call and Cancel. Ask one short question naming it by its last four digits (\"Call the " +
                "number ending in ${found.number.filter { it.isDigit() }.takeLast(4)}?\") and call listen_for_reply. " +
                "If they say yes, call this tool again with exactly the same input; if not, drop it.",
            "Confirm the call",
        ).copy(card = RichCard.Confirm(key, "Call this number?", prettyNumber(found.number), "Call"))
    }

    /**
     * Someone in the contacts, by name or by their exact saved number. Emergency numbers don't wait either:
     * Android never lets an ordinary app dial those itself, it opens the phone's dialer with the number
     * filled in, and an extra question would only cost time.
     */
    private fun dialsRightAway(context: Context, to: String, number: String): Boolean =
        !looksLikeNumber(to) || ContactBook.isSaved(context, number) ||
            runCatching { context.getSystemService(TelephonyManager::class.java)?.isEmergencyNumber(number) }.getOrNull() == true

    private fun dial(context: Context, found: Recipient.Found, speaker: Boolean): ToolResult {
        placeCall(context, found.number, speaker)
        RecentPeople.note(context, found.number)
        return ok("Calling ${found.spoken}${if (speaker) " on speaker" else ""}.", "Calling ${found.short}")
    }

    private fun placeCall(context: Context, number: String, speaker: Boolean) {
        val uri = Uri.fromParts("tel", number, null)
        val extras = Bundle().apply {
            if (speaker) putBoolean(TelecomManager.EXTRA_START_CALL_WITH_SPEAKERPHONE, true)
            // The line chosen in Settings; without one, Telecom uses its default.
            Lines.callAccount(context, lol.fucking.phone.settings.Prefs(context).callSubId)
                ?.let { putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, it) }
        }
        // TelecomManager.placeCall is ACTION_CALL without an activity start, so it is immune to
        // background-start limits; fall back to the ACTION_CALL intent if telecom refuses.
        val telecom = context.getSystemService(TelecomManager::class.java)
        if (telecom != null) {
            try {
                telecom.placeCall(uri, extras)
                return
            } catch (e: SecurityException) {
                throw e
            } catch (e: RuntimeException) {
                debugLog("placeCall failed, using ACTION_CALL: $e")
            }
        }
        val intent = Intent(Intent.ACTION_CALL, uri).putExtras(extras)
        if (!context.launch(intent)) throw IllegalStateException("No phone app can place calls")
    }
}

// SmsManager.RESULT_ERROR_* values 5..8 (stable since API 27), spelled out to avoid SDK-stub surprises.
private const val SMS_LIMIT_EXCEEDED = 5
private const val SMS_FDN_CHECK_FAILURE = 6
private const val SMS_SHORT_CODE_NOT_ALLOWED = 7
private const val SMS_SHORT_CODE_NEVER_ALLOWED = 8

internal class SendTextTool(app: Context) : BaseTool(app) {
    override val lockAccess = LockAccess.MESSAGING

    override val spec = ToolSpec(
        name = "send_text",
        description = "Sends an SMS text message to a contact (by name) or a phone number and waits " +
            "for the network to confirm it went out. Before sending, read the recipient and message " +
            "back and get a yes (\"Text Mike Torres: running late. Send it?\") unless the user already " +
            "said to just send it. Write the message in the user's words, plain text, no markdown. " +
            "If the name matches several contacts or numbers, this returns an error listing them: ask " +
            "which one, then send again. Works on the lock screen.",
        inputSchema = Schema.obj(
            "to" to Schema.string("Contact name as the user said it, or a phone number."),
            "message" to Schema.string("The exact text to send."),
            "number_type" to Schema.string("Which of the contact's numbers, only if the user said. Default: mobile.", NUMBER_TYPES),
            "confirmed" to Schema.boolean("Only true in a later turn, after the user said yes to the read-back. Omit on the first call."),
            required = listOf("to", "message"),
        ),
    )

    override fun permissionsFor(input: JSONObject) = buildList {
        add(Manifest.permission.SEND_SMS)
        if (needsContacts(input.str("to"))) add(Manifest.permission.READ_CONTACTS)
    }

    override fun chipFor(input: JSONObject): String {
        val to = input.str("to") ?: return "Sending text…"
        return "Texting ${if (looksLikeNumber(to)) prettyNumber(to) else to}…"
    }

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val to = input.requireStr("to")
        val message = input.requireStr("message")
        val numberType = input.choice("number_type", NUMBER_TYPES, NUMBER_TYPE_ALIASES)
        val found = when (val r = resolveRecipient(ctx.context, to, numberType, Purpose.TEXT)) {
            is Recipient.Problem -> return fail(r.message, "Which $to?")
            is Recipient.Found -> r
        }
        val app = ctx.context.applicationContext
        if (input.bool("confirmed") != true) {
            // First call: draft only. Nothing is sent until the user says yes in a later turn.
            PendingTexts.draft(found.number, found.short, found.spoken, message)
            ConvLog.event("text_draft", "to", found.short, "body", message)
            return ok(
                "Drafted on a card with Send and Cancel; nothing is sent yet. In one short sentence say who " +
                    "it's to and the message (text ${found.spoken} saying \"$message\"), ask \"Send it?\", and " +
                    "call listen_for_reply. Don't say it hasn't been sent. " +
                    "Call again with confirmed true only in a later turn, after they say yes.",
                "Confirm the text",
            ).copy(card = RichCard.MessageDraft(found.short, message))
        }
        if (PendingTexts.takeApproved(found.number, message) == null) {
            return if (PendingTexts.isWaiting(found.number, message)) {
                fail("The user hasn't said yes yet. Ask them first.", "Confirm first")
            } else {
                fail("No text to ${found.spoken} is waiting for a yes. Read the message back and ask first.", "Confirm first")
            }
        }
        return deliver(app, found.number, found.short, found.spoken, message)
    }

    /** Sends the text now. Only after a yes: used by the voice path and by the card's Send button. */
    internal suspend fun deliver(app: Context, number: String, short: String, spoken: String, message: String): ToolResult {
        val subId = Prefs(app).smsSubId
        var viaSms = ""
        if (BridgeClient.usable(app, subId)) {
            val failed = withContext(Dispatchers.IO) { BridgeClient.sendText(app, subId, number, message) }
            if (failed == null) {
                ConvLog.event("text_sent", "to", short, "via", "bridge")
                RecentPeople.note(app, number)
                SentTexts.note(app, short, message)
                return ok("Sent to $spoken.", "Sent to $short").copy(card = RichCard.Message(short, message, null))
            }
            // The bridge is down or refused: fall back to SMS so the text still goes out.
            debugLog("bridge text failed ($failed), using SMS")
            // Say why it's going as SMS: one health check, only on this failure path.
            val up = withContext(Dispatchers.IO) { BridgeClient.health(app) }
            viaSms = if (up == true) " It went as a regular SMS because the bridge couldn't send it. Mention that in a few words."
            else " " + BridgeClient.DOWN_NOTE
        }
        val sms = smsManager(app)
            ?: return fail("This phone can't send SMS right now (no SIM that can text).", "Text not sent")
        val parts = sms.divideMessage(message)
        if (parts.isEmpty()) throw BadInput("\"message\" is empty.")
        val code = sendAndAwait(app, sms, number, parts, short)
        ConvLog.event("text_sent", "to", short, "via", "sms", "result", code?.toString() ?: "pending")
        if (code == null || code == Activity.RESULT_OK) {
            RecentPeople.note(app, number)
            SentTexts.note(app, short, message)
        }
        return when (code) {
            null -> ok(
                "Sending to $spoken. The network hasn't confirmed it yet; it should go through shortly.$viaSms",
                if (viaSms.isEmpty()) "Sending to $short" else "Sending to $short as SMS",
            )
            Activity.RESULT_OK -> ok("Sent to $spoken.$viaSms", if (viaSms.isEmpty()) "Sent to $short" else "Sent to $short as SMS")
                .copy(card = RichCard.Message(short, message, null))
            else -> fail("The text to $spoken didn't send: ${smsError(code)}. Tell the user.", "Text not sent")
        }
    }

    private fun smsManager(context: Context): SmsManager? {
        val base = context.getSystemService(SmsManager::class.java) ?: return null
        return Lines.smsManager(context, lol.fucking.phone.settings.Prefs(context).smsSubId)
    }

    /**
     * Sends all parts and returns the worst sent-result code (Activity.RESULT_OK when all went out),
     * or null if the radio has not reported back within 20 s. The system writes the message to the
     * Sent box for us because we are not the default SMS app.
     */
    private suspend fun sendAndAwait(context: Context, sms: SmsManager, number: String, parts: ArrayList<String>, who: String): Int? {
        val action = "${context.packageName}.SMS_SENT.${UUID.randomUUID()}"
        val results = Channel<Int>(capacity = Channel.UNLIMITED)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                results.trySend(resultCode)
            }
        }
        context.registerReceiver(receiver, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
        try {
            val sentIntents = ArrayList(parts.indices.map { i ->
                PendingIntent.getBroadcast(
                    context, i, Intent(action).setPackage(context.packageName),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT,
                )
            })
            // Delivery reports come later from the carrier; SmsDeliveryReceiver logs them. Mutable
            // so the system can attach the report pdu (explicit component, so that's allowed).
            val batch = UUID.randomUUID().hashCode()
            val deliveryIntents = ArrayList(parts.indices.map { i ->
                PendingIntent.getBroadcast(
                    context, batch + i,
                    Intent(context, SmsDeliveryReceiver::class.java)
                        .putExtra(SmsDeliveryReceiver.EXTRA_TO, who)
                        .putExtra(SmsDeliveryReceiver.EXTRA_PART, i)
                        .putExtra(SmsDeliveryReceiver.EXTRA_PARTS, parts.size),
                    PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_ONE_SHOT,
                )
            })
            if (parts.size == 1) {
                sms.sendTextMessage(number, null, parts[0], sentIntents[0], deliveryIntents[0])
            } else {
                sms.sendMultipartTextMessage(number, null, parts, sentIntents, deliveryIntents)
            }
            return withTimeoutOrNull(20_000) {
                var worst = Activity.RESULT_OK
                repeat(parts.size) {
                    val code = results.receive()
                    if (code != Activity.RESULT_OK) worst = code
                }
                worst
            }
        } finally {
            runCatching { context.unregisterReceiver(receiver) }
            results.close()
        }
    }

    private fun smsError(code: Int): String = when (code) {
        SmsManager.RESULT_ERROR_RADIO_OFF -> "the phone's radio is off (airplane mode?)"
        SmsManager.RESULT_ERROR_NO_SERVICE -> "there is no cell service"
        SmsManager.RESULT_ERROR_NULL_PDU, SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "the carrier rejected it"
        SMS_LIMIT_EXCEEDED -> "Android's texting rate limit was hit"
        SMS_FDN_CHECK_FAILURE -> "fixed dialing blocks that number"
        SMS_SHORT_CODE_NOT_ALLOWED, SMS_SHORT_CODE_NEVER_ALLOWED ->
            "Android blocks texts to that short code from this app"
        else -> "error code $code"
    }
}

internal class ReadTextsTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "read_texts",
        description = "Reads recent received SMS text messages, newest first: sender, when, and the " +
            "message. Optionally only from one person (name or number) or only unread ones. Use for " +
            "\"read my texts\", \"did Mike text me\", \"what did Mom say\". Summarize or read them " +
            "naturally; for several messages, say who and when, then the gist. RCS chat messages " +
            "that never went over SMS are included when the Google Messages bridge is set up.",
        inputSchema = Schema.obj(
            "from" to Schema.string("Only messages from this contact name or phone number."),
            "limit" to Schema.integer("How many messages, default 5.", 1, 10),
            "unread_only" to Schema.boolean("True for only messages not yet read."),
        ),
    )
    override val lockAccess = LockAccess.PERSONAL

    override fun permissionsFor(input: JSONObject) = buildList {
        add(Manifest.permission.READ_SMS)
        if (needsContacts(input.str("from"))) add(Manifest.permission.READ_CONTACTS)
    }

    override fun chipFor(input: JSONObject): String =
        input.str("from")?.let { "Checking texts from $it…" } ?: "Checking texts…"

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val context = ctx.context
        val limit = (input.int("limit") ?: 5).coerceIn(1, 10)
        val unreadOnly = input.bool("unread_only") == true
        val from = input.str("from")

        var numbers: List<String>? = null // match these numbers
        var senderText: String? = null // or alphanumeric senders like "Chase"
        var label: String? = null
        if (from != null) {
            if (looksLikeNumber(from)) {
                numbers = listOf(from)
                label = prettyNumber(from)
            } else {
                val hits = ContactBook.search(context, from, limit = 6)
                if (hits.isEmpty()) {
                    senderText = from
                    label = from
                } else {
                    val top = hits[0]
                    val rivals = hits.drop(1).filter { top.score - it.score < Fuzzy.MARGIN }
                    if (rivals.isNotEmpty() && !(top.score == 100 && rivals.none { it.score == 100 })) {
                        val names = (listOf(top) + rivals).take(5).map { it.name }
                        return fail(
                            "More than one contact matches \"$from\": ${spokenList(names)}. Ask the user which one.",
                            "Which $from?",
                        )
                    }
                    numbers = top.numbers.map { it.number }
                    label = top.name
                    if (numbers.isEmpty()) return ok("${top.name} has no phone number saved, so no texts from them.")
                }
            }
        }

        val matchNumbers = numbers
        val matchSender = senderText
        val fromLabel = label
        val canName = context.hasPermission(Manifest.permission.READ_CONTACTS)
        val names = HashMap<String, String?>()
        fun senderName(address: String): String {
            val cached = if (names.containsKey(address)) names[address] else {
                val looked = if (canName && looksLikeNumber(address)) {
                    runCatching { ContactBook.nameForNumber(context, address) }.getOrNull()
                } else null
                names[address] = looked
                looked
            }
            return cached ?: if (looksLikeNumber(address)) prettyNumber(address) else address
        }

        data class Msg(val address: String, val body: String, val date: Long, val read: Boolean)
        val found = ArrayList<Msg>()
        var unreadTotal = 0
        context.contentResolver.query(
            Telephony.Sms.Inbox.CONTENT_URI,
            arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.READ),
            if (unreadOnly) "${Telephony.Sms.READ} = 0" else null,
            null,
            Telephony.Sms.Inbox.DEFAULT_SORT_ORDER,
        )?.use { c ->
            var scanned = 0
            while (c.moveToNext() && scanned < 2000) {
                scanned++
                val address = c.getString(0).orEmpty()
                val read = c.getInt(3) != 0
                val matches = when {
                    matchNumbers != null -> matchNumbers.any { sameNumber(it, address) }
                    matchSender != null -> Fuzzy.score(matchSender, address) >= 70 ||
                        Fuzzy.score(matchSender, senderName(address)) >= 70
                    else -> true
                }
                if (!matches) continue
                if (!read) unreadTotal++
                if (found.size < limit) found += Msg(address, c.getString(1).orEmpty(), c.getLong(2), read)
            }
        }

        var bridgeNote = ""
        // RCS and other Google Messages texts come from the bridge, not the SMS inbox. Unread-only keeps
        // the ones the bridge marks unread (in an unread thread, after the user's last reply).
        if (BridgeClient.configured(context)) {
            val fromBridge = BridgeClient.inbound(context, limit * 3)
            if (fromBridge == null) bridgeNote = "\n" + BridgeClient.READ_DOWN_NOTE
            fromBridge?.forEach { m ->
                // A name also matches whoever actually texted with that name: "Chris" has a contact named
                // just Chris who never texts, while Chris Parker did ("No texts from Chris" before).
                val nameHit = from != null && !looksLikeNumber(from) && m.fromName.contains(from.trim(), ignoreCase = true)
                val mine = when {
                    matchNumbers != null -> matchNumbers.any { sameNumber(it, m.from) } || nameHit ||
                        (m.from.isBlank() && fromLabel != null && Fuzzy.score(fromLabel, m.fromName) >= 70)
                    matchSender != null -> Fuzzy.score(matchSender, senderName(m.sender)) >= 70
                    else -> true
                }
                // SMS also shows up in the bridge's history: skip a copy already read from the inbox.
                val dup = found.any { sameNumber(it.address, m.from) && it.body.trim() == m.text.trim() && kotlin.math.abs(it.date - m.time) < 120_000 }
                // A photo, video or file: say so, so "what did Jamie send?" isn't answered with nothing.
                val kind = when {
                    m.media.startsWith("image/") -> "a photo"
                    m.media.startsWith("video/") -> "a video"
                    m.media.isNotBlank() -> "a file"
                    else -> null
                }
                val body = when {
                    kind == null -> m.text
                    m.text.isBlank() -> "(sent $kind; look_at_text_photo can see photos)"
                    else -> "${m.text} (with $kind)"
                }
                // The unread total stays the SMS inbox's: the bridge's history repeats SMS, so adding
                // its unread ones could count a text twice. Each message still says if it's unread.
                if (mine && !dup && (!unreadOnly || m.unread)) found += Msg(m.sender, body, m.time, !m.unread)
            }
            found.sortByDescending { it.date }
            while (found.size > limit) found.removeAt(found.size - 1)
        }

        val who = fromLabel?.let { " from $it" }.orEmpty()
        if (found.isEmpty()) {
            val text = if (unreadOnly) "No unread texts$who." else "No texts$who."
            return ok(text + bridgeNote, "No texts$who")
        }
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val lines = found.mapIndexed { i, m ->
            val t = Instant.ofEpochMilli(m.date).atZone(zone)
            val whenText = "${TimeFmt.day(t.toLocalDate(), today)} at ${TimeFmt.clock(context, t)}"
            val sender = if (fromLabel != null && matchNumbers != null && matchNumbers.any { sameNumber(it, m.address) }) fromLabel else senderName(m.address)
            val body = m.body.replace(Regex("\\s+"), " ").trim().let { if (it.length > 400) it.take(400) + "…" else it }
            "${i + 1}. From $sender, $whenText${if (m.read) "" else " (unread)"}: ${body.ifEmpty { "(no text)" }}"
        }
        val header = buildString {
            append(if (found.size == 1) "Latest text$who" else "${found.size} latest texts$who, newest first")
            if (!unreadOnly && unreadTotal > 0) append(". $unreadTotal unread")
            append(':')
        }
        return ok((listOf(header) + lines).joinToString("\n") + bridgeNote, "Read ${found.size} text${if (found.size == 1) "" else "s"}")
    }
}
