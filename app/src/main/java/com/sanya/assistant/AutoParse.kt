package com.sanya.assistant

/**
 * AutoParse: which spoken phrases control Autopilot. No Android calls, so it is unit-tested.
 *
 *   when i plug in at night set alarm at 6 30     -> AddTrigger (plug, night)
 *   when i unplug in the morning open youtube     -> AddTrigger (unplug, morning)
 *   list my triggers / delete all triggers        -> ListTriggers / RemoveTriggers
 *   autopilot status                              -> Status
 *   what did you do by yourself                   -> History
 *   undo that                                     -> Undo (only just after she did something by herself)
 *   don't do that automatically                   -> Never (same)
 *   pause autopilot / stop everything             -> Paused(true);  resume autopilot -> Paused(false)
 *   autopilot level 1 open youtube                -> Level (she says this to herself after you agree)
 */
object AutoParse {

    sealed class Cmd {
        data class AddTrigger(val kind: String, val window: String, val command: String) : Cmd()
        data class RemoveTriggers(val kind: String) : Cmd()
        data class Paused(val paused: Boolean) : Cmd()
        data class Level(val level: Int, val key: String) : Cmd()
        data class Say(val text: String) : Cmd()
        object ListTriggers : Cmd()
        object Status : Cmd()
        object History : Cmd()
        object Undo : Cmd()
        object Never : Cmd()
    }

    fun norm(raw: String): String =
        IntentScorer.tokens(raw, emptyList(), false).joinToString(" ")

    private val ADD = Regex(
        """^when i (plug in|plug|start charging|unplug|stop charging|disconnect)(?: (?:my |the )?(?:phone|charger))?(?: (at night|in the morning))?(?: then)?(?: (?:do|run))? (.+)$"""
    )
    private val LIST = Regex(
        """^(?:what are|list|show|read|tell me)(?: me)?(?: all)?(?: my| the)? (?:triggers|automations)$"""
    )
    private val REMOVE = Regex(
        """^(?:remove|delete|clear|cancel) (?:all )?(?:my |the )?(?:(plug|unplug) )?(?:triggers|trigger|automations)$"""
    )
    private val STATUS = Regex("""^autopilot (?:status|settings)$|^what is autopilot doing$""")
    private val HISTORY = Regex(
        """^what (?:did you do|have you done) (?:by yourself|automatically|on your own)(?: today| recently)?$|^autopilot (?:history|log)$"""
    )
    private val UNDO = Regex("""^undo (?:that|it|the last (?:automatic )?action)$""")
    private val NEVER = Regex(
        """^(?:don't|dont|do not|never) do that (?:automatically|by yourself|again)$|^stop doing that automatically$"""
    )
    private val PAUSE = Regex(
        """^(?:autopilot off|pause autopilot|stop autopilot|turn off autopilot|stop everything|stop all automation)$"""
    )
    private val RESUME = Regex("""^(?:autopilot on|resume autopilot|start autopilot|turn on autopilot)$""")
    private val LEVEL = Regex("""^autopilot level ([012]) (.+)$""")

    /** Is [raw] an Autopilot command? Null if not. */
    fun parse(raw: String): Cmd? {

        val t = norm(raw)
        if (t.isEmpty()) return null

        LEVEL.matchEntire(t)?.let { return Cmd.Level(it.groupValues[1].toInt(), it.groupValues[2].trim()) }

        if (PAUSE.matches(t)) return Cmd.Paused(true)
        if (RESUME.matches(t)) return Cmd.Paused(false)
        if (STATUS.matches(t)) return Cmd.Status
        if (HISTORY.matches(t)) return Cmd.History
        if (UNDO.matches(t)) return Cmd.Undo
        if (NEVER.matches(t)) return Cmd.Never
        if (LIST.matches(t)) return Cmd.ListTriggers

        REMOVE.matchEntire(t)?.let { return Cmd.RemoveTriggers(it.groupValues[1]) }

        ADD.matchEntire(t)?.let { m ->
            val kind = if (m.groupValues[1] in setOf("plug in", "plug", "start charging")) "plug" else "unplug"
            val window = when (m.groupValues[2]) {
                "at night" -> "night"
                "in the morning" -> "morning"
                else -> ""
            }
            val command = m.groupValues[3].trim()
            if (command.isEmpty()) {
                return Cmd.Say("What should I do? Say, for example: when I plug in at night, set an alarm at 6 30.")
            }
            return Cmd.AddTrigger(kind, window, command)
        }

        return null
    }
}
