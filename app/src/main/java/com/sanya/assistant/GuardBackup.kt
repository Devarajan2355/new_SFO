package com.sanya.assistant

/**
 * GuardBackup: the pure rules for putting Focus Guard settings back from a backup. No Android calls,
 * so it is unit-tested.
 *
 * A backup must never be a way round the guard. So a restore may only make the guard TIGHTER or fill
 * in what is missing, never loosen what is set now:
 *
 *   switches (guard, Shorts, adult filter, settings lock ...)   only ever turned ON, never OFF
 *   app limits                                                  the smaller limit wins; limits that
 *                                                               exist on one side only are kept
 *   app schedules                                               what is set now wins; schedules only
 *                                                               in the backup are added
 *   your blocked words and sites                                both lists are joined
 *   partner, Private DNS host                                   only filled in if empty now
 *
 * The weekly counters are only restored on a phone that has none yet (see Backup), so an old backup
 * can never hide a bad week.
 */
object GuardBackup {

    /** What each switch is when it has never been set. Must match Guard / GuardCare. */
    fun defaultOf(key: String): Boolean = key != "alert_on"

    /** A switch after restore: on if it is on now OR on in the backup. */
    fun mergeBool(current: Boolean, backup: Boolean): Boolean = current || backup

    private fun parseLimits(raw: String): LinkedHashMap<String, Int> {

        val out = LinkedHashMap<String, Int>()

        for (part in raw.split(";")) {
            val kv = part.split("=")
            if (kv.size != 2) continue
            val m = kv[1].toIntOrNull() ?: continue
            if (kv[0].isNotEmpty() && m > 0) out[kv[0]] = m
        }

        return out
    }

    /** "youtube=60;chrome=45" from two such lists: the smaller limit wins. */
    fun mergeLimits(current: String, backup: String): String {

        val m = parseLimits(current)

        for ((label, minutes) in parseLimits(backup)) {
            val now = m[label]
            m[label] = if (now == null) minutes else minOf(now, minutes)
        }

        return m.entries.joinToString(";") { it.key + "=" + it.value }
    }

    /** What is set now wins for an app; schedules only in the backup are added. */
    fun mergeSchedules(current: String, backup: String): String {

        val now = GuardSchedule.decode(current)
        val have = now.map { it.label }.toSet()
        val extra = GuardSchedule.decode(backup).filter { it.label !in have }

        return GuardSchedule.encode(now + extra)
    }

    /** Your blocked words and sites ("w:term" / "s:term"), both lists joined. */
    fun mergeWords(current: String, backup: String): String {

        fun clean(raw: String): List<String> =
            raw.split(";").filter { it.length >= 3 && (it.startsWith("w:") || it.startsWith("s:")) }

        return (clean(current) + clean(backup)).distinct().joinToString(";")
    }
}
