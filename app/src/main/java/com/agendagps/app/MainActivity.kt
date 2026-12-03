package com.agendagps.app

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.location.Priority
import com.google.android.gms.location.LocationServices
import com.google.android.gms.tasks.CancellationTokenSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val dao by lazy { AgendaDatabase.get(applicationContext).eventDao() }
    private val locationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (result[Manifest.permission.ACCESS_FINE_LOCATION] == true) {
                lifecycleScope.launch(Dispatchers.IO) {
                    GeofenceManager.sync(this@MainActivity, dao.upcoming(System.currentTimeMillis()))
                }
            } else if (result[Manifest.permission.ACCESS_COARSE_LOCATION] == true) {
                Toast.makeText(
                    this,
                    "Ubicación aproximada disponible; las alertas cercanas necesitan ubicación precisa.",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                Toast.makeText(
                    this,
                    "Sin permiso de ubicación no se puede guardar tu posición ni activar alertas cercanas.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                AgendaScreen(
                    dao = dao,
                    onRequestLocation = { requestLocationPermissions() },
                    onEnableGeofences = { requestGeofenceAccess() },
                    onUseCurrentLocation = { callback -> getCurrentLocation(callback) }
                )
            }
        }
    }

    private fun requestLocationPermissions() {
        val permissions = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= 33) permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        locationPermissionLauncher.launch(permissions.toTypedArray())
    }

    private fun requestGeofenceAccess() {
        if (!GeofenceManager.hasLocationPermission(this)) {
            requestLocationPermissions()
            Toast.makeText(this, "Después, vuelve a tocar «Activar alertas cercanas».", Toast.LENGTH_LONG).show()
            return
        }
        if (!GeofenceManager.hasBackgroundPermission(this)) {
            Toast.makeText(
                this,
                "Para alertas cuando la app esté cerrada, permite ubicación «Todo el tiempo» en Permisos > Ubicación.",
                Toast.LENGTH_LONG
            ).show()
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                )
            )
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            GeofenceManager.sync(this@MainActivity, dao.upcoming(System.currentTimeMillis()))
            withContext(Dispatchers.Main) {
                Toast.makeText(this@MainActivity, "Alertas cercanas actualizadas.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun getCurrentLocation(callback: (Double, Double) -> Unit) {
        if (!GeofenceManager.hasLocationPermission(this)) {
            requestLocationPermissions()
            Toast.makeText(this, "Concede permiso de ubicación y vuelve a intentarlo.", Toast.LENGTH_LONG).show()
            return
        }
        try {
            LocationServices.getFusedLocationProviderClient(this)
                .getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, CancellationTokenSource().token)
                .addOnSuccessListener { location ->
                    if (location == null) {
                        Toast.makeText(this, "Ubicación no disponible; activa el GPS e inténtalo de nuevo.", Toast.LENGTH_LONG).show()
                    } else callback(location.latitude, location.longitude)
                }
                .addOnFailureListener {
                    Toast.makeText(this, "No se pudo obtener la ubicación: ${it.localizedMessage}", Toast.LENGTH_LONG).show()
                }
        } catch (error: SecurityException) {
            Toast.makeText(this, "Permiso de ubicación denegado.", Toast.LENGTH_LONG).show()
        }
    }
}

