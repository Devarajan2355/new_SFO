package com.sanya.assistant

import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs

/**
 * AutoRules: the pure decisions behind Autopilot. No Android calls, so they are unit-tested.
 *
 * THE LADDER (per command, e.g. "open youtube"):
 *   level 0  suggest     "Around now you usually say X. Shall I do that?"
 *   level 1  do + tell   she does it and says so ("say undo that")
 *   level 2  silent      she does it and only writes it in the audit log
 * Moving up ALWAYS needs your spoken yes:
 *   0 -> 1 after 3 yes answers in a row;  1 -> 2 after 7 automatic runs you never undid.
 * A "no" or an undo drops her back and she waits 7 days before asking again.
 *
 * RISK: only SAFE commands (open an app, volume, Wi-Fi, Bluetooth, flashlight, music keys, alarm,
 * timer, pomodoro) can ever go above level 0. Calls, messages, deleting and anything else are
 * ASK_ONLY: they are never done by themselves.
 */
object AutoRules {

    enum class Risk { SAFE, ASK_ONLY }

    const val MAX_LEVEL = 2
    const val NEED_ACCEPTS = 3
    const val NEED_RUNS = 7
    const val NEVER_ASK = Long.MAX_VALUE
    private const val ASK_GAP_MS = 7L * 24L * 3_600_000L

    private val SAFE_RX = Regex(
        """^(?:open [a-z0-9 ]+|turn (?:on|off) (?:wifi|bluetooth|flashlight)|volume (?:up|down)|play [a-z0-9 ]+|pause|resume|next|previous|alarm at \d{2}:\d{2}|set timer \d+ (?:minutes|seconds)|start pomodoro(?: for [a-z0-9 ]+)?)$"""
    )
    private val COMPOUND = Regex("""\b(?:and|then)\b""")

    /** Lower case, letters, digits, ':' and single spaces. */
    fun norm(raw: String): String =
        raw.lowercase().replace(Regex("[^a-z0-9: ]"), " ").replace(Regex("\\s+"), " ").trim()

    /** The command in the form the rules know ("turn on the torch" -> "turn on flashlight"). */
    fun canonical(raw: String): String {
        val r = IntentScorer.interpret(raw)
        val c = when (r) {
            is IntentScorer.Result.Sure -> r.command
            is IntentScorer.Result.Unsure -> r.command
            else -> raw
        }
        return norm(c)
    }

    fun risk(cmd: String): Risk {
        val n = norm(cmd)
        if (COMPOUND.containsMatchIn(n)) return Risk.ASK_ONLY
        return if (SAFE_RX.matches(n)) Risk.SAFE else Risk.ASK_ONLY
    }

    fun maxLevel(r: Risk): Int = if (r == Risk.SAFE) MAX_LEVEL else 0

    /** The command that reverses [cmd], or null if it cannot be reversed. */
    fun inverse(cmd: String): String? {
        val n = norm(cmd)
        return when {
            n.startsWith("turn on ") -> "turn off " + n.removePrefix("turn on ")
            n.startsWith("turn off ") -> "turn on " + n.removePrefix("turn off ")
            n == "volume up" -> "volume down"
            n == "volume down" -> "volume up"
            n == "pause" -> "resume"
            n == "resume" -> "pause"
            n == "next" -> "previous"
            n == "previous" -> "next"
            else -> null
        }
    }

    // ---------------------------------------------------------------
    // Learning your answers
    // ---------------------------------------------------------------

    data class Stat(
        val level: Int = 0,
        val streak: Int = 0,        // yes answers in a row
        val declined: Int = 0,
        val undone: Int = 0,
        val runs: Int = 0,          // automatic runs since the last change of level
        val askedAt: Long = 0L      // when she last asked to move up (NEVER_ASK = never again)
    )

    enum class Reply { ACCEPT, DECLINE }

    fun reply(s: Stat, r: Reply): Stat = when (r) {
        Reply.ACCEPT -> s.copy(streak = s.streak + 1)
        Reply.DECLINE -> s.copy(streak = 0, declined = s.declined + 1, level = maxOf(0, s.level - 1), runs = 0)
    }

    fun ran(s: Stat): Stat = s.copy(runs = s.runs + 1)

    fun undone(s: Stat, now: Long): Stat =
        s.copy(level = 0, streak = 0, runs = 0, undone = s.undone + 1, askedAt = now)

    /** You said no to "Shall I do it myself from now on?". */
    fun consentRefused(s: Stat, now: Long): Stat =
        s.copy(streak = 0, declined = s.declined + 1, askedAt = now)

    /** "Don't do that automatically": level 0 and she never asks again. */
    fun never(s: Stat): Stat = s.copy(level = 0, streak = 0, runs = 0, askedAt = NEVER_ASK)

    fun promoted(s: Stat, to: Int, risk: Risk): Stat =
        s.copy(level = to.coerceIn(0, maxLevel(risk)), streak = 0, runs = 0, askedAt = 0L)

    /** The level she should ASK to move to, or null. */
    fun promotion(s: Stat, risk: Risk, now: Long): Int? {

        if (s.level >= maxLevel(risk)) return null
        if (s.askedAt == NEVER_ASK || now - s.askedAt < ASK_GAP_MS) return null

        return when (s.level) {
            0 -> if (s.streak >= NEED_ACCEPTS) 1 else null
            1 -> if (s.runs >= NEED_RUNS) 2 else null
            else -> null
        }
    }

    private fun clean(s: String) = s.replace('\t', ' ').replace('\n', ' ').trim()

    fun encodeLedger(m: Map<String, Stat>): List<String> =
        m.map { (k, s) ->
            listOf("L", clean(k), s.level, s.streak, s.declined, s.undone, s.runs, s.askedAt).joinToString("\t")
        }

