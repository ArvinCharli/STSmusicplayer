package com.example.musicplayer

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

data class Song(val id: Long, val title: String, val artist: String, val uri: Uri)

class MusicService : Service() {

    interface ServiceListener {
        fun onSongsUpdated(songs: List<Song>)
        fun onPlaybackStateChanged(isPlaying: Boolean, songTitle: String, currentIndex: Int)
        fun onProgressChanged(position: Int, duration: Int)
        fun onSpeedChanged(speedKmh: Float, volumePercent: Int)
        fun onStatusMessage(message: String)
    }

    inner class LocalBinder : Binder() {
        fun getService(): MusicService = this@MusicService
    }

    private val binder = LocalBinder()
    private var listener: ServiceListener? = null

    private var mediaPlayer: MediaPlayer? = null
    private val songList = mutableListOf<Song>()
    private var currentSongIndex = -1
    private var isPrepared = false

    private var currentSpeed = 0f
    private val speedSamples = ArrayDeque<Float>()
    private var lastVolumeTier = -1
    private var currentVolumePercent = 40
    var autoVolumeEnabled = true
        private set

    private var locationManager: LocationManager? = null
    private var locationListener: LocationListener? = null

    private lateinit var audioManager: AudioManager
    private var audioFocusRequest: AudioFocusRequest? = null
    private var hasAudioFocus = false
    private var resumeOnFocusGain = false

