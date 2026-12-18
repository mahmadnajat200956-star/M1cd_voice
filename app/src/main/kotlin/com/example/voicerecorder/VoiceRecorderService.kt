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
import android.net.Uri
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
        const val ACTION_RECORDING_SAVED = "com.example.voicerecorder.SAVED"
    }

    private val handler = Handler(Looper.getMainLooper())
    private var recorder: MediaRecorder? = null
    private var pfd: ParcelFileDescriptor? = null
    private var pendingUri: Uri? = null
    private var currentFallbackFile: File? = null

    private var isMonitoring = false
    private var isRecordingClip = false
    private var lastVoiceTime = 0L
    private var clipStartTime = 0L
    private var savedCount = 0

    private var voiceThreshold = 1200
    private var silenceTimeoutMs = 2000L
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopMonitoring()
            broadcastStatus("في وضع الاستعداد", false, 0)
            stopSelf()
            return START_NOT_STICKY
        }

        voiceThreshold = (intent?.getIntExtra(EXTRA_THRESHOLD, 1200) ?: 1200).coerceAtLeast(300)
        silenceTimeoutMs = (intent?.getLongExtra(EXTRA_SILENCE_MS, 2000L) ?: 2000L).coerceAtLeast(800L)

        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification("يراقب الغرفة... بانتظار صوت"))

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            updateNotification("خطأ: صلاحية الميكروفون غير ممنوحة")
            broadcastStatus("تم رفض إذن الميكروفون", false, savedCount)
            stopSelf()
            return START_NOT_STICKY
        }

        acquireWakeLock()

        if (!isMonitoring) {
            isMonitoring = true
            handler.removeCallbacks(monitorLoop)
            handler.post(monitorLoop)
        }

        broadcastStatus("يراقب الغرفة (خلفية)", true, savedCount)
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
            if (!isMonitoring) return

            val amplitude = try {
                if (isRecordingClip) recorder?.maxAmplitude ?: 0 else sampleAmbientNoise()
            } catch (_: Exception) {
                0
            }

            val now = System.currentTimeMillis()
            val voiceDetected = amplitude >= voiceThreshold

            if (voiceDetected) {
                lastVoiceTime = now
                if (!isRecordingClip) {
                    startNewClip(now)
                }
            } else if (isRecordingClip) {
                val silentFor = now - lastVoiceTime
                val clipDuration = now - clipStartTime
                if (silentFor >= silenceTimeoutMs && clipDuration >= 900L) {
                    finalizeClip()
                }
            }

            handler.postDelayed(this, 180L)
        }
    }

    private fun sampleAmbientNoise(): Int {
        // قياس سريع لمستوى الصوت عند عدم التسجيل باستخدام ملف مؤقت يُحذف فوراً
        val tempFile = File(cacheDir, "probe.3gp")
        var probe: MediaRecorder? = null
        return try {
            probe = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(this)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            probe.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.THREE_GPP)
                setAudioEncoder(MediaRecorder.AudioEncoder.AMR_NB)
                setOutputFile(tempFile.absolutePath)
                prepare()
                start()
            }
            Thread.sleep(110L)
            val amp = try {
                probe.maxAmplitude
            } catch (_: Exception) {
                0
            }
            amp
        } catch (_: Exception) {
            0
        } finally {
            try { probe?.stop() } catch (_: Exception) {}
            try { probe?.release() } catch (_: Exception) {}
            try { tempFile.delete() } catch (_: Exception) {}
        }
    }

    private fun startNewClip(now: Long) {
        releaseRecorderOnly(discard = true)

        val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date(now))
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
                    val descriptor = contentResolver.openFileDescriptor(uri, "w")
                        ?: throw IllegalStateException("تعذر فتح الملف للكتابة")
                    pendingUri = uri
                    pfd = descriptor
                    currentFallbackFile = null
                    setOutputFile(descriptor.fileDescriptor)
                } else {
                    val dir = File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
                        "SmartVoiceRecorder"
                    ).apply { mkdirs() }
                    val outFile = File(dir, fileName)
                    pendingUri = null
                    pfd = null
                    currentFallbackFile = outFile
                    setOutputFile(outFile.absolutePath)
                }

                prepare()
                start()
            }

            recorder = mr
            isRecordingClip = true
            clipStartTime = now
            lastVoiceTime = now
            updateNotification("يسجّل مقطعاً جديداً: $fileName")
            broadcastStatus("يسجّل الآن ($fileName)", true, savedCount)
        } catch (e: Exception) {
            isRecordingClip = false
            releaseRecorderOnly(discard = true)
            updateNotification("خطأ تسجيل: ${e.message ?: "الميكروفون مشغول"}")
        }
    }

    private fun finalizeClip() {
        releaseRecorderOnly(discard = false)
        isRecordingClip = false

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pendingUri != null) {
            try {
                val done = ContentValues().apply {
                    put(MediaStore.Audio.Media.IS_PENDING, 0)
                }
                contentResolver.update(pendingUri!!, done, null, null)
                savedCount++
                sendBroadcast(Intent(ACTION_RECORDING_SAVED).apply { setPackage(packageName) })
            } catch (_: Exception) {
            }
        } else if (currentFallbackFile != null && currentFallbackFile!!.exists() && currentFallbackFile!!.length() > 512) {
            savedCount++
            sendBroadcast(Intent(ACTION_RECORDING_SAVED).apply { setPackage(packageName) })
        }

        pendingUri = null
        currentFallbackFile = null
        updateNotification("تم الحفظ ($savedCount) • بانتظار الصوت التالي")
        broadcastStatus("يراقب الغرفة • محفوظ: $savedCount", true, savedCount)
    }

    private fun releaseRecorderOnly(discard: Boolean) {
        try { recorder?.stop() } catch (_: Exception) {}
        try { recorder?.release() } catch (_: Exception) {}
        recorder = null

        try { pfd?.close() } catch (_: Exception) {}
        pfd = null

        if (discard) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pendingUri != null) {
                try { contentResolver.delete(pendingUri!!, null, null) } catch (_: Exception) {}
            } else {
                try { currentFallbackFile?.delete() } catch (_: Exception) {}
            }
            pendingUri = null
            currentFallbackFile = null
        }
    }

    private fun stopMonitoring() {
        isMonitoring = false
        handler.removeCallbacks(monitorLoop)
        if (isRecordingClip) {
            finalizeClip()
        } else {
            releaseRecorderOnly(discard = true)
        }
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun broadcastStatus(text: String, active: Boolean, count: Int) {
        sendBroadcast(Intent(ACTION_STATUS).apply {
            setPackage(packageName)
            putExtra("status", text)
            putExtra("active", active)
            putExtra("count", count)
        })
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "مراقبة وتسجيل الصوت",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("مسجل الصوت الذكي")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_voice_badge)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }

    override fun onDestroy() {
        stopMonitoring()
        super.onDestroy()
    }
}
