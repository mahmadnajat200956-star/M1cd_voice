package com.example.autorecorder

import android.app.*
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import kotlin.concurrent.thread
import kotlin.math.log10
import kotlin.math.sqrt

class RecordingService : Service() {
    companion object {
        const val ACTION_STOP = "com.example.autorecorder.STOP"
        const val CHANNEL_ID = "recorder_fg"
        const val NOTIF_ID = 1001
    }

    @Volatile private var running = false
    private var worker: Thread? = null
    private var outputDir: File? = null
    private var wakeLock: PowerManager.WakeLock? = null

    // إعدادات كشف الصوت
    private val thresholdDb = -45.0
    private val silenceMs = 2000L
    private val confirmMs = 150L

    override fun onCreate() {
        super.onCreate()
        outputDir = File(filesDir, "recordings").apply { mkdirs() }
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!running) {
            running = true
            startForeground(NOTIF_ID, buildNotification())
            acquireWakeLock()
            worker = thread(name = "rec-worker") { loop() }
        }
        return START_STICKY
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "autorecorder:wl")
            wakeLock?.acquire(10 * 60 * 60 * 1000L)
        } catch (_: Exception) {}
    }

    private fun loop() {
        val sampleRate = 44100
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val bufSize = maxOf(minBuf * 2, 8192)

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.MIC, sampleRate,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            stopSelf(); return
        }
        recorder.startRecording()
        val buf = ShortArray(bufSize / 2)

        var encoder: AacEncoder? = null
        var aboveStart = 0L
        var belowStart = 0L

        try {
            while (running) {
                val n = recorder.read(buf, 0, buf.size)
                if (n <= 0) continue

                val db = calcDb(buf, n)
                val now = System.currentTimeMillis()

                if (db > thresholdDb) {
                    belowStart = 0L
                    if (encoder == null) {
                        if (aboveStart == 0L) aboveStart = now
                        else if (now - aboveStart >= confirmMs) {
                            val file = File(outputDir, makeName(now))
                            encoder = AacEncoder(file, sampleRate)
                            aboveStart = 0L
                        }
                    }
                } else {
                    aboveStart = 0L
                    if (encoder != null) {
                        if (belowStart == 0L) belowStart = now
                        else if (now - belowStart >= silenceMs) {
                            encoder.finish()
                            encoder = null
                            belowStart = 0L
                        }
                    }
                }

                encoder?.encode(buf, n)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        } finally {
            try { recorder.stop() } catch (_: Exception) {}
            try { recorder.release() } catch (_: Exception) {}
            try { encoder?.finish() } catch (_: Exception) {}
        }
    }

    private fun calcDb(buf: ShortArray, n: Int): Double {
        var sum = 0.0
        for (i in 0 until n) {
            val s = buf[i] / 32768.0
            sum += s * s
        }
        val rms = sqrt(sum / n)
        return 20.0 * log10(rms + 1e-12)
    }

    private fun makeName(ts: Long): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US)
        return "rec_${sdf.format(Date(ts))}.mp4"
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID, "Auto Voice Recorder",
                NotificationManager.IMPORTANCE_LOW
            )
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("مسجل الصوت يعمل")
            .setContentText("يستمع لأي صوت في الغرفة...")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        running = false
        try { worker?.join(3000) } catch (_: Exception) {}
        try { wakeLock?.release() } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
