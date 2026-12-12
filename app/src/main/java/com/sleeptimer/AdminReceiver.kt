package com.sleeptimer

import android.app.admin.DeviceAdminReceiver

/** Нужен только для того, чтобы приложение могло выключить экран (lockNow). */
class AdminReceiver : DeviceAdminReceiver()
