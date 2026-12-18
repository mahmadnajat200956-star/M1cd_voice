package com.example.voicerecorder

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var filesText: TextView

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants[Manifest.permission.RECORD_AUDIO] == true) {
            startRecorderService()
        } else {
            statusText.text = "يجب السماح بالوصول إلى الميكروفون"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        filesText = findViewById(R.id.filesText)

        findViewById<Button>(R.id.startBtn).setOnClickListener {
            ensurePermissionsAndStart()
        }

        findViewById<Button>(R.id.stopBtn).setOnClickListener {
            val intent = Intent(this, VoiceRecorderService::class.java).apply {
                action = VoiceRecorderService.ACTION_STOP
            }
            startService(intent)
            statusText.text = "تم إيقاف الخدمة"
            refreshFiles()
        }

        findViewById<Button>(R.id.refreshBtn).setOnClickListener {
            refreshFiles()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshFiles()
    }

    private fun ensurePermissionsAndStart() {
        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            startRecorderService()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun startRecorderService() {
        val intent = Intent(this, VoiceRecorderService::class.java).apply {
            action = VoiceRecorderService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
        statusText.text = "الخدمة تعمل (حتى عند إطفاء الشاشة)"
    }

    private fun refreshFiles() {
        val dir = File(getExternalFilesDir(null), "Recordings")
        val files = dir.listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()
        filesText.text = if (files.isEmpty()) {
            "لا توجد تسجيلات محفوظة بعد."
        } else {
            files.joinToString("\n") { "${it.name} (${it.length() / 1024} KB)" }
        }
    }
}
