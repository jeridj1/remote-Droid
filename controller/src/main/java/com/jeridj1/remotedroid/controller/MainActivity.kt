package com.jeridj1.remotedroid.controller

import android.app.Activity
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }

        content.addView(TextView(this).apply {
            text = "Remote Droid Controller"
            textSize = 24f
        })
        content.addView(TextView(this).apply {
            text = "Controller app scaffold. Pairing and authenticated sessions are not implemented yet."
            textSize = 16f
            setPadding(0, 20, 0, 0)
        })

        setContentView(content)
    }
}
