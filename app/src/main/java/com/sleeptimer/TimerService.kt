package com.sleeptimer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.KeyEvent
import android.widget.Toast
import kotlin.math.ceil

/**
 * Считает время в фоне. Когда время выходит:
 * 1) последние 30 секунд плавно убавляет громкость;
 * 2) забирает аудиофокус и шлёт «паузу», поэтому YouTube и другие плееры останавливаются;
 * 3) возвращает громкость и, если включено, выключает экран.
 */
class TimerService : Service() {

    companion object {
        const val ACTION_START = "com.sleeptimer.START"
        const val ACTION_ADD = "com.sleeptimer.ADD"
        const val ACTION_CANCEL = "com.sleeptimer.CANCEL"
        const val EXTRA_MINUTES = "minutes"
        const val EXTRA_LOCK = "lock"

        private const val CHANNEL_ID = "sleep_timer"
        private const val NOTIF_ID = 1
        private const val FADE_MS = 30_000L
        private const val ADD_MS = 15 * 60_000L

        /** Момент окончания в elapsedRealtime, 0 значит «таймер не запущен». */
        @Volatile
        var endAt: Long = 0L
            private set

        fun remainingMs(): Long =
            if (endAt == 0L) 0L else (endAt - SystemClock.elapsedRealtime()).coerceAtLeast(0L)

        fun send(context: Context, action: String, configure: Intent.() -> Unit = {}) {
            val intent = Intent(context, TimerService::class.java).setAction(action).apply(configure)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
            else context.startService(intent)
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var audio: AudioManager
    private var lockScreen = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var volumeBeforeFade = -1
    /** Громкость, которую мы сами выставили при затухании. Если она вдруг другая, значит нажали кнопку громкости. */
    private var lastSetVolume = -1
    /** Начальное время таймера: на него (но не больше 15 минут) откладываем по кнопке громкости. */
    private var initialMs = ADD_MS
    private var focusRequest: AudioFocusRequest? = null
    private val focusListener = AudioManager.OnAudioFocusChangeListener { }

    private val afterPause = Runnable {
        restoreVolume()
        if (lockScreen) lockDevice()
        stopTimer()
    }

    private val tick = object : Runnable {
        override fun run() {
            val left = remainingMs()
            if (left <= 0L) {
                finishTimer()
                return
            }
            if (left <= FADE_MS) {
                // Во время затухания нажали кнопку громкости — откладываем таймер.
                if (lastSetVolume >= 0 && audio.getStreamVolume(AudioManager.STREAM_MUSIC) != lastSetVolume) {
                    snoozeByVolumeKey()
                    return
                }
                fadeVolume(left)
            }
            // Во время затухания проверяем чаще, чтобы быстро заметить нажатие.
            handler.postDelayed(this, if (left <= FADE_MS + 1000L) 250L else 1000L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Вызов startForeground обязателен после startForegroundService, даже если сразу остановимся.
        goForeground()

        when (intent?.action) {
            ACTION_START -> {
                val minutes = intent.getIntExtra(EXTRA_MINUTES, 30).coerceIn(1, 120)
                lockScreen = intent.getBooleanExtra(EXTRA_LOCK, false)
                restoreVolume()
                initialMs = minutes * 60_000L
                endAt = SystemClock.elapsedRealtime() + initialMs
                startTicking()
            }
            ACTION_ADD -> {
                if (endAt == 0L) {
                    stopTimer()
                } else {
                    restoreVolume()
                    endAt += ADD_MS
                    startTicking()
                }
            }
            ACTION_CANCEL -> stopTimer()
            else -> if (endAt == 0L) stopTimer()
        }
        return START_NOT_STICKY
    }

    private fun startTicking() {
        handler.removeCallbacks(tick)
        handler.removeCallbacks(afterPause)
        holdWakeLock()
        notifyManager().notify(NOTIF_ID, buildNotification())
        handler.post(tick)
    }

    private fun fadeVolume(left: Long) {
        if (volumeBeforeFade < 0) volumeBeforeFade = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val target = ceil(volumeBeforeFade * left.toDouble() / FADE_MS).toInt()
        if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) > target) {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        }
        lastSetVolume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
    }

    /** Откладывает таймер на 15 минут, но не больше начального времени таймера. */
    private fun snoozeByVolumeKey() {
        restoreVolume()
        val snoozeMs = minOf(ADD_MS, initialMs)
        endAt = SystemClock.elapsedRealtime() + snoozeMs
        startTicking()
        Toast.makeText(this, "Таймер отложен на ${snoozeMs / 60_000} мин", Toast.LENGTH_SHORT).show()
    }

    private fun restoreVolume() {
        if (volumeBeforeFade >= 0) {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, volumeBeforeFade, 0)
            volumeBeforeFade = -1
        }
        lastSetVolume = -1
    }

    private fun finishTimer() {
        endAt = 0L
        pauseMedia()
        // Даём плееру время встать на паузу, потом возвращаем громкость и гасим экран.
        handler.postDelayed(afterPause, 3000L)
    }

    private fun pauseMedia() {
        // Захват аудиофокуса: YouTube и другие плееры при этом ставят видео на паузу.
        if (Build.VERSION.SDK_INT >= 26) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .setOnAudioFocusChangeListener(focusListener)
                .build()
            focusRequest = req
            audio.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            audio.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        }
        // На всякий случай ещё и медиакнопка «Пауза».
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE))
    }

    private fun releaseFocus() {
        if (Build.VERSION.SDK_INT >= 26) {
            focusRequest?.let { audio.abandonAudioFocusRequest(it) }
            focusRequest = null
        } else {
            @Suppress("DEPRECATION")
            audio.abandonAudioFocus(focusListener)
        }
    }

    private fun lockDevice() {
        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val admin = ComponentName(this, AdminReceiver::class.java)
        if (dpm.isAdminActive(admin)) {
            try {
                dpm.lockNow()
            } catch (_: SecurityException) {
            }
        }
    }

    private fun stopTimer() {
        handler.removeCallbacks(tick)
        restoreVolume()
        releaseFocus()
        endAt = 0L
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        restoreVolume()
        releaseFocus()
        endAt = 0L
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    /** Не даёт процессору уснуть, пока идёт таймер (иначе при выключенном экране он может опоздать). */
    private fun holdWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SleepTimer::timer").apply {
            setReferenceCounted(false)
            acquire(remainingMs() + 60_000L)
        }
    }

    // ---------- Уведомление ----------

    private fun notifyManager() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL_ID, "Таймер сна", NotificationManager.IMPORTANCE_LOW)
            channel.setShowBadge(false)
            notifyManager().createNotificationChannel(channel)
        }
    }

    private fun goForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun servicePending(action: String, code: Int): PendingIntent {
        val intent = Intent(this, TimerService::class.java).setAction(action)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return if (Build.VERSION.SDK_INT >= 26) PendingIntent.getForegroundService(this, code, intent, flags)
        else PendingIntent.getService(this, code, intent, flags)
    }

    private fun buildNotification(): Notification {
        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID)
        else Notification.Builder(this)

        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val icon = Icon.createWithResource(this, R.drawable.ic_stat)

        builder.setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Таймер сна")
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(icon, "+15 мин", servicePending(ACTION_ADD, 1)).build())
            .addAction(Notification.Action.Builder(icon, "Отменить", servicePending(ACTION_CANCEL, 2)).build())

        val left = remainingMs()
        if (left > 0) {
            // Системные часы сами отсчитывают время, обновлять уведомление каждую секунду не нужно.
            builder.setWhen(System.currentTimeMillis() + left)
                .setShowWhen(true)
                .setUsesChronometer(true)
                .setChronometerCountDown(true)
                .setContentText("Видео встанет на паузу через")
        } else {
            builder.setContentText("Запуск…")
        }
        return builder.build()
    }
}
