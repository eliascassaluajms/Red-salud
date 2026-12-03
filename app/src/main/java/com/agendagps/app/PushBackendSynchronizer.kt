package com.agendagps.app

import android.content.Context
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.appcheck.FirebaseAppCheck
import com.google.firebase.appcheck.debug.DebugAppCheckProviderFactory
import com.google.firebase.appcheck.playintegrity.PlayIntegrityAppCheckProviderFactory
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Source
import com.google.firebase.firestore.SetOptions
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import com.google.android.gms.tasks.Tasks
import java.util.Locale
import kotlin.coroutines.resume

object PushBackendSynchronizer {
    private const val TAG = "AgendaPush"
    private const val PREFERENCES = "agenda_web_data"
    private const val SYNC_WORK_NAME = "agenda-cloud-sync"
    private val EMAIL_PATTERN = Regex("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$")
    private val USERNAME_PATTERN = Regex("^[A-Za-z0-9._-]{3,24}$")
    private val appCheckInstalled = AtomicBoolean(false)

    fun initialize(context: Context) {
        if (!BuildConfig.FCM_CONFIGURED || FirebaseApp.initializeApp(context) == null) return
        installAppCheckProvider()
        val auth = FirebaseAuth.getInstance()
        val user = auth.currentUser
        if (user != null) {
            if (user.isEmailVerified && !user.isAnonymous) {
                registerFcmToken(context.applicationContext, user.uid)
                schedule(context.applicationContext)
            }
        }
    }

    fun syncAgenda(context: Context) {
        if (!BuildConfig.FCM_CONFIGURED || FirebaseApp.initializeApp(context) == null) return
        installAppCheckProvider()
        val user = FirebaseAuth.getInstance().currentUser
        if (user == null || user.isAnonymous || !user.isEmailVerified) {
            return
        }
        registerFcmToken(context.applicationContext, user.uid)
        schedule(context.applicationContext)
    }

    fun onNewToken(context: Context, token: String) {
        val user = FirebaseAuth.getInstance().currentUser ?: return
        if (user.isAnonymous || !user.isEmailVerified) return
        storeFcmToken(context.applicationContext, user.uid, token)
    }

    private fun registerFcmToken(context: Context, uid: String) {
        FirebaseMessaging.getInstance().token
            .addOnSuccessListener { token ->
                if (token.isNullOrBlank()) {
                    Log.w(TAG, "FCM returned an empty registration token")
                    return@addOnSuccessListener
                }
                storeFcmToken(context, uid, token)
            }
            .addOnFailureListener { error ->
                Log.e(TAG, "Could not obtain an FCM registration token", error)
            }
    }

    private fun storeFcmToken(context: Context, uid: String, token: String) {
        if (token.isBlank()) return
        val tokenId = stableDocumentId(token)
        FirebaseFirestore.getInstance()
            .collection("users").document(uid)
            .collection("devices").document(tokenId)
            .set(
                mapOf(
                    "token" to token,
                    "updatedAt" to FieldValue.serverTimestamp()
                ),
                SetOptions.merge()
            )
            .addOnFailureListener { error ->
                Log.e(TAG, "Could not register the FCM token", error)
            }
    }

    fun submitChanges(context: Context, serializedChanges: String, callback: (Boolean, String, String?) -> Unit) {
        val changes = try {
            JSONArray(serializedChanges)
        } catch (error: Exception) {
            callback(false, "La cola local de sincronización no es válida.", null)
            return
        }
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val activeUser = FirebaseAuth.getInstance().currentUser
        if (activeUser == null || activeUser.isAnonymous || !activeUser.isEmailVerified ||
            preferences.getString("owner_uid", null) != activeUser.uid
        ) {
            callback(false, "Inicia sesión con una cuenta cuyo correo esté verificado.", null)
            return
        }
        synchronized(this) {
            val current = JSONArray(preferences.getString("pending_sync", "[]"))
            val merged = JSONObject()
            for (index in 0 until current.length()) {
                val item = current.optJSONObject(index) ?: continue
                merged.put(item.optString("changeId"), item)
            }
            for (index in 0 until changes.length()) {
                val item = changes.optJSONObject(index) ?: continue
                merged.put(item.optString("changeId"), item)
            }
            val pending = JSONArray()
            val keys = merged.keys()
            while (keys.hasNext()) pending.put(merged.getJSONObject(keys.next()))
            preferences.edit().putString("pending_sync", pending.toString()).commit()
        }
        if (!BuildConfig.FCM_CONFIGURED) {
            callback(false, "Firebase no está configurado; los cambios siguen guardados localmente.", null)
            return
        }
        syncPending(context.applicationContext) { success, response, error ->
            callback(success, response, error)
            if (!success) schedule(context.applicationContext)
        }
        schedule(context.applicationContext)
    }

