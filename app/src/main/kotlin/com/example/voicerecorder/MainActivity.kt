package com.example.voicerecorder

import android.Manifest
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
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class RecordingItem(
    val id: Long,
    val name: String,
    val dateLabel: String,
    val uri: Uri,
    val sizeKb: Long
)

class MainActivity : AppCompatActivity() {

    private lateinit var statusBadge: TextView
    private lateinit var countBadge: TextView
    private lateinit var toggleBtn: Button
    private lateinit var thresholdSeek: SeekBar
    private lateinit var silenceSeek: SeekBar
    private lateinit var thresholdValue: TextView
    private lateinit var silenceValue: TextView
    private lateinit var recycler: RecyclerView
    private lateinit var emptyView: TextView

    private var isMonitoring = false
    private var mediaPlayer: MediaPlayer? = null
    private var playingId: Long? = null
    private val items = mutableListOf<RecordingItem>()
    private lateinit var adapter: RecordingsAdapter

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants[Manifest.permission.RECORD_AUDIO] == true) {
            startRecorderService()
        } else {
            statusBadge.text = "تم رفض إذن الميكروفون"
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                VoiceRecorderService.ACTION_STATUS -> {
                    val text = intent.getStringExtra("status") ?: return
                    val active = intent.getBooleanExtra("active", false)
                    isMonitoring = active
                    statusBadge.text = text
                    toggleBtn.text = if (active) "إيقاف المراقبة" else "بدء المراقبة"
                }
                VoiceRecorderService.ACTION_RECORDING_SAVED -> {
                    loadRecordings()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusBadge = findViewById(R.id.statusBadge)
        countBadge = findViewById(R.id.countBadge)
        toggleBtn = findViewById(R.id.toggleBtn)
        thresholdSeek = findViewById(R.id.thresholdSeek)
        silenceSeek = findViewById(R.id.silenceSeek)
        thresholdValue = findViewById(R.id.thresholdValue)
        silenceValue = findViewById(R.id.silenceValue)
        recycler = findViewById(R.id.recordingsRecycler)
        emptyView = findViewById(R.id.emptyView)

        thresholdSeek.max = 7000
        thresholdSeek.progress = 1200
        thresholdValue.text = "1200"

        silenceSeek.max = 5000
        silenceSeek.progress = 2000
        silenceValue.text = "2.0 ث"

        thresholdSeek.setOnSeekBarChangeListener(simpleSeek { p ->
            thresholdValue.text = "${p.coerceAtLeast(300)}"
        })
        silenceSeek.setOnSeekBarChangeListener(simpleSeek { p ->
            val ms = p.coerceAtLeast(800)
            silenceValue.text = String.format(Locale.US, "%.1f ث", ms / 1000f)
        })

        adapter = RecordingsAdapter(
            onPlay = { togglePlay(it) },
            onShare = { shareRecording(it) },
            onDelete = { deleteRecording(it) }
        )
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter

        toggleBtn.setOnClickListener {
            if (isMonitoring) stopRecorderService() else ensurePermissionsAndStart()
        }

        findViewById<Button>(R.id.refreshBtn).setOnClickListener {
            loadRecordings()
        }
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
        loadRecordings()
    }

    override fun onPause() {
        super.onPause()
        try { unregisterReceiver(receiver) } catch (_: Exception) {}
    }

    override fun onDestroy() {
        stopPlayer()
        super.onDestroy()
    }

    private fun ensurePermissionsAndStart() {
        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
            needed.add(Manifest.permission.READ_MEDIA_AUDIO)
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
        val threshold = thresholdSeek.progress.coerceAtLeast(300)
        val silenceMs = silenceSeek.progress.coerceAtLeast(800).toLong()
        val intent = Intent(this, VoiceRecorderService::class.java).apply {
            action = VoiceRecorderService.ACTION_START
            putExtra(VoiceRecorderService.EXTRA_THRESHOLD, threshold)
            putExtra(VoiceRecorderService.EXTRA_SILENCE_MS, silenceMs)
        }
        ContextCompat.startForegroundService(this, intent)
        isMonitoring = true
        statusBadge.text = "يراقب الغرفة (خلفية)"
        toggleBtn.text = "إيقاف المراقبة"
    }

    private fun stopRecorderService() {
        val intent = Intent(this, VoiceRecorderService::class.java).apply {
            action = VoiceRecorderService.ACTION_STOP
        }
        startService(intent)
        isMonitoring = false
        statusBadge.text = "في وضع الاستعداد"
        toggleBtn.text = "بدء المراقبة"
        loadRecordings()
    }

    private fun formatDate(millis: Long): String {
        val fmt = SimpleDateFormat("yyyy/MM/dd • hh:mm:ss a", Locale.US)
        return fmt.format(Date(millis))
    }

    private fun loadRecordings() {
        items.clear()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val projection = arrayOf(
                MediaStore.Audio.Media._ID,
                MediaStore.Audio.Media.DISPLAY_NAME,
                MediaStore.Audio.Media.SIZE,
                MediaStore.Audio.Media.DATE_ADDED
            )
            val selection = "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?"
            val args = arrayOf("%SmartVoiceRecorder%")
            contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                args,
                "${MediaStore.Audio.Media.DATE_ADDED} DESC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val name = cursor.getString(nameCol)
                    val sizeKb = (cursor.getLong(sizeCol) / 1024).coerceAtLeast(1)
                    val dateMs = cursor.getLong(dateCol) * 1000L
                    val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                    items.add(RecordingItem(id, name, formatDate(dateMs), uri, sizeKb))
                }
            }
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
                "SmartVoiceRecorder"
            )
            dir.listFiles()?.sortedByDescending { it.lastModified() }?.forEach { file ->
                items.add(
                    RecordingItem(
                        file.lastModified(),
                        file.name,
                        formatDate(file.lastModified()),
                        Uri.fromFile(file),
                        (file.length() / 1024).coerceAtLeast(1)
                    )
                )
            }
        }

        countBadge.text = "${items.size}"
        emptyView.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        adapter.submit(items)
    }

    private fun togglePlay(item: RecordingItem) {
        if (playingId == item.id) {
            stopPlayer()
            adapter.setPlaying(null)
            return
        }
        stopPlayer()
        try {
            mediaPlayer = MediaPlayer().apply {
                setDataSource(this@MainActivity, item.uri)
                prepare()
                start()
                setOnCompletionListener {
                    stopPlayer()
                    adapter.setPlaying(null)
                }
            }
            playingId = item.id
            adapter.setPlaying(item.id)
        } catch (e: Exception) {
            Toast.makeText(this, "تعذر تشغيل الملف: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopPlayer() {
        try { mediaPlayer?.stop() } catch (_: Exception) {}
        try { mediaPlayer?.release() } catch (_: Exception) {}
        mediaPlayer = null
        playingId = null
    }

    private fun shareRecording(item: RecordingItem) {
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "audio/mp4"
            putExtra(Intent.EXTRA_STREAM, item.uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(shareIntent, "مشاركة التسجيل"))
    }

    private fun deleteRecording(item: RecordingItem) {
        if (playingId == item.id) stopPlayer()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                contentResolver.delete(item.uri, null, null)
            } else {
                File(item.uri.path ?: "").delete()
            }
            loadRecordings()
        } catch (e: Exception) {
            Toast.makeText(this, "تعذر الحذف: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun simpleSeek(onChanged: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) = onChanged(progress)
        override fun onStartTrackingTouch(seekBar: SeekBar?) {}
        override fun onStopTrackingTouch(seekBar: SeekBar?) {}
    }
}

class RecordingsAdapter(
    private val onPlay: (RecordingItem) -> Unit,
    private val onShare: (RecordingItem) -> Unit,
    private val onDelete: (RecordingItem) -> Unit
) : RecyclerView.Adapter<RecordingsAdapter.VH>() {

    private var data: List<RecordingItem> = emptyList()
    private var playingId: Long? = null

    fun submit(list: List<RecordingItem>) {
        data = list
        notifyDataSetChanged()
    }

    fun setPlaying(id: Long?) {
        playingId = id
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_recording, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = data[position]
        holder.name.text = item.name
        holder.meta.text = "${item.dateLabel} • ${item.sizeKb} KB"
        holder.playBtn.text = if (playingId == item.id) "إيقاف" else "تشغيل"
        holder.playBtn.setOnClickListener { onPlay(item) }
        holder.shareBtn.setOnClickListener { onShare(item) }
        holder.deleteBtn.setOnClickListener { onDelete(item) }
    }

    override fun getItemCount(): Int = data.size

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val name: TextView = view.findViewById(R.id.recName)
        val meta: TextView = view.findViewById(R.id.recMeta)
        val playBtn: Button = view.findViewById(R.id.playBtn)
        val shareBtn: Button = view.findViewById(R.id.shareBtn)
        val deleteBtn: Button = view.findViewById(R.id.deleteBtn)
    }
}
