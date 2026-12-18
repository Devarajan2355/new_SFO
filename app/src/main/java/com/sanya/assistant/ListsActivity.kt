package com.sanya.assistant

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.time.LocalDate

/**
 * My lists: every list (shopping, packing, to-do ...) with its items.
 *
 *   - tabs for each list, with how many items are still open
 *   - tap an item to tick it or untick it, X to delete it
 *   - + Item (with an optional due date such as "tomorrow" or "friday"), + List, Clear done
 *
 * Uses the same data as the voice commands ("add milk to my shopping list"), so both always agree.
 * It does nothing in the background: it only reads the lists while it is open.
 */
class ListsActivity : Activity() {

    private var current = ListParse.DEFAULT

    private lateinit var chipRow: LinearLayout
    private lateinit var summary: TextView
    private lateinit var box: LinearLayout

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun cap(s: String) = s.replaceFirstChar { it.uppercase() }

    private fun nameOf(key: String) = if (key == ListParse.DEFAULT) "To-do" else cap(key)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Brain.setup(this)

        val wanted = intent?.getStringExtra("list")
        if (!wanted.isNullOrBlank()) current = ListParse.key(wanted)

        val pad = dp(12)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(TextView(this).apply {
            text = "My lists"
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        top.addView(Button(this).apply {
            text = "Done"
            isAllCaps = false
            setOnClickListener { finish() }
        })
        root.addView(top)

        val scroller = HorizontalScrollView(this)
        chipRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        scroller.addView(chipRow)
        root.addView(scroller)

        summary = TextView(this).apply {
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(8), 0, dp(4))
        }
        root.addView(summary)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(box)
        root.addView(scroll)

        val bottom = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bottom.addView(action("+ Item") { addItem() })
        bottom.addView(action("+ List") { addList() })
        bottom.addView(action("Clear done") { clearDone() })
        root.addView(bottom)

        setContentView(root)
        render()
    }

    override fun onResume() {
        super.onResume()
        render()      // pick up anything added by voice
    }

    private fun action(label: String, click: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { click() }
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
    }

    // ---------------------------------------------------------------
    // Drawing
    // ---------------------------------------------------------------

    private fun render() {

        val keys = Lists.listKeys(this)

        if (current !in keys) current = ListParse.DEFAULT

        val all = Lists.snapshot(this)
        val today = LocalDate.now()

        chipRow.removeAllViews()

        for (k in keys) {

            val open = all.count { it.list == k && !it.done }
            val selected = k == current

            chipRow.addView(Button(this).apply {
                text = nameOf(k) + " (" + open + ")"
                isAllCaps = false
                alpha = if (selected) 1f else 0.55f
                if (selected) setTypeface(typeface, Typeface.BOLD)
                setOnClickListener {
                    current = k
                    render()
                }
            })
        }

        val mine = all
            .filter { it.list == current }
            .sortedWith(compareBy<Lists.Entry>({ it.done }, { it.due == null }, { it.due }, { it.created }))

        val open = mine.count { !it.done }
        val done = mine.size - open

        summary.text =
            if (mine.isEmpty()) {
                nameOf(current) + ": empty"
            } else {
                nameOf(current) + ": " + open + " open" + (if (done > 0) ", $done done" else "")
            }

        box.removeAllViews()

        if (mine.isEmpty()) {
            box.addView(TextView(this).apply {
                text = "Say: add milk to my " + (if (current == ListParse.DEFAULT) "" else "$current ") +
                    "list.\nOr tap + Item."
                setPadding(0, dp(16), 0, 0)
            })
            return
        }

        for (e in mine) box.addView(row(e, today))
    }

    private fun row(e: Lists.Entry, today: LocalDate): View {

        val line = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }

        val due = e.due

        val dueText = when {
            due == null -> ""
            !e.done && due.isBefore(today) -> "   overdue (" + due.dayOfMonth + "/" + due.monthValue + ")"
            else -> "   due " + due.dayOfMonth + "/" + due.monthValue
        }

        line.addView(TextView(this).apply {
            text = (if (e.done) "✓  " else "○  ") + e.text + dueText
            textSize = 16f
            if (e.done) {
                alpha = 0.6f
                paintFlags = paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                Lists.setDoneById(this@ListsActivity, e.id, !e.done)
                render()
            }
        })

        line.addView(Button(this).apply {
            text = "✕"
            isAllCaps = false
            setOnClickListener { confirmDelete(e) }
        })

        return line
    }

    // ---------------------------------------------------------------
    // Adding, deleting
    // ---------------------------------------------------------------

    private fun form(): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }

    private fun field(hintText: String) = EditText(this).apply {
        hint = hintText
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    }

    private fun addItem() {

        val f = form()
        val what = field("What? (milk, call the bank ...)")
        val whenBox = field("Due? (optional: tomorrow, friday, 12 march)")

        f.addView(what)
        f.addView(whenBox)

        AlertDialog.Builder(this)
            .setTitle("Add to " + nameOf(current))
            .setView(f)
            .setPositiveButton("Save") { _, _ ->

                val text = what.text.toString().trim()
                val dueText = whenBox.text.toString().trim()

                if (text.isEmpty()) {
                    toast("Please write the item")
                } else {
                    val due = if (dueText.isEmpty()) null else ListParse.dueFrom(dueText, LocalDate.now())

                    if (dueText.isNotEmpty() && due == null) {
                        toast("I can't read that date. Try: tomorrow, friday, 12 march.")
                    } else {
                        Lists.addByHand(this, current, text, due)
                        render()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun addList() {

        val f = form()
        val name = field("Name (shopping, packing ...)")

        f.addView(name)

        AlertDialog.Builder(this)
            .setTitle("New list")
            .setView(f)
            .setPositiveButton("Create") { _, _ ->

                val key = ListParse.key(name.text.toString())

                if (name.text.toString().isBlank()) {
                    toast("Please write a name")
                } else if (key in setOf("daily", "weekly", "monthly", "yearly")) {
                    toast("That name is used by routines. Pick another.")
                } else {
                    Lists.createByHand(this, key)
                    current = key
                    render()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDelete(e: Lists.Entry) {

        AlertDialog.Builder(this)
            .setTitle("Delete this item?")
            .setMessage(e.text)
            .setPositiveButton("Delete") { _, _ ->
                Lists.deleteById(this, e.id)
                render()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun clearDone() {
        toast(Lists.clearDoneByHand(this, current))
        render()
    }
}
