# Agenda de visitas GPS

Aplicación web en `web/` empaquetada como APK Android WebView. Incluye citas recurrentes con día ancla, calendario, ubicación GPS, enlaces a Google Maps, recordatorios locales vibratorios y almacenamiento offline.

## Compilar la APK

Requiere JDK 17, Android SDK Platform 35 y Gradle 8.9 o posterior. Compila con `gradlew.bat assembleDebug`; la APK queda en `app/build/outputs/apk/debug/app-debug.apk`. Para release usa `gradlew.bat assembleRelease`. La firma release se configura mediante `AGENDA_RELEASE_PROPERTIES`; conserva la keystore y sus contraseñas fuera del repositorio.

Para habilitar cuentas y sincronización, registra una app Android con el ID `com.agendagps.app` en Firebase y coloca su `google-services.json` en `app/google-services.json` (el archivo está excluido de Git). En Firebase Console activa **Authentication → Sign-in method → Email/Password**, crea la base **Cloud Firestore** y publica `firestore.rules`. La APK solicita correo, alias y contraseña al registrarse, envía verificación por correo y bloquea la agenda hasta verificarla. El inicio de sesión usa el correo y la contraseña.

## Datos y sincronización

IndexedDB sigue siendo la agenda local principal. Android mantiene una copia en preferencias privadas para sus alarmas/recordatorios locales. Al iniciar sesión, las visitas y estados de ocurrencias se sincronizan con Firestore bajo `users/{uid}`. Se conserva una copia local separada por UID al cerrar sesión o cambiar de cuenta.

Los datos respaldados se guardan bajo el UID de Firebase: visitas en `users/{uid}/visits/{visitId}`, estados de ocurrencias en `users/{uid}/occurrenceStates/{sha256(occurrenceId)}` y tokens FCM en `users/{uid}/devices/{sha256(token)}`. Firestore restringe la lectura de tokens y solo permite al dueño verificado registrar/eliminar los suyos. El perfil/alias se guarda en `users/{uid}` y `usernames/{username}`; cada alias es único, y no contiene el correo de la persona.

La app conserva una cola de cambios offline y la sincroniza con Firestore al volver la conexión. Los cambios se fusionan por `lastModified` y los borrados se conservan como tombstones. Los datos locales preexistentes se mantienen en el primer dispositivo y se asocian a la primera cuenta que inicia sesión; no se borran al cerrar sesión. Otro teléfono recupera la copia cloud al entrar con la cuenta verificada. Mantén `google-services.json` fuera del control de versiones; no incluyas credenciales de Admin SDK en la APK.

Las reglas se pueden publicar sin desplegar Functions:

```powershell
firebase deploy --only firestore:rules --project visitas-e4bb4
```

Confirma en la consola que `visitas-e4bb4` es tu proyecto antes de publicar reglas. La APK no necesita Cloud Functions ni Blaze para los recordatorios locales: Android los revisa en el dispositivo usando WorkManager.

## Límites sin facturación

- WorkManager comprueba las visitas cada 15 minutos. Es una programación de mejor esfuerzo: Doze, restricciones del fabricante, falta de permiso o “Forzar detención” pueden retrasar o pausar los avisos. El recordatorio local no necesita conexión ni backend.
- La notificación local se programa cuando se guarda una visita y al iniciar la app si el permiso ya está concedido. En Android 13 o posterior el usuario debe aceptar el permiso del sistema una vez.
- El modo local es por dispositivo; al instalar en otro teléfono, inicia sesión/sincroniza los datos y permite notificaciones para que ese teléfono programe sus recordatorios.
- Las notificaciones push remotas mediante FCM requieren una función de servidor programada. En este proyecto la función aún no está desplegada; Cloud Functions/Scheduler requieren Blaze para su despliegue. Sin eso, usa los recordatorios locales gratuitos.
- `VisitFirebaseMessagingService` recibe mensajes FCM de datos y publica una notificación nativa con título/cuerpo y un `PendingIntent` explícito a la APK. La aplicación crea `visit-day-reminders-alarm-v2` al iniciar y declara ese canal como predeterminado para FCM.
- La pantalla de notificaciones muestra si Android aplica optimización de batería y ofrece abrir sus ajustes. La exención no se fuerza: FCM de prioridad alta suele funcionar con Doze, y la detención forzada por el usuario bloquea entregas hasta volver a abrir la app. En teléfonos con administración agresiva del fabricante, el usuario puede permitir actividad en segundo plano desde Ajustes.
- `notifyByEmail` permanece desactivado en las nuevas visitas. El correo de confirmación de cuenta lo envía Firebase Authentication. Para recordatorios por correo hace falta desplegar/configurar el servicio de email descrito en `functions/`.
- Configura Play Integrity en Firebase App Check para release. Para compilar debug, registra en Firebase el token de depuración de App Check que aparece en Logcat.

## Verificación rápida

1. Inicia sesión en la APK. En el primer inicio, acepta el permiso de notificaciones de Android.
2. Crea una visita para dentro de unos minutos y comprueba que aparece en la agenda.
3. Cierra la APK normalmente (no uses “Forzar detención”). WorkManager debería publicar el recordatorio local en la próxima comprobación, con una posible demora de hasta 15 minutos o más por restricciones de Android.
4. Verifica Ajustes → Aplicaciones → Agenda GPS → Notificaciones y que el canal “Alarmas de visitas” no esté silenciado. Si el teléfono restringe la app, usa **Ajustes de batería** en la agenda y permite actividad en segundo plano.
5. Si usas otro teléfono, inicia sesión y permite notificaciones allí también; cada dispositivo programa sus alertas locales por separado.

Los conflictos se resuelven por `lastModified` del dispositivo; si los relojes están desajustados puede prevalecer una edición distinta a la más reciente en tiempo real.
