package com.sanya.assistant

import android.content.Context
import android.content.SharedPreferences
import java.io.File
import java.util.Base64

/**
 * Backup: everything Sanya knows about you, in ONE text file.
 *
 * Included: the Brain file (rules, settings, to-dos, notes, routines), reminders, lists, the money log,
 * the study log, the routine history, her learned model of how you speak, her memory stats, Autopilot,
 * and (new) the Focus Guard settings (app limits, app schedules, your blocked words, partner, switches),
 * what she learned about which nudges you like, and the weekly guard counters.
 *
 * NOT included:
 *   - secrets saved with "remember my password is ...". They are encrypted with a key that never
 *     leaves this phone's Keystore, so they cannot be restored anywhere (not even here after a
 *     reinstall).
 *   - your Smart mode API key (a secret: keep it somewhere safe yourself)
 *   - voice models (big, and re-downloadable), the answer cache and the error log.
 *
 * FOCUS GUARD IS RESTORED CAREFULLY. A backup must never be a way round the guard, so restoring only
 * makes it tighter or fills in what is missing (see GuardBackup). The weekly counters come back only on a
 * phone that has none, so an old backup can never hide a bad week.
 *
 * File format (plain text, one record per line):
 *   SANYA-BACKUP 1
 *   F <tab> file name <tab> base64 of the file
 *   P <tab> key <tab> I or L <tab> number                      (her memory stats)
 *   S <tab> prefs file <tab> key <tab> S/B <tab> base64 value  (guard and nudge settings)
 * An older Sanya ignores the S lines, and this one reads older backups that have none.
 *
 * Restore replaces your current data. The current data is first saved to
 * files/before-restore.sanyabackup, so one "Undo last restore" is always possible.
 *
 * encode() and decode() are pure Kotlin and unit-tested (BackupTest, BackupExtrasTest).
 */
object Backup {

    private const val HEADER = "SANYA-BACKUP 1"
    private const val SNAPSHOT = "before-restore.sanyabackup"
    private const val MIND = "sanya_mind"

    /** The only files a backup may contain or write. A backup can never touch any other path. */
    val FILES = listOf(
        "brain.txt", "reminders.txt", "money.log", "time.log",
        "routine.log", "learner.txt", "mind.log", "lists.txt", "autopilot.txt", "autolog.txt", "autoctx.log"
    )

    private val MIND_KEYS = mapOf("total" to 'I', "first" to 'L', "last" to 'L')

    /**
     * The only preference values a backup may carry: file name -> (key -> S for text, B for on/off).
     * Anything else in a backup is ignored, so a backup can never write somewhere unexpected.
     */
    val EXTRA_KEYS: Map<String, Map<String, Char>> = mapOf(
        "sanya_proactive" to mapOf("ledger" to 'S'),
        "sanya_guard_log" to mapOf("days" to 'S', "urge_hours" to 'S'),
        "sanya_guard" to mapOf(
            "on" to 'B', "shorts" to 'B', "words" to 'B',
            "limits" to 'S', "sched" to 'S', "xwords" to 'S',
            "partner_name" to 'S', "partner_num" to 'S', "report_on" to 'B',
            "slock" to 'B', "slock_always" to 'B', "alert_on" to 'B', "dns_host" to 'S'
        )
    )

    data class Pref(val key: String, val type: Char, val value: Long)

    data class Extra(val file: String, val key: String, val type: Char, val value: String)

    class Decoded(
        val files: Map<String, ByteArray>,
        val prefs: List<Pref>,
        val extras: List<Extra> = emptyList()
    )

    // ---------------------------------------------------------------
    // The format (pure, testable)
    // ---------------------------------------------------------------

    fun encode(files: Map<String, ByteArray>, prefs: List<Pref>, extras: List<Extra> = emptyList()): String {

        val enc = Base64.getEncoder()
        val sb = StringBuilder()

        sb.append(HEADER).append('\n')

        for ((name, bytes) in files) {
            sb.append("F\t").append(name).append('\t').append(enc.encodeToString(bytes)).append('\n')
        }

        for (p in prefs) {
            sb.append("P\t").append(p.key).append('\t').append(p.type).append('\t').append(p.value).append('\n')
        }

        for (x in extras) {
            sb.append("S\t").append(x.file).append('\t').append(x.key).append('\t').append(x.type).append('\t')
                .append(enc.encodeToString(x.value.toByteArray(Charsets.UTF_8))).append('\n')
        }

        return sb.toString()
    }

