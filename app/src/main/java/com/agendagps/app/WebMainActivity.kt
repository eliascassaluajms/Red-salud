package com.agendagps.app

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.os.PowerManager
import android.provider.Settings
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.webkit.ServiceWorkerClientCompat
import androidx.webkit.ServiceWorkerControllerCompat
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewClientCompat
import org.json.JSONArray
import org.json.JSONObject

class WebMainActivity : ComponentActivity() {
    private lateinit var webView: WebView
    private var pendingGeoOrigin: String? = null
    private var pendingGeoCallback: GeolocationPermissions.Callback? = null

    private val locationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val allowed =
                result[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                    result[Manifest.permission.ACCESS_COARSE_LOCATION] == true ||
                    hasLocationPermission()
            pendingGeoOrigin?.let { origin ->
                pendingGeoCallback?.invoke(origin, allowed, false)
            }
            pendingGeoCallback = null
            pendingGeoOrigin = null
            if (!allowed) {
                Toast.makeText(this, "Permiso de ubicación denegado.", Toast.LENGTH_LONG).show()
            }
        }

        override fun onNewIntent(intent: Intent) {
            super.onNewIntent(intent)
            setIntent(intent)
            if (::webView.isInitialized) {
                webView.evaluateJavascript("window.onAndroidPushNotification?.()", null)
            }
        }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            getSharedPreferences("agenda_web_data", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("notification_permission_requested", true)
                .apply()
            if (granted) NativeVisitReminder.schedule(applicationContext)
            PushBackendSynchronizer.syncAgenda(applicationContext)
            val result = if (granted) "true" else "false"
            if (::webView.isInitialized) {
                webView.evaluateJavascript("window.onAndroidNotificationPermission($result)", null)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, true)
        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            ServiceWorkerControllerCompat.getInstance().setServiceWorkerClient(
                object : ServiceWorkerClientCompat() {
                    override fun shouldInterceptRequest(request: WebResourceRequest): android.webkit.WebResourceResponse? =
                        assetLoader.shouldInterceptRequest(request.url)
                }
            )
        }

