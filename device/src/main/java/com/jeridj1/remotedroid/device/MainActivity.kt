package com.jeridj1.remotedroid.device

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
            text = "Remote Droid Device"
            textSize = 24f
        })
        content.addView(TextView(this).apply {
            text = "Companion app scaffold. No remote services are active yet.\n\nTarget: Moto G Pure (ellis) · Android 12 · Magisk 31.1"
            textSize = 16f
            setPadding(0, 20, 0, 0)
        })

        setContentView(content)
    }
}
