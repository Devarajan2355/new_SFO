package com.sanya.assistant

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle

/**
 * ReplyParse: which spoken phrases are "reply to a message". No Android calls, so it is unit-tested.
 *
 *   reply to ravi saying i will be late      -> Reply("ravi", "i will be late")
 *   reply saying ok                          -> Reply(null, "ok")        (the newest message)
 *   reply to ravi ok see you at five         -> Reply("ravi", "ok see you at five")
 *
 * The text keeps your capital letters and punctuation.
 */
object ReplyParse {

    data class Reply(val who: String?, val text: String)

    private val SAYING = Regex(
        """^(?:reply|respond|answer)(?: to (.+?))? (?:saying|with|that says|and say) (.+)$""",
        RegexOption.IGNORE_CASE
    )
    private val PLAIN = Regex("""^(?:reply|respond|answer) to (\S+) (.+)$""", RegexOption.IGNORE_CASE)
    private val GENERIC = Regex(
        """^(?:(?:the|this|that|my) )?(?:(?:last|latest|new) )?(?:message|text|chat|one)$|^(?:it|him|her|them|that|this)$""",
        RegexOption.IGNORE_CASE
    )

    private fun who(s: String?): String? {
        val w = s?.trim() ?: return null
        return if (w.isEmpty() || GENERIC.matches(w)) null else w
    }

    fun parse(raw: String): Reply? {

        val t = raw.trim().replace(Regex("""\s+"""), " ")

        SAYING.matchEntire(t)?.let { m ->
            val text = m.groupValues[2].trim()
            if (text.isNotEmpty()) return Reply(who(m.groupValues[1]), text)
        }

        PLAIN.matchEntire(t)?.let { m ->
            val name = who(m.groupValues[1]) ?: return null
            val text = m.groupValues[2].trim()
            if (text.isNotEmpty()) return Reply(name, text)
        }

        return null
    }
}

/**
 * QuickReply: answer a WhatsApp / SMS / Telegram notification by voice, using the notification's own
 * Reply button. It ALWAYS reads the message back and waits for your yes: she never sends by herself.
 *
 * Needs Notification access (Notices keeps the Reply action of each messaging notification in memory only).
 */
object QuickReply {

    private class Pend(
        val action: Notification.Action,
        val who: String,
        val app: String,
        val text: String,
        val at: Long
    )

    private const val PENDING_MS = 20_000L

    @Volatile private var pending: Pend? = null

    private val YES = Regex("""^(?:yes|yeah|yep|yup|ya|ok|okay|sure|send|send it|do it|go ahead|confirm)\b""", RegexOption.IGNORE_CASE)
    private val NO = Regex("""^(?:no|nope|nah|never mind|nevermind|cancel|forget it|stop|dont|do not)\b""", RegexOption.IGNORE_CASE)

    fun wantsReply(): Boolean {
        val p = pending ?: return false
        return System.currentTimeMillis() - p.at < PENDING_MS
    }

    fun understands(ctx: Context, raw: String): Boolean = wantsReply() || ReplyParse.parse(raw) != null

    /** Null if [raw] is not about replying. Otherwise what she should say. */
    fun handle(ctx: Context, raw: String): String? {

        val p = pending

        if (p != null) {
            pending = null
            if (System.currentTimeMillis() - p.at < PENDING_MS) {
                val t = raw.trim()
                if (YES.containsMatchIn(t)) return send(ctx, p)
                if (NO.containsMatchIn(t)) return "Okay. I won't send it."
            }
        }

        val cmd = ReplyParse.parse(raw) ?: return null

        Brain.setup(ctx)

        if (!Notices.connected) {
            return "I need notification access to reply. Say enable notification access."
        }

        val spoken = cmd.who?.let { ContactBook.resolve(it) }
        val note = Notices.findReplyable(spoken)
            ?: return if (cmd.who == null) {
                "I don't see a message I can reply to."
            } else {
                "I don't see a recent message from ${cmd.who} that I can reply to."
            }

        val action = note.reply ?: return "That message can't be answered from here."

        pending = Pend(action, note.title.ifEmpty { note.app }, note.app, cmd.text, System.currentTimeMillis())

        return "Reply to ${note.title.ifEmpty { note.app }} on ${note.app}: ${cmd.text}. Send it? Say yes or no."
    }

    private fun send(ctx: Context, p: Pend): String {

        try {
            val inputs = p.action.remoteInputs ?: return "That chat can't take a reply any more."
            val intent = Intent()
            val bundle = Bundle()

            for (r in inputs) bundle.putCharSequence(r.resultKey, p.text)

            RemoteInput.addResultsToIntent(inputs, intent, bundle)
            p.action.actionIntent.send(ctx, 0, intent)

            Autopilot.audit(ctx, "reply", 0, "reply to " + p.who, "you approved it")

            return "Sent to ${p.who}."

        } catch (e: PendingIntent.CanceledException) {
            return "That chat was closed, so I couldn't reply."
        } catch (e: Throwable) {
            ErrorLog.add(ctx, "Quick reply", e)
            return "I couldn't send that reply."
        }
    }
}