    private val handler = Handler(Looper.getMainLooper())
    private val progressRunnable = object : Runnable {
        override fun run() {
            try {
                val mp = mediaPlayer
                if (mp != null && isPrepared && mp.isPlaying) {
                    listener?.onProgressChanged(mp.currentPosition, mp.duration)
                }
            } catch (_: Exception) {
            }
            handler.postDelayed(this, 500)
        }
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                pausePlayback(userInitiated = true)
            }
        }
    }

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
                try {
                    mediaPlayer?.setVolume(1.0f, 1.0f)
                    if (resumeOnFocusGain && isPrepared) {
                        mediaPlayer?.start()
                        resumeOnFocusGain = false
                        notifyPlaybackState()
                        updateNotification()
                    }
                } catch (_: Exception) {
                }
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                // تماس تلفنی یا دستیار صوتی: توقف موقت و ادامه پس از پایان
                try {
                    val mp = mediaPlayer
                    if (mp != null && isPrepared && mp.isPlaying) {
                        mp.pause()
                        resumeOnFocusGain = true
                        notifyPlaybackState()
                        updateNotification()
                    }
                } catch (_: Exception) {
                }
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // اعلام مسیر توسط مسیریاب (نشان/بلد/ویز): کاهش موقت صدای موزیک
                try {
                    if (isPrepared) {
                        mediaPlayer?.setVolume(0.22f, 0.22f)
                    }
                } catch (_: Exception) {
                }
            }

            AudioManager.AUDIOFOCUS_LOSS -> {
                hasAudioFocus = false
                resumeOnFocusGain = false
                pausePlayback(userInitiated = true)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        createNotificationChannel()
        initMediaPlayer()

        ContextCompat.registerReceiver(
            this,
            noisyReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        autoVolumeEnabled = prefs.getBoolean(KEY_AUTO_VOLUME, true)

        reloadAllSongs()
        startLocationUpdates()
        handler.post(progressRunnable)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForeground()
        when (intent?.action) {
            ACTION_PLAY_PAUSE -> togglePlayPause()
            ACTION_NEXT -> playNext()
            ACTION_PREV -> playPrevious()
            ACTION_STOP_SERVICE -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    fun setListener(newListener: ServiceListener?) {
        listener = newListener
        newListener?.onSongsUpdated(songList.toList())
        notifyPlaybackState()
        newListener?.onSpeedChanged(currentSpeed, currentVolumePercent)
        try {
            val mp = mediaPlayer
            if (mp != null && isPrepared) {
                newListener?.onProgressChanged(mp.currentPosition, mp.duration)
            }
        } catch (_: Exception) {
        }
    }

    fun setAutoVolume(enabled: Boolean) {
        autoVolumeEnabled = enabled
        lastVolumeTier = -1
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_VOLUME, enabled)
            .apply()
        if (enabled) {
            adjustVolumeBasedOnSpeed(force = true)
        }
    }

    fun onPermissionsGranted() {
        ensureForeground()
        reloadAllSongs()
        startLocationUpdates()
    }

    fun addFolderTreeUri(treeUri: Uri) {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val saved = prefs.getStringSet(KEY_FOLDER_URIS, emptySet())?.toMutableSet() ?: mutableSetOf()
        saved.add(treeUri.toString())
        prefs.edit().putStringSet(KEY_FOLDER_URIS, saved).apply()
        reloadAllSongs()
    }

    fun reloadAllSongs() {
        val collected = mutableListOf<Song>()
        val seenUris = HashSet<String>()

        if (hasAudioPermission()) {
            loadMediaStoreSongs(collected, seenUris)
        }
        loadFolderTreeSongs(collected, seenUris)

        songList.clear()
        songList.addAll(collected.sortedBy { it.title.lowercase() })
        listener?.onSongsUpdated(songList.toList())
    }

    private fun loadMediaStoreSongs(target: MutableList<Song>, seenUris: MutableSet<String>) {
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
                    val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                    if (seenUris.add(uri.toString())) {
                        target.add(Song(id, title, artist, uri))
                    }
                }
            }
        } catch (_: Exception) {
            listener?.onStatusMessage("خطا در خواندن حافظه داخلی")
        }
    }

    private fun loadFolderTreeSongs(target: MutableList<Song>, seenUris: MutableSet<String>) {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val saved = prefs.getStringSet(KEY_FOLDER_URIS, emptySet()) ?: return
        var idCounter = -1L

        for (uriString in saved) {
            try {
                val treeUri = Uri.parse(uriString)
                val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
                scanDocumentFolder(treeUri, rootDocId, target, seenUris, depth = 0) {
                    idCounter--
                }
            } catch (_: Exception) {
                // مثلاً اگر فلش مموری USB جدا شده باشد، بدون کرش رد می‌شود
            }
        }
    }

    private fun scanDocumentFolder(
        treeUri: Uri,
        parentDocId: String,
        target: MutableList<Song>,
        seenUris: MutableSet<String>,
        depth: Int,
        nextId: () -> Long
    ) {
        if (depth > 4) return
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )

        contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            if (idCol < 0 || nameCol < 0 || mimeCol < 0) return

            while (cursor.moveToNext()) {
                val docId = cursor.getString(idCol) ?: continue
                val name = cursor.getString(nameCol) ?: "فایل صوتی"
                val mime = cursor.getString(mimeCol) ?: ""

                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    scanDocumentFolder(treeUri, docId, target, seenUris, depth + 1, nextId)
                } else if (isAudioFile(name, mime)) {
                    val fileUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    if (seenUris.add(fileUri.toString())) {
                        val cleanTitle = name.substringBeforeLast('.')
                        target.add(Song(nextId(), cleanTitle, "USB / پوشه", fileUri))
                    }
                }
            }
        }
    }

    private fun isAudioFile(name: String, mime: String): Boolean {
        if (mime.startsWith("audio/")) return true
        val lower = name.lowercase()
        return lower.endsWith(".mp3") || lower.endsWith(".wav") ||
            lower.endsWith(".flac") || lower.endsWith(".m4a") ||
            lower.endsWith(".aac") || lower.endsWith(".ogg") ||
            lower.endsWith(".opus") || lower.endsWith(".wma")
    }

    private fun initMediaPlayer() {
        mediaPlayer = MediaPlayer().apply {
            setWakeMode(applicationContext, PowerManager.PARTIAL_WAKE_LOCK)
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .build()
            )
            setOnPreparedListener { mp ->
                isPrepared = true
                if (requestAudioFocus()) {
                    mp.setVolume(1.0f, 1.0f)
                    mp.start()
                }
                notifyPlaybackState()
                updateNotification()
            }
            setOnCompletionListener {
                isPrepared = false
                if (currentSongIndex < songList.size - 1) {
                    playNext()
                } else {
                    notifyPlaybackState()
                    listener?.onProgressChanged(0, 0)
                    updateNotification()
                }
            }
            setOnErrorListener { mp, _, _ ->
                isPrepared = false
                try {
                    mp.reset()
                } catch (_: Exception) {
                }
                listener?.onStatusMessage("خطا در پخش فایل صوتی")
                notifyPlaybackState()
                updateNotification()
                true
            }
        }
    }

    fun playSong(index: Int) {
        if (index !in songList.indices) return
        ensureForeground()
        currentSongIndex = index
        val song = songList[index]

        try {
            isPrepared = false
            resumeOnFocusGain = false
            if (mediaPlayer == null) {
                initMediaPlayer()
            }
            mediaPlayer?.apply {
                reset()
                setDataSource(applicationContext, song.uri)
                prepareAsync()
            }
            notifyPlaybackState()
            updateNotification()
        } catch (_: Exception) {
            isPrepared = false
            listener?.onStatusMessage("این فایل قابل پخش نیست")
        }
    }

    fun togglePlayPause() {
        val mp = mediaPlayer ?: return
        try {
            if (isPrepared && mp.isPlaying) {
                pausePlayback(userInitiated = true)
            } else if (isPrepared && currentSongIndex != -1) {
                if (requestAudioFocus()) {
                    mp.setVolume(1.0f, 1.0f)
                    mp.start()
                    resumeOnFocusGain = false
                    notifyPlaybackState()
                    updateNotification()
                }
            } else if (songList.isNotEmpty()) {
                val targetIndex = if (currentSongIndex in songList.indices) currentSongIndex else 0
                playSong(targetIndex)
            }
        } catch (_: IllegalStateException) {
            listener?.onStatusMessage("پخش‌کننده آماده نیست")
        }
    }

    private fun pausePlayback(userInitiated: Boolean) {
        try {
            val mp = mediaPlayer
            if (mp != null && isPrepared && mp.isPlaying) {
                mp.pause()
            }
            if (userInitiated) {
                resumeOnFocusGain = false
                abandonAudioFocus()
            }
            notifyPlaybackState()
            updateNotification()
        } catch (_: Exception) {
        }
    }

    fun playNext() {
        if (currentSongIndex < songList.size - 1) {
            playSong(currentSongIndex + 1)
        }
    }

    fun playPrevious() {
        if (currentSongIndex > 0) {
            playSong(currentSongIndex - 1)
        }
    }

    fun seekTo(position: Int) {
        if (isPrepared) {
            try {
                mediaPlayer?.seekTo(position)
            } catch (_: IllegalStateException) {
            }
        }
    }

    private fun requestAudioFocus(): Boolean {
        if (hasAudioFocus) return true
        val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(true)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener(audioFocusListener)
                .build()
            audioFocusRequest = req
            audioManager.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                audioFocusListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            )
        }
        hasAudioFocus = (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        return hasAudioFocus
    }

    private fun abandonAudioFocus() {
        hasAudioFocus = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(audioFocusListener)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        if (!hasLocationPermission() || locationListener != null) return

        try {
            locationManager = getSystemService(LOCATION_SERVICE) as? LocationManager
            val lm = locationManager ?: return
            if (lm.getProvider(LocationManager.GPS_PROVIDER) == null) return

            locationListener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    if (location.hasSpeed()) {
                        val rawSpeed = location.speed * 3.6f
                        if (speedSamples.size >= 3) speedSamples.removeFirst()
                        speedSamples.addLast(rawSpeed)
                        currentSpeed = speedSamples.average().toFloat()

                        adjustVolumeBasedOnSpeed(force = false)
                        listener?.onSpeedChanged(currentSpeed, currentVolumePercent)
                        updateNotification()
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
        } catch (_: Exception) {
        }
    }

    private fun adjustVolumeBasedOnSpeed(force: Boolean) {
        if (!autoVolumeEnabled) return

        val tier = when {
            currentSpeed < 20f -> 0
            currentSpeed < 40f -> 1
            currentSpeed < 60f -> 2
            currentSpeed < 80f -> 3
            else -> 4
        }
        if (!force && tier == lastVolumeTier) return
        lastVolumeTier = tier

        try {
            val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val factor = when (tier) {
                0 -> 0.40f
                1 -> 0.55f
                2 -> 0.70f
                3 -> 0.85f
                else -> 1.00f
            }
            currentVolumePercent = (factor * 100).toInt()
            val targetVolume = (factor * maxVolume).toInt().coerceIn(0, maxVolume)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVolume, 0)
        } catch (_: Exception) {
        }
    }

    private fun notifyPlaybackState() {
        val isPlaying = try {
            isPrepared && (mediaPlayer?.isPlaying == true)
        } catch (_: Exception) {
            false
        }
        val title = songList.getOrNull(currentSongIndex)?.title ?: "-"
        listener?.onPlaybackStateChanged(isPlaying, title, currentSongIndex)
    }

    @SuppressLint("MissingPermission")
    private fun ensureForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            if (hasLocationPermission()) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            }
            startForeground(NOTIFICATION_ID, notification, types)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification() {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val isPlaying = try {
            isPrepared && (mediaPlayer?.isPlaying == true)
        } catch (_: Exception) {
            false
        }
        val songTitle = songList.getOrNull(currentSongIndex)?.title ?: "آماده پخش"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(songTitle)
            .setContentText("سرعت: ${currentSpeed.toInt()} km/h | ولوم: $currentVolumePercent%")
            .setContentIntent(openPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, "قبلی", serviceActionPending(ACTION_PREV, 1))
            .addAction(0, if (isPlaying) "توقف" else "پخش", serviceActionPending(ACTION_PLAY_PAUSE, 2))
            .addAction(0, "بعدی", serviceActionPending(ACTION_NEXT, 3))
            .addAction(0, "بستن", serviceActionPending(ACTION_STOP_SERVICE, 4))
            .build()
    }

    private fun serviceActionPending(action: String, reqCode: Int): PendingIntent {
        val intent = Intent(this, MusicService::class.java).apply { this.action = action }
        return PendingIntent.getService(
            this,
            reqCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "پخش موسیقی و کنترل سرعت",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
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

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(progressRunnable)
        try {
            unregisterReceiver(noisyReceiver)
        } catch (_: Exception) {
        }
        locationListener?.let {
            try {
                locationManager?.removeUpdates(it)
            } catch (_: Exception) {
            }
        }
        abandonAudioFocus()
        isPrepared = false
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
    }

    companion object {
        private const val CHANNEL_ID = "music_speed_channel"
        private const val NOTIFICATION_ID = 1001
        private const val PREFS_NAME = "music_speed_prefs"
        private const val KEY_AUTO_VOLUME = "auto_volume_enabled"
        private const val KEY_FOLDER_URIS = "saved_folder_uris"

        const val ACTION_PLAY_PAUSE = "com.example.musicplayer.ACTION_PLAY_PAUSE"
        const val ACTION_NEXT = "com.example.musicplayer.ACTION_NEXT"
        const val ACTION_PREV = "com.example.musicplayer.ACTION_PREV"
        const val ACTION_STOP_SERVICE = "com.example.musicplayer.ACTION_STOP_SERVICE"
    }
}
