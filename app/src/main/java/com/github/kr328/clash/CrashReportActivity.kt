package com.github.kr328.clash

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.nio.charset.StandardCharsets

class CrashReportActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val trace = intent.getStringExtra(EXTRA_CRASH_TEXT)
            ?: runCatching {
                File(cacheDir, CRASH_FILE_NAME)
                    .takeIf { it.isFile }
                    ?.readText(StandardCharsets.UTF_8)
            }.getOrNull()
            ?: "Tidak ada detail error."

        val dp = resources.displayMetrics.density
        val pad = (16 * dp).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#121216"))
            setPadding(pad, (36 * dp).toInt(), pad, pad)
        }

        val title = TextView(this).apply {
            text = "Rzk Store Mengalami Error"
            setTextColor(Color.parseColor("#F87171"))
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
        }

        val subtitle = TextView(this).apply {
            text = "Salin pesan error di bawah ini dan kirim ke developer untuk perbaikan:"
            setTextColor(Color.parseColor("#D1D5DB"))
            textSize = 13f
            setPadding(0, (6 * dp).toInt(), 0, (12 * dp).toInt())
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, (12 * dp).toInt())
        }

        val copyBtn = Button(this).apply {
            text = "Salin Error"
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("Rzk Store Crash", trace))
                Toast.makeText(this@CrashReportActivity, "Error disalin ke clipboard", Toast.LENGTH_SHORT).show()
            }
        }

        val closeBtn = Button(this).apply {
            text = "Tutup"
            setOnClickListener {
                finish()
            }
        }

        btnRow.addView(
            copyBtn,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (8 * dp).toInt()
            },
        )
        btnRow.addView(
            closeBtn,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )

        val logText = TextView(this).apply {
            text = trace
            setTextColor(Color.parseColor("#E5E7EB"))
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#1C1C22"))
            val innerPad = (12 * dp).toInt()
            setPadding(innerPad, innerPad, innerPad, innerPad)
            addView(logText)
        }

        root.addView(title)
        root.addView(subtitle)
        root.addView(btnRow)
        root.addView(
            scroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )

        setContentView(root)
    }

    companion object {
        const val EXTRA_CRASH_TEXT = "extra_crash_text"
        const val CRASH_FILE_NAME = "last_crash.txt"

        fun createIntent(context: Context, trace: String): Intent {
            return Intent(context, CrashReportActivity::class.java)
                .putExtra(EXTRA_CRASH_TEXT, trace)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION,
                )
        }
    }
}
