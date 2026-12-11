package com.sanya.assistant

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.Calendar

/**
 * Autopilot: Sanya doing safe things by herself, within limits you control. All on this phone.
 *
 *   1. CONTEXT LOG   every SAFE command you run is noted with hour, weekday/weekend, charging, Wi-Fi.
 *                    (files/autoctx.log; calls, messages and the like are never logged here.)
 *   2. HABITS        AutoRules.best() finds what you usually do in the situation you are in now.
 *                    At level 0 she suggests it; you can promote it (see AutoRules for the ladder).
 *   3. TRIGGERS      "when I plug in at night, set an alarm at 6 30": run when the charger is
 *                    connected or removed (BubbleService forwards the broadcast to fire()).
 *   4. SAFETY        daily cap of 4 automatic actions, 20 minutes apart, none in quiet hours, none
 *                    with the screen off or during a call. "undo that" reverses the last one,
 *                    "pause autopilot" / "stop everything" stops all of it at once.
 *   5. AUDIT         files/autolog.txt: what she did, when, and why. Ask: "what did you do by yourself".
 *
 * Stored in files/autopilot.txt (ladder + triggers), autolog.txt and autoctx.log: all in the backup.
 */
object Autopilot {

    sealed class Action {
        /** Say [text], then do [cmd] if the answer is yes (StepRunner.offer). */
        data class Offer(val text: String, val cmd: String) : Action()

        /** Do [cmd] now. [text] is spoken first ("" = silent). */
        data class Run(val cmd: String, val text: String) : Action()
    }

    private const val STATE = "autopilot.txt"
    private const val LOG = "autolog.txt"
    private const val CTX = "autoctx.log"
    private const val PREFS = "sanya_autopilot"
    private const val KEEP_CTX = 600
    private const val KEEP_LOG = 120
    private const val MIN_MS = 60_000L
    private const val HOUR_MS = 3_600_000L
    private const val GAP_MS = 20 * MIN_MS
    private const val PENDING_MS = 25_000L
    private const val RECENT_MS = 2 * HOUR_MS
    private const val MAX_PER_DAY = 4
    private const val MAX_TRIGGERS = 10

    private val YES = Regex("""^(?:yes|yeah|yep|yup|ya|ok|okay|sure|correct|right|do it|please do|go ahead|confirm)\b""")
    private val NO = Regex("""^(?:no|nope|nah|never mind|nevermind|cancel|forget it|skip|stop|dont|do not)\b""")

    private val ledger = LinkedHashMap<String, AutoRules.Stat>()
    private val triggers = ArrayList<AutoRules.Trigger>()
    private var loaded = false

    // The parsed context log is kept until the file really changes, instead of being read and
    // parsed (up to 700 lines) on every check.
    private var evCache: List<AutoRules.Event> = emptyList()
    private var evStamp = -1L

    private fun p(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun file(ctx: Context, name: String) = File(ctx.filesDir, name)

    private fun lines(ctx: Context, name: String): List<String> =
        try {
            val f = file(ctx, name)
            if (f.exists()) f.readLines() else emptyList()
        } catch (e: Exception) {
            emptyList()
        }

    private fun loadEvents(ctx: Context): List<AutoRules.Event> {

        val f = file(ctx, CTX)
        val stamp = if (f.exists()) f.lastModified() * 31 + f.length() else 0L

        if (stamp != evStamp) {
            evCache = AutoRules.parseEvents(lines(ctx, CTX))
            evStamp = stamp
        }

        return evCache
    }

    /** After a restore: read the files again next time. */
    @Synchronized
    fun reload() {
        ledger.clear()
        triggers.clear()
        loaded = false
        evCache = emptyList()
        evStamp = -1L
    }

    private fun load(ctx: Context) {

        if (loaded) return
        loaded = true

        val l = lines(ctx, STATE)
        ledger.putAll(AutoRules.decodeLedger(l))
        triggers.addAll(AutoRules.decodeTriggers(l))
    }

    private fun save(ctx: Context) {

        val text = (AutoRules.encodeLedger(ledger) + AutoRules.encodeTriggers(triggers)).joinToString("\n") + "\n"
        val f = file(ctx, STATE)
        val tmp = File(f.parentFile, STATE + ".tmp")

        try {
            tmp.writeText(text)
            if (!tmp.renameTo(f)) {
                f.writeText(text)
                tmp.delete()
            }
        } catch (e: Exception) {
            ErrorLog.add(ctx, "Saving autopilot", e)
        }
    }

    fun paused(ctx: Context): Boolean = p(ctx).getBoolean("paused", false)

    // ---------------------------------------------------------------
    // Where you are right now
    // ---------------------------------------------------------------

    private fun current(ctx: Context): AutoRules.Ctx {

        val c = Calendar.getInstance()
        val dow = c.get(Calendar.DAY_OF_WEEK)
        val weekend = dow == Calendar.SATURDAY || dow == Calendar.SUNDAY

        val charging = try {
            val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val s = i?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            s == BatteryManager.BATTERY_STATUS_CHARGING || s == BatteryManager.BATTERY_STATUS_FULL
        } catch (e: Throwable) {
            false
        }

        val wifi = try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        } catch (e: Throwable) {
            false
        }

        return AutoRules.Ctx(c.get(Calendar.HOUR_OF_DAY), weekend, charging, wifi)
    }

