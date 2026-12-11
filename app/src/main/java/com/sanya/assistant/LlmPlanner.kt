package com.sanya.assistant

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * LlmPlanner: "smart mode". When her own rules do not understand a sentence, an AI model turns it into
 * ONE of her existing commands (or a short spoken answer). The rules stay in charge:
 *
 *   - the command is only used if StepRunner.understands() accepts it, so nothing new can run
 *   - calls, messages and clearing lists still ask yes or no as before
 *   - Focus Guard, Autopilot and lock commands are never accepted from the model
 *   - a short phrase she was taught this way is saved as slang after your "yes", so next time
 *     the rules handle it offline and the model is not called at all
 *
 * Off until you save an API key (Start screen > Smart mode). The key lives in its own preferences file,
 * not in the Brain file, so it never ends up in a backup or a share.
 *
 * Settings (Brain file):  smart mode = off     smart model = claude-haiku-5-5
 *
 * Only the sentence you said is sent. No contacts, no files, no history.
 * Limits: 80 calls a day, at least 2 seconds apart.
 *
 * Check the request format against https://docs.claude.com before relying on it.
 */
object LlmPlanner {

    sealed class Plan {
        data class Command(val command: String) : Plan()
        data class Say(val text: String) : Plan()
    }

    private const val PREFS = "sanya_llm"
    private const val API = "https://api.anthropic.com/v1/messages"
    private const val DAILY_MAX = 80
    private const val GAP_MS = 2_000L
    private const val DAY_MS = 86_400_000L

    private val FORBIDDEN = Regex(
        """\b(?:focus guard|guard|autopilot|unlock|lock|partner|urge|forget|wipe|erase|uninstall)\b"""
    )

    private fun p(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun hasKey(ctx: Context): Boolean = !p(ctx).getString("key", "").isNullOrBlank()

    fun setKey(ctx: Context, key: String) {
        p(ctx).edit().putString("key", key.trim()).apply()
    }

    fun enabled(ctx: Context): Boolean {
        Brain.setup(ctx)
        return hasKey(ctx) && Brain.setting("smart mode", "on") != "off"
    }

    private fun model(): String = Brain.setting("smart model", "claude-haiku-5-5")

    // At most DAILY_MAX calls a day, and never two within GAP_MS.
    @Synchronized
    private fun allowed(ctx: Context): Boolean {

        val pr = p(ctx)
        val now = System.currentTimeMillis()
        val day = now / DAY_MS

        if (pr.getLong("day", 0L) != day) pr.edit().putLong("day", day).putInt("n", 0).apply()

        val n = pr.getInt("n", 0)

        if (n >= DAILY_MAX) return false
        if (now - pr.getLong("last", 0L) < GAP_MS) return false

        pr.edit().putInt("n", n + 1).putLong("last", now).apply()

        return true
    }

    // The only place that talks to the network. To use a different provider or an on-device model
    // later, change only this function.
    private fun call(ctx: Context, system: String, user: String, maxTokens: Int): String? {

        if (!enabled(ctx) || !allowed(ctx)) return null

        val key = p(ctx).getString("key", "") ?: return null

        val body = JSONObject()
            .put("model", model())
            .put("max_tokens", maxTokens)
            .put("system", system)
            .put(
                "messages",
                JSONArray().put(JSONObject().put("role", "user").put("content", user))
            )

        val c = URL(API).openConnection() as? HttpURLConnection ?: return null

        return try {
            c.requestMethod = "POST"
            c.connectTimeout = 6000
            c.readTimeout = 10000
            c.doOutput = true
            c.setRequestProperty("content-type", "application/json")
            c.setRequestProperty("x-api-key", key)
            c.setRequestProperty("anthropic-version", "2023-06-01")

            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            if (c.responseCode !in 200..299) {
                ErrorLog.note(ctx, "Smart mode", "The AI service answered HTTP " + c.responseCode)
                return null
            }

            val raw = c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val parts = JSONObject(raw).optJSONArray("content") ?: return null
            val sb = StringBuilder()

            for (i in 0 until parts.length()) {
                val o = parts.optJSONObject(i) ?: continue
                if (o.optString("type") == "text") sb.append(o.optString("text"))
            }

            sb.toString().trim().ifEmpty { null }

        } catch (e: Throwable) {
            ErrorLog.add(ctx, "Smart mode", e)
            null
        } finally {
            c.disconnect()
        }
    }

    // ---------------------------------------------------------------
    // Turning a sentence into one of her commands
    // ---------------------------------------------------------------

    private fun systemPrompt(): String {

        val mine = Brain.map("slang").entries.take(8)
            .joinToString("\n") { "\"" + it.key + "\" means: " + it.value }

        return """
You are the command planner inside Sanya, an Android voice assistant. The words come from speech recognition, so they may be misheard, may mix English with Tamil (Tanglish), and may contain Indian names.

Reply with ONE JSON object and nothing else:
{"action":"command","command":"<one command>"}
or
{"action":"say","text":"<a short spoken answer, at most two sentences>"}

Commands you may output, in exactly this style (lower case):
open <app> | call <name> | whatsapp call <name> | message <name> saying <text> | search <query> | play <query> | navigate to <place> | set timer <n> minutes | alarm at HH:MM | remind me <when> to <what> | add <item> to my <list> list | read my <list> list | what is due today | spent <amount> on <what> | earned <amount> from <what> | how much did i spend <today|this week|this month> | start pomodoro | stop pomodoro | start timer for <activity> | stop timer | log <n> minutes for <activity> | turn on <wifi|bluetooth|flashlight> | turn off <wifi|bluetooth|flashlight> | volume up | volume down | what time is it | what is my day | any missed calls | battery

If the request is a general question, use "say". If it is unclear, use "say" and ask one short question. Never output anything about focus guard, autopilot, locking or unlocking, or forgetting data.

The user's own phrases:
$mine
""".trimIndent()
    }

    /** Pure: the first JSON object in [text], even inside a code fence. */
    fun parseJson(text: String): JSONObject? {
        val a = text.indexOf('{')
        val b = text.lastIndexOf('}')
        if (a < 0 || b <= a) return null
        return try {
            JSONObject(text.substring(a, b + 1))
        } catch (e: Exception) {
            null
        }
    }

    /**
     * What the model says to do with [spoken], or null (smart mode off, offline, over the limit, or an
     * answer her rules would not accept). [understands] is StepRunner.understands.
     * Blocks on the network: call it from the background thread.
     */
    fun plan(ctx: Context, spoken: String, understands: (String) -> Boolean): Plan? {

        val text = call(ctx, systemPrompt(), spoken.take(300), 200) ?: return null
        val json = parseJson(text) ?: return null

        return when (json.optString("action")) {

            "command" -> {
                val cmd = json.optString("command").lowercase().replace(Regex("\\s+"), " ").trim()

                if (cmd.isEmpty() || cmd.length > 140) return null
                if (FORBIDDEN.containsMatchIn(cmd)) return null
                if (!understands(cmd)) return null

                Plan.Command(cmd)
            }

            "say" -> {
                val say = json.optString("text").trim().take(300)
                if (say.isEmpty()) null else Plan.Say(say)
            }

            else -> null
        }
    }

    /** A short spoken answer to a general question, or null. Used when the web lookup finds nothing. */
    fun ask(ctx: Context, question: String): String? {

        val system = "You are Sanya, a voice assistant. Answer in at most two short spoken sentences, " +
            "with no markdown. If the answer may have changed recently, say it may be out of date. " +
            "If you do not know, say so."

        return call(ctx, system, question.take(300), 160)?.take(400)
    }
}
