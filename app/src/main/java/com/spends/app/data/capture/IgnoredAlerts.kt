package com.spends.app.data.capture

import android.content.Context

/**
 * The exact alerts the user tapped "Ignore" on, saved on the phone, so an ignored alert never comes back.
 *
 * Before this, Ignore only closed the notification and added one to a counter. The memory that stops a chat
 * app's repeats ([RecentCaptureGuard]) lives in RAM: once the phone stopped Spends in the background, the next
 * repost of the same chat asked about the ignored payment again (owner, 24 Dec 2026: "it just keeps coming
 * back"). Stores hashes and a time only, never the text. Device-local.
 */
object IgnoredAlerts {

    data class Entry(val hash: String, val relaxedHash: String, val bodyFingerprint: String, val atMillis: Long)

    /** A repost of the very same text, for alerts whose date is not in the text (their hash moves each day). */
    const val SAME_TEXT_MILLIS: Long = 7L * 24 * 60 * 60 * 1000
    private const val MAX_KEPT = 300

    /** SAME = surely the ignored alert, drop it. SIMILAR = maybe its twin, maybe a second payment: never drop. */
    enum class Match { NONE, SAME, SIMILAR }

    /**
     * SAME only on proof: the same bank reference, or the same text within a week. A hash with no reference is
     * just day + amount + card, and two ₹50 rides on one card share it, so that is SIMILAR: no prompt, but it
     * goes to the review list. Two payments that each carry their OWN reference are not even similar.
     */
    fun match(entries: List<Entry>, hash: String, relaxedHash: String, bodyFingerprint: String, now: Long): Match {
        val hasRef = hash != relaxedHash
        var similar = false
        for (e in entries) {
            if (hasRef && e.hash == hash) return Match.SAME
            if (e.bodyFingerprint == bodyFingerprint && now - e.atMillis in 0..SAME_TEXT_MILLIS) return Match.SAME
            val savedHasRef = e.hash != e.relaxedHash
            if (e.relaxedHash == relaxedHash && !(hasRef && savedHasRef)) similar = true
        }
        return if (similar) Match.SIMILAR else Match.NONE
    }

    internal fun encode(entries: List<Entry>): String =
        entries.takeLast(MAX_KEPT).joinToString("\n") { "${it.hash}|${it.relaxedHash}|${it.bodyFingerprint}|${it.atMillis}" }

    internal fun decode(raw: String?): List<Entry> = raw.orEmpty().lines().mapNotNull { line ->
        val p = line.split("|")
        val at = p.getOrNull(3)?.toLongOrNull()
        if (p.size == 4 && at != null) Entry(p[0], p[1], p[2], at) else null
    }

    @Synchronized
    fun add(context: Context, hash: String, relaxedHash: String, body: String, now: Long = System.currentTimeMillis()) {
        runCatching {
            val entry = Entry(hash, relaxedHash, SmsSeen.fingerprint(body), now)
            // commit, not apply: this runs in a short broadcast and the phone may stop the app right after it.
            prefs(context).edit().putString(KEY, encode(read(context).filter { it.hash != hash } + entry)).commit()
        }
    }

    fun find(context: Context, hash: String, relaxedHash: String, body: String, now: Long = System.currentTimeMillis()): Match =
        runCatching { match(read(context), hash, relaxedHash, SmsSeen.fingerprint(body), now) }.getOrDefault(Match.NONE)

    private fun read(context: Context): List<Entry> = decode(prefs(context).getString(KEY, null))

    private fun prefs(context: Context) = context.getSharedPreferences("ignored_alerts", Context.MODE_PRIVATE)

    private const val KEY = "entries"
}
