package com.david.jarvis

import android.app.admin.DeviceAdminReceiver

/** Solo sirve para «bloquea la pantalla». La única política declarada es force-lock. */
class LockAdmin : DeviceAdminReceiver()
