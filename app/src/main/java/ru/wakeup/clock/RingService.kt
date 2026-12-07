package ru.wakeup.clock

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import kotlin.math.ceil

class RingService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var store: AlarmStore
    private lateinit var audio: AudioManager
    private lateinit var layers: AlarmSoundLayers
    private var current: RingSession? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeLockRenewAt = 0L
    private var focus: AudioFocusRequest? = null
    private var beganElapsed = 0L
    private var focusPaused = false
    private val attributes = AlarmAudio.attributes

    private val pulse = object : Runnable {
        override fun run() {
            val session = current ?: return
            if (focusPaused) return
            val active = store.activeSession()
            if (active?.token != session.token) {
                releasePlayback()
                if (active != null) start(this@RingService)
                else {
                    AlarmScheduler.cancelRecovery(this@RingService)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
                return
            }
            val elapsed = SystemClock.elapsedRealtime() - beganElapsed
            if (pauseAutomatically(session, elapsed)) return
            if (session.alarm.persistence == Persistence.STRONG ||
                SystemClock.elapsedRealtime() - beganElapsed <= session.alarm.fadeInSeconds * 1000L) updateVolume(session)
            play(session)
            keepAwakeForPlayback()
            scheduleNextPulse(session)
        }
    }

    override fun onCreate() {
        super.onCreate()
        store = AlarmStore(this)
        audio = getSystemService(AudioManager::class.java)
        layers = AlarmSoundLayers(this, onPlaybackError = {
            if (current != null && !focusPaused) schedulePulse(1_000L)
        })
        wakeLock = getSystemService(PowerManager::class.java).newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK, "wakeup:ringing").apply { setReferenceCounted(false) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val session = store.activeSession()?.let(store::resolveSound)?.let { store.beginRinging(it) }
        if (session == null) {
            // Even a stale startForegroundService request must be acknowledged before stopping.
            foreground(AlarmNotifications.finished(this))
            releasePlayback()
            AlarmScheduler.cancelRecovery(this)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        AlarmScheduler.cancelRecovery(this)
        foreground(AlarmNotifications.ringing(this, session))

        if (current?.token != session.token) {
            handler.removeCallbacks(pulse)
            layers.release()
            current = session
            focusPaused = false
            beganElapsed = SystemClock.elapsedRealtime() - IrritationRules.elapsed(session, System.currentTimeMillis())
            val elapsed = SystemClock.elapsedRealtime() - beganElapsed
            if (pauseAutomatically(session, elapsed)) return START_STICKY
            if (store.originalVolume() == null) store.rememberVolume(audio.getStreamVolume(AudioManager.STREAM_ALARM))
            focus?.let { audio.abandonAudioFocusRequest(it) }
            focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attributes).setOnAudioFocusChangeListener {
                    // Alarms pause for a call; resume when Android returns audio focus.
                    val active = current ?: return@setOnAudioFocusChangeListener
                    focusPaused = it != AudioManager.AUDIOFOCUS_GAIN
                    handler.removeCallbacks(pulse)
                    if (focusPaused) {
                        layers.pause()
                        getSystemService(Vibrator::class.java).cancel()
                        releaseWakeLock()
                    } else if (!pauseAutomatically(active, SystemClock.elapsedRealtime() - beganElapsed)) {
                        layers.resume()
                        vibrate(active)
                        keepAwakeForPlayback()
                        schedulePulse(0)
                    }
                }.build()
            audio.requestAudioFocus(focus!!)
            updateVolume(session)
            play(session)
            vibrate(session)
            keepAwakeForPlayback()
            scheduleNextPulse(session)
            sendBroadcast(Intent(STATE_CHANGED).setPackage(packageName))
        }
        return START_STICKY
    }

    private fun foreground(notification: android.app.Notification) {
        if (Build.VERSION.SDK_INT >= 29) startForeground(AlarmNotifications.ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(AlarmNotifications.ID, notification)
    }

    private fun pauseAutomatically(session: RingSession, elapsed: Long): Boolean {
        if (!AutoRepeatRules.shouldPause(session, elapsed) || !RingActions.automaticRepeat(this, session, elapsed)) return false
        releasePlayback()
        return true
    }

    private fun schedulePulse(delayMillis: Long) {
        handler.removeCallbacks(pulse)
        handler.postDelayed(pulse, delayMillis)
    }

    private fun scheduleNextPulse(session: RingSession) {
        val delay = RingTiming.nextDelay(session, SystemClock.elapsedRealtime() - beganElapsed, layers.irritation != null)
        schedulePulse(if (layers.main == null) minOf(delay, 5_000L) else delay)
    }

    private fun vibrate(session: RingSession) {
        val vibrator = getSystemService(Vibrator::class.java)
        vibrator.cancel()
        if (session.alarm.vibrate)
            vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 700, 500), 0), attributes)
    }

    private fun keepAwakeForPlayback() {
        val now = SystemClock.elapsedRealtime()
        if (wakeLock?.isHeld != true || now >= wakeLockRenewAt) {
            wakeLock?.acquire(10 * 60_000L)
            wakeLockRenewAt = now + 9 * 60_000L
        }
    }

    private fun releaseWakeLock() {
        if (wakeLock?.isHeld == true) wakeLock?.release()
        wakeLockRenewAt = 0
    }

    private fun updateVolume(session: RingSession) {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_ALARM)
        val fraction = if (session.alarm.fadeInSeconds > 0)
            (0.25 + 0.75 * ((SystemClock.elapsedRealtime() - beganElapsed) / (session.alarm.fadeInSeconds * 1000.0)).coerceIn(0.0, 1.0)) else 1.0
        val volume = ceil(max * (session.alarm.volume / 100.0) * fraction).toInt().coerceIn(1, max)
        // Some DND policies prohibit stream changes. Keep trying sound without crashing the service.
        runCatching {
            if (audio.getStreamVolume(AudioManager.STREAM_ALARM) != volume)
                audio.setStreamVolume(AudioManager.STREAM_ALARM, volume, 0)
        }
    }

    private fun play(session: RingSession) {
        layers.ensure(session, SystemClock.elapsedRealtime() - beganElapsed)
        val irritating = layers.irritation != null
        val fallbackChanged = store.soundFallback() != layers.usedFallback
        val irritationChanged = store.irritationActive() != irritating
        val changed = fallbackChanged || irritationChanged
        if (fallbackChanged) store.setSoundFallback(layers.usedFallback)
        if (irritationChanged) store.setIrritationActive(irritating)
        if (changed) sendBroadcast(Intent(STATE_CHANGED).setPackage(packageName))
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping away the app is not a dismissal. A pending exact alarm also recovers a killed service.
        if (store.activeSession() != null) AlarmScheduler.scheduleRecovery(this)
        super.onTaskRemoved(rootIntent)
    }

    private fun releasePlayback() {
        handler.removeCallbacksAndMessages(null)
        current = null
        layers.release()
        getSystemService(Vibrator::class.java).cancel()
        focus?.let { audio.abandonAudioFocusRequest(it) }
        focus = null
        releaseWakeLock()
        store.originalVolume()?.let { runCatching { audio.setStreamVolume(AudioManager.STREAM_ALARM, it, 0) } }
        if (store.originalVolume() != null) store.forgetVolume()
        if (store.soundFallback()) store.setSoundFallback(false)
        if (store.irritationActive()) store.setIrritationActive(false)
    }

    override fun onDestroy() {
        releasePlayback()
        if (store.activeSession() != null) AlarmScheduler.scheduleRecovery(this)
        else AlarmScheduler.cancelRecovery(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val STATE_CHANGED = "ru.wakeup.clock.STATE_CHANGED"
        fun start(context: Context) {
            if (AlarmStore(context).activeSession() == null) {
                AlarmScheduler.cancelRecovery(context)
                return
            }
            context.startForegroundService(Intent(context, RingService::class.java))
        }
    }
}
