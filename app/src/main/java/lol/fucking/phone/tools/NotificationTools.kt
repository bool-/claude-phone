package lol.fucking.phone.tools

import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import lol.fucking.phone.core.ConvLog
import lol.fucking.phone.core.LockAccess
import lol.fucking.phone.core.PendingActions
import lol.fucking.phone.core.RichCard
import lol.fucking.phone.core.ToolContext
import lol.fucking.phone.core.ToolResult
import lol.fucking.phone.core.ToolSpec
import lol.fucking.phone.notify.NotificationStore
import lol.fucking.phone.notify.PhoneNotification
import org.json.JSONObject

internal const val NO_NOTIFICATION_ACCESS =
    "Claude Phone doesn't have notification access. Tell the user to turn it on in Claude Phone settings."

/** The live shade, or an error result when notification access is off or the listener won't bind. */
private suspend fun shade(context: Context): Pair<List<PhoneNotification>?, ToolResult?> {
    if (!NotificationStore.isAccessGranted(context)) return null to fail(NO_NOTIFICATION_ACCESS, "Needs notification access")
    if (!NotificationStore.awaitConnected(context)) {
        return null to fail(
            "Notification access is on, but Android hasn't connected Claude Phone's listener yet. Tell the " +
                "user to try again in a moment, or turn notification access off and on in Claude Phone settings.",
            "Notifications unavailable",
        )
    }
    // A chat app's group summary repeats its children; keep it only when it's alone.
    val all = NotificationStore.snapshot()
    val groupsWithChildren = all.filter { !it.isGroupSummary }.mapNotNull { it.groupKey }.toSet()
    return all.filterNot { it.isGroupSummary && it.groupKey in groupsWithChildren } to null
}

private fun oneLine(s: String, max: Int = 300): String =
    s.replace(Regex("\\s+"), " ").trim().let { if (it.length > max) it.take(max) + "…" else it }

// ---------------------------------------------------------------------------------------------
// Priority for "what did I miss": needs you > your people > missed calls > social chatter > useful
// app alerts > everything else (a count).

/** Someone is waiting on the user: a question, a request to reply or call, or urgency. */
private val NEEDS_YOU = Regex(
    """\?|\b(eta|call me|call back|call you|where are you|where r u|where you at|urgent|asap|emergency|""" +
        """help|are you (up|there|ok|okay|coming|home)|let me know|lmk|pick up|answer)\b""",
    RegexOption.IGNORE_CASE,
)
private val FAMILY = Regex("""\b(mom|mum|mommy|mama|dad|daddy|papa|grandma|grandpa|nana|wife|husband|babe|bae)\b""", RegexOption.IGNORE_CASE)
private val SOCIAL_LOW = Regex("""sent you a (reel|post|snap|video|tiktok)|\bliked\b|\breacted\b|started following|new snap|is typing""", RegexOption.IGNORE_CASE)
private val SOCIAL_APPS = setOf("com.instagram.android", "com.snapchat.android", "com.zhiliaoapp.musically", "com.twitter.android", "com.reddit.frontpage", "com.facebook.katana")
private val USEFUL_APP = Regex("""fraud|suspicious|security alert|unusual|sign-?in|delivered|out for delivery|arriving|payment (due|failed)|declined|low battery|starts in|reminder""", RegexOption.IGNORE_CASE)

/** Numeric short codes (shops, banks, 2FA) are businesses, not people. */
private val SHORT_CODE = Regex("""^\+?\d{3,6}$""")

internal fun fromPerson(n: PhoneNotification): Boolean {
    val who = (n.conversation ?: n.title).orEmpty().replace(" ", "")
    if (SHORT_CODE.matches(who)) return false
    return n.messages.isNotEmpty() || n.canReply || n.conversation != null
}

private enum class Tier(val tag: String) { NeedsYou("needs you"), People("from a person"), Social("social"), Useful("app alert worth a mention"), Noise("app") }

private data class Ranked(val n: PhoneNotification, val score: Int, val tier: Tier)

/** Starred contacts' names, to rank close people higher. Empty without contacts permission. */
private fun starredNames(context: Context): Set<String> = runCatching {
    context.contentResolver.query(
        android.provider.ContactsContract.Contacts.CONTENT_URI,
        arrayOf(android.provider.ContactsContract.Contacts.DISPLAY_NAME),
        "${android.provider.ContactsContract.Contacts.STARRED}=1", null, null,
    )?.use { c -> buildSet { while (c.moveToNext()) c.getString(0)?.let { add(it.lowercase()) } } }.orEmpty()
}.getOrDefault(emptySet())

