package com.example.voicerecorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class VoiceRecorderService : Service() {

    companion object {
        const val CHANNEL_ID = "voice_recorder_channel"
        const val NOTIF_ID = 101
        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"
        const val VOICE_THRESHOLD = 3500
        const val SILENCE_TIMEOUT_MS = 2500L
    }

    private val handler = Handler(Looper.getMainLooper())
    private var monitorRecorder: MediaRecorder? = null
    private var fileRecorder: MediaRecorder? = null
    private var isMonitoring = false
    private var isRecordingFile = false
    private var lastVoiceTime = 0L
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopAll()
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                createNotificationChannel()
                startForeground(NOTIF_ID, buildNotification("جاري مراقبة الصوت في الغرفة..."))
                acquireWakeLock()
                startMonitoring()
            }
        }
        return START_STICKY
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "SmartVoiceRecorder::MicWakeLock"
        ).apply {
            acquire(12 * 60 * 60 * 1000L)
        }
    }

    private fun startMonitoring() {
        if (isMonitoring) return
        val tempFile = File(cacheDir, "monitor_dummy.mp4")
        monitorRecorder = createRecorder(tempFile).apply {
            prepare()
            start()
        }
        isMonitoring = true
        handler.post(monitorLoop)
    }

    private val monitorLoop = object : Runnable {
        override fun run() {
            if (!isMonitoring) return
            val amplitude = try {
                monitorRecorder?.maxAmplitude ?: 0
            } catch (_: Exception) {
                0
            }

            val now = System.currentTimeMillis()
            if (amplitude >= VOICE_THRESHOLD) {
                lastVoiceTime = now
                if (!isRecordingFile) {
                    startSavingClip()
                }
            } else if (isRecordingFile && (now - lastVoiceTime) >= SILENCE_TIMEOUT_MS) {
                stopSavingClip()
            }

            handler.postDelayed(this, 200L)
        }
    }

    private fun startSavingClip() {
        val dir = File(getExternalFilesDir(null), "Recordings").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
        val outFile = File(dir, "REC_$stamp.mp4")

        fileRecorder = createRecorder(outFile).apply {
            prepare()
            start()
        }
        isRecordingFile = true
        updateNotification("يسجل الآن: $stamp.mp4")
    }

    private fun stopSavingClip() {
        try {
            fileRecorder?.apply {
                stop()
                release()
            }
        } catch (_: Exception) {
        } finally {
            fileRecorder = null
            isRecordingFile = false
            updateNotification("بانتظار صوت... (تم الحفظ)")
        }
    }

    private fun createRecorder(outputFile: File): MediaRecorder {
        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(this)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        return recorder.apply {
            setAudioSource(MediaRecorder.AudioSource.MIC)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            setAudioSamplingRate(44100)
            setAudioEncodingBitRate(128000)
            setOutputFile(outputFile.absolutePath)
        }
    }

    private fun stopAll() {
        isMonitoring = false
        handler.removeCallbacks(monitorLoop)
        stopSavingClip()
        try {
            monitorRecorder?.apply {
                stop()
                release()
            }
        } catch (_: Exception) {
        } finally {
            monitorRecorder = null
        }
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "مراقبة وتسجيل الصوت",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("مسجل الصوت الذكي")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIF_ID, buildNotification(text))
    }

    override fun onDestroy() {
        stopAll()
        super.onDestroy()
    }
}
