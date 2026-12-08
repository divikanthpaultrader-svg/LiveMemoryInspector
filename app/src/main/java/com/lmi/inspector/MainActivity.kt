package com.lmi.inspector

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad * 2, pad, pad); setBackgroundColor(0xFF0B0F14.toInt()) }
        fun t(s: String, sz: Float, c: Int) = TextView(this).apply { text = s; textSize = sz; setTextColor(c); typeface = Typeface.MONOSPACE }
        fun bt(s: String, f: () -> Unit) = Button(this).apply { text = s; isAllCaps = false; setOnClickListener { f() } }
        root.addView(t("Live Memory Inspector", 20f, 0xFF00FF9C.toInt()))
        root.addView(t("Read-only debugger for your own process / authorized test targets.\nUse PID 'self' and the Test buffer / Self fn buttons for a safe demo.\n", 12f, Color.WHITE))
        root.addView(bt("1. Grant overlay permission") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        })
        root.addView(bt("2. Start floating inspector") {
            if (!Settings.canDrawOverlays(this)) Toast.makeText(this, "Grant overlay permission first", Toast.LENGTH_LONG).show()
            else startForegroundService(Intent(this, OverlayService::class.java))
        })
        root.addView(bt("3. Stop floating inspector") { stopService(Intent(this, OverlayService::class.java)) })
        setContentView(root)
    }
}