    fun schedule(context: Context) {
        if (!BuildConfig.FCM_CONFIGURED) return
        WorkManager.getInstance(context).enqueueUniqueWork(
            SYNC_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<AgendaCloudSyncWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .build()
        )
    }

    fun isConfigured(): Boolean = BuildConfig.FCM_CONFIGURED

    fun signIn(
        context: Context,
        email: String,
        username: String,
        password: String,
        createAccount: Boolean,
        callback: (Boolean, String?) -> Unit
    ) {
        if (!BuildConfig.FCM_CONFIGURED || FirebaseApp.initializeApp(context) == null) {
            callback(false, "Firebase no está configurado.")
            return
        }
        installAppCheckProvider()
        if (createAccount) {
            if (!EMAIL_PATTERN.matches(email) || !USERNAME_PATTERN.matches(username)) {
                callback(false, "Escribe un correo válido y un nombre de usuario de 3–24 caracteres.")
                return
            }
            FirebaseAuth.getInstance().createUserWithEmailAndPassword(email.trim(), password)
                .addOnSuccessListener { result ->
                    val user = result.user
                    if (user == null) {
                        callback(false, "Firebase no devolvió la cuenta creada.")
                        return@addOnSuccessListener
                    }
                    saveProfile(user, username) { profileError ->
                        if (profileError != null) {
                            Log.e(TAG, "Could not save the new account profile", profileError)
                            callback(false, safeProfileError(profileError))
                            return@saveProfile
                        }
                        user.sendEmailVerification()
                            .addOnSuccessListener { callback(true, null) }
                            .addOnFailureListener { error ->
                                Log.e(TAG, "Could not send verification email", error)
                                callback(
                                    true,
                                    "La cuenta se creó, pero no se pudo enviar el correo. Usa «Reenviar correo»."
                                )
                            }
                    }
                }
                .addOnFailureListener { error ->
                    Log.e(TAG, "Firebase account creation failed", error)
                    callback(false, safeAuthError(error))
                }
            return
        }
        FirebaseAuth.getInstance().signInWithEmailAndPassword(email.trim(), password)
            .addOnSuccessListener { result ->
                val user = result.user
                if (user == null) {
                    callback(false, "Firebase no devolvió la cuenta.")
                    return@addOnSuccessListener
                }
                user.reload()
                    .addOnSuccessListener {
                        user.getIdToken(true)
                            .addOnSuccessListener {
                                if (user.isEmailVerified) {
                                    switchLocalAccount(context.applicationContext, user.uid)
                                    registerFcmToken(context.applicationContext, user.uid)
                                    schedule(context.applicationContext)
                                }
                                callback(true, null)
                            }
                            .addOnFailureListener { error ->
                                Log.e(TAG, "Could not refresh the account token", error)
                                callback(false, "No se pudo actualizar la sesión. Intenta de nuevo.")
                            }
                    }
                    .addOnFailureListener { error ->
                        Log.e(TAG, "Could not reload the account", error)
                        callback(false, "No se pudo comprobar el estado de la cuenta. Intenta de nuevo.")
                    }
            }
            .addOnFailureListener { error ->
                Log.e(TAG, "Firebase sign-in failed", error)
                callback(false, safeLoginError(error))
            }
    }

    fun completeProfile(context: Context, username: String, callback: (Boolean, String?) -> Unit) {
        if (!USERNAME_PATTERN.matches(username)) {
            callback(false, "El nombre de usuario debe tener entre 3 y 24 caracteres.")
            return
        }
        val user = FirebaseAuth.getInstance().currentUser
        if (user == null || user.isAnonymous) {
            callback(false, "Inicia sesión antes de completar el perfil.")
            return
        }
        saveProfile(user, username) { profileError ->
            if (profileError != null) {
                callback(false, safeProfileError(profileError))
                return@saveProfile
            }
            if (user.isEmailVerified) {
                switchLocalAccount(context.applicationContext, user.uid)
                registerFcmToken(context.applicationContext, user.uid)
                schedule(context.applicationContext)
                callback(true, null)
            } else {
                user.sendEmailVerification()
                    .addOnSuccessListener { callback(true, null) }
                    .addOnFailureListener { callback(false, "Perfil guardado, pero no se pudo reenviar el correo.") }
            }
        }
    }

