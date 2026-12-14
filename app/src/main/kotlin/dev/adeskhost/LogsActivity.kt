package dev.adeskhost

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.DateFormat
import java.util.Date
import kotlin.math.roundToInt

class LogsActivity : Activity() {
    private lateinit var content: LinearLayout
    private lateinit var scroll: ScrollView
    private var previous: List<LogEntry>? = null
    private val update = object : Runnable {
        override fun run() {
            render()
            content.postDelayed(this, 750)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val margin = dp(24)
            setOnApplyWindowInsetsListener { view, input ->
                val insets = input.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(insets.left + margin, insets.top + margin, insets.right + margin, insets.bottom + margin)
                input
            }
        }
        root.addView(TextView(this).apply {
            setText(R.string.logs_title)
            textSize = 30f
            setAccessibilityHeading(true)
        })
        val actions = LinearLayout(this)
        actions.addView(Button(this).apply {
            setText(R.string.logs_back)
            setOnClickListener { finish() }
        })
        actions.addView(Button(this).apply {
            setText(R.string.logs_clear)
            setOnClickListener {
                HostLogs.app.clear()
                render()
            }
        })
        root.addView(actions)
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll = ScrollView(this).apply { addView(content) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    override fun onStart() {
        super.onStart()
        update.run()
    }

    override fun onStop() {
        content.removeCallbacks(update)
        super.onStop()
    }

    private fun render() {
        val entries = HostLogs.app.snapshot()
        if (entries == previous) return
        previous = entries
        val position = scroll.scrollY
        content.removeAllViews()
        if (entries.isEmpty()) {
            content.addView(row(getString(R.string.logs_empty)))
            return
        }
        val format = DateFormat.getTimeInstance(DateFormat.MEDIUM)
        entries.asReversed().forEach { entry ->
            val transport = entry.transport?.label ?: getString(R.string.logs_host)
            content.addView(row(getString(R.string.logs_row,
                format.format(Date(entry.time)), transport, entry.event.description)))
        }
        scroll.post { scroll.scrollTo(0, position) }
    }

    private fun row(value: String): View = TextView(this).apply {
        text = value
        textSize = 16f
        setPadding(0, dp(9), 0, dp(9))
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
}
