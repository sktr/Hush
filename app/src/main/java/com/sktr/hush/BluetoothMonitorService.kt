package com.sktr.hush

import android.annotation.SuppressLint
import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import androidx.core.app.NotificationCompat

class BluetoothMonitorService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val lastHandledConnections = mutableMapOf<String, Long>()
    private var suppressSavedVolume: Int? = null
    private var suppressAttempts = 0
    private var suppressPoll: Runnable? = null
    private var settlePoll: Runnable? = null
    private var guardArmed = false
    private var lastPlaybackActive = false
    private var lastLoggedVolume = -1
    private var audioFocusRequest: AudioFocusRequest? = null
    private val focusListener = AudioManager.OnAudioFocusChangeListener { }

    /**
     * Fires on every playback state change, so a start minutes after connect
     * (e.g. the head unit touching absolute volume) is caught without polling.
     * The 15s window still owns the initial autoplay; this only acts on the
     * first start of the connection and then lets manual starts through.
     */
    private val audioPlaybackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
            val audioManager = getSystemService(AudioManager::class.java) ?: return
            val active = audioManager.isMusicActive
            when (PlaybackBlocker.playbackTransition(lastPlaybackActive, active)) {
                PlaybackBlocker.PlaybackTransition.NONE -> return
                PlaybackBlocker.PlaybackTransition.STOPPED -> {
                    lastPlaybackActive = false
                    DebugLog.i("Playback stopped")
                    return
                }
                PlaybackBlocker.PlaybackTransition.STARTED -> lastPlaybackActive = true
            }
            val screenOn = isScreenOn()
            val windowActive = suppressPoll != null || settlePoll != null
            val volume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            DebugLog.i("Playback started (armed=$guardArmed, window=$windowActive, screenOn=$screenOn, vol=$volume)")
            DebugLog.i("Playing: ${configs.joinToString("; ") { it.toString() }.take(240)}")
            if (!guardArmed) return
            val action = PlaybackBlocker.guardAction(guardArmed, windowActive)
            // First start of this connection: window or guard handles it, then manual plays.
            guardArmed = false
            when (action) {
                PlaybackBlocker.GuardAction.IGNORE ->
                    DebugLog.i("Guard released after first playback (window=$windowActive)")
                PlaybackBlocker.GuardAction.SUPPRESS -> {
                    DebugLog.i("Guard: suppressing late first playback")
                    suppressAutoplay()
                }
            }
        }
    }

    /** Logs only changes we did not make (mutes/restores go through [setMusicVolume]). */
    private val volumeObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            val audioManager = getSystemService(AudioManager::class.java) ?: return
            val volume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            if (volume == lastLoggedVolume) return
            DebugLog.i("Volume changed $lastLoggedVolume -> $volume (armed=$guardArmed)")
            lastLoggedVolume = volume
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val state = if (intent.action == Intent.ACTION_SCREEN_ON) "on" else "off"
            DebugLog.i("Screen $state (armed=$guardArmed)")
        }
    }

    private val bluetoothReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context, intent: Intent) {
            val device: BluetoothDevice? = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }

            when (intent.action) {
                BluetoothDevice.ACTION_ACL_CONNECTED -> device?.let {
                    DebugLog.i("ACL connected: ${it.address}")
                    maybeHandleDeviceConnected(it)
                }
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    device?.let {
                        DebugLog.i("ACL disconnected: ${it.address}")
                        lastHandledConnections.remove(it.address)
                        if (guardArmed || suppressSavedVolume != null) {
                            guardArmed = false
                            DebugLog.i("Guard disarmed (device disconnected)")
                            restoreSuppressedVolume(settle = false)
                        }
                    }
                }
                BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(
                        BluetoothA2dp.EXTRA_STATE, BluetoothA2dp.STATE_DISCONNECTED
                    )
                    if (state == BluetoothA2dp.STATE_CONNECTED) device?.let {
                        DebugLog.i("A2DP connected: ${it.address}")
                        // ponytail: A2DP bypasses dedupe so late system volume restore is adopted
                        lastHandledConnections[it.address] = SystemClock.elapsedRealtime()
                        handleDeviceConnected(it)
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        DebugLog.init(this)
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        val filter = IntentFilter(BluetoothDevice.ACTION_ACL_CONNECTED).apply {
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
        }
        registerReceiver(bluetoothReceiver, filter)
        registerReceiver(
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            },
        )
        contentResolver.registerContentObserver(Settings.System.CONTENT_URI, true, volumeObserver)
        val audioManager = getSystemService(AudioManager::class.java)
        lastPlaybackActive = audioManager?.isMusicActive == true
        lastLoggedVolume = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: -1
        audioManager?.registerAudioPlaybackCallback(audioPlaybackCallback, handler)
        DebugLog.i("Monitor service created (playing=$lastPlaybackActive, vol=$lastLoggedVolume)")
        suppressExistingConnections()
    }

    /**
     * A device already connected before the service started never fires an
     * ACL/A2DP broadcast, so autoplay slips through (first run after reboot or
     * a STICKY restart). Enumerate connected audio profiles and route them
     * through the same handler the broadcast path uses.
     */
    @SuppressLint("MissingPermission")
    private fun suppressExistingConnections() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val manager = getSystemService(BluetoothManager::class.java) ?: return
        val connected = (
            connectedOn(manager, BluetoothProfile.A2DP) +
                connectedOn(manager, BluetoothProfile.HEADSET)
            ).distinctBy { it.address }
        for (device in connected) {
            DebugLog.i("Already connected at service start: ${device.address}")
            maybeHandleDeviceConnected(device)
        }
    }

    /** Some devices (emulators, BT-less hardware) reject unsupported profiles. */
    @SuppressLint("MissingPermission")
    private fun connectedOn(manager: BluetoothManager, profile: Int): List<BluetoothDevice> =
        try {
            manager.getConnectedDevices(profile)
        } catch (_: IllegalArgumentException) {
            emptyList()
        }

    private fun isAudioDevice(device: BluetoothDevice): Boolean {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val major = device.bluetoothClass?.majorDeviceClass ?: return false
        return major == BluetoothClass.Device.Major.AUDIO_VIDEO
    }

    private fun maybeHandleDeviceConnected(device: BluetoothDevice) {
        val now = SystemClock.elapsedRealtime()
        val previous = lastHandledConnections[device.address]
        if (isDuplicateConnection(previous, now)) {
            DebugLog.i("Ignoring duplicate connection callback for ${device.address}")
            return
        }
        lastHandledConnections[device.address] = now
        handleDeviceConnected(device)
    }

    private fun handleDeviceConnected(device: BluetoothDevice) {
        val prefs = getSharedPreferences(MainActivity.PREFS_NAME, MODE_PRIVATE)
        val anyDevice = prefs.getBoolean(MainActivity.PREF_ANY_DEVICE, false)
        if (anyDevice && !isAudioDevice(device)) {
            DebugLog.i("Skipped non-audio device ${device.address} (any-device mode)")
            return
        }
        if (!anyDevice) {
            val selectedAddresses = prefs.getStringSet(MainActivity.PREF_SELECTED_DEVICES, emptySet()) ?: emptySet()
            if (selectedAddresses.isEmpty() || device.address !in selectedAddresses) {
                DebugLog.i("Skipped unselected device ${device.address}")
                return
            }
        }

        DebugLog.i("Handling configured device connection: ${device.address}")
        guardArmed = true
        DebugLog.i("Guard armed for ${device.address}")
        suppressAutoplay()
    }

    private fun suppressAutoplay() {
        val audioManager = getSystemService(AudioManager::class.java) ?: return
        // ponytail: adopt upward only; early trigger reads pre-A2DP 0, system restores real vol later
        val current = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (PlaybackBlocker.shouldAdoptVolume(suppressSavedVolume, current)) {
            suppressSavedVolume = current
            persistLastKnownVolume(current)
            DebugLog.i("Adopted volume $current")
        }
        DebugLog.i("Suppress start (savedVol=$suppressSavedVolume)")
        setMusicVolume(audioManager, PlaybackBlocker.MUTE_VOLUME, "mute")
        stealAudioFocus(audioManager)
        suppressPoll?.let { handler.removeCallbacks(it) }
        settlePoll?.let { handler.removeCallbacks(it) }
        settlePoll = null
        suppressAttempts = 0

        fun dispatchStopPause() {
            for ((action, keyCode) in PlaybackBlocker.stopKeyEvents() + PlaybackBlocker.pauseKeyEvents()) {
                audioManager.dispatchMediaKeyEvent(KeyEvent(action, keyCode))
            }
        }

        fun broadcastMediaStop() {
            for ((action, keyCode) in PlaybackBlocker.stopKeyEvents()) {
                sendOrderedBroadcast(
                    Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
                        Intent.EXTRA_KEY_EVENT, KeyEvent(action, keyCode)
                    ),
                    null,
                )
            }
        }

        broadcastMediaStop()
        dispatchStopPause()
        var lastPolledPlaying: Boolean? = null
        val poll = object : Runnable {
            override fun run() {
                // ponytail: full-window suppression, no early restore (late autoplay slips through)
                val playing = audioManager.isMusicActive
                val vol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                if (PlaybackBlocker.shouldAdoptVolume(suppressSavedVolume, vol)) {
                    suppressSavedVolume = vol
                    persistLastKnownVolume(vol)
                    DebugLog.i("Adopted volume $vol")
                }
                if (playing) {
                    if (vol != PlaybackBlocker.MUTE_VOLUME) {
                        setMusicVolume(audioManager, PlaybackBlocker.MUTE_VOLUME, "re-mute")
                    }
                    broadcastMediaStop()
                    dispatchStopPause()
                }
                // One line per state change, not per poll.
                if (playing != lastPolledPlaying) {
                    DebugLog.i("Poll #$suppressAttempts playing=$playing STOP+PAUSE sent")
                    lastPolledPlaying = playing
                }
                suppressAttempts++
                if (PlaybackBlocker.shouldContinuePolling(suppressAttempts)) {
                    handler.postDelayed(this, PlaybackBlocker.POLL_INTERVAL_MS)
                } else {
                    restoreSuppressedVolume()
                }
            }
        }
        suppressPoll = poll
        handler.postDelayed(poll, PlaybackBlocker.POLL_INTERVAL_MS)
    }

    private fun stealAudioFocus(audioManager: AudioManager) {
        if (audioFocusRequest != null) return
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setOnAudioFocusChangeListener(focusListener)
            .build()
        if (audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            audioFocusRequest = request
            DebugLog.i("Transient audio focus acquired")
        } else {
            DebugLog.i("Audio focus request denied")
        }
    }

    private fun abandonAudioFocus() {
        val request = audioFocusRequest ?: return
        audioFocusRequest = null
        val audioManager = getSystemService(AudioManager::class.java) ?: return
        audioManager.abandonAudioFocusRequest(request)
        DebugLog.i("Audio focus abandoned")
    }

    private fun isScreenOn(): Boolean =
        getSystemService(PowerManager::class.java)?.isInteractive ?: true

    private fun setMusicVolume(audioManager: AudioManager, volume: Int, reason: String) {
        lastLoggedVolume = volume
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, volume, 0)
        DebugLog.i("Volume set to $volume ($reason)")
    }

    private fun persistLastKnownVolume(volume: Int) {
        getSharedPreferences(MainActivity.PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putInt(MainActivity.PREF_LAST_KNOWN_VOLUME, volume)
            .apply()
    }

    private fun restoreSuppressedVolume(settle: Boolean = true) {
        suppressPoll?.let { handler.removeCallbacks(it) }
        suppressPoll = null
        settlePoll?.let { handler.removeCallbacks(it) }
        settlePoll = null
        // ponytail: release first; focus gain can make the stopped app resume, so settle while still muted
        abandonAudioFocus()
        // ponytail: fallback reuses last observed volume; stale if user lowered to 0 mid-connection, then per-device keying
        val lastKnown = getSharedPreferences(MainActivity.PREFS_NAME, MODE_PRIVATE)
            .getInt(MainActivity.PREF_LAST_KNOWN_VOLUME, -1)
            .takeIf { it >= 0 }
        val saved = PlaybackBlocker.restoreVolume(suppressSavedVolume, lastKnown)
        val attempts = suppressAttempts
        suppressSavedVolume = null
        suppressAttempts = 0
        if (saved == null) return
        val audioManager = getSystemService(AudioManager::class.java) ?: return
        if (!settle) {
            setMusicVolume(audioManager, saved, "restore")
            DebugLog.i("Volume restored to $saved (polls=$attempts)")
            return
        }
        settleThenRestore(audioManager, saved, attempts)
    }

    /**
     * Window end releases focus, which can un-pause the app we stopped. Stay
     * muted, keep stopping any resume, then restore the volume only after the
     * stream is quiet (hard cap so a stubborn player cannot mute forever).
     */
    private fun settleThenRestore(audioManager: AudioManager, saved: Int, attempts: Int) {
        var mutedLeft = PlaybackBlocker.SETTLE_ATTEMPTS
        var restoredLeft = PlaybackBlocker.POST_RESTORE_CHECKS
        var volumeRestored = false
        var checks = 0
        val settlePollRunnable = object : Runnable {
            override fun run() {
                val playing = audioManager.isMusicActive
                if (playing) {
                    for ((action, keyCode) in PlaybackBlocker.stopKeyEvents() + PlaybackBlocker.pauseKeyEvents()) {
                        audioManager.dispatchMediaKeyEvent(KeyEvent(action, keyCode))
                    }
                }
                checks++
                if (checks >= PlaybackBlocker.SETTLE_MAX_CHECKS) {
                    settlePoll = null
                    if (playing) {
                        // ponytail: never unmute a stream that is still playing; disconnect restores
                        suppressSavedVolume = saved
                        DebugLog.i("Settle capped while playing, staying muted (polls=$attempts, checks=$checks)")
                        return
                    }
                    if (!volumeRestored) {
                        setMusicVolume(audioManager, saved, "restore")
                        DebugLog.i("Volume restored to $saved (polls=$attempts)")
                    }
                    DebugLog.i("Settle capped (polls=$attempts, checks=$checks)")
                    return
                }
                if (!volumeRestored) {
                    mutedLeft = PlaybackBlocker.settleCountdown(
                        mutedLeft,
                        playing,
                        PlaybackBlocker.SETTLE_ATTEMPTS,
                    )
                    if (mutedLeft > 0) {
                        handler.postDelayed(this, PlaybackBlocker.POLL_INTERVAL_MS)
                        return
                    }
                    setMusicVolume(audioManager, saved, "restore")
                    DebugLog.i("Volume restored to $saved (polls=$attempts)")
                    volumeRestored = true
                    restoredLeft = PlaybackBlocker.POST_RESTORE_CHECKS
                    handler.postDelayed(this, PlaybackBlocker.POLL_INTERVAL_MS)
                    return
                }
                restoredLeft = PlaybackBlocker.settleCountdown(
                    restoredLeft,
                    playing,
                    PlaybackBlocker.POST_RESTORE_CHECKS,
                )
                if (restoredLeft > 0) {
                    handler.postDelayed(this, PlaybackBlocker.POLL_INTERVAL_MS)
                } else {
                    settlePoll = null
                    DebugLog.i("Settle done (polls=$attempts)")
                }
            }
        }
        settlePoll = settlePollRunnable
        handler.postDelayed(settlePollRunnable, PlaybackBlocker.POLL_INTERVAL_MS)
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.monitor_channel_name),
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = getString(R.string.monitor_channel_desc)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification() =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.persistent_notification))
            .setSmallIcon(R.drawable.ic_music_note)
            .setOngoing(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 0,
                    Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        getSystemService(AudioManager::class.java)
            ?.unregisterAudioPlaybackCallback(audioPlaybackCallback)
        contentResolver.unregisterContentObserver(volumeObserver)
        unregisterReceiver(screenReceiver)
        guardArmed = false
        restoreSuppressedVolume(settle = false)
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        unregisterReceiver(bluetoothReceiver)
        DebugLog.i("Monitor service destroyed")
    }

    companion object {
        private const val TAG = "Hush"
        private const val CHANNEL_ID = "hush_monitor"
        private const val NOTIFICATION_ID = 1

        internal const val CONNECTION_DEDUPE_MS = 3_000L

        internal fun isDuplicateConnection(
            lastHandledAt: Long?,
            now: Long,
            windowMs: Long = CONNECTION_DEDUPE_MS,
        ): Boolean = lastHandledAt != null && now - lastHandledAt in 0 until windowMs
    }
}