    fun reloadVerification(context: Context, callback: (Boolean, String?) -> Unit) {
        val user = FirebaseAuth.getInstance().currentUser
        if (user == null || user.isAnonymous) {
            callback(false, "No hay una cuenta pendiente de verificación.")
            return
        }
        user.reload()
            .addOnSuccessListener {
                if (!user.isEmailVerified) {
                    callback(true, null)
                    return@addOnSuccessListener
                }
                user.getIdToken(true)
                    .addOnSuccessListener {
                        switchLocalAccount(context.applicationContext, user.uid)
                        registerFcmToken(context.applicationContext, user.uid)
                        schedule(context.applicationContext)
                        callback(true, null)
                    }
                    .addOnFailureListener {
                        callback(false, "No se pudo actualizar la sesión. Comprueba tu conexión.")
                    }
            }
            .addOnFailureListener {
                callback(false, "No se pudo actualizar la cuenta. Comprueba tu conexión.")
            }
    }

    fun resendVerification(callback: (Boolean, String?) -> Unit) {
        val user = FirebaseAuth.getInstance().currentUser
        if (user == null || user.isAnonymous) {
            callback(false, "No hay una cuenta pendiente de verificación.")
            return
        }
        user.sendEmailVerification()
            .addOnSuccessListener { callback(true, null) }
            .addOnFailureListener {
                callback(false, "No se pudo enviar el correo. Comprueba la conexión e inténtalo más tarde.")
            }
    }

    fun signOut(callback: () -> Unit) {
        val auth = FirebaseAuth.getInstance()
        val user = auth.currentUser
        if (user == null || user.isAnonymous) {
            auth.signOut()
            callback()
            return
        }
        FirebaseMessaging.getInstance().token
            .continueWithTask { tokenTask ->
                val token = tokenTask.result
                if (token.isNullOrBlank()) {
                    com.google.android.gms.tasks.Tasks.forResult<Void>(null)
                } else {
                    FirebaseFirestore.getInstance()
                        .collection("users").document(user.uid)
                        .collection("devices").document(stableDocumentId(token))
                        .delete()
                }
            }
            .addOnCompleteListener {
                if (!it.isSuccessful) Log.w(TAG, "FCM token could not be removed at sign-out", it.exception)
                auth.signOut()
                callback()
            }
    }

    private fun saveProfile(user: com.google.firebase.auth.FirebaseUser, username: String, callback: (Exception?) -> Unit) {
        val normalized = username.trim().lowercase(Locale.ROOT)
        val database = FirebaseFirestore.getInstance()
        val profileRef = database.collection("users").document(user.uid)
        val usernameRef = database.collection("usernames").document(normalized)
        database.runTransaction { transaction ->
            val profile = transaction.get(profileRef)
            val usernameDocument = transaction.get(usernameRef)
            val existingOwner = usernameDocument.getString("uid")
            if (usernameDocument.exists() && existingOwner != user.uid) {
                throw UsernameTakenException()
            }
            val previousUsername = profile.getString("usernameNormalized")
            val previousRef = if (!previousUsername.isNullOrBlank() && previousUsername != normalized) {
                database.collection("usernames").document(previousUsername)
            } else null
            val previous = previousRef?.let { transaction.get(it) }
            if (previous?.getString("uid") == user.uid) previousRef?.let { transaction.delete(it) }

            val profileData = mutableMapOf<String, Any>(
                "uid" to user.uid,
                "email" to (user.email ?: ""),
                "emailVerified" to user.isEmailVerified,
                "username" to username.trim(),
                "usernameNormalized" to normalized,
                "updatedAt" to FieldValue.serverTimestamp()
            )
            if (!profile.exists()) profileData["createdAt"] = FieldValue.serverTimestamp()
            transaction.set(usernameRef, mapOf(
                "uid" to user.uid,
                "username" to normalized,
                "updatedAt" to FieldValue.serverTimestamp()
            ))
            transaction.set(profileRef, profileData, SetOptions.merge())
            true
        }.addOnSuccessListener {
            callback(null)
        }.addOnFailureListener { error ->
            callback(error)
        }
    }

