package com.example.musicplayer

import android.Manifest
import android.content.ContentUris
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

data class Song(val id: Long, val title: String, val artist: String, val uri: Uri)

class MainActivity : AppCompatActivity() {

    private var mediaPlayer: MediaPlayer? = null
    private val songList = mutableListOf<Song>()
    private var currentSongIndex = -1
    private var isPrepared = false
    private var isSeeking = false

    private lateinit var adapter: SongAdapter
    private lateinit var recyclerView: RecyclerView
    private lateinit var tvSpeed: TextView
    private lateinit var tvNowPlaying: TextView
    private lateinit var tvEmpty: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var btnPlayPause: Button

    private var currentSpeed = 0f
    private var lastVolumeTier = -1
    private var locationListener: LocationListener? = null
    private var locationManager: LocationManager? = null

    private val handler = Handler(Looper.getMainLooper())
    private val updateSeekBarRunnable = object : Runnable {
        override fun run() {
            try {
                val mp = mediaPlayer
                if (mp != null && isPrepared && mp.isPlaying && !isSeeking) {
                    seekBar.max = mp.duration
                    seekBar.progress = mp.currentPosition
                }
            } catch (_: Exception) {
                // جلوگیری از کرش در صورت تغییر وضعیت ناگهانی MediaPlayer
            }
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setupCrashLogger()

        try {
            setContentView(R.layout.activity_main)
            showLastCrashIfAny()
            initViews()
            initMediaPlayer()
            setupListeners()

            if (hasAudioPermission()) {
                loadSongs()
                adapter.notifyDataSetChanged()
            }
            updateEmptyState()

            if (hasLocationPermission()) {
                startLocationUpdates()
            }

            requestAllPermissions()
            handler.post(updateSeekBarRunnable)
        } catch (e: Throwable) {
            showFatalErrorOnScreen(e)
        }
    }

    private fun initViews() {
        recyclerView = findViewById(R.id.recyclerView)
        tvSpeed = findViewById(R.id.tvSpeed)
        tvNowPlaying = findViewById(R.id.tvNowPlaying)
        tvEmpty = findViewById(R.id.tvEmpty)
        seekBar = findViewById(R.id.seekBar)
        btnPlayPause = findViewById(R.id.btnPlayPause)

        recyclerView.layoutManager = LinearLayoutManager(this)
        adapter = SongAdapter(songList) { _, index -> playSong(index) }
        recyclerView.adapter = adapter
    }

    private fun initMediaPlayer() {
        mediaPlayer = MediaPlayer().apply {
            setOnPreparedListener { mp ->
                isPrepared = true
                mp.start()
                seekBar.max = mp.duration
                seekBar.progress = 0
                btnPlayPause.text = "توقف"
            }
            setOnCompletionListener {
                isPrepared = false
                if (currentSongIndex < songList.size - 1) {
                    playNext()
                } else {
                    btnPlayPause.text = "پخش"
                    seekBar.progress = 0
                }
            }
            setOnErrorListener { mp, _, _ ->
                isPrepared = false
                try {
                    mp.reset()
                } catch (_: Exception) {
                }
                btnPlayPause.text = "پخش"
                Toast.makeText(this@MainActivity, "خطا در پخش فایل صوتی", Toast.LENGTH_SHORT).show()
                true
            }
        }
    }

    private fun setupListeners() {
        val btnNext = findViewById<Button>(R.id.btnNext)
        val btnPrev = findViewById<Button>(R.id.btnPrev)

        btnPlayPause.setOnClickListener {
            val mp = mediaPlayer ?: return@setOnClickListener
            try {
                if (isPrepared && mp.isPlaying) {
                    mp.pause()
                    btnPlayPause.text = "پخش"
                } else if (isPrepared && currentSongIndex != -1) {
                    mp.start()
                    btnPlayPause.text = "توقف"
                } else if (songList.isNotEmpty()) {
                    val indexToPlay = if (currentSongIndex in songList.indices) currentSongIndex else 0
                    playSong(indexToPlay)
                }
            } catch (_: IllegalStateException) {
                Toast.makeText(this, "پخش‌کننده آماده نیست", Toast.LENGTH_SHORT).show()
            }
        }

        btnNext.setOnClickListener { playNext() }
        btnPrev.setOnClickListener { playPrevious() }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && isPrepared) {
                    try {
                        mediaPlayer?.seekTo(progress)
                    } catch (_: IllegalStateException) {
                    }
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

    private fun updateEmptyState() {
        if (songList.isEmpty()) {
            recyclerView.visibility = View.GONE
            tvEmpty.visibility = View.VISIBLE
        } else {
            recyclerView.visibility = View.VISIBLE
            tvEmpty.visibility = View.GONE
        }
    }

    private fun loadSongs() {
        if (!hasAudioPermission()) return

        songList.clear()
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST
        )
        try {
            contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                "${MediaStore.Audio.Media.IS_MUSIC} != 0",
                null,
                "${MediaStore.Audio.Media.TITLE} ASC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndex(MediaStore.Audio.Media._ID)
                val titleCol = cursor.getColumnIndex(MediaStore.Audio.Media.TITLE)
                val artistCol = cursor.getColumnIndex(MediaStore.Audio.Media.ARTIST)

                if (idCol < 0 || titleCol < 0 || artistCol < 0) return

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val title = cursor.getString(titleCol) ?: "ناشناس"
                    val artist = cursor.getString(artistCol) ?: "ناشناس"
                    val contentUri = ContentUris.withAppendedId(
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                        id
                    )
                    songList.add(Song(id, title, artist, contentUri))
                }
            }
        } catch (e: Exception) {
            Toast.makeText(this, "خطا در خواندن فایل‌های صوتی", Toast.LENGTH_SHORT).show()
        }
    }

    private fun playSong(index: Int) {
        if (index !in songList.indices) return
        currentSongIndex = index
        val song = songList[index]

        try {
            isPrepared = false
            seekBar.progress = 0
            btnPlayPause.text = "پخش"
            tvNowPlaying.text = "در حال پخش: ${song.title}"

            if (mediaPlayer == null) {
                initMediaPlayer()
            }

            mediaPlayer?.apply {
                reset()
                setDataSource(applicationContext, song.uri)
                prepareAsync()
            }
        } catch (e: Exception) {
            isPrepared = false
            Toast.makeText(this, "خطا در پخش فایل", Toast.LENGTH_SHORT).show()
        }
    }

    private fun playNext() {
        if (currentSongIndex < songList.size - 1) {
            playSong(currentSongIndex + 1)
        }
    }

    private fun playPrevious() {
        if (currentSongIndex > 0) {
            playSong(currentSongIndex - 1)
        }
    }

    private fun adjustVolumeBasedOnSpeed() {
        val tier = when {
            currentSpeed < 20f -> 0
            currentSpeed < 40f -> 1
            currentSpeed < 60f -> 2
            currentSpeed < 80f -> 3
            else -> 4
        }
        // فقط زمانی که بازه سرعت تغییر کرد صدا را تنظیم کن تا تنظیم دستی کاربر هر ۲ ثانیه به هم نریزد
        if (tier == lastVolumeTier) return
        lastVolumeTier = tier

        try {
            val audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
            val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val factor = when (tier) {
                0 -> 0.4f
                1 -> 0.55f
                2 -> 0.7f
                3 -> 0.85f
                else -> 1.0f
            }
            val targetVolume = (factor * maxVolume).toInt().coerceIn(0, maxVolume)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVolume, 0)
        } catch (_: Exception) {
        }
    }

    private fun hasAudioPermission(): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun hasLocationPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestAllPermissions() {
        val permissions = mutableListOf<String>()
        if (!hasAudioPermission()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                permissions.add(Manifest.permission.READ_MEDIA_AUDIO)
            } else {
                permissions.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }
        if (!hasLocationPermission()) {
            permissions.add(Manifest.permission.ACCESS_FINE_LOCATION)
            permissions.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }

        if (permissions.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, permissions.toTypedArray(), REQUEST_PERMISSIONS_CODE)
        }
    }

    private fun startLocationUpdates() {
        if (!hasLocationPermission() || locationListener != null) return

        try {
            locationManager = getSystemService(LOCATION_SERVICE) as? LocationManager
            val lm = locationManager ?: return

            if (lm.getProvider(LocationManager.GPS_PROVIDER) == null) {
                Toast.makeText(this, "سنسور GPS در این دستگاه موجود نیست", Toast.LENGTH_SHORT).show()
                return
            }

            locationListener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    if (location.hasSpeed()) {
                        currentSpeed = location.speed * 3.6f
                        tvSpeed.text = "سرعت: ${currentSpeed.toInt()} km/h"
                        adjustVolumeBasedOnSpeed()
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                override fun onProviderEnabled(provider: String) {}
                override fun onProviderDisabled(provider: String) {}
            }

            lm.requestLocationUpdates(
                LocationManager.GPS_PROVIDER,
                2000L,
                0f,
                locationListener!!
            )
        } catch (_: SecurityException) {
            Toast.makeText(this, "دسترسی به GPS داده نشده است", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            Toast.makeText(this, "GPS فعال نیست", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_PERMISSIONS_CODE) {
            if (hasLocationPermission()) {
                startLocationUpdates()
            }
            if (hasAudioPermission() && songList.isEmpty()) {
                loadSongs()
                adapter.notifyDataSetChanged()
                updateEmptyState()
            }
        }
    }

    // --- سیستم ثبت خطای کرش برای دیباگ بدون کامپیوتر ---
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
        handler.removeCallbacks(updateSeekBarRunnable)
        locationListener?.let { listener ->
            try {
                locationManager?.removeUpdates(listener)
            } catch (_: Exception) {
            }
        }
        locationListener = null
        isPrepared = false
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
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
        holder.itemView.setOnClickListener { onClick(song, position) }
    }

    override fun getItemCount(): Int = songs.size
}
