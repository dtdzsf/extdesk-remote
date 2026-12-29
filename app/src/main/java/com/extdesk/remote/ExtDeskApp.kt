package com.extdesk.remote

import android.app.Application
import android.os.Build
import com.extdesk.remote.diag.DiagLogger

class ExtDeskApp : Application() {
    override fun onCreate() {
        super.onCreate()
        DiagLogger.i(
            "App",
            "ExtDesk PoC started | ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})"
        )
    }
}
