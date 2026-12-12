# kiku

![licencia](https://img.shields.io/badge/licencia-Apache--2.0-blue)
![android](https://img.shields.io/badge/android-8.0%2B-3ddc84)
![version](https://img.shields.io/badge/version-2.1.0-2ea043)

Reproductor Android de música autoalojada (Subsonic / Navidrome / OpenSubsonic) con
**control remoto por LAN**: la app se anuncia en la red y acepta comandos de un mando de
escritorio tras un emparejamiento con PIN.

La app sigue siendo un reproductor completo por sí sola. El control remoto es opcional,
pasivo y aislado: si no hay PC, no hay red o el servidor no arranca, la música suena igual.

```
┌────────────────┐   WS :30001 (token)   ┌─────────────────┐
│  mando de PC   │ ────────────────────> │  kiku (esta)    │
│  kiku-remote   │ <──── notificaciones  │  Media3 + FGS   │
└────────────────┘                       └─────────────────┘
        └── descubre por mDNS / UDP / escaneo
```

<p align="left">
  <img src="docs/icon.png" alt="kiku" width="140">
  <img src="docs/mando.png" alt="mando de PC" width="420">
</p>

> El icono de la app es el nuevo (ámbar `#f4d35e`, onda de un solo trazo).
> La captura de la derecha es el mando de PC controlando el móvil.


---

## Qué añade este fork

| Añadido | Detalle |
|---|---|
| **Servidor de control** | WebSocket en `:30001`, autenticado por token, protocolo v1.1 con `reqId` |
| **Descubrimiento** | mDNS `_kiku._tcp` (+ `_chora-remote._tcp` legacy) con `MulticastLock` + UDP `:30002` |
| **Emparejamiento** | PIN de 6 dígitos → token permanente (la app guarda solo su SHA-256) |
| **Desvinculación** | acción "Desvincular PCs" en la notificación (revoca tokens, cierra sockets `1008` y regenera PIN) |
| **Playlists, cola y búsqueda** | CRUD de playlists (Navidrome/Subsonic), gestión de cola, búsqueda en servidor, volumen y repetición |
| **Identidad propia** | `applicationId` = `me.alpefe.kiku`, instalable junto a la app original |

El motor de reproducción es el del proyecto original: Subsonic/Navidrome/OpenSubsonic, playlists, Android Auto
y TV, letras sincronizadas, descargas, radio, transcoding.

---

## Instalación

Descarga el APK del [último release](../../releases/latest) e instálalo (sideload).

```bash
adb install -r kiku-2.1.0.apk
```

- Requiere **Android 8.0+**.
- Es una **app independiente**: no actualiza la app original de Play Store/F-Droid; conviven.
- Firmada con clave propia (`CN=Alex, O=AlPeFe`), así que las actualizaciones se instalan
  encima sin desinstalar.

---

## Uso

### Como reproductor

Igual que el reproductor original: añade un servidor (Navidrome, Subsonic) o usa la biblioteca local.

### Como receptor del mando

1. Abre la app y pon algo a sonar (el servicio es donde vive el servidor de control).
2. En el PC, arranca [kiku-remote](https://github.com/AlPeFe/kiku-remote) y pulsa
   *Buscar dispositivo*.
3. En el móvil aparece una notificación: **"Control remoto · PIN 123456"**.
4. Escribe ese PIN en el PC. Una sola vez.

La notificación también trae la acción **"Desvincular PCs"**, que revoca todos los tokens.

### Permisos que necesitas conceder

| Permiso | Para qué |
|---|---|
| `POST_NOTIFICATIONS` | ver el PIN (Android 13+). Si lo deniegas, no hay forma de emparejar |
| `ACCESS_LOCAL_NETWORK` | **obligatorio en Android 17**: sin él la LAN queda bloqueada |
| `CHANGE_WIFI_MULTICAST_STATE` | mantener `MulticastLock` activo para mDNS en reposo |
| `INTERNET` | ya lo usaba la app |

En Android 13 (FiiO M21) el segundo no aplica. En Android 17 se pide al arrancar; si lo
deniegas, el servidor no será alcanzable aunque la app funcione.

---

## Cómo funciona

| Pieza | Fichero |
|---|---|
| Servidor WS + mDNS + UDP + auth | `app/src/main/java/com/craftworks/music/player/RemoteControlServer.kt` |
| PIN y tokens (SHA-256) | `.../player/PairingStore.kt` |
| Notificación con PIN y desvincular | `.../player/RemoteNotification.kt` |
| Receiver del botón desvincular | `.../player/RemoteUnpairReceiver.kt` |
| Arranque y parada | `.../player/MusicService.kt` (tras crear la sesión Media3) |

El servidor arranca cuando se crea el servicio de reproducción y se para en `onDestroy`.

### Aislamiento (importante)

- Solo `MusicService` referencia las clases remotas; ninguna pantalla ni repositorio.
- El listener de Media3 está envuelto para que una excepción **nunca** llegue al hilo de
  ExoPlayer (eso pararía la música).
- Los accesos al `Player` se hacen siempre en el hilo principal.

### Comportamiento en reposo (medido)

Con música sonando y el móvil en **deep idle (Doze)**: la conexión sigue viva, la posición
avanza y el servicio permanece en foreground. Igual con el reproductor pausado y en
*App Standby*. Si el sistema **mata el proceso**, el mando pierde la conexión y se recupera
solo al reabrir la app (token persistente, sin volver a pedir PIN).

---

## Protocolo

Contrato completo en [PROTOCOL.md](PROTOCOL.md) (v1.1, retrocompatible con v1). Resumen:

```json
// PC → app
{"type":"auth","data":"{\"token\":\"<64 hex>\"}"}
{"type":"command","token":"<64 hex>","reqId":"1","data":"{\"command\":\"next\",\"data\":\"\"}"}

// app → PC
{"type":"hello","data":"{\"name\":\"kiku M21\",\"pairing\":true,\"protocol\":\"1.1\",\"supportsPlaylists\":true}"}
{"type":"notification","data":"{\"currentTrack\":{...}}"}
```

Comandos:
- **Reproducción**: `play`, `pause`, `next`, `prev`, `seek`, `skipTo`, `shufflePlaylist`, `repeatMode`, `volume`, `state`, `unpair`.
- **Playlists**: `getPlaylists`, `getPlaylistSongs`, `playPlaylist`, `createPlaylist`, `addToPlaylist`, `removeFromPlaylist`, `deletePlaylist`.
- **Biblioteca y cola**: `getAlbums`, `getAlbumSongs`, `playAlbum`, `getSongs`, `search`, `playSong`, `playAll`, `playLibrary`, `getQueue`, `addToQueue`, `playNext`, `removeFromQueue`, `moveQueueItem`, `clearQueue`.

---

## Compilar

Requisitos: JDK 21 y Android SDK 37.

```bash
export JAVA_HOME=~/opt/jdk-21.0.13.1+2   # o tu JDK 21
export ANDROID_HOME=~/Android/Sdk
./gradlew :app:assembleRelease
# APK: app/build/outputs/apk/release/app-release.apk
```

Firma: se lee de `keystore.properties` en la raíz (no versionado):

```properties
storeFile=/ruta/a/kiku-release.jks
storePassword=…
keyAlias=alpefe
keyPassword=…
```

Sin ese fichero, el release no se firma. Para desarrollo: `./gradlew :app:assembleDebug`.

---

## Seguridad

- **Sin emparejar no hay control**: el servidor cierra la conexión (código 1008) y no
  entrega ni el estado de reproducción.
- **PIN de un solo uso**, mostrado solo en la notificación del propio dispositivo y
  regenerado al emparejar o reiniciar el servicio.
- **Tokens**: 32 bytes; la app almacena solo el `SHA-256`. Un volcado de preferencias no
  permite reutilizarlos.
- **Ámbito LAN**. No hay TLS: no expongas el puerto 30001 a Internet.
- Desvinculación manual desde la notificación.

---

## Problemas conocidos

| Síntoma | Causa | Solución |
|---|---|---|
| No aparece la notificación con el PIN | `POST_NOTIFICATIONS` denegado | Ajustes → Apps → kiku → Notificaciones |
| "PIN incorrecto" con el PIN en pantalla | versión anterior a 1.31.10 (caducaba sin refrescarse) | actualiza el APK |
| El mando no conecta | el servicio no está arrancado | pon algo a sonar en la app |
| `Address already in use` en logcat | reinicio rápido del servicio | corregido con `SO_REUSEADDR` (≥1.31.4) |
| MIUI cierra la app en reposo | ahorro de batería agresivo | *Sin restricciones* para la app |
| Solo aparecen algunas canciones locales | `is_music` nulo en MediaStore | vuelve a escanear la carpeta |

---

## Estado

Probado en dispositivo real (Xiaomi Mi Note 10 Lite, Android 12 / MIUI 13):

- servidor en `:30001` y mDNS registrado ✔
- emparejamiento con PIN real ✔
- reconexión con token tras reiniciar la app ✔
- `play` / `pause` / `next` / `prev` / `seek` / `skipTo` ✔
- cola y biblioteca desde el PC ✔
- app viva con el PC desconectado ✔

Pendiente: **FiiO M21** (Android 13) y playlists reales con Navidrome — la biblioteca local
del proyecto base no implementa playlists (`getPlaylistList` es un TODO de upstream).

---

## Licencia

Apache-2.0. La atribución del proyecto original está en [LICENSE](LICENSE) y
[NOTICE](NOTICE).
Las modificaciones viven en la rama `master`. El mando de PC es
[AlPeFe/kiku-remote](https://github.com/AlPeFe/kiku-remote) (MIT).

> Iconos de [Remix Icon](https://remixicon.com/) y [Google Icons](https://fonts.google.com/icons).