private fun rank(context: Context, items: List<PhoneNotification>): List<Ranked> {
    val starred = starredNames(context)
    val now = System.currentTimeMillis()
    return items.map { n ->
        val who = (n.conversation ?: n.messages.lastOrNull()?.sender ?: n.title).orEmpty()
        val latest = n.messages.lastOrNull()?.text ?: n.text.orEmpty()
        val all = (n.messages.joinToString(" ") { it.text } + " " + n.text.orEmpty())
        val hoursAgo = ((now - n.postedAt) / 3_600_000L).toInt().coerceAtLeast(0)
        val recency = (10 - hoursAgo).coerceAtLeast(0)
        var score: Int
        val tier: Tier
        if (fromPerson(n)) {
            val socialChatter = n.packageName in SOCIAL_APPS && SOCIAL_LOW.containsMatchIn(all)
            val group = n.messages.mapNotNull { it.sender }.distinct().size > 1
            score = if (socialChatter) 25 else 50
            if (who.lowercase() in starred || FAMILY.containsMatchIn(who)) score += 20
            if (n.messages.size >= 3) score += 10
            if (group) score -= 15
            // The ask has to be recent and at the end of what they last said, not buried in a long text.
            // A question mark only counts in a short message (people ask briefly; long forwards and
            // articles contain incidental ones).
            val tail = latest.takeLast(120)
            val asks = !socialChatter && hoursAgo < 12 &&
                (NEEDS_YOU.findAll(tail).any { it.value != "?" } || (latest.length <= 160 && '?' in tail))
            if (asks) score += 40
            tier = when {
                asks || (n.messages.size >= 3 && !group && !socialChatter) -> Tier.NeedsYou
                socialChatter || group -> Tier.Social
                else -> Tier.People
            }
        } else if (USEFUL_APP.containsMatchIn(all + " " + n.title.orEmpty())) {
            score = 30; tier = Tier.Useful
        } else {
            score = 0; tier = Tier.Noise
        }
        Ranked(n, score + recency, tier)
    }.sortedByDescending { it.score }
}

/** How well [query] (a person, chat or app as spoken) names this notification. */
private fun matchScore(query: String, n: PhoneNotification): Int {
    val names = buildList {
        n.conversation?.let(::add)
        n.title?.let(::add)
        n.messages.mapNotNullTo(this) { it.sender }
    }
    val person = names.maxOfOrNull { Fuzzy.nameScore(query, it) } ?: 0
    val app = Fuzzy.score(query, n.app)
    return maxOf(person, app - 10)
}

