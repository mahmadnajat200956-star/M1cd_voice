package com.example.voicerecorder

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

class MainActivity : AppCompatActivity() {
    private val REQ = 1001
    private lateinit var listView: LinearLayout
    private lateinit var btnToggle: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 60, 40, 40)
        }

        btnToggle = Button(this).apply {
            text = "▶ بدء المراقبة"
            setOnClickListener { toggleService() }
        }
        root.addView(btnToggle)

        val title = TextView(this).apply {
            text = "📁 التسجيلات"
            textSize = 18f
            setPadding(0, 40, 0, 20)
        }
        root.addView(title)

        listView = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { addView(listView) })

        setContentView(root)

        askPermissions()
        refreshList()
    }

    private fun toggleService() {
        val prefs = getSharedPreferences("rec", MODE_PRIVATE)
        val running = prefs.getBoolean("running", false)
        if (running) {
            startService(Intent(this, VoiceRecorderService::class.java).apply {
                action = VoiceRecorderService.ACTION_STOP
            })
            prefs.edit().putBoolean("running", false).apply()
            btnToggle.text = "▶ بدء المراقبة"
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
                askPermissions(); return
            }
            val i = Intent(this, VoiceRecorderService::class.java)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
            prefs.edit().putBoolean("running", true).apply()
            btnToggle.text = "⏹ إيقاف المراقبة"
        }
    }

    private fun askPermissions() {
        val perms = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED)
            perms.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED)
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        if (perms.isNotEmpty())
            ActivityCompat.requestPermissions(this, perms.toTypedArray(), REQ)
    }

    private fun refreshList() {
        listView.removeAllViews()
        val dir = File(filesDir, "recordings")
        val files = dir.listFiles()?.sortedByDescending { it.lastModified() } ?: emptyList()
        if (files.isEmpty()) {
            listView.addView(TextView(this).apply { text = "لا توجد تسجيلات بعد" })
            return
        }
        val sdf = SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.US)
        for (f in files) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 20, 0, 20)
            }
            row.addView(TextView(this).apply {
                text = "${sdf.format(f.lastModified())}  •  ${f.length() / 1024}KB"
            })
            row.addView(Button(this).apply {
                text = "▶ تشغيل"
                setOnClickListener { play(f) }
            })
            listView.addView(row)
        }
    }

    private fun play(f: File) {
        try {
            MediaPlayer().apply {
                setDataSource(f.absolutePath)
                prepare()
                start()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    override fun onResume() {
        super.onResume()
        val running = getSharedPreferences("rec", MODE_PRIVATE).getBoolean("running", false)
        btnToggle.text = if (running) "⏹ إيقاف المراقبة" else "▶ بدء المراقبة"
        refreshList()
    }
}