@Composable
private fun AgendaScreen(
    dao: EventDao,
    onRequestLocation: () -> Unit,
    onEnableGeofences: () -> Unit,
    onUseCurrentLocation: ((Double, Double) -> Unit) -> Unit
) {
    val context = LocalContext.current
    val events by dao.observeAll().collectAsState(initial = emptyList())
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf<EventEntity?>(null) }
    var showForm by remember { mutableStateOf(false) }
    var showMap by remember { mutableStateOf(false) }
    var currentLocation by remember { mutableStateOf<Pair<Double, Double>?>(null) }

    LaunchedEffect(events) {
        withContext(Dispatchers.IO) {
            GeofenceManager.sync(context, events.filter { it.eventTime >= System.currentTimeMillis() })
        }
    }

    Scaffold { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("Agenda GPS", style = MaterialTheme.typography.headlineMedium)
            Text(
                "Eventos de hoy y próximos · alertas por ubicación",
                style = MaterialTheme.typography.bodyMedium
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { editing = null; showForm = true }) { Text("＋ Evento") }
                OutlinedButton(onClick = { showMap = !showMap }) {
                    Text(if (showMap) "Ver agenda" else "Ver mapa")
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onRequestLocation) { Text("Permisos") }
                OutlinedButton(onClick = onEnableGeofences) { Text("Activar alertas cercanas") }
            }
            if (showMap) {
                OpenStreetMap(
                    events = events.filter { isToday(it.eventTime) && it.latitude != null && it.longitude != null },
                    modifier = Modifier.fillMaxWidth().weight(1f)
                )
                if (events.none { isToday(it.eventTime) && it.latitude != null && it.longitude != null }) {
                    Text("Añade coordenadas a un evento de hoy para verlo en el mapa.")
                }
            } else {
                val todaysEvents = events.filter { isToday(it.eventTime) }
                Text(if (todaysEvents.isEmpty()) "Hoy todavía no tienes eventos." else "Hoy")
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(todaysEvents, key = { it.id }) { event ->
                        EventCard(
                            event = event,
                            currentLocation = currentLocation,
                            onEdit = { editing = event; showForm = true },
                            onDelete = {
                                scope.launch(Dispatchers.IO) { dao.delete(event) }
                            },
                            onLocate = {
                                onUseCurrentLocation { lat, lon -> currentLocation = lat to lon }
                            }
                        )
                    }
                    val upcoming = events.filter { !isToday(it.eventTime) }
                    if (upcoming.isNotEmpty()) {
                        item { Text("Próximos eventos", style = MaterialTheme.typography.titleMedium) }
                        items(upcoming, key = { it.id }) { event ->
                            EventCard(
                                event = event,
                                currentLocation = currentLocation,
                                onEdit = { editing = event; showForm = true },
                                onDelete = { scope.launch(Dispatchers.IO) { dao.delete(event) } },
                                onLocate = {
                                    onUseCurrentLocation { lat, lon -> currentLocation = lat to lon }
                                }
                            )
                        }
                    }
                }
                Text(
                    "Los tiempos mostrados son estimaciones base; el tráfico en tiempo real requiere configurar una clave de Google Routes API.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }

    if (showForm) {
        EventDialog(
            initial = editing,
            onDismiss = { showForm = false },
            onUseCurrentLocation = onUseCurrentLocation,
            onSave = { event ->
                scope.launch(Dispatchers.IO) {
                    if (event.id == 0L) dao.insert(event) else dao.update(event)
                }
                showForm = false
            }
        )
    }
}

@Composable
private fun EventCard(
    event: EventEntity,
    currentLocation: Pair<Double, Double>?,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onLocate: () -> Unit
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.fillMaxWidth().padding(12.dp)) {
            Text(event.title, style = MaterialTheme.typography.titleMedium)
            Text(formatDate(event.eventTime))
            if (event.place.isNotBlank()) Text(event.place)
            if (event.latitude != null && event.longitude != null && currentLocation != null) {
                val km = distanceKm(
                    currentLocation.first,
                    currentLocation.second,
                    event.latitude,
                    event.longitude
                )
                val minutes = (km / 30.0 * 60.0).toInt().coerceAtLeast(1)
                Text(String.format(Locale.getDefault(), "%.1f km · ~%d min (estimación sin tráfico)", km, minutes))
            } else if (event.latitude != null) {
                Text(String.format(Locale.getDefault(), "%.5f, %.5f", event.latitude, event.longitude))
            }
            if (event.description.isNotBlank()) Text(event.description)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(onClick = onEdit) { Text("Editar") }
                TextButton(onClick = onDelete) { Text("Eliminar") }
                if (event.latitude != null) TextButton(onClick = onLocate) { Text("Mi distancia") }
            }
        }
    }
}

