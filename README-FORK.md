# Chora Remote (Android)

Fork de [Chora](https://github.com/CraftWorksMC/Chora) (Apache-2.0) que añade **control
remoto por LAN**: la app se anuncia en la red y acepta comandos de un mando de PC tras
un emparejamiento con PIN.

- `applicationId`: **`me.alpefe.chora`** (namespace `com.craftworks.music` intacto)
- Servidor WebSocket en **:30001**, mDNS `_chora-remote._tcp`, broadcast UDP **:30002**
- Emparejamiento: PIN de 6 dígitos → token permanente (la app guarda solo su SHA-256)
- Desvinculación manual desde la notificación de control remoto

Protocolo: `PROTOCOL.md` (idéntico al del repo del mando de PC).

## Independencia del mando de PC

El control remoto es **opcional y pasivo**. La app funciona igual sin PC, sin red o si el
servidor no consigue arrancar:

- Todo el subsistema remoto vive en cuatro ficheros y **solo lo referencia `MusicService`**:
  ninguna pantalla, repositorio ni el reproductor dependen de él.
- El arranque está dentro de un `try/catch`: si el puerto está ocupado, NSD falla o no hay
  red, se registra el error y la reproducción continúa con normalidad.
- El listener de Media3 que notifica cambios está envuelto: una excepción nunca sube al
  hilo de ExoPlayer (eso pararía la música).
- El servidor solo escucha; no intercepta audio, botones ni el ciclo de reproducción.
- Sin PC conectado no hay tráfico: no hay polling ni gasto de batería.

## Qué cambia respecto a upstream

| Fichero | Cambio |
|---|---|
| `player/RemoteControlServer.kt` | nuevo: WebSocket + mDNS + UDP + auth |
| `player/PairingStore.kt` | nuevo: PIN, tokens (SHA-256), revocación |
| `player/RemoteNotification.kt` | nuevo: notificación con PIN y acción "Desvincular" |
| `player/RemoteUnpairReceiver.kt` | nuevo: receiver del botón de desvincular |
| `player/MusicService.kt` | arranca el servidor tras crear la sesión Media3; lo para en `onDestroy` |
| `app/build.gradle.kts` | `applicationId`, `Java-WebSocket`, firma propia |
| `AndroidManifest.xml` | receiver de desvinculación |
| `.github/workflows/build-signed-apk.yml` | build + firma en CI |

El resto es Chora upstream: Subsonic/Navidrome, playlists, Android Auto/TV, Media3.

## Compilar

```bash
export JAVA_HOME=~/opt/jdk-21.0.13.1+2
export ANDROID_HOME=~/Android/Sdk
./gradlew :app:assembleRelease
# APK: app/build/outputs/apk/release/app-release.apk
```

Firma: lee `keystore.properties` de la raíz (no versionado):

```properties
storeFile=/ruta/a/chora-release.jks
storePassword=...
keyAlias=alpefe
keyPassword=...
```

En CI, los mismos valores como secretos: `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`.

## Instalar en el FiiO M21

```bash
adb connect <ip-del-m21>:5555
adb install -r app/build/outputs/apk/release/app-release.apk
```

El PIN aparece en la notificación "Control remoto · PIN xxxxxx" mientras el servicio
de reproducción está vivo. Si no la ves, concede notificaciones a la app.

## Permisos

- `INTERNET` (ya en upstream)
- `ACCESS_LOCAL_NETWORK` — **obligatorio en Android 17 (targetSdk 37)** para tocar la LAN;
  ya declarado y solicitado en `MainActivity`. En Android 13 (M21) no aplica.
- `POST_NOTIFICATIONS` — necesario para ver el PIN en Android 13+.

## Seguridad

- Sin `auth`/`pair` válidos el servidor cierra la conexión (1008) y no filtra el track.
- Los tokens se guardan como SHA-256: un volcado de preferencias no permite reutilizarlos.
- El PIN caduca a los 5 minutos y se invalida al usarse.
- Ámbito: LAN de confianza. No exponer el puerto a Internet.

## Estado

Compilado y firmado en local (2026-12-11). Flujo de emparejamiento probado contra el
simulador del repo del mando; **pendiente de probar en el dispositivo real**.

### Probado en dispositivo (Xiaomi Mi Note 10 Lite · Android 12 / MIUI 13)

- Instalación como app independiente `me.alpefe.chora` ✔
- Servidor escuchando en `:30001` ✔
- mDNS registrado como `Chora Mi Note 10 Lite` ✔
- Emparejamiento con el PIN real leído de la notificación ✔
- Reconexión automática con el token guardado tras reiniciar la app, sin PIN ✔
- `play` / `pause` / `next` / `prev` / `seek` aceptados sin excepciones ✔
- La app sigue viva al desconectar el PC, sin errores en logcat ✔

Bugs encontrados y corregidos en la prueba real (1.31.4):

1. `Player is accessed on the wrong thread` en `state` → todo acceso al `Player` va al hilo principal.
2. NSD `Invalid port number` → el puerto se guarda en una propiedad propia, no se lee del socket heredado.
3. `Address already in use` al reiniciar → `setReuseAddr(true)` (SO_REUSEADDR) antes de `start()`.

Pendiente de probar con contenido real: cambiar de pista requiere una biblioteca
configurada (Navidrome o local) en la app.