    // ---------------------------------------------------------------
    // The log of what you do (SAFE commands only)
    // ---------------------------------------------------------------

    /** Called by BubbleService for every command you speak. Her own automatic runs are skipped. */
    @Synchronized
    fun noteCommand(ctx: Context, raw: String) {

        try {
            val pr = p(ctx)
            val now = System.currentTimeMillis()

            if (now < pr.getLong("self_until", 0L)) return

            val cmd = AutoRules.canonical(raw)

            if (cmd.length < 4 || cmd.length > 70) return
            if (AutoRules.risk(cmd) != AutoRules.Risk.SAFE) return

            val c = current(ctx)
            val e = AutoRules.Event(now, c.hour, c.weekend, c.charging, c.wifi, cmd)
            val f = file(ctx, CTX)

            f.appendText(AutoRules.encodeEvent(e) + "\n")

            // Only look at the whole file once it has grown past what is kept.
            if (f.length() > 40_000L) {
                val all = f.readLines()
                if (all.size > KEEP_CTX + 100) f.writeText(all.takeLast(KEEP_CTX).joinToString("\n") + "\n")
            }

        } catch (e: Throwable) {
            ErrorLog.add(ctx, "Autopilot log", e)
        }
    }

    // ---------------------------------------------------------------
    // Audit
    // ---------------------------------------------------------------

    private fun clip(s: String) = s.replace('\t', ' ').replace('\n', ' ').trim().take(80)

    @Synchronized
    fun audit(ctx: Context, source: String, level: Int, cmd: String, note: String) {

        try {
            val f = file(ctx, LOG)

            f.appendText(System.currentTimeMillis().toString() + "\t" + source + "\t" + level + "\t" +
                clip(cmd) + "\t" + clip(note) + "\n")

            val all = f.readLines()
            if (all.size > KEEP_LOG + 40) f.writeText(all.takeLast(KEEP_LOG).joinToString("\n") + "\n")

        } catch (e: Throwable) {
            ErrorLog.add(ctx, "Autopilot audit", e)
        }
    }

    private fun historyText(ctx: Context): String {

        val rows = lines(ctx, LOG)
            .map { it.split("\t") }
            .filter { it.size >= 5 && it[0].toLongOrNull() != null }
            .takeLast(5)
            .reversed()

        if (rows.isEmpty()) return "I haven't done anything by myself yet."

        val now = System.currentTimeMillis()

        return "Recently: " + rows.joinToString("; ") {
            it[3] + ", " + CallParse.ago(it[0].toLong(), now) + " (" + it[1] + ")"
        } + "."
    }

    // ---------------------------------------------------------------
    // Habits: look around and decide (called by BubbleService.proactiveCheck)
    // ---------------------------------------------------------------

    @Synchronized
    fun check(ctx: Context, reason: String): Action? =
        try {
            evaluate(ctx)
        } catch (e: Throwable) {
            ErrorLog.add(ctx, "Autopilot", e)
            null
        }