@Composable
private fun EventDialog(
    initial: EventEntity?,
    onDismiss: () -> Unit,
    onUseCurrentLocation: ((Double, Double) -> Unit) -> Unit,
    onSave: (EventEntity) -> Unit
) {
    var title by remember(initial) { mutableStateOf(initial?.title.orEmpty()) }
    var place by remember(initial) { mutableStateOf(initial?.place.orEmpty()) }
    var description by remember(initial) { mutableStateOf(initial?.description.orEmpty()) }
    var latitude by remember(initial) { mutableStateOf(initial?.latitude?.toString().orEmpty()) }
    var longitude by remember(initial) { mutableStateOf(initial?.longitude?.toString().orEmpty()) }
    val defaultTime = initial?.eventTime ?: (System.currentTimeMillis() + 60 * 60 * 1000)
    var dateTime by remember(initial) { mutableStateOf(editableDate(defaultTime)) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "Nuevo evento" else "Editar evento") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().height(480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(title, { title = it }, label = { Text("Título") }, singleLine = true)
                OutlinedTextField(place, { place = it }, label = { Text("Lugar / dirección") })
                OutlinedTextField(
                    dateTime,
                    { dateTime = it },
                    label = { Text("Fecha y hora (AAAA-MM-DD HH:MM)") },
                    singleLine = true
                )
                OutlinedTextField(latitude, { latitude = it }, label = { Text("Latitud") }, singleLine = true)
                OutlinedTextField(longitude, { longitude = it }, label = { Text("Longitud") }, singleLine = true)
                OutlinedButton(
                    onClick = {
                        onUseCurrentLocation { lat, lon ->
                            latitude = lat.toString()
                            longitude = lon.toString()
                        }
                    }
                ) { Text("Usar mi ubicación") }
                OutlinedTextField(
                    description,
                    { description = it },
                    label = { Text("Notas") },
                    minLines = 2
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Text("Introduce coordenadas manualmente o usa tu ubicación actual.")
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val parsedTime = runCatching { parseEditableDate(dateTime) }.getOrNull()
                val lat = latitude.toDoubleOrNull()
                val lon = longitude.toDoubleOrNull()
                if (title.isBlank()) error = "El título es obligatorio."
                else if (parsedTime == null) error = "Usa el formato de fecha y hora indicado."
                else if ((latitude.isNotBlank() && lat == null) || (longitude.isNotBlank() && lon == null)) {
                    error = "Las coordenadas deben ser números."
                } else if ((lat == null) != (lon == null)) {
                    error = "Indica ambas coordenadas o deja ambas vacías."
                } else if (lat != null && (lat !in -90.0..90.0 || lon == null || lon !in -180.0..180.0)) {
                    error = "Las coordenadas están fuera de rango."
                } else {
                    onSave(
                        EventEntity(
                            id = initial?.id ?: 0,
                            title = title.trim(),
                            description = description.trim(),
                            place = place.trim(),
                            eventTime = parsedTime!!,
                            latitude = lat,
                            longitude = lon
                        )
                    )
                }
            }) { Text("Guardar") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } }
    )
}

@Composable
private fun OpenStreetMap(events: List<EventEntity>, modifier: Modifier = Modifier) {
    var webView by remember { mutableStateOf<android.webkit.WebView?>(null) }
    AndroidView(
        modifier = modifier,
        factory = { context ->
            android.webkit.WebView(context).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                webViewClient = object : android.webkit.WebViewClient() {
                    override fun onPageFinished(view: android.webkit.WebView, url: String) {
                        (view.tag as? String)?.let { view.evaluateJavascript(it, null) }
                    }
                }
                loadUrl("file:///android_asset/map.html")
                webView = this
            }
        },
        update = {
            val markers = JSONArray()
            events.forEach { event ->
                markers.put(
                    JSONObject()
                        .put("title", event.title)
                        .put("place", event.place)
                        .put("time", formatDate(event.eventTime))
                        .put("lat", event.latitude)
                        .put("lon", event.longitude)
                )
            }
            val script = "window.setEvents && window.setEvents($markers)"
            webView?.let {
                it.tag = script
                it.evaluateJavascript(script, null)
            }
        }
    )
}

private fun isToday(time: Long): Boolean {
    val zone = ZoneId.systemDefault()
    return Instant.ofEpochMilli(time).atZone(zone).toLocalDate() ==
        LocalDateTime.now(zone).toLocalDate()
}

private fun formatDate(time: Long): String =
    Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("EEE d MMM, HH:mm", Locale.getDefault()))

private fun editableDate(time: Long): String =
    Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.getDefault()))

private fun parseEditableDate(value: String): Long =
    LocalDateTime.parse(value, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
        .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

private fun distanceKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val earthRadius = 6371.0
    val dLat = Math.toRadians(lat2 - lat1)
    val dLon = Math.toRadians(lon2 - lon1)
    val a = Math.sin(dLat / 2).let { it * it } +
        Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) *
        Math.sin(dLon / 2).let { it * it }
    return earthRadius * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a))
}