    private class UsernameTakenException : IllegalStateException("USERNAME_TAKEN")

    fun switchLocalAccount(context: Context, uid: String) {
        val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val previousUid = prefs.getString("owner_uid", null)
        if (previousUid == uid) return
        if (previousUid == null && uid.isBlank()) return
        if (previousUid == null && uid.isNotBlank()) {
            prefs.edit().putString("owner_uid", uid).commit()
            return
        }
        if (!previousUid.isNullOrBlank()) {
            val snapshot = JSONObject()
                .put("web_visits", prefs.getString("web_visits", "[]"))
                .put("occurrence_states", prefs.getString("occurrence_states", "[]"))
                .put("pending_sync", prefs.getString("pending_sync", "[]"))
            context.getSharedPreferences(snapshotName(previousUid), Context.MODE_PRIVATE)
                .edit().putString("snapshot", snapshot.toString()).commit()
        }
        val editor = prefs.edit()
            .remove("web_visits")
            .remove("occurrence_states")
            .remove("pending_sync")
            .putString("owner_uid", uid)
        if (uid.isNotBlank()) {
            val saved = context.getSharedPreferences(snapshotName(uid), Context.MODE_PRIVATE)
                .getString("snapshot", null)
            if (saved != null) {
                val snapshot = JSONObject(saved)
                editor.putString("web_visits", snapshot.optString("web_visits", "[]"))
                    .putString("occurrence_states", snapshot.optString("occurrence_states", "[]"))
                    .putString("pending_sync", snapshot.optString("pending_sync", "[]"))
            }
        }
        editor.commit()
    }

    private fun snapshotName(uid: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(uid.toByteArray(Charsets.UTF_8))
            .take(12)
            .joinToString("") { "%02x".format(it) }
        return "agenda_account_$digest"
    }

    private fun installAppCheckProvider() {
        if (!appCheckInstalled.compareAndSet(false, true)) return
        val factory = if (BuildConfig.DEBUG) {
            DebugAppCheckProviderFactory.getInstance()
        } else {
            PlayIntegrityAppCheckProviderFactory.getInstance()
        }
        FirebaseAppCheck.getInstance().installAppCheckProviderFactory(factory)
    }

    private fun syncPending(context: Context, callback: ((Boolean, String, String?) -> Unit)? = null) {
        if (!BuildConfig.FCM_CONFIGURED || FirebaseApp.initializeApp(context) == null) {
            callback?.invoke(false, "Firebase no está configurado.", null)
            return
        }
        installAppCheckProvider()
        val user = FirebaseAuth.getInstance().currentUser
        if (user == null || user.isAnonymous || !user.isEmailVerified) {
            callback?.invoke(false, "No hay una sesión Firebase activa.", null)
            return
        }
        val ownerUid = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .getString("owner_uid", null)
        if (ownerUid != user.uid) {
            callback?.invoke(false, "Los datos locales están asociados a otra cuenta.", null)
            return
        }
        Thread {
            try {
                val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                val pending = JSONArray(preferences.getString("pending_sync", "[]"))
                val pendingChanges = (0 until pending.length())
                    .mapNotNull { pending.optJSONObject(it) }
                val database = FirebaseFirestore.getInstance()
                for (change in pendingChanges) {
                    applyChange(database, user.uid, change)
                    acknowledgeNativeQueue(context, listOf(change))
                }
                val userRef = database.collection("users").document(user.uid)
                val visitsSnapshot = Tasks.await(userRef.collection("visits").get(Source.SERVER))
                val statesSnapshot = Tasks.await(userRef.collection("occurrenceStates").get(Source.SERVER))
                val response = JSONObject()
                    .put("visits", JSONArray().apply {
                        visitsSnapshot.documents.forEach { document ->
                            document.data?.let { put(it.toJsonObject()) }
                        }
                    })
                    .put("occurrenceStates", JSONArray().apply {
                        statesSnapshot.documents.forEach { document ->
                            document.data?.let { put(it.toJsonObject()) }
                        }
                    })
                updateReminderSnapshots(context, response)
                NativeVisitReminder.schedule(context)
                callback?.invoke(true, response.toString(), null)
            } catch (error: Exception) {
                Log.e(TAG, "Visit sync failed; changes remain queued locally", error)
                callback?.invoke(false, "", "No se pudo sincronizar; tus cambios siguen guardados y se reintentará cuando vuelva la conexión.")
            }
        }.start()
    }

