package com.sleeptimer

import android.Manifest
import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    companion object {
        private const val REQ_ADMIN = 10
        private const val PREFS = "settings"
        private const val KEY_MINUTES = "minutes"
        private const val KEY_LOCK = "lock"
    }

    private lateinit var statusText: TextView
    private lateinit var timeText: TextView
    private lateinit var seek: SeekBar
    private lateinit var lockBox: CheckBox
    private lateinit var startBtn: Button
    private lateinit var runningRow: View
    private lateinit var presetButtons: List<View>

    private var selectedMinutes = 30
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 500L)
        }
    }

    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val dpm by lazy { getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager }
    private val admin by lazy { ComponentName(this, AdminReceiver::class.java) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.status)
        timeText = findViewById(R.id.time)
        seek = findViewById(R.id.seek)
        lockBox = findViewById(R.id.lock)
        startBtn = findViewById(R.id.start)
        runningRow = findViewById(R.id.runningRow)

        selectedMinutes = prefs.getInt(KEY_MINUTES, 30)
        seek.progress = selectedMinutes / 5 - 1
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) selectMinutes((progress + 1) * 5)
            }
            override fun onStartTrackingTouch(bar: SeekBar) {}
            override fun onStopTrackingTouch(bar: SeekBar) {}
        })

        val presets = mapOf(
            R.id.p15 to 15, R.id.p30 to 30, R.id.p45 to 45,
            R.id.p60 to 60, R.id.p90 to 90, R.id.p120 to 120
        )
        presetButtons = presets.map { (id, minutes) ->
            findViewById<Button>(id).apply {
                setOnClickListener {
                    selectMinutes(minutes)
                    seek.progress = minutes / 5 - 1
                }
            }
        }

        lockBox.isChecked = prefs.getBoolean(KEY_LOCK, false) && dpm.isAdminActive(admin)
        lockBox.setOnCheckedChangeListener { _, checked ->
            if (checked && !dpm.isAdminActive(admin)) requestAdmin()
            prefs.edit().putBoolean(KEY_LOCK, checked).apply()
        }

        startBtn.setOnClickListener { startTimer() }
        findViewById<Button>(R.id.add).setOnClickListener {
            TimerService.send(this, TimerService.ACTION_ADD)
        }
        findViewById<Button>(R.id.cancel).setOnClickListener {
            TimerService.send(this, TimerService.ACTION_CANCEL)
        }

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    override fun onResume() {
        super.onResume()
        handler.post(ticker)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    private fun selectMinutes(minutes: Int) {
        selectedMinutes = minutes
        prefs.edit().putInt(KEY_MINUTES, minutes).apply()
        refresh()
    }

    private fun startTimer() {
        TimerService.send(this, TimerService.ACTION_START) {
            putExtra(TimerService.EXTRA_MINUTES, selectedMinutes)
            putExtra(TimerService.EXTRA_LOCK, lockBox.isChecked && dpm.isAdminActive(admin))
        }
        Toast.makeText(this, "Таймер запущен, можно включать видео", Toast.LENGTH_SHORT).show()
        // Сворачиваемся, чтобы сразу вернуться в YouTube.
        moveTaskToBack(true)
    }

    private fun requestAdmin() {
        val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
            .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, admin)
            .putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, getString(R.string.admin_desc))
        startActivityForResult(intent, REQ_ADMIN)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_ADMIN && !dpm.isAdminActive(admin)) {
            lockBox.isChecked = false
            Toast.makeText(this, "Без этого разрешения экран выключить нельзя", Toast.LENGTH_LONG).show()
        }
    }

    private fun refresh() {
        val left = TimerService.remainingMs()
        val running = left > 0
        if (running) {
            statusText.text = "Пауза через"
            timeText.text = format(left)
        } else {
            statusText.text = "Выключить через"
            timeText.text = format(selectedMinutes * 60_000L)
        }
        startBtn.visibility = if (running) View.GONE else View.VISIBLE
        runningRow.visibility = if (running) View.VISIBLE else View.GONE
        seek.isEnabled = !running
        presetButtons.forEach { it.isEnabled = !running; it.alpha = if (running) 0.4f else 1f }
    }

    private fun format(ms: Long): String {
        val total = (ms + 999) / 1000
        return "%d:%02d:%02d".format(total / 3600, (total % 3600) / 60, total % 60)
    }
}