    /** Null if [text] is not a Sanya backup, or is damaged. Unknown file names and keys are ignored. */
    fun decode(text: String): Decoded? {

        val dec = Base64.getDecoder()
        val lines = text.replace("\r", "").split("\n")

        if (lines.isEmpty() || lines[0].trim() != HEADER) return null

        val files = LinkedHashMap<String, ByteArray>()
        val prefs = ArrayList<Pref>()
        val extras = ArrayList<Extra>()

        for (line in lines.drop(1)) {

            if (line.isBlank() || line.startsWith("#")) continue

            val p = line.split("\t")

            when (p[0]) {

                "F" -> {
                    if (p.size < 3) return null
                    val bytes = try {
                        dec.decode(p[2].trim())
                    } catch (e: IllegalArgumentException) {
                        return null
                    }
                    if (p[1] in FILES) files[p[1]] = bytes
                }

                "P" -> {
                    if (p.size < 4) return null
                    val type = MIND_KEYS[p[1]]
                    val value = p[3].trim().toLongOrNull()
                    if (type != null && type == p[2].singleOrNull() && value != null) {
                        prefs.add(Pref(p[1], type, value))
                    }
                }

                "S" -> {
                    if (p.size < 5) return null
                    val type = p[3].singleOrNull()
                    if (type != null && EXTRA_KEYS[p[1]]?.get(p[2]) == type) {
                        val value = try {
                            String(dec.decode(p[4].trim()), Charsets.UTF_8)
                        } catch (e: IllegalArgumentException) {
                            return null
                        }
                        extras.add(Extra(p[1], p[2], type, value))
                    }
                }
            }
        }

        return if (files.isEmpty()) null else Decoded(files, prefs, extras)
    }

    // ---------------------------------------------------------------
    // Making a backup
    // ---------------------------------------------------------------

    private fun readExtras(ctx: Context): List<Extra> {

        val out = ArrayList<Extra>()

        for ((file, keys) in EXTRA_KEYS) {

            val p = ctx.getSharedPreferences(file, Context.MODE_PRIVATE)

            for ((key, type) in keys) {

                if (!p.contains(key)) continue

                val v = try {
                    if (type == 'B') p.getBoolean(key, false).toString() else (p.getString(key, "") ?: "")
                } catch (e: Exception) {
                    continue
                }

                out.add(Extra(file, key, type, v))
            }
        }

        return out
    }

    fun export(ctx: Context): String {

        Brain.setup(ctx)
        Learner.flush(ctx)                     // make sure her learned model is on disk

        val files = LinkedHashMap<String, ByteArray>()

        for (name in FILES) {
            if (name == "brain.txt") {
                files[name] = Brain.text().toByteArray(Charsets.UTF_8)
                continue
            }
            val f = File(ctx.filesDir, name)
            if (f.exists()) files[name] = f.readBytes()
        }

        val p = ctx.getSharedPreferences(MIND, Context.MODE_PRIVATE)
        val prefs = ArrayList<Pref>()

        for ((key, type) in MIND_KEYS) {
            if (!p.contains(key)) continue
            val v = if (type == 'I') p.getInt(key, 0).toLong() else p.getLong(key, 0L)
            prefs.add(Pref(key, type, v))
        }

        return encode(files, prefs, readExtras(ctx))
    }

    // ---------------------------------------------------------------
    // Restoring
    // ---------------------------------------------------------------