        webView = WebView(this)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(true)
        }
        webView.settings.setGeolocationEnabled(true)
        webView.addJavascriptInterface(AgendaBridge(this), "AgendaAndroid")
        webView.webViewClient = object : WebViewClientCompat() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): android.webkit.WebResourceResponse? = assetLoader.shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                openExternalIfNeeded(request.url.toString())
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onGeolocationPermissionsShowPrompt(
                origin: String,
                callback: GeolocationPermissions.Callback
            ) {
                if (hasLocationPermission()) {
                    callback.invoke(origin, true, false)
                } else {
                    pendingGeoOrigin = origin
                    pendingGeoCallback = callback
                    locationPermissionLauncher.launch(
                        arrayOf(
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION
                        )
                    )
                }
            }

            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message
            ): Boolean {
                val url = view.hitTestResult?.extra
                if (isUserGesture && !url.isNullOrBlank()) openExternalIfNeeded(url)
                return false
            }
        }
        setContentView(webView)
        webView.loadUrl("https://appassets.androidplatform.net/assets/index.html")
        PushBackendSynchronizer.initialize(applicationContext)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else finish()
            }
        })
    }

    override fun onResume() {
        super.onResume()
        if (::webView.isInitialized) {
            val isOptimized = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                !getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
            webView.evaluateJavascript("window.onAndroidBatteryStatus?.($isOptimized)", null)
        }
    }

    override fun onDestroy() {
        if (::webView.isInitialized) {
            webView.removeJavascriptInterface("AgendaAndroid")
            webView.destroy()
        }
        super.onDestroy()
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun openExternalIfNeeded(value: String): Boolean {
        val uri = runCatching { Uri.parse(value) }.getOrNull() ?: return true
        if (uri.host == "appassets.androidplatform.net") return false
        if (uri.scheme != "https" && uri.scheme != "http" && uri.scheme != "geo") return true
        return try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
            true
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "No hay una aplicación para abrir este enlace.", Toast.LENGTH_LONG).show()
            true
        }
    }

    inner class AgendaBridge(private val activity: Activity) {
        @JavascriptInterface
        fun hasNotificationPermission(): Boolean = NativeVisitReminder.hasPermission(activity)

        @JavascriptInterface
        fun isBatteryOptimizationEnabled(): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                !activity.getSystemService(PowerManager::class.java)
                    .isIgnoringBatteryOptimizations(activity.packageName)

        @JavascriptInterface
        fun openBatteryOptimizationSettings() {
            activity.runOnUiThread {
                val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                } else {
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:${activity.packageName}")
                    )
                }
                runCatching { activity.startActivity(intent) }
                    .onFailure {
                        activity.startActivity(
                            Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:${activity.packageName}")
                            )
                        )
                    }
            }
        }

        @JavascriptInterface
        fun requestNotifications() {
            activity.runOnUiThread {
                if (NativeVisitReminder.hasPermission(activity)) {
                    NativeVisitReminder.schedule(activity.applicationContext)
                    PushBackendSynchronizer.syncAgenda(activity.applicationContext)
                    webView.evaluateJavascript("window.onAndroidNotificationPermission(true)", null)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val preferences = activity.getSharedPreferences("agenda_web_data", Context.MODE_PRIVATE)
                    val requestedBefore = preferences.getBoolean("notification_permission_requested", false)
                    if (requestedBefore && !activity.shouldShowRequestPermissionRationale(
                            Manifest.permission.POST_NOTIFICATIONS
                        )
                    ) {
                        openNotificationSettings()
                    } else {
                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                } else {
                    openNotificationSettings()
                }
            }
        }

        @JavascriptInterface
        fun ensureNotificationsEnabledAutomatically() {
            activity.runOnUiThread {
                val preferences = activity.getSharedPreferences("agenda_web_data", Context.MODE_PRIVATE)
                if (NativeVisitReminder.hasPermission(activity)) {
                    NativeVisitReminder.schedule(activity.applicationContext)
                    PushBackendSynchronizer.syncAgenda(activity.applicationContext)
                    webView.evaluateJavascript("window.onAndroidNotificationPermission(true)", null)
                    return@runOnUiThread
                }
                val requestedBefore = preferences.getBoolean("notification_permission_requested", false)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !requestedBefore) {
                    preferences.edit().putBoolean("notification_permission_requested", true).apply()
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    webView.evaluateJavascript("window.onAndroidNotificationPermission(false)", null)
                }
            }
        }

        private fun openNotificationSettings() {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
            } else {
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${activity.packageName}")
                )
            }
            activity.startActivity(intent)
        }

        @JavascriptInterface
        fun showNotification(
            title: String,
            body: String,
            latitude: String,
            longitude: String,
            occurrenceId: String
        ): Boolean {
            val lat = latitude.toDoubleOrNull()
            val lng = longitude.toDoubleOrNull()
            return NativeVisitReminder.show(
                activity.applicationContext,
                title,
                body,
                lat,
                lng,
                occurrenceId
            )
        }

        @JavascriptInterface
        fun saveVisit(serializedVisit: String) {
            val visit = JSONObject(serializedVisit)
            synchronized(this) {
                val preferences = activity.getSharedPreferences("agenda_web_data", Context.MODE_PRIVATE)
                val current = JSONArray(preferences.getString("web_visits", "[]"))
                val updated = JSONArray()
                for (index in 0 until current.length()) {
                    val item = current.optJSONObject(index) ?: continue
                    if (item.optString("id") != visit.optString("id")) updated.put(item)
                }
                updated.put(visit)
                preferences.edit().putString("web_visits", updated.toString()).apply()
            }
            NativeVisitReminder.schedule(activity.applicationContext)
            PushBackendSynchronizer.syncAgenda(activity.applicationContext)
        }

        @JavascriptInterface
        fun deleteVisit(id: String) {
            synchronized(this) {
                val preferences = activity.getSharedPreferences("agenda_web_data", Context.MODE_PRIVATE)
                val current = JSONArray(preferences.getString("web_visits", "[]"))
                val updated = JSONArray()
                var deletedVisit: JSONObject? = null
                for (index in 0 until current.length()) {
                    val item = current.optJSONObject(index) ?: continue
                    if (item.optString("id") != id) updated.put(item)
                    else deletedVisit = JSONObject(item.toString())
                }
                deletedVisit?.let {
                    val now = java.time.Instant.now().toString()
                    it.put("deleted", true).put("updatedAt", now).put("lastModified", now)
                    updated.put(it)
                }
                val currentStates = JSONArray(preferences.getString("occurrence_states", "[]"))
                val keptStates = JSONArray()
                for (index in 0 until currentStates.length()) {
                    val state = currentStates.optJSONObject(index) ?: continue
                    if (state.optString("visitId") == id) {
                        state.put("deleted", true).put("lastModified", java.time.Instant.now().toString())
                    }
                    keptStates.put(state)
                }
                preferences.edit()
                    .putString("web_visits", updated.toString())
                    .putString("occurrence_states", keptStates.toString())
                    .apply()
            }
            PushBackendSynchronizer.syncAgenda(activity.applicationContext)
        }

        @JavascriptInterface
        fun getSavedVisits(): String =
            activity.getSharedPreferences("agenda_web_data", Context.MODE_PRIVATE)
                .getString("web_visits", "[]")
                .orEmpty()

        @JavascriptInterface
        fun saveOccurrenceState(serializedState: String) {
            val state = JSONObject(serializedState)
            synchronized(this) {
                val preferences = activity.getSharedPreferences("agenda_web_data", Context.MODE_PRIVATE)
                val current = JSONArray(preferences.getString("occurrence_states", "[]"))
                val updated = JSONArray()
                for (index in 0 until current.length()) {
                    val item = current.optJSONObject(index) ?: continue
                    if (item.optString("occurrenceId") != state.optString("occurrenceId")) updated.put(item)
                }
                updated.put(state)
                preferences.edit().putString("occurrence_states", updated.toString()).apply()
            }
            NativeVisitReminder.resetAlert(activity.applicationContext, state.optString("occurrenceId"))
            NativeVisitReminder.schedule(activity.applicationContext)
            PushBackendSynchronizer.syncAgenda(activity.applicationContext)
        }

        @JavascriptInterface
        fun getSavedOccurrenceStates(): String =
            activity.getSharedPreferences("agenda_web_data", Context.MODE_PRIVATE)
                .getString("occurrence_states", "[]")
                .orEmpty()

        @JavascriptInterface
        fun takePendingNotificationNavigation(): String {
            val launchIntent = activity.intent
            val occurrenceId = launchIntent.getStringExtra(VisitFirebaseMessagingService.EXTRA_OCCURRENCE_ID)
                ?: return ""
            val payload = JSONObject()
                .put("occurrenceId", occurrenceId)
                .put("visitId", launchIntent.getStringExtra(VisitFirebaseMessagingService.EXTRA_VISIT_ID))
                .put("startAt", launchIntent.getStringExtra(VisitFirebaseMessagingService.EXTRA_VISIT_START_AT))
                .put("latitude", launchIntent.getDoubleExtra("visitLatitude", Double.NaN).takeUnless { it.isNaN() })
                .put("longitude", launchIntent.getDoubleExtra("visitLongitude", Double.NaN).takeUnless { it.isNaN() })
            launchIntent.removeExtra(VisitFirebaseMessagingService.EXTRA_OCCURRENCE_ID)
            launchIntent.removeExtra(VisitFirebaseMessagingService.EXTRA_VISIT_ID)
            launchIntent.removeExtra(VisitFirebaseMessagingService.EXTRA_VISIT_START_AT)
            launchIntent.removeExtra("visitLatitude")
            launchIntent.removeExtra("visitLongitude")
            return payload.toString()
        }

        @JavascriptInterface
        fun isRemotePushConfigured(): Boolean = BuildConfig.FCM_CONFIGURED

        @JavascriptInterface
        fun isFirebaseSignedIn(): Boolean {
            if (!BuildConfig.FCM_CONFIGURED || com.google.firebase.FirebaseApp.getApps(activity).isEmpty()) return false
            val user = com.google.firebase.auth.FirebaseAuth.getInstance().currentUser
            return user != null && !user.isAnonymous && user.isEmailVerified
        }

        @JavascriptInterface
        fun getFirebaseAccount(): String {
            if (!BuildConfig.FCM_CONFIGURED ||
                com.google.firebase.FirebaseApp.getApps(activity).isEmpty()
            ) return JSONObject().put("signedIn", false).toString()
            val user = com.google.firebase.auth.FirebaseAuth.getInstance().currentUser
            return JSONObject()
                .put("signedIn", user != null)
                .put("anonymous", user?.isAnonymous == true)
                .put("email", user?.email)
                .put("uid", user?.uid)
                .put("emailVerified", user?.isEmailVerified == true)
                .toString()
        }

        @JavascriptInterface
        fun signInFirebase(email: String, username: String, password: String, createAccount: Boolean, requestId: Int) {
            PushBackendSynchronizer.signIn(
                activity.applicationContext,
                email.trim(),
                username.trim(),
                password,
                createAccount
            ) { success, error ->
                activity.runOnUiThread {
                    val user = com.google.firebase.auth.FirebaseAuth.getInstance().currentUser
                    val account = JSONObject()
                        .put("signedIn", user != null)
                        .put("anonymous", user?.isAnonymous == true)
                        .put("uid", user?.uid)
                        .put("email", user?.email)
                        .put("emailVerified", user?.isEmailVerified == true)
                        .toString()
                    val errorLiteral = if (error == null) "null" else JSONObject.quote(error)
                    webView.evaluateJavascript(
                        "window.onFirebaseAuthResult($requestId,${success},${JSONObject.quote(account)},$errorLiteral)",
                        null
                    )
                }
            }
        }

        @JavascriptInterface
        fun completeFirebaseProfile(username: String, requestId: Int) {
            PushBackendSynchronizer.completeProfile(activity.applicationContext, username.trim()) { success, error ->
                val errorLiteral = if (error == null) "null" else JSONObject.quote(error)
                activity.runOnUiThread {
                    webView.evaluateJavascript(
                        "window.onFirebaseAuthResult($requestId,${success},\"{}\",$errorLiteral)",
                        null
                    )
                }
            }
        }

        @JavascriptInterface
        fun reloadFirebaseUser(requestId: Int) {
            PushBackendSynchronizer.reloadVerification(activity.applicationContext) { success, error ->
                val errorLiteral = if (error == null) "null" else JSONObject.quote(error)
                activity.runOnUiThread {
                    webView.evaluateJavascript(
                        "window.onFirebaseVerificationResult($requestId,${success},$errorLiteral)",
                        null
                    )
                }
            }
        }

        @JavascriptInterface
        fun resendFirebaseVerification(requestId: Int) {
            PushBackendSynchronizer.resendVerification { success, error ->
                val errorLiteral = if (error == null) "null" else JSONObject.quote(error)
                activity.runOnUiThread {
                    webView.evaluateJavascript(
                        "window.onFirebaseVerificationSent($requestId,${success},$errorLiteral)",
                        null
                    )
                }
            }
        }

        @JavascriptInterface
        fun switchFirebaseLocalAccount(uid: String) {
            PushBackendSynchronizer.switchLocalAccount(activity.applicationContext, uid)
        }

        @JavascriptInterface
        fun signOutFirebase() {
            PushBackendSynchronizer.signOut {
                activity.runOnUiThread { webView.evaluateJavascript("window.onFirebaseSignedOut?.()", null) }
            }
        }

        @JavascriptInterface
        fun syncPendingChanges(serializedChanges: String, requestId: String) {
            PushBackendSynchronizer.submitChanges(
                activity.applicationContext,
                serializedChanges,
            ) { success, response, error ->
                activity.runOnUiThread {
                    val successValue = if (success) "true" else "false"
                    val errorValue = if (error == null) "null" else JSONObject.quote(error)
                    webView.evaluateJavascript(
                        "window.onCloudSyncResult(${JSONObject.quote(requestId)},$successValue,${JSONObject.quote(response)},$errorValue)",
                        null
                    )
                }
            }
        }
    }
}
