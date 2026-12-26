package com.whispercppdemo.bench

import android.app.Activity
import android.os.Bundle
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/** Non-exported target for repeatable editor tests. No microphone or system IME needed. */
class ProbeActivity : Activity() {
    lateinit var field: EditText
    lateinit var other: EditText
    lateinit var preview: TextView

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun editor() = EditText(this).apply {
            showSoftInputOnFocus = false
            maxLines = 5
            root.addView(this)
        }
        field = editor()
        other = editor()
        preview = TextView(this).apply { root.addView(this) }
        setContentView(root)
    }
}
