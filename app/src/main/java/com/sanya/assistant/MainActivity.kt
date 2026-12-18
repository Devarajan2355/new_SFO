package com.sanya.assistant

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.time.LocalDate

class MainActivity : Activity() {
    private lateinit var editor: EditText
    private lateinit var status: TextView
    private lateinit var dl: Button
    private lateinit var undoBtn: Button
    private var loaded = ""

    private companion object {
        const val REQ_BACKUP = 41
        const val REQ_RESTORE = 42
    }

    private fun same(a: String, b: String) = a.trimEnd() == b.trimEnd()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        ErrorLog.install(this)
        Brain.setup(this)
        val pad = (12 * resources.displayMetrics.density).toInt()
        fun btn(label: String, w: Float, click: () -> Unit) = Button(this).apply {
            text = label
            setOnClickListener { click() }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, w)
        }
        fun wide(label: String, click: () -> Unit) = btn(label, 0f, click).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        loaded = Brain.text()
        editor = EditText(this).apply {
            setText(loaded)
            typeface = Typeface.MONOSPACE
            textSize = 12f
            gravity = Gravity.TOP
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        status = TextView(this).apply { textSize = 14f; setPadding(0, pad / 2, 0, pad / 2) }
        dl = wide("Download offline voice (about 40 MB)") { download() }
        val start = wide("Start Sanya") { go() }.apply { textSize = 20f }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(btn("Save", 1f) { saveNow(); toast("Saved"); refreshModel() })
            addView(btn("Share / backup", 1f) { share() })
        }
        val backupRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(btn("Back up everything", 1f) { backupEverything() })
            addView(btn("Restore everything", 1f) { restoreEverything() })
        }
        undoBtn = wide("Undo last restore") { undoRestore() }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
            addView(start)
            addView(row)
            addView(status)
            addView(dl)
            addView(wide("Choose voice: US / Indian English") { switchVoice() })
            addView(wide("Hearing: offline / Google (better for Indian names)") { switchHearing() })
            addView(wide("Smart mode (AI key)") { smartKey() })
            addView(wide("Health check (what is wrong, and how to fix it)") { openScreen(HealthActivity::class.java, "HealthActivity") })
            addView(wide("My routines (chart and checklist)") { openScreen(RoutineActivity::class.java, "RoutineActivity") })
            addView(wide("My lists (shopping, tasks)") { openScreen(ListsActivity::class.java, "ListsActivity") })
            addView(wide("My reminders (list, add, delete)") { openScreen(RemindersActivity::class.java, "RemindersActivity") })
            addView(wide("My money (spent, earned, budget)") { openScreen(MoneyActivity::class.java, "MoneyActivity") })
            addView(wide("Study time (timer and log)") { openScreen(TimeActivity::class.java, "TimeActivity") })
            addView(wide("Focus Guard (block Shorts, app limits)") { openScreen(GuardActivity::class.java, "GuardActivity") })
            addView(wide("Edit rules (organised: nicknames, slang, facts...)") { openScreen(BrainActivity::class.java, "BrainActivity") })
            addView(backupRow)
            addView(undoBtn)
            addView(wide("Keep Sanya alive (Xiaomi settings)") { keepAlive() })
            addView(editor)
        })
        refreshModel()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun refreshModel() {
        val url = ModelStore.currentUrl()
        val ok = ModelStore.ready(this)
        val have = listOf(ModelStore.DEFAULT_URL, ModelStore.INDIAN_URL)
            .filter { ModelStore.isInstalled(this, it) }
            .joinToString(", ") { ModelStore.label(it) }
            .ifEmpty { "none" }
        val google = Brain.setting("hearing", "offline") == "google"
        val ears = if (google) " Hearing: Google (online or offline pack)." else ""
        val smart = if (LlmPlanner.enabled(this)) " Smart mode: on." else ""
        status.text = if (ok) {
            "Voice: ${ModelStore.label(url)} (ready). Downloaded: $have. Tap Start Sanya.$ears$smart"
        } else {
            "Voice: ${ModelStore.label(url)} is not downloaded yet (one time, needs internet). Downloaded: $have.$ears$smart"
        }
        dl.text = "Download ${ModelStore.label(url)} voice (about 40 MB)"
        dl.visibility = if (ok) View.GONE else View.VISIBLE

        // Only offered while a safety copy from the last restore exists.
        undoBtn.visibility = if (Backup.hasSnapshot(this)) View.VISIBLE else View.GONE

        val missing = missingScreens()
        if (missing.isNotEmpty()) {
            status.text = status.text.toString() +
                "\n\nSETUP PROBLEM: AndroidManifest.xml is missing " + missing.joinToString(" and ") +
                ". Add the line for it inside <application>, then rebuild."
        }
    }

    // Screens that exist in the code but are not declared in AndroidManifest.xml cannot open.
    private fun missingScreens(): List<String> {

        val out = ArrayList<String>()

        val screens = listOf<Pair<Class<*>, String>>(
            Pair(BrainActivity::class.java, "BrainActivity"),
            Pair(RoutineActivity::class.java, "RoutineActivity"),
            Pair(HealthActivity::class.java, "HealthActivity"),
            Pair(MoneyActivity::class.java, "MoneyActivity"),
            Pair(TimeActivity::class.java, "TimeActivity"),
            Pair(RemindersActivity::class.java, "RemindersActivity"),
            Pair(GuardActivity::class.java, "GuardActivity")
        )

        for (s in screens) {
            try {
                packageManager.getActivityInfo(ComponentName(this, s.first), 0)
            } catch (e: Exception) {
                out.add(s.second)
            }
        }

        return out
    }

    private fun openScreen(cls: Class<*>, name: String) {
        try {
            startActivity(Intent(this, cls))
        } catch (e: Exception) {
            toast("Can't open $name. It is missing from AndroidManifest.xml. Add it and rebuild.")
        }
    }

    // ---------------------------------------------------------------
    // Smart mode: an AI service helps when her own rules do not understand you
    // ---------------------------------------------------------------

    private fun smartKey() {

        val box = EditText(this).apply {
            hint = if (LlmPlanner.hasKey(this@MainActivity)) {
                "A key is saved. Paste a new one, or leave empty to turn off"
            } else {
                "Paste your API key"
            }
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }

        AlertDialog.Builder(this)
            .setTitle("Smart mode")
            .setMessage(
                "When my own rules don't understand you, an AI service helps. " +
                    "Only the sentence you said is sent, never your contacts or files. " +
                    "Leave empty to turn it off."
            )
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                LlmPlanner.setKey(this, box.text.toString())
                toast(if (LlmPlanner.hasKey(this)) "Smart mode on" else "Smart mode off")
                refreshModel()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun download() {
        saveNow()
        dl.isEnabled = false
        Thread {
            val err = ModelStore.download(this) { p -> runOnUiThread { status.text = "Downloading… $p%" } }
            runOnUiThread {
                dl.isEnabled = true
                if (err == null) {
                    // The running service still holds the old model in memory; restart it on the next Start.
                    stopService(Intent(this, BubbleService::class.java))
                    refreshModel()
                } else status.text = "Download failed: $err"
            }
        }.start()
    }

    // Flips the "voice model url" line between the US and Indian English voices.
    // A voice that is already downloaded switches instantly (no re-download).
    private fun switchVoice() {
        saveNow()
        val next = if (ModelStore.currentUrl() == ModelStore.INDIAN_URL) ModelStore.DEFAULT_URL else ModelStore.INDIAN_URL
        Brain.put("setting", "voice model url", next)
        loaded = Brain.text()
        editor.setText(loaded)
        refreshModel()
        if (ModelStore.isInstalled(this, next)) {
            // Restart the service so the next Start loads this voice.
            stopService(Intent(this, BubbleService::class.java))
            toast("Switched to ${ModelStore.label(next)}. Tap Start Sanya.")
        } else {
            toast("${ModelStore.label(next)} is not downloaded yet. Tap the download button once.")
        }
    }

    // Flips "setting | hearing" between my own offline ears and Google's recogniser.
    // Tap Start Sanya afterwards so she picks it up.
    private fun switchHearing() {
        saveNow()
        val google = Brain.setting("hearing", "offline") == "google"
        Brain.put("setting", "hearing", if (google) "offline" else "google")
        loaded = Brain.text()
        editor.setText(loaded)
        toast(if (google) "Offline hearing. Tap Start Sanya." else "Google hearing (needs internet or the offline English-India pack). Tap Start Sanya.")
        refreshModel()
    }

    private fun keepAlive() {
        Toast.makeText(this, "Turn on Autostart. Set Battery saver to No restrictions. Allow 'Display pop-up windows while running in the background'.", Toast.LENGTH_LONG).show()
        val tries = listOf(
            Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        for (i in tries) { if (runCatching { startActivity(i) }.isSuccess) return }
    }

    private fun saveNow() {
        Brain.save(editor.text.toString())
        loaded = Brain.text()
    }

    private fun share() {
        saveNow()
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, Brain.text()), "Back up Sanya's brain"))
    }

    // ---------------------------------------------------------------
    // Full backup: ONE file with everything (see Backup.kt)
    // ---------------------------------------------------------------

    private fun backupEverything() {
        saveNow()
        try {
            startActivityForResult(
                Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_TITLE, "sanya-backup-" + LocalDate.now() + ".txt"),
                REQ_BACKUP
            )
        } catch (e: Exception) {
            ErrorLog.add(this, "Backup picker", e)
            toast("This phone has no file picker to save the backup with.")
        }
    }

    private fun restoreEverything() {
        try {
            startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*"),
                REQ_RESTORE
            )
        } catch (e: Exception) {
            ErrorLog.add(this, "Restore picker", e)
            toast("This phone has no file picker to open a backup with.")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)

        val uri = data?.data

        if (resultCode != RESULT_OK || uri == null) return

        when (requestCode) {
            REQ_BACKUP -> writeBackup(uri)
            REQ_RESTORE -> readBackup(uri)
        }
    }

    private fun writeBackup(uri: Uri) {

        Thread {
            val msg = try {
                val text = Backup.export(this)

                val out = contentResolver.openOutputStream(uri, "wt")
                    ?: throw IllegalStateException("could not open the file")

                out.use { it.write(text.toByteArray(Charsets.UTF_8)) }

                "Everything backed up (" + (text.length / 1024 + 1) + " KB). Keep that file safe."
            } catch (e: Exception) {
                ErrorLog.add(this, "Full backup", e)
                "Backup failed: " + (e.message ?: e.javaClass.simpleName)
            }

            runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
        }.start()
    }

    private fun readBackup(uri: Uri) {

        Thread {
            val text = try {
                contentResolver.openInputStream(uri)?.use { String(it.readBytes(), Charsets.UTF_8) }
            } catch (e: Exception) {
                ErrorLog.add(this, "Reading a backup", e)
                null
            }

            runOnUiThread {
                if (text == null) {
                    toast("I couldn't read that file.")
                } else if (Backup.decode(text) == null) {
                    toast("That is not a Sanya backup file.")
                } else {
                    confirmRestore(text)
                }
            }
        }.start()
    }

    private fun confirmRestore(text: String) {

        AlertDialog.Builder(this)
            .setTitle("Replace everything?")
            .setMessage(
                "Your rules, reminders, money, study log, routines and learned speech will be replaced " +
                    "by this backup. Your current data is saved first, so you can undo once."
            )
            .setPositiveButton("Restore") { _, _ ->
                Thread {
                    val msg = Backup.restore(this, text)
                    runOnUiThread { afterRestore(msg) }
                }.start()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun undoRestore() {
        Thread {
            val msg = Backup.undoRestore(this)
            runOnUiThread { afterRestore(msg) }
        }.start()
    }

    // The editor must show the restored Brain, or onPause would save the old text back over it.
    private fun afterRestore(msg: String) {
        loaded = Brain.text()
        editor.setText(loaded)
        refreshModel()
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    override fun onPause() {
        super.onPause()
        if (!same(editor.text.toString(), loaded)) saveNow()
    }

    override fun onResume() {
        super.onResume()
        refreshModel()
        val cur = Brain.text()
        if (same(editor.text.toString(), loaded) && !same(cur, loaded)) { editor.setText(cur); loaded = cur }
    }

    private fun go() {
        saveNow()
        if (!Settings.canDrawOverlays(this)) {
            // Turn on "Display over other apps" for Sanya, then come back and tap Start again
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        val perms = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.ANSWER_PHONE_CALLS,
            Manifest.permission.READ_CALENDAR
        )
        if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
        val need = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1) else start()
    }

    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, g: IntArray) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) start()
    }

    private fun start() {
        getSharedPreferences("sanya", MODE_PRIVATE).edit().putBoolean("autostart", true).apply()
        startForegroundService(Intent(this, BubbleService::class.java))
        finish()
    }
}