internal class ReadNotificationsTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "read_notifications",
        description = "Reads the notifications currently in the phone's notification shade, newest " +
            "first: app, who or what, when, and the text (the latest few messages for chats). Use for " +
            "\"what did I miss\", \"any new messages\", \"what did Sarah say on WhatsApp\". Optionally " +
            "only from one app or person. Summarize naturally: who and the gist, not every word. Items " +
            "marked (can reply) work with reply_to_notification. Ongoing ones (music, navigation) are skipped.",
        inputSchema = Schema.obj(
            "app" to Schema.string("Only notifications from this app (\"WhatsApp\", \"Gmail\")."),
            "from" to Schema.string("Only notifications from this person or chat."),
            "limit" to Schema.integer("How many, default 6.", 1, 15),
            "include_silent" to Schema.boolean("True to include low-priority silent notifications too."),
        ),
    )
    override val lockAccess = LockAccess.PERSONAL

    override fun chipFor(input: JSONObject): String =
        (input.str("from") ?: input.str("app"))?.let { "Checking notifications from $it…" } ?: "Checking notifications…"

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val context = ctx.context
        val (list, error) = shade(context)
        if (error != null) return error
        val appQuery = input.str("app")
        val fromQuery = input.str("from")
        val limit = (input.int("limit") ?: 6).coerceIn(1, 15)
        val includeSilent = input.bool("include_silent") == true

        var items = list.orEmpty()
        val silentCount = items.count { it.silent }
        if (!includeSilent) items = items.filterNot { it.silent }
        if (appQuery != null) items = items.filter { Fuzzy.score(appQuery, it.app) >= 70 }
        if (fromQuery != null) items = items.filter { matchScore(fromQuery, it) >= 70 }

        val scope = listOfNotNull(fromQuery?.let { "from $it" }, appQuery?.let { "in $it" }).joinToString(" ")
            .let { if (it.isEmpty()) "" else " $it" }
        if (items.isEmpty()) {
            val more = if (!includeSilent && silentCount > 0 && appQuery == null && fromQuery == null) {
                " There ${if (silentCount == 1) "is 1 silent notification" else "are $silentCount silent notifications"}."
            } else ""
            return ok("No notifications$scope.$more", "No notifications")
        }
        // Rank: someone waiting on you, then your people, social chatter, useful app alerts, then the rest.
        val ranked = rank(context, items)
        val tierOf = ranked.associate { it.n.key to it.tier }
        items = ranked.map { it.n }
        val people = items.count { fromPerson(it) }
        val shown = items.take(limit)
        val lines = shown.mapIndexed { i, n ->
            val who = n.conversation ?: n.title
            val body = if (n.messages.isNotEmpty()) {
                n.messages.joinToString(" / ") { m ->
                    val sender = m.sender?.takeIf { n.conversation != null && it != n.conversation }
                    (sender?.let { "$it: " } ?: "") + oneLine(m.text, 200)
                }
            } else {
                n.text?.let { oneLine(it) } ?: "(no text)"
            }
            buildString {
                append("${i + 1}. [${tierOf[n.key]?.tag}] ${n.app}")
                if (who != null && who != n.app) append(", $who")
                append(", ${TimeFmt.ago(context, n.postedAt)}")
                if (n.canReply) append(" (can reply)")
                append(": $body")
            }
        }
        val header = (if (items.size > shown.size) {
            "${items.size} notifications$scope, $people from people (listed first), showing ${shown.size}:"
        } else {
            "${items.size} notification${if (items.size == 1) "" else "s"}$scope, $people from people (listed first):"
        }) + " Ranked most important first. Lead with anyone tagged \"needs you\" (say what they want), " +
            "then name the other people; social chatter briefly; skip plain app notifications unless asked."
        val card = RichCard.Notifications(
            items = ranked.filter { it.tier != Tier.Noise }.take(5).map { r ->
                val n = r.n
                val last = n.messages.lastOrNull()
                RichCard.Notifications.Item(
                    app = n.app,
                    who = n.conversation ?: last?.sender ?: n.title,
                    text = oneLine(last?.text ?: n.text ?: "", 120),
                    ago = TimeFmt.ago(context, n.postedAt),
                    key = n.key,
                    needsYou = r.tier == Tier.NeedsYou,
                )
            },
            otherCount = ranked.count { it.tier == Tier.Noise } + (ranked.count { it.tier != Tier.Noise } - 5).coerceAtLeast(0),
        ).takeIf { it.items.isNotEmpty() }
        return ok((listOf(header) + lines).joinToString("\n"), "Read ${shown.size} notification${if (shown.size == 1) "" else "s"}").copy(card = card)
    }
}

internal class ReplyToNotificationTool(app: Context) : BaseTool(app) {
    override val lockAccess = LockAccess.MESSAGING

    override val spec = ToolSpec(
        name = "reply_to_notification",
        description = "Replies to a chat notification (WhatsApp, Messenger, Slack, Google Messages and " +
            "others whose notification has a Reply button) by person, chat or app name, without opening " +
            "the app. The first call only drafts the reply on a card with Send and Cancel: nothing goes out. " +
            "Read it back (\"Reply to Sarah on WhatsApp: on my way. Send it?\") and call again with confirmed " +
            "true only in a later turn, after the user says yes. For a plain SMS with no notification " +
            "use send_text. If several notifications match, this returns an error listing them: ask which.",
        inputSchema = Schema.obj(
            "to" to Schema.string("The person, chat or app to reply to, as the user said it."),
            "message" to Schema.string("The reply text, in the user's words."),
            "app" to Schema.string("Only this app's notifications, if the user named one."),
            "confirmed" to Schema.boolean("Only true in a later turn, after the user said yes to the read-back. Omit on the first call."),
            required = listOf("to", "message"),
        ),
    )

    override fun chipFor(input: JSONObject) = "Replying to ${input.str("to") ?: "message"}…"

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val context = ctx.context
        val to = input.requireStr("to")
        val message = input.requireStr("message")
        if (message.length > 2000) throw BadInput("\"message\" is too long.")
        val appQuery = input.str("app")
        val (list, error) = shade(context)
        if (error != null) return error