    fun decodeLedger(lines: List<String>): Map<String, Stat> {

        val out = LinkedHashMap<String, Stat>()

        for (line in lines) {
            val p = line.split("\t")
            if (p.size < 8 || p[0] != "L" || p[1].isEmpty()) continue
            val level = p[2].toIntOrNull() ?: continue
            val streak = p[3].toIntOrNull() ?: continue
            val declined = p[4].toIntOrNull() ?: continue
            val undone = p[5].toIntOrNull() ?: continue
            val runs = p[6].toIntOrNull() ?: continue
            val asked = p[7].toLongOrNull() ?: continue
            out[p[1]] = Stat(level.coerceIn(0, MAX_LEVEL), streak, declined, undone, runs, asked)
        }

        return out
    }

    // ---------------------------------------------------------------
    // Triggers: "when I plug in at night, set an alarm"
    // ---------------------------------------------------------------

    /** kind is "plug" or "unplug". from == to means any time of day. Minutes after midnight. */
    data class Trigger(val kind: String, val from: Int, val to: Int, val cmd: String)

    fun window(name: String): Pair<Int, Int> = when (name) {
        "night" -> Pair(21 * 60, 6 * 60)
        "morning" -> Pair(5 * 60, 11 * 60)
        else -> Pair(0, 0)
    }

    fun windowText(from: Int, to: Int): String = when {
        from == to -> ""
        from == 21 * 60 && to == 6 * 60 -> " at night"
        from == 5 * 60 && to == 11 * 60 -> " in the morning"
        else -> ""
    }

    fun inWindow(minutes: Int, from: Int, to: Int): Boolean = when {
        from == to -> true
        from < to -> minutes in from until to
        else -> minutes >= from || minutes < to
    }

    fun encodeTriggers(l: List<Trigger>): List<String> =
        l.map { listOf("T", it.kind, it.from, it.to, clean(it.cmd)).joinToString("\t") }

    fun decodeTriggers(lines: List<String>): List<Trigger> {

        val out = ArrayList<Trigger>()

        for (line in lines) {
            val p = line.split("\t")
            if (p.size < 5 || p[0] != "T") continue
            if (p[1] != "plug" && p[1] != "unplug") continue
            val from = p[2].toIntOrNull() ?: continue
            val to = p[3].toIntOrNull() ?: continue
            val cmd = p.drop(4).joinToString(" ").trim()
            if (cmd.isNotEmpty()) out.add(Trigger(p[1], from, to, cmd))
        }

        return out
    }

    // ---------------------------------------------------------------
    // Context log and the habit miner
    // ---------------------------------------------------------------

    data class Ctx(val hour: Int, val weekend: Boolean, val charging: Boolean, val wifi: Boolean)

    data class Event(
        val ts: Long,
        val hour: Int,
        val weekend: Boolean,
        val charging: Boolean,
        val wifi: Boolean,
        val cmd: String
    )

    private fun b(x: Boolean) = if (x) 1 else 0

    /** ts|hour|weekend|charging|wifi|command */
    fun encodeEvent(e: Event): String =
        "${e.ts}|${e.hour}|${b(e.weekend)}|${b(e.charging)}|${b(e.wifi)}|${e.cmd}"

    fun parseEvents(lines: List<String>): List<Event> {

        val out = ArrayList<Event>()

        for (line in lines) {
            val p = line.split("|", limit = 6)
            if (p.size < 6) continue
            val ts = p[0].toLongOrNull() ?: continue
            val hour = p[1].toIntOrNull() ?: continue
            out.add(Event(ts, hour, p[2] == "1", p[3] == "1", p[4] == "1", p[5]))
        }

        return out
    }

    data class Cand(val cmd: String, val days: Int, val ratio: Double, val strict: Boolean)

    private fun dayOf(ts: Long, zone: ZoneId): Long =
        Instant.ofEpochMilli(ts).atZone(zone).toLocalDate().toEpochDay()

    private fun hourNear(a: Int, b: Int): Boolean {
        val d = abs(a - b)
        return minOf(d, 24 - d) <= 1
    }

    /**
     * The safe command you usually run in THIS situation: within an hour of now, same kind of day, and
     * (first try) the same charging and Wi-Fi state. Needs 3 different earlier days, and the command on at
     * least 60% of the days you used her in that situation. Today never counts.
     */
    fun best(events: List<Event>, now: Long, zone: ZoneId, ctx: Ctx, minDays: Int = 3): Cand? {

        val today = dayOf(now, zone)

        for (strict in listOf(true, false)) {

            val inCtx = events.filter { e ->
                val d = dayOf(e.ts, zone)
                d < today && d >= today - 28 &&
                    hourNear(e.hour, ctx.hour) &&
                    e.weekend == ctx.weekend &&
                    (!strict || (e.charging == ctx.charging && e.wifi == ctx.wifi))
            }

            val daysAll = inCtx.map { dayOf(it.ts, zone) }.toSet().size
            if (daysAll < minDays) continue

            val byCmd = inCtx
                .filter { risk(it.cmd) == Risk.SAFE && ProactiveRules.meaningful(it.cmd) }
                .groupBy { norm(it.cmd) }

            var best: Cand? = null

            for ((cmd, list) in byCmd) {
                val days = list.map { dayOf(it.ts, zone) }.toSet().size
                val ratio = days.toDouble() / daysAll
                val cur = best
                if (days >= minDays && ratio >= 0.6 &&
                    (cur == null || days > cur.days || (days == cur.days && ratio > cur.ratio))
                ) {
                    best = Cand(cmd, days, ratio, strict)
                }
            }

            if (best != null) return best
        }

        return null
    }
}