    private fun doneToday(raw: String, today: Long): List<String> =
        if (raw.startsWith("$today|")) raw.substringAfter('|').split(";").filter { it.isNotEmpty() } else emptyList()

    private fun evaluate(ctx: Context): Action? {

        Brain.setup(ctx)

        if (paused(ctx)) return null

        val pr = p(ctx)
        val now = System.currentTimeMillis()
        val today = LocalDate.now().toEpochDay()

        if (pr.getLong("day", 0L) != today) pr.edit().putLong("day", today).putInt("count", 0).apply()

        if (pr.getInt("count", 0) >= MAX_PER_DAY) return null
        if (now - pr.getLong("last", 0L) < GAP_MS) return null

        val cal = Calendar.getInstance()
        val minutes = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)

        if (ProactiveRules.inQuiet(minutes, Brain.setting("quiet hours", "22:00-07:00"))) return null

        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isInteractive) return null

        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (am.mode == AudioManager.MODE_IN_CALL || am.mode == AudioManager.MODE_IN_COMMUNICATION || Calls.ringing) return null

        load(ctx)

        val events = loadEvents(ctx)
        val c = AutoRules.best(events, now, ZoneId.systemDefault(), current(ctx)) ?: return null

        val done = doneToday(pr.getString("done", "") ?: "", today)

        if (c.cmd in done) return null

        // You already did it yourself in the last 3 hours.
        if (events.any { it.cmd == c.cmd && now - it.ts < 3 * HOUR_MS }) return null

        val risk = AutoRules.risk(c.cmd)
        val st = ledger[c.cmd] ?: AutoRules.Stat()

        pr.edit()
            .putString("done", "$today|" + (done + c.cmd).joinToString(";"))
            .putInt("count", pr.getInt("count", 0) + 1)
            .putLong("last", now)
            .apply()

        val to = AutoRules.promotion(st, risk, now)

        if (to != null) {
            ledger[c.cmd] = st.copy(askedAt = now)
            save(ctx)
            pr.edit().putString("pend", "consent|" + c.cmd + "|" + now).apply()

            val text = if (to == 1) {
                "You've said yes to ${c.cmd} ${st.streak} times in a row. " +
                    "Shall I just do it myself from now on, and tell you after?"
            } else {
                "I've done ${c.cmd} by myself ${st.runs} times and you never undid it. " +
                    "Shall I do it silently from now on?"
            }

            return Action.Offer(text, "autopilot level $to ${c.cmd}")
        }

        if (st.level == 0 || risk != AutoRules.Risk.SAFE) {
            pr.edit().putString("pend", "suggest|" + c.cmd + "|" + now).apply()
            return Action.Offer("Around now you usually say ${c.cmd}. Shall I do that?", c.cmd)
        }

        ledger[c.cmd] = AutoRules.ran(st)
        save(ctx)
        startedByHer(ctx, c.cmd, "habit", now)
        audit(ctx, "habit", st.level, c.cmd, "you did this on ${c.days} different days around now")

        return Action.Run(
            c.cmd,
            if (st.level == 1) "Doing ${c.cmd}, as usual. Say undo that if you don't want it." else ""
        )
    }

    private fun startedByHer(ctx: Context, cmd: String, source: String, now: Long) {
        p(ctx).edit()
            .putString("lastauto", "$cmd|$now|$source")
            .putLong("self_until", now + 20_000L)
            .apply()
    }

    // ---------------------------------------------------------------
    // Triggers
    // ---------------------------------------------------------------

    /** The charger was connected ("plug") or removed ("unplug"). Returns what to run now. */
    @Synchronized
    fun fire(ctx: Context, kind: String): List<Action.Run> {

        try {
            Brain.setup(ctx)

            if (paused(ctx)) return emptyList()

            val pr = p(ctx)
            val now = System.currentTimeMillis()

            if (now - pr.getLong("fire_$kind", 0L) < MIN_MS) return emptyList()

            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (am.mode == AudioManager.MODE_IN_CALL || am.mode == AudioManager.MODE_IN_COMMUNICATION) return emptyList()

            load(ctx)

            val cal = Calendar.getInstance()
            val minutes = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)

            val hits = triggers.filter { it.kind == kind && AutoRules.inWindow(minutes, it.from, it.to) }

            if (hits.isEmpty()) return emptyList()

            pr.edit().putLong("fire_$kind", now).apply()

            for (t in hits) {
                startedByHer(ctx, t.cmd, "trigger", now)
                audit(ctx, "trigger", 1, t.cmd, if (kind == "plug") "charger connected" else "charger removed")
            }

            return hits.map { Action.Run(it.cmd, "Running ${it.cmd}.") }

        } catch (e: Throwable) {
            ErrorLog.add(ctx, "Autopilot trigger", e)
            return emptyList()
        }
    }

    // ---------------------------------------------------------------
    // Your answers
    // ---------------------------------------------------------------

    /**
     * Called by BubbleService with every command you speak. If she had just suggested something, this
     * is your answer. A yes to a suggestion counts toward promotion; a no to the question "Shall I do it
     * myself?" makes her wait a week.
     */
    @Synchronized
    fun noteReply(ctx: Context, raw: String) {

        try {
            val pr = p(ctx)
            val pend = pr.getString("pend", "") ?: ""

            if (pend.isEmpty()) return

            pr.edit().remove("pend").apply()

            val parts = pend.split("|", limit = 3)
            if (parts.size < 3) return

            val kind = parts[0]
            val cmd = parts[1]
            val at = parts[2].toLongOrNull() ?: 0L
            val now = System.currentTimeMillis()

            if (now - at > PENDING_MS) return

            val t = Brain.clean(raw)
            val yes = YES.containsMatchIn(t)
            val no = NO.containsMatchIn(t)

            load(ctx)

            val s = ledger[cmd] ?: AutoRules.Stat()

            val next = when {
                kind == "suggest" && yes -> AutoRules.reply(s, AutoRules.Reply.ACCEPT)
                kind == "suggest" && no -> AutoRules.reply(s, AutoRules.Reply.DECLINE)
                kind == "consent" && no -> AutoRules.consentRefused(s, now)
                else -> return
            }

            ledger[cmd] = next
            save(ctx)

        } catch (e: Throwable) {
            ErrorLog.add(ctx, "Autopilot reply", e)
        }
    }

    // ---------------------------------------------------------------
    // Voice
    // ---------------------------------------------------------------

    private fun recentAuto(ctx: Context): Triple<String, Long, String>? {

        val raw = p(ctx).getString("lastauto", "") ?: ""
        val parts = raw.split("|", limit = 3)

        if (parts.size < 3) return null

        val at = parts[1].toLongOrNull() ?: return null

        if (System.currentTimeMillis() - at > RECENT_MS) return null

        return Triple(parts[0], at, parts[2])
    }

    /** Would [raw] be handled here? "undo that" only counts just after she did something by herself. */
    fun understands(ctx: Context, raw: String): Boolean {

        val c = AutoParse.parse(raw) ?: return false

        return when (c) {
            AutoParse.Cmd.Undo, AutoParse.Cmd.Never -> recentAuto(ctx) != null
            else -> true
        }
    }

    /** Null if [raw] is not about Autopilot. Otherwise what she should say. */
    @Synchronized
    fun handle(ctx: Context, raw: String): String? {

        val c = AutoParse.parse(raw) ?: return null

        if ((c == AutoParse.Cmd.Undo || c == AutoParse.Cmd.Never) && recentAuto(ctx) == null) return null

        Brain.setup(ctx)

        return try {
            load(ctx)
            run(ctx, c)
        } catch (e: Throwable) {
            ErrorLog.add(ctx, "Autopilot command", e)
            "I couldn't change that just now."
        }
    }

    private fun run(ctx: Context, c: AutoParse.Cmd): String? {

        val now = System.currentTimeMillis()
        val pr = p(ctx)

        return when (c) {

            is AutoParse.Cmd.Say -> c.text

            is AutoParse.Cmd.Paused -> {
                pr.edit().putBoolean("paused", c.paused).remove("pend").apply()
                if (c.paused) {
                    "Okay. Autopilot is paused. Nothing will run by itself. Say resume autopilot to bring it back."
                } else {
                    "Okay. Autopilot is back on."
                }
            }

            AutoParse.Cmd.Status -> {
                val l1 = ledger.values.count { it.level == 1 }
                val l2 = ledger.values.count { it.level == 2 }
                "Autopilot is " + (if (paused(ctx)) "paused. " else "on. ") +
                    (if (l1 + l2 == 0) {
                        "You haven't given me permission to do anything by myself yet. "
                    } else {
                        "I do $l1 " + (if (l1 == 1) "thing" else "things") + " and tell you, and $l2 silently. "
                    }) +
                    (if (triggers.isEmpty()) "No triggers." else "${triggers.size} " + (if (triggers.size == 1) "trigger." else "triggers."))
            }

            AutoParse.Cmd.History -> historyText(ctx)

            AutoParse.Cmd.ListTriggers ->
                if (triggers.isEmpty()) {
                    "You have no triggers. Say, for example: when I plug in at night, set an alarm at 6 30."
                } else {
                    triggers.joinToString(". ") {
                        (if (it.kind == "plug") "When you plug in" else "When you unplug") +
                            AutoRules.windowText(it.from, it.to) + ": " + it.cmd
                    } + "."
                }

            is AutoParse.Cmd.RemoveTriggers -> {
                val before = triggers.size
                triggers.removeAll { c.kind.isEmpty() || it.kind == c.kind }
                save(ctx)
                val n = before - triggers.size
                if (n == 0) "You have no such triggers." else "Okay. Removed $n " + (if (n == 1) "trigger." else "triggers.")
            }

            is AutoParse.Cmd.AddTrigger -> {

                val cmd = AutoRules.canonical(c.command)

                when {
                    AutoRules.risk(cmd) != AutoRules.Risk.SAFE ->
                        "I only automate safe things: opening apps, volume, Wi-Fi, Bluetooth, the flashlight, " +
                            "alarms, timers and music. Calls, messages and deleting always need you."

                    triggers.size >= MAX_TRIGGERS -> "You already have $MAX_TRIGGERS triggers. Remove one first."

                    else -> {
                        val w = AutoRules.window(c.window)
                        triggers.add(AutoRules.Trigger(c.kind, w.first, w.second, cmd))
                        save(ctx)
                        "Okay. When you " + (if (c.kind == "plug") "plug in" else "unplug") + " the phone" +
                            AutoRules.windowText(w.first, w.second) + ", I'll run: $cmd. " +
                            "Say list my triggers to review them, or stop everything to pause."
                    }
                }
            }

            is AutoParse.Cmd.Level -> {
                val risk = AutoRules.risk(c.key)
                val s = ledger[c.key] ?: AutoRules.Stat()
                val next = AutoRules.promoted(s, c.level, risk)
                ledger[c.key] = next
                save(ctx)
                when (next.level) {
                    0 -> "Okay. I'll keep asking before I do ${c.key}."
                    1 -> "Okay. From now on I'll do ${c.key} myself around the usual time and tell you. " +
                        "Say undo that right after if I get it wrong."
                    else -> "Okay. I'll do ${c.key} silently. Say what did you do by yourself to check, " +
                        "or pause autopilot to stop everything."
                }
            }

            AutoParse.Cmd.Undo -> {

                val r = recentAuto(ctx) ?: return null
                val cmd = r.first

                if (r.third == "habit") {
                    ledger[cmd] = AutoRules.undone(ledger[cmd] ?: AutoRules.Stat(), now)
                    save(ctx)
                }

                pr.edit().remove("lastauto").putLong("self_until", now + 20_000L).apply()

                val inv = AutoRules.inverse(cmd)

                if (inv != null) {
                    Proactive.runCommand(ctx, inv)
                    "Okay, undone." + (if (r.third == "habit") " I'll ask before doing that again." else "")
                } else {
                    "Okay. I can't reverse that one" +
                        (if (r.third == "habit") ", but I'll ask before doing it again." else ".")
                }
            }

            AutoParse.Cmd.Never -> {
                val r = recentAuto(ctx) ?: return null
                ledger[r.first] = AutoRules.never(ledger[r.first] ?: AutoRules.Stat())
                save(ctx)
                pr.edit().remove("lastauto").apply()
                "Okay. I won't do ${r.first} by myself, and I won't ask again."
            }
        }
    }
}
