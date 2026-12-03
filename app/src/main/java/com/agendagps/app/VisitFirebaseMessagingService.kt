package com.agendagps.app

import android.content.Context
import android.content.Intent
import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

class VisitFirebaseMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        PushBackendSynchronizer.onNewToken(applicationContext, token)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val data = message.data
        val occurrenceId = data["occurrenceId"]?.takeIf(String::isNotBlank)
            ?: "push:${message.messageId ?: System.currentTimeMillis()}"
        val latitude = data["latitude"]?.toDoubleOrNull()?.takeIf { it in -90.0..90.0 }
        val longitude = data["longitude"]?.toDoubleOrNull()?.takeIf { it in -180.0..180.0 }
        val title = data["title"]?.takeIf(String::isNotBlank)
            ?: message.notification?.title?.takeIf(String::isNotBlank)
            ?: "Agenda de visitas"
        val body = data["body"]?.takeIf(String::isNotBlank)
            ?: message.notification?.body?.takeIf(String::isNotBlank)
            ?: "Tienes una notificación nueva. Toca para abrir la aplicación."
        Log.i(
            TAG,
            "FCM received: priority=${message.priority}, dataOnly=${message.notification == null}, hasVisit=${data["occurrenceId"] != null}"
        )
        val shown = NativeVisitReminder.show(
            applicationContext,
            title,
            body,
            latitude,
            longitude,
            occurrenceId,
            launchIntent = Intent(this, WebMainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
                data["occurrenceId"]?.let { putExtra(EXTRA_OCCURRENCE_ID, it) }
                data["visitId"]?.let { putExtra(EXTRA_VISIT_ID, it) }
                data["startAt"]?.let { putExtra(EXTRA_VISIT_START_AT, it) }
                latitude?.let { putExtra("visitLatitude", it) }
                longitude?.let { putExtra("visitLongitude", it) }
            }
        )
        if (!shown) {
            Log.w(TAG, "FCM was received but no visual notification was posted; check notification permission and channel settings")
        }
    }

    companion object {
        private const val TAG = "VisitFCMService"
        const val EXTRA_OCCURRENCE_ID = "visitOccurrenceId"
        const val EXTRA_VISIT_ID = "visitId"
        const val EXTRA_VISIT_START_AT = "visitStartAt"
    }
}