    private fun writeAtomic(f: File, bytes: ByteArray) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(f)) {
            f.writeBytes(bytes)
            tmp.delete()
        }
    }

    // One Focus Guard value: only ever tighter, or filled in where it was empty.
    private fun mergeGuard(p: SharedPreferences, ed: SharedPreferences.Editor, x: Extra) {

        when (x.key) {

            "limits" -> ed.putString("limits", GuardBackup.mergeLimits(p.getString("limits", "") ?: "", x.value))

            "sched" -> ed.putString("sched", GuardBackup.mergeSchedules(p.getString("sched", "") ?: "", x.value))

            "xwords" -> ed.putString("xwords", GuardBackup.mergeWords(p.getString("xwords", "") ?: "", x.value))

            // A partner is one person with one number: they are only filled in together.
            "partner_name", "partner_num" ->
                if ((p.getString("partner_name", "") ?: "").isEmpty()) ed.putString(x.key, x.value)

            "dns_host" ->
                if ((p.getString("dns_host", "") ?: "").isEmpty()) ed.putString(x.key, x.value)

            "on", "shorts", "words", "slock", "slock_always", "report_on", "alert_on" -> {
                val now = p.getBoolean(x.key, GuardBackup.defaultOf(x.key))
                ed.putBoolean(x.key, GuardBackup.mergeBool(now, x.value == "true"))
            }
        }
    }

    private fun applyExtras(ctx: Context, extras: List<Extra>) {

        for ((file, list) in extras.groupBy { it.file }) {

            val allowed = EXTRA_KEYS[file] ?: continue
            val p = ctx.getSharedPreferences(file, Context.MODE_PRIVATE)
            val ed = p.edit()

            for (x in list) {

                if (allowed[x.key] != x.type) continue

                when (file) {

                    "sanya_guard" -> mergeGuard(p, ed, x)

                    // The weekly counters only come back where there are none, so an old backup
                    // cannot overwrite (and hide) a recent bad week.
                    "sanya_guard_log" ->
                        if ((p.getString(x.key, "") ?: "").isEmpty()) ed.putString(x.key, x.value)

                    // What she learned about which nudges you like: replaced, like the rest.
                    else -> ed.putString(x.key, x.value)
                }
            }

            ed.commit()
        }
    }

    // Puts a backup in place of the current data, then makes every in-memory copy reload.
    private fun apply(ctx: Context, d: Decoded) {

        Brain.setup(ctx)

        for (name in FILES) {

            val bytes = d.files[name]

            if (name == "brain.txt") {
                if (bytes != null) Brain.save(String(bytes, Charsets.UTF_8))
                continue
            }

            val f = File(ctx.filesDir, name)

            // A file that was not in the backup did not exist then: remove it, so the result matches.
            if (bytes == null) f.delete() else writeAtomic(f, bytes)
        }

        val ed = ctx.getSharedPreferences(MIND, Context.MODE_PRIVATE).edit().clear()

        for (p in d.prefs) {
            if (p.type == 'I') ed.putInt(p.key, p.value.toInt()) else ed.putLong(p.key, p.value)
        }

        ed.commit()

        applyExtras(ctx, d.extras)

        Routines.reload()
        Lists.reload()
        Autopilot.reload()
        Learner.reload()
        Reminders.reload(ctx)
        SanyaWidget.refresh(ctx)
    }

    fun snapshotFile(ctx: Context) = File(ctx.filesDir, SNAPSHOT)

    fun hasSnapshot(ctx: Context): Boolean = snapshotFile(ctx).exists()

    /** What she says / shows. Saves your current data first, so [undoRestore] works. */
    fun restore(ctx: Context, text: String): String {

        val d = decode(text) ?: return "That is not a Sanya backup file, so nothing was changed."

        try {
            snapshotFile(ctx).writeText(export(ctx))
        } catch (e: Exception) {
            ErrorLog.add(ctx, "Backup safety copy", e)
            return "I couldn't save a safety copy of your current data first, so nothing was changed."
        }

        return try {
            apply(ctx, d)
            "Restored " + d.files.size + " files" +
                (if (d.extras.isEmpty()) "" else " and " + d.extras.size + " guard and nudge settings") +
                ". Focus Guard limits only ever get tighter on a restore. Tap Undo last restore if that was a mistake."
        } catch (e: Exception) {
            ErrorLog.add(ctx, "Restore", e)
            "Restore stopped part-way (" + (e.message ?: e.javaClass.simpleName) + "). Tap Undo last restore."
        }
    }

    fun undoRestore(ctx: Context): String {

        val f = snapshotFile(ctx)

        if (!f.exists()) return "Nothing to undo."

        val d = decode(f.readText()) ?: return "The safety copy is damaged, so I left everything as it is."

        return try {
            apply(ctx, d)
            f.delete()
            "Brought back the data from before the restore."
        } catch (e: Exception) {
            ErrorLog.add(ctx, "Undo restore", e)
            "Undo failed: " + (e.message ?: e.javaClass.simpleName)
        }
    }
}
