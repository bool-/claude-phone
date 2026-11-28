package lol.fucking.phone.tools

import java.text.Normalizer
import java.util.Locale

/**
 * Forgiving name matching for spoken input: case and accent blind, word order tolerant, prefix and
 * small-typo tolerant ("Mike Torez"), with common English nicknames ("Bob" finds "Robert").
 * Scores run 0..100; [MIN_SCORE] is the floor for a usable match and [MARGIN] the lead a top match
 * needs over the next one to be picked without asking.
 */
internal object Fuzzy {
    const val MIN_SCORE = 40
    const val MARGIN = 15

    private val MARKS = Regex("\\p{Mn}+")
    private val NON_WORD = Regex("[^\\p{L}\\p{N}]+")

    fun normalize(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFD)
            .replace(MARKS, "")
            .lowercase(Locale.ROOT)
            .replace(NON_WORD, " ")
            .trim()

    /** Plain score of [query] against [candidate] (no nickname expansion). */
    fun score(query: String, candidate: String): Int = scoreNormalized(normalize(query), normalize(candidate))

    /**
     * App names as people say them: "Google Drive" finds "Drive", "the Instagram app" finds
     * "Instagram". Also scores without a leading "Google", and counts a label whose words all appear
     * in what was said.
     */
    fun appScore(query: String, label: String): Int {
        val q = normalize(query).removePrefix("the ").removeSuffix(" app").trim()
        val c = normalize(label)
        if (c.isEmpty()) return 0
        var best = maxOf(scoreNormalized(q, c), scoreNormalized(q.removePrefix("google ").trim(), c))
        val qt = q.split(' ').toSet()
        if (c.split(' ').all { it in qt }) best = maxOf(best, 80)
        return best
    }

    /** Best score, also trying each query word's nicknames (scored a little lower than a direct hit). */
    fun nameScore(query: String, candidate: String): Int {
        val q = normalize(query)
        val c = normalize(candidate)
        var best = scoreNormalized(q, c)
        if (best >= 100 || q.isEmpty()) return best
        val words = q.split(' ')
        for (i in words.indices) {
            val alternatives = NICKNAMES[words[i]] ?: continue
            for (alt in alternatives) {
                val variant = words.toMutableList().also { it[i] = alt }.joinToString(" ")
                best = maxOf(best, scoreNormalized(variant, c) - 15)
            }
        }
        return best
    }

    private fun scoreNormalized(q: String, c: String): Int {
        if (q.isEmpty() || c.isEmpty()) return 0
        if (q == c) return 100
        val qJoined = q.replace(" ", "")
        val cJoined = c.replace(" ", "")
        if (qJoined == cJoined) return 95 // "you tube" / "YouTube"
        val qt = q.split(' ')
        val ct = c.split(' ')
        if (qt.size > 1 && qt.all { it in ct }) return 90 // "torres mike"
        if (qt.size == 1 && q in ct) return if (ct.first() == q) 85 else 80 // first or last name
        if (c.startsWith(q)) return 75
        if (qt.all { t -> ct.any { it.startsWith(t) } }) return 70 // "mike tor"
        if (qJoined.length >= 3 && cJoined.contains(qJoined)) return 50
        if (qt.all { t -> ct.any { closeEnough(t, it) } }) return 45 // recognizer misspellings
        return 0
    }

    private fun closeEnough(a: String, b: String): Boolean {
        if (a.length < 3 || b.length < 3) return false
        val allowed = if (a.length >= 5) 2 else 1
        if (kotlin.math.abs(a.length - b.length) > allowed) return false
        return levenshtein(a, b) <= allowed
    }

    private fun levenshtein(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(cur[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
            }
            val t = prev; prev = cur; cur = t
        }
        return prev[b.length]
    }

    /** Groups of interchangeable first names (and family words people save contacts under). */
    private val GROUPS = listOf(
        "michael mike mikey mick", "robert rob bob bobby robbie bert", "william will bill billy liam willy",
        "richard rick rich ricky dick", "james jim jimmy jamie", "joseph joe joey", "thomas tom tommy",
        "christopher chris topher", "christine chris christina tina", "matthew matt matty",
        "anthony tony", "daniel dan danny", "david dave davey", "steven stephen steve stevie",
        "jonathan jon jonny", "john johnny jack", "elizabeth liz beth betty lizzie eliza libby",
        "katherine catherine kathryn kate katie kathy cathy kat", "margaret maggie meg peggy",
        "jennifer jen jenny", "rebecca becca becky", "alexander alex xander", "alexandra alex lexi alexa",
        "andrew andy drew", "benjamin ben benny", "nicholas nick nicky", "samuel sam sammy",
        "samantha sam sammie", "edward ed eddie ted", "patrick pat paddy", "patricia pat patty trish tricia",
        "jessica jess jessie", "victoria vicky tori", "zachary zach zack", "timothy tim timmy",
        "gregory greg", "jacob jake", "joshua josh", "kenneth ken kenny", "ronald ron ronnie",
        "donald don donnie", "charles charlie chuck chas", "frederick fred freddie", "gerald jerry",
        "lawrence larry", "leonard leo lenny", "susan sue susie suzy", "deborah debra deb debbie",
        "kimberly kim", "abigail abby", "gabriel gabe", "gabrielle gabby gabi", "nathan nathaniel nate",
        "raymond ray", "peter pete", "philip phillip phil", "douglas doug", "jeffrey jeff geoff",
        "stephanie steph", "melissa mel missy", "amanda mandy", "theodore theo teddy ted",
        "jacqueline jackie", "nicole nikki", "natalie nat", "allison alison ali allie",
        "mom mother mommy mama mum", "dad father daddy papa pop", "grandma granny nana grandmother",
        "grandpa grandfather gramps granddad", "brother bro", "sister sis",
    )

    private val NICKNAMES: Map<String, Set<String>> = buildMap<String, MutableSet<String>> {
        for (group in GROUPS) {
            val names = group.split(' ')
            for (n in names) getOrPut(n) { mutableSetOf() }.addAll(names - n)
        }
    }
}
