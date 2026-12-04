package com.example.musicplayer

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

class MainActivity : AppCompatActivity(), MusicService.ServiceListener {

    private var musicService: MusicService? = null
    private var isBound = false
    private var isSeeking = false

    private val displayedSongs = mutableListOf<Song>()
    private lateinit var adapter: SongAdapter

    private lateinit var recyclerView: RecyclerView
    private lateinit var tvSpeed: TextView
    private lateinit var tvVolumeInfo: TextView
    private lateinit var tvNowPlaying: TextView
    private lateinit var tvEmpty: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var btnPlayPause: Button
    private lateinit var switchAutoVolume: SwitchCompat

    private val folderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: SecurityException) {
            }
            musicService?.addFolderTreeUri(uri)
            Toast.makeText(this, "پوشه / فلش اضافه شد", Toast.LENGTH_SHORT).show()
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as MusicService.LocalBinder
            musicService = binder.getService()
            isBound = true
            switchAutoVolume.isChecked = musicService?.autoVolumeEnabled ?: true
            musicService?.setListener(this@MainActivity)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            isBound = false
            musicService = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupCrashLogger()

        try {
            setContentView(R.layout.activity_main)
            showLastCrashIfAny()
            initViews()
            setupListeners()
            requestAllPermissions()
            startAndBindMusicService()
        } catch (e: Throwable) {
            showFatalErrorOnScreen(e)
        }
    }

    private fun initViews() {
        recyclerView = findViewById(R.id.recyclerView)
        tvSpeed = findViewById(R.id.tvSpeed)
        tvVolumeInfo = findViewById(R.id.tvVolumeInfo)
        tvNowPlaying = findViewById(R.id.tvNowPlaying)
        tvEmpty = findViewById(R.id.tvEmpty)
        seekBar = findViewById(R.id.seekBar)
        btnPlayPause = findViewById(R.id.btnPlayPause)
        switchAutoVolume = findViewById(R.id.switchAutoVolume)

        recyclerView.layoutManager = LinearLayoutManager(this)
        adapter = SongAdapter(displayedSongs) { _, index ->
            musicService?.playSong(index)
        }
        recyclerView.adapter = adapter
    }

    private fun setupListeners() {
        val btnNext = findViewById<Button>(R.id.btnNext)
        val btnPrev = findViewById<Button>(R.id.btnPrev)
        val btnPickFolder = findViewById<Button>(R.id.btnPickFolder)

        btnPlayPause.setOnClickListener { musicService?.togglePlayPause() }
        btnNext.setOnClickListener { musicService?.playNext() }
        btnPrev.setOnClickListener { musicService?.playPrevious() }
        btnPickFolder.setOnClickListener { folderPickerLauncher.launch(null) }

        switchAutoVolume.setOnCheckedChangeListener { _, isChecked ->
            musicService?.setAutoVolume(isChecked)
        }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    musicService?.seekTo(progress)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isSeeking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isSeeking = false
            }
        })
    }

    private fun startAndBindMusicService() {
        val intent = Intent(this, MusicService::class.java)
        ContextCompat.startForegroundService(this, intent)
        bindService(intent, serviceConnection, BIND_AUTO_CREATE)
    }

    override fun onSongsUpdated(songs: List<Song>) {
        displayedSongs.clear()
        displayedSongs.addAll(songs)
        adapter.notifyDataSetChanged()
        if (displayedSongs.isEmpty()) {
            recyclerView.visibility = View.GONE
            tvEmpty.visibility = View.VISIBLE
        } else {
            recyclerView.visibility = View.VISIBLE
            tvEmpty.visibility = View.GONE
        }
    }

    override fun onPlaybackStateChanged(isPlaying: Boolean, songTitle: String, currentIndex: Int) {
        btnPlayPause.text = if (isPlaying) "توقف" else "پخش"
        tvNowPlaying.text = "در حال پخش: $songTitle"
        adapter.setActiveIndex(currentIndex)
    }

    override fun onProgressChanged(position: Int, duration: Int) {
        if (!isSeeking) {
            seekBar.max = duration
            seekBar.progress = position
        }
    }

    override fun onSpeedChanged(speedKmh: Float, volumePercent: Int) {
        tvSpeed.text = "سرعت: ${speedKmh.toInt()} km/h"
        tvVolumeInfo.text = "سطح ولوم خودکار: $volumePercent%"
    }

    override fun onStatusMessage(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun requestAllPermissions() {
        val permissions = mutableListOf<String>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                permissions.add(Manifest.permission.READ_MEDIA_AUDIO)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                permissions.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                permissions.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.ACCESS_FINE_LOCATION)
            permissions.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }

        if (permissions.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, permissions.toTypedArray(), REQUEST_PERMISSIONS_CODE)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_PERMISSIONS_CODE) {
            musicService?.onPermissionsGranted()
        }
    }

    private fun setupCrashLogger() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val trace = Log.getStackTraceString(throwable)
                getSharedPreferences(PREFS_CRASH, MODE_PRIVATE)
                    .edit()
                    .putString(KEY_LAST_CRASH, trace)
                    .commit()
            } catch (_: Exception) {
            }
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    private fun showLastCrashIfAny() {
        val prefs = getSharedPreferences(PREFS_CRASH, MODE_PRIVATE)
        val lastCrash = prefs.getString(KEY_LAST_CRASH, null) ?: return
        prefs.edit().remove(KEY_LAST_CRASH).apply()

        AlertDialog.Builder(this)
            .setTitle("گزارش کرش قبلی")
            .setMessage(lastCrash)
            .setPositiveButton("بستن", null)
            .show()
    }

    private fun showFatalErrorOnScreen(error: Throwable) {
        val tv = TextView(this).apply {
            text = "خطا هنگام اجرای برنامه:\n\n${Log.getStackTraceString(error)}"
            setTextIsSelectable(true)
            setPadding(32, 64, 32, 32)
        }
        setContentView(ScrollView(this).apply { addView(tv) })
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isBound) {
            musicService?.setListener(null)
            unbindService(serviceConnection)
            isBound = false
        }
    }

    companion object {
        private const val REQUEST_PERMISSIONS_CODE = 100
        private const val PREFS_CRASH = "app_crash_prefs"
        private const val KEY_LAST_CRASH = "last_crash_trace"
    }
}

class SongAdapter(
    private val songs: List<Song>,
    private val onClick: (Song, Int) -> Unit
) : RecyclerView.Adapter<SongAdapter.ViewHolder>() {

    private var activeIndex = -1

    fun setActiveIndex(index: Int) {
        if (activeIndex == index) return
        val old = activeIndex
        activeIndex = index
        if (old in songs.indices) notifyItemChanged(old)
        if (activeIndex in songs.indices) notifyItemChanged(activeIndex)
    }

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val title: TextView = view.findViewById(android.R.id.text1)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(android.R.layout.simple_list_item_1, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val song = songs[position]
        holder.title.text = "${song.title} - ${song.artist}"
        holder.title.setTextColor(
            if (position == activeIndex) Color.parseColor("#4FC3F7") else Color.WHITE
        )
        holder.itemView.setOnClickListener { onClick(song, position) }
    }

    override fun getItemCount(): Int = songs.size
}
