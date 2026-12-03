package com.agendagps.app

import android.app.Application

class AgendaApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        NativeVisitReminder.ensureChannel(applicationContext)
        if (NativeVisitReminder.hasPermission(applicationContext)) {
            NativeVisitReminder.schedule(applicationContext)
        }
        PushBackendSynchronizer.initialize(applicationContext)
    }
}