    private fun acknowledgeNativeQueue(context: Context, sent: List<JSONObject>) {
        val acknowledged = sent.associate { it.optString("changeId") to it.optString("updatedAt") }
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        synchronized(this) {
            val current = JSONArray(preferences.getString("pending_sync", "[]"))
            val remaining = JSONArray()
            for (index in 0 until current.length()) {
                val item = current.optJSONObject(index) ?: continue
                if (acknowledged[item.optString("changeId")] != item.optString("updatedAt")) remaining.put(item)
            }
            preferences.edit().putString("pending_sync", remaining.toString()).apply()
        }
    }

    private fun updateReminderSnapshots(context: Context, response: JSONObject) {
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val pending = JSONArray(preferences.getString("pending_sync", "[]"))
        val pendingVisitIds = mutableSetOf<String>()
        val pendingStateIds = mutableSetOf<String>()
        for (index in 0 until pending.length()) {
            val change = pending.optJSONObject(index) ?: continue
            if (change.optString("entityType") == "visit") pendingVisitIds += change.optString("entityId")
            else pendingStateIds += change.optString("entityId")
        }
        val visits = mergeSnapshot(
            JSONArray(preferences.getString("web_visits", "[]")),
            response.optJSONArray("visits") ?: JSONArray(),
            "id",
            pendingVisitIds
        )
        val states = mergeSnapshot(
            JSONArray(preferences.getString("occurrence_states", "[]")),
            response.optJSONArray("occurrenceStates") ?: JSONArray(),
            "occurrenceId",
            pendingStateIds
        )
        preferences.edit()
            .putString("web_visits", visits.toString())
            .putString("occurrence_states", states.toString())
            .apply()
    }

    private fun mergeSnapshot(local: JSONArray, remote: JSONArray, idKey: String, pendingIds: Set<String>): JSONArray {
        val byId = linkedMapOf<String, JSONObject>()
        for (index in 0 until local.length()) local.optJSONObject(index)?.let { byId[it.optString(idKey)] = it }
        for (index in 0 until remote.length()) {
            val item = remote.optJSONObject(index) ?: continue
            val id = item.optString(idKey)
            if (id.isBlank() || id in pendingIds) continue
            val existing = byId[id]
            val localTime = existing?.optString("lastModified")?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0L
            val remoteTime = item.optString("lastModified").let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0L
            if (existing == null || remoteTime >= localTime) byId[id] = item
        }
        return JSONArray().apply { byId.values.forEach(::put) }
    }

    private fun applyChange(database: FirebaseFirestore, uid: String, change: JSONObject) {
        val entityType = change.optString("entityType")
        val entityId = change.optString("entityId")
        require(entityId.isNotBlank()) { "A sync change is missing its entity ID." }
        val collection = when (entityType) {
            "visit" -> "visits"
            "occurrence" -> "occurrenceStates"
            else -> throw IllegalArgumentException("Unsupported sync entity: $entityType")
        }
        val documentId = if (entityType == "occurrence") stableDocumentId(entityId) else safeDocumentId(entityId)
        val document = database.collection("users").document(uid)
            .collection(collection).document(documentId)
        val payload = change.optJSONObject("payload")
            ?: throw IllegalArgumentException("A sync change is missing its payload.")
        val data = payload.toFirestoreMap().toMutableMap()
        val updatedAt = change.optString("updatedAt").ifBlank { payload.optString("lastModified") }
        data["lastModified"] = updatedAt
        data["deleted"] = change.optString("operation") == "delete" || payload.optBoolean("deleted")
        if (entityType == "visit") {
            data["id"] = entityId
            data["timezone"] = java.time.ZoneId.systemDefault().id
        } else {
            data["occurrenceId"] = entityId
        }

        Tasks.await(database.runTransaction { transaction ->
            val remote = transaction.get(document)
            val remoteTimestamp = remote.getString("lastModified")?.toEpochMillis() ?: 0L
            val localTimestamp = updatedAt.toEpochMillis() ?: 0L
            if (!remote.exists() || localTimestamp >= remoteTimestamp) transaction.set(document, data)
            true
        })
    }