        var candidates = list.orEmpty().filter { it.canReply }
        if (appQuery != null) candidates = candidates.filter { Fuzzy.score(appQuery, it.app) >= 70 }
        if (candidates.isEmpty()) {
            val where = appQuery?.let { " from $it" }.orEmpty()
            return fail("There's no notification$where with a reply button right now, so I can't reply to $to that way. " +
                "If it's a text message, use send_text.", "Nothing to reply to")
        }
        val scored = candidates.map { it to matchScore(to, it) }.filter { it.second >= Fuzzy.MIN_SCORE }
            .sortedByDescending { it.second }
        if (scored.isEmpty()) {
            val names = candidates.take(5).map { "${it.conversation ?: it.title ?: "someone"} on ${it.app}" }.distinct()
            return fail("No notification you can reply to matches \"$to\". Ones with a reply button: " +
                "${names.joinToString("; ")}. Ask the user which one.", "Who to reply to?")
        }
        val top = scored[0]
        // Several notifications from the same chat are one target: reply to the newest.
        val rivals = scored.drop(1).filter { (n, s) ->
            top.second - s < Fuzzy.MARGIN && !(n.packageName == top.first.packageName && sameChat(n, top.first))
        }
        if (rivals.isNotEmpty()) {
            val names = (listOf(top) + rivals).take(5).map { (n, _) -> "${n.conversation ?: n.title ?: "someone"} on ${n.app}" }.distinct()
            return fail("More than one notification matches \"$to\": ${names.joinToString("; ")}. Ask the user which one.", "Which chat?")
        }
        val target = top.first
        val who = chatName(target) ?: to
        val key = "reply ${target.key}\n$who\n$message"
        if (input.bool("confirmed") == true) {
            val held = PendingActions.takeApproved(key) ?: return fail(
                "No reply to $who with this exact text has a yes from the user. Call this without confirmed to draft it, read it back and ask.",
                "Confirm first",
            )
            return held.run()
        }
        // First call: draft only. Nothing is sent until the user says yes in a later turn or taps Send.
        PendingActions.hold(key, listOf("send", "reply")) { deliver(context.applicationContext, target, who, message) }
        ConvLog.event("reply_draft", "to", who, "app", target.app, "body", message)
        return ok(
            "Drafted on a card with Send and Cancel; nothing is sent yet. In one short sentence say who it's to " +
                "and the message (reply to $who on ${target.app} saying \"$message\"), ask \"Send it?\", and call " +
                "listen_for_reply. Don't say it hasn't been sent. Call again with confirmed true only in a later " +
                "turn, after they say yes.",
            "Confirm the reply",
        ).copy(card = RichCard.Confirm(key, "Reply to $who on ${target.app}?", message, "Send"))
    }

    /** Sends the reply now, through the notification as it is at this moment. Only after a yes or a tap on Send. */
    private fun deliver(context: Context, drafted: PhoneNotification, who: String, message: String): ToolResult {
        val gone = fail("That notification is gone, so the reply wasn't sent. Tell the user.", "Reply not sent")
        val target = NotificationStore.snapshot().firstOrNull { it.key == drafted.key } ?: return gone
        // Some apps reuse one notification for whichever chat is newest: never answer a different one.
        if (chatName(target) != chatName(drafted)) {
            return fail("That notification now shows a different chat, so the reply wasn't sent. Tell the user.", "Reply not sent")
        }
        val action = target.reply ?: return fail("That notification can't take a reply.", "Can't reply")
        val inputSpec = target.replyInput ?: return fail("That notification can't take a reply.", "Can't reply")

        val fillIn = Intent()
        val results = Bundle().apply { putCharSequence(inputSpec.resultKey, message) }
        RemoteInput.addResultsToIntent(action.remoteInputs ?: arrayOf(inputSpec), fillIn, results)
        RemoteInput.setResultsSource(fillIn, RemoteInput.SOURCE_FREE_FORM_INPUT)
        return try {
            action.actionIntent.send(context, 0, fillIn)
            ConvLog.event("reply_sent", "to", who, "app", target.app)
            ok("Replied to $who on ${target.app}.", "Replied to $who")
        } catch (e: PendingIntent.CanceledException) {
            gone
        }
    }

    /** The person or group a notification is about, without a trailing count ("Sarah (2 messages)"). */
    private fun chatName(n: PhoneNotification): String? =
        (n.conversation ?: n.title)?.replace(Regex("""\s*\(\d+[^)]*\)$"""), "")?.trim()?.ifEmpty { null }

    private fun sameChat(a: PhoneNotification, b: PhoneNotification): Boolean {
        val x = a.conversation ?: a.title
        val y = b.conversation ?: b.title
        return x != null && y != null && Fuzzy.normalize(x) == Fuzzy.normalize(y)
    }
}
