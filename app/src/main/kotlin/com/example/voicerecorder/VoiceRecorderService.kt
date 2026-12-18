package com.example.voicerecorder

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.provider.MediaStore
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
        const val EXTRA_THRESHOLD = "EXTRA_THRESHOLD"
        const val EXTRA_SILENCE_MS = "EXTRA_SILENCE_MS"
        const val ACTION_STATUS = "com.example.voicerecorder.STATUS"
    }

    private val handler = Handler(Looper.getMainLooper())
    private var recorder: MediaRecorder? = null
    private var pfd: ParcelFileDescriptor? = null
    private var currentFallbackFile: File? = null
    private var isRunning = false
    private var isRecordingClip = false
    private var lastVoiceTime = 0L
    private var voiceThreshold = 1400
    private var silenceTimeoutMs = 2000L
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopAll()
            broadcastStatus("في وضع الاستعداد", false)
            stopSelf()
            return START_NOT_STICKY
        }

        voiceThreshold = intent?.getIntExtra(EXTRA_THRESHOLD, 1400) ?: 1400
        silenceTimeoutMs = intent?.getLongExtra(EXTRA_SILENCE_MS, 2000L) ?: 2000L

        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification("جاري مراقبة الصوت في الغرفة..."))

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            updateNotification("خطأ: صلاحية الميكروفون غير ممنوحة")
            broadcastStatus("تم رفض إذن الميكروفون", false)
            stopSelf()
            return START_NOT_STICKY
        }

        acquireWakeLock()
        if (!isRunning) {
            isRunning = true
            startClipRecording()
            handler.post(monitorLoop)
        }
        broadcastStatus("يراقب الصوت (خلفية)", true)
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

    private val monitorLoop = object : Runnable {
        override fun run() {
            if (!isRunning) return
            val amplitude = try {
                recorder?.maxAmplitude ?: 0
            } catch (_: Exception) {
                0
            }
            val now = System.currentTimeMillis()
            if (amplitude >= voiceThreshold) {
                lastVoiceTime = now
                if (!isRecordingClip) {
                    startClipRecording()
                }
            } else if (isRecordingClip && lastVoiceTime > 0L && (now - lastVoiceTime) >= silenceTimeoutMs) {
                finalizeCurrentClip()
            }
            handler.postDelayed(this, 250L)
        }
    }

    private fun startClipRecording() {
        releaseRecorderOnly()
        val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
        val fileName = "REC_$stamp.mp4"

        try {
            val mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(this)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }

            mr.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioSamplingRate(44100)
                setAudioEncodingBitRate(128000)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Audio.Media.DISPLAY_NAME, fileName)
                        put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4")
                        put(
                            MediaStore.Audio.Media.RELATIVE_PATH,
                            "${Environment.DIRECTORY_MUSIC}/SmartVoiceRecorder"
                        )
                        put(MediaStore.Audio.Media.IS_PENDING, 1)
                    }
                    val uri = contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                        ?: throw IllegalStateException("تعذر إنشاء ملف في MediaStore")
                    pfd = contentResolver.openFileDescriptor(uri, "w")
                        ?: throw IllegalStateException("تعذر فتح واصف الملف")
                    setOutputFile(pfd!!.fileDescriptor)
                    currentFallbackFile = null
                    tagUri(uri, values)
                } else {
                    val dir = File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
                        "SmartVoiceRecorder"
                    ).apply { mkdirs() }
                    val outFile = File(dir, fileName)
                    setOutputFile(outFile.absolutePath)
                    currentFallbackFile = outFile
                }

                prepare()
                start()
            }

            recorder = mr
            isRecordingClip = true
            lastVoiceTime = System.currentTimeMillis()
            updateNotification("يسجل الآن: $fileName")
        } catch (e: Exception) {
            isRecordingClip = false
            releaseRecorderOnly()
            updateNotification("خطأ تسجيل: ${e.message ?: "فشل الميكروفون"}")
        }
    }

    private var pendingUri: android.net.Uri? = null
    private var pendingValues: ContentValues? = null

    private fun tagUri(uri: android.net.Uri, values: ContentValues) {
        pendingUri = uri
        pendingValues = values
    }

    private fun finalizeCurrentClip() {
        releaseRecorderOnly()
        isRecordingClip = false

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pendingUri != null) {
            try {
                val doneValues = ContentValues().apply {
                    put(MediaStore.Audio.Media.IS_PENDING, 0)
                }
                contentResolver.update(pendingUri!!, doneValues, null, null)
            } catch (_: Exception) {
            }
            pendingUri = null
            pendingValues = null
        }
        updateNotification("بانتظار صوت... (تم الحفظ في Music)")
    }

    private fun releaseRecorderOnly() {
        try {
            recorder?.stop()
        } catch (_: Exception) {
        }
        try {
            recorder?.release()
        } catch (_: Exception) {
        }
        recorder = null
        try {
            pfd?.close()
        } catch (_: Exception) {
        }
        pfd = null
    }

    private fun stopAll() {
        isRunning = false
        handler.removeCallbacks(monitorLoop)
        finalizeCurrentClip()
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun broadcastStatus(text: String, active: Boolean) {
        val intent = Intent(ACTION_STATUS).apply {
            setPackage(packageName)
            putExtra("status", text)
            putExtra("active", active)
        }
        sendBroadcast(intent)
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