    private fun JSONObject.toFirestoreMap(): Map<String, Any> {
        val result = mutableMapOf<String, Any>()
        val keys = keys()
        while (keys.hasNext()) {
            val key = keys.next()
            when (val value = opt(key)) {
                null, JSONObject.NULL -> Unit
                is JSONObject -> result[key] = value.toFirestoreMap()
                is JSONArray -> result[key] = value.toFirestoreList()
                else -> result[key] = value
            }
        }
        return result
    }

    private fun JSONArray.toFirestoreList(): List<Any?> =
        (0 until length()).map { index ->
            when (val value = opt(index)) {
                null, JSONObject.NULL -> null
                is JSONObject -> value.toFirestoreMap()
                is JSONArray -> value.toFirestoreList()
                else -> value
            }
        }

    private fun Map<String, Any>.toJsonObject(): JSONObject {
        val result = JSONObject()
        forEach { (key, value) -> result.put(key, value.toJsonValue()) }
        return result
    }

    private fun Any?.toJsonValue(): Any = when (this) {
        null -> JSONObject.NULL
        is Map<*, *> -> JSONObject().apply {
            entries.forEach { (key, value) -> if (key is String) put(key, value.toJsonValue()) }
        }
        is List<*> -> JSONArray().apply { forEach { put(it.toJsonValue()) } }
        is com.google.firebase.Timestamp -> toDate().toInstant().toString()
        is java.util.Date -> toInstant().toString()
        else -> this
    }

    private fun safeDocumentId(value: String): String =
        if (value.matches(Regex("^[A-Za-z0-9_-]{1,128}$"))) value else stableDocumentId(value)

    private fun stableDocumentId(value: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun String.toEpochMillis(): Long? =
        runCatching { java.time.Instant.parse(this).toEpochMilli() }.getOrNull()

    private fun safeAuthError(error: Exception): String = when ((error as? FirebaseAuthException)?.errorCode) {
        "ERROR_OPERATION_NOT_ALLOWED" -> "Firebase no tiene activado Email/Password en Authentication."
        "ERROR_EMAIL_ALREADY_IN_USE" -> "Ese correo ya tiene una cuenta. Inicia sesión con ese correo."
        "ERROR_INVALID_EMAIL" -> "El formato del correo electrónico no es válido."
        "ERROR_WEAK_PASSWORD" -> "La contraseña no cumple los requisitos de Firebase."
        "ERROR_TOO_MANY_REQUESTS" -> "Firebase limitó temporalmente los intentos. Espera e inténtalo de nuevo."
        "ERROR_NETWORK_REQUEST_FAILED" -> "No hay conexión con Firebase. Comprueba internet e inténtalo de nuevo."
        "ERROR_APP_NOT_AUTHORIZED" -> "Firebase rechazó esta versión. Revisa el paquete y la configuración de App Check."
        else -> "No se pudo completar la autenticación. Revisa Firebase Authentication, la conexión y los datos."
    }

    private fun safeProfileError(error: Exception): String = when {
        error is UsernameTakenException -> "Ese nombre de usuario ya está ocupado. Elige otro alias."
        error is FirebaseFirestoreException && error.code == FirebaseFirestoreException.Code.PERMISSION_DENIED ->
            "Firestore rechazó el perfil. Revisa las reglas publicadas y el token de App Check."
        else -> "No se pudo guardar el perfil en Firestore. Revisa la conexión e inténtalo de nuevo."
    }

    private fun safeLoginError(error: Exception): String =
        if ((error as? FirebaseAuthException)?.errorCode == "ERROR_NETWORK_REQUEST_FAILED") {
            "No hay conexión con Firebase. Comprueba tu red e inténtalo de nuevo."
        } else {
            "Correo o contraseña incorrectos."
        }

    class AgendaCloudSyncWorker(context: Context, parameters: WorkerParameters) :
            CoroutineWorker(context, parameters) {
        override suspend fun doWork(): Result {
            val user = FirebaseAuth.getInstance().currentUser
            if (!BuildConfig.FCM_CONFIGURED || user == null || user.isAnonymous || !user.isEmailVerified) return Result.success()
            return try {
                val result = kotlinx.coroutines.suspendCancellableCoroutine<Pair<Boolean, String>> { continuation ->
                    syncPending(applicationContext) { success, response, _ ->
                        if (continuation.isActive) continuation.resume(success to response)
                    }
                }
                if (result.first) Result.success() else Result.retry()
            } catch (error: Exception) {
                Log.e(TAG, "Background agenda sync failed", error)
                Result.retry()
            }
        }
    }
}
