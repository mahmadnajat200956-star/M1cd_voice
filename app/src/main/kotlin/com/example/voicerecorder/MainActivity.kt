package com.example.voicerecorder

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var mediaPlayer: MediaPlayer? = null
    private var pendingThreshold = 1200
    private var pendingSilenceMs = 2000L

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants[Manifest.permission.RECORD_AUDIO] == true) {
            launchService(pendingThreshold, pendingSilenceMs)
        } else {
            pushEventToJs("onError", JSONObject().put("message", "تم رفض إذن الميكروفون"))
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                VoiceRecorderService.ACTION_STATUS -> {
                    val payload = JSONObject()
                        .put("status", intent.getStringExtra("status") ?: "")
                        .put("active", intent.getBooleanExtra("active", false))
                        .put("count", intent.getIntExtra("count", 0))
                    pushEventToJs("onStatus", payload)
                }
                VoiceRecorderService.ACTION_RECORDING_SAVED -> {
                    pushEventToJs(
                        "onRecordingsUpdated",
                        JSONObject().put("recordings", queryRecordingsJson())
                    )
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this).apply {
            setBackgroundColor(0xFF070B14.toInt())
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = true
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    pushEventToJs(
                        "onRecordingsUpdated",
                        JSONObject().put("recordings", queryRecordingsJson())
                    )
                }
            }
            addJavascriptInterface(NativeBridge(), "AndroidBridge")
            loadUrl("file:///android_asset/index.html")
        }
        setContentView(webView)
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter().apply {
            addAction(VoiceRecorderService.ACTION_STATUS)
            addAction(VoiceRecorderService.ACTION_RECORDING_SAVED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(receiver, filter)
        }
        pushEventToJs("onRecordingsUpdated", JSONObject().put("recordings", queryRecordingsJson()))
    }

    override fun onPause() {
        super.onPause()
        try { unregisterReceiver(receiver) } catch (_: Exception) {}
    }

    override fun onDestroy() {
        stopAudio()
        webView.destroy()
        super.onDestroy()
    }

    private fun ensurePermissionsAndStart(threshold: Int, silenceMs: Long) {
        pendingThreshold = threshold
        pendingSilenceMs = silenceMs

        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
            needed.add(Manifest.permission.READ_MEDIA_AUDIO)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            launchService(threshold, silenceMs)
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun launchService(threshold: Int, silenceMs: Long) {
        val intent = Intent(this, VoiceRecorderService::class.java).apply {
            action = VoiceRecorderService.ACTION_START
            putExtra(VoiceRecorderService.EXTRA_THRESHOLD, threshold)
            putExtra(VoiceRecorderService.EXTRA_SILENCE_MS, silenceMs)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopServiceRecording() {
        val intent = Intent(this, VoiceRecorderService::class.java).apply {
            action = VoiceRecorderService.ACTION_STOP
        }
        startService(intent)
    }

    private fun queryRecordingsJson(): JSONArray {
        val arr = JSONArray()
        val fmt = SimpleDateFormat("yyyy/MM/dd • hh:mm:ss a", Locale.US)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val projection = arrayOf(
                MediaStore.Audio.Media._ID,
                MediaStore.Audio.Media.DISPLAY_NAME,
                MediaStore.Audio.Media.SIZE,
                MediaStore.Audio.Media.DATE_ADDED
            )
            contentResolver.query
