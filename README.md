# PcRemote: Remote desktop

The RDP server of LineageOS for PCs. When the user turns **Remote desktop** on (Settings >
System > Remote desktop), another computer can connect to this PC with any RDP client
(Windows' Remote Desktop Connection, FreeRDP's `xfreerdp`/`sdl-freerdp`, [CapivaRDP](https://github.com/mateusseiboth/rdp-client-android) on Android) and
use it: see the screen, type, use the mouse, copy and paste text, and hear its sound.

![Remote desktop on, waiting for a connection.](docs/screenshots/01-remote-desktop.png)

It is off by default, and nothing listens on the network while it is off.

## Features

- **Settings screen** (`ui/`): the switch; the addresses and port to type on the other computer,
  the user name and a reminder of the password; who is connected now, with a Disconnect button;
  user name, password and port. The switch asks for a password first; the password itself is
  never stored, only its NT hash. The switch sits in a large header card whose color follows the
  server (off, starting, waiting, someone connected, failed); on a wide window the connection details
  and the settings take two columns.
- **Server**: FreeRDP's shadow server on the chosen port (3389 by default), Network Level
  Authentication (CredSSP with NTLM against a SAM file holding the NT hash), TLS with a self
  signed certificate the server creates on first start, several clients at once.
- **Screen**: the default display is mirrored into an ImageReader by an auto mirror virtual
  display (CAPTURE_VIDEO_OUTPUT); only changed areas are encoded. Graphics go through the RDP
  graphics pipeline with RemoteFX progressive, RemoteFX or planar. H.264 (AVC420, encoded by
  FreeRDP's MediaCodec backend) is off by default: Android's software H.264 decoder holds
  pictures back and clients using it stayed blank. `setprop persist.pcremote.h264 1` turns it on
  for testing (with trailing unchanged frames that push the pictures out). When the display
  changes size or rotates, the mirror is rebuilt and clients get a desktop resize.
- **Input**: keys arrive as PC scancodes and are injected (INJECT_EVENTS) as the key at that
  place on the attached keyboard's layout, with the keyboard's device id so apps use its layout;
  modifiers and Caps/Num/Scroll Lock are tracked; Unicode input from clients is typed. Mouse
  moves, the left, right, middle, back and forward buttons and both wheels are injected on the
  mirrored display.
- **Clipboard** both ways (text), only while a client is connected: READ_CLIPBOARD_IN_BACKGROUND
  lets the service follow the user's clipboard, and SUPPRESS_CLIPBOARD_ACCESS_NOTIFICATION keeps
  Android's "pasted from your clipboard" toast from showing on each copy.
- **Sound**: what apps play (media, games, unspecified) is looped back by an audio policy mix
  (MODIFY_AUDIO_ROUTING, CAPTURE_AUDIO_OUTPUT) while it keeps playing on the PC, and sent to the
  clients at 44.1 kHz stereo.
- **Cursor**: clients get the system arrow; Android does not tell apps which cursor another app
  shows.
- **Notifications**: a quiet one while waiting for connections (with the address), a visible
  one with a status bar icon and a Disconnect action while someone is connected.
- The screen and sound are only captured while someone is connected. The server starts again
  after a restart if the user left it on.

## How it works

```
Settings > System > Remote desktop ──> RemoteSettingsActivity (Compose)
                                              │ RemoteSettings (prefs: on/off, port, user, NT hash)
RemoteDesktopService (foreground) ────────────┤
  ScreenMirror ── frames ──> libpcremote_jni.so ── FreeRDP shadow server ── clients
  AudioLoopback ── PCM ───>        │  (android_subsystem.c, clients.c)
  ClipboardSync <── text ──>       │
  InputInjector <── keys, mouse ───┘
```

`jni/` is the native side: `android_subsystem.c` is the shadow server's subsystem
(`ShadowSubsystemEntry`): the app pushes frames into a back buffer, a capture thread swaps it in,
finds the changed area against the shadow surface, copies it and publishes the frame (clients
pace the capture); input callbacks go back to Kotlin. `clients.c` keeps the client list and a
clipboard (cliprdr) server per client. `pcremote_jni.c` starts and stops the server and
computes the NT hash.

FreeRDP's server pieces are built by Soong from `external/freerdp` (branch `pc` of
[mateusseiboth/FreeRDP](https://github.com/mateusseiboth/FreeRDP)), against the platform's
BoringSSL; see `android/README.md` there.

## Building and checking

Part of the platform build (`PcRemote` in `PRODUCT_PACKAGES`). Without a full build:

- `tools/typecheck.sh` compiles the Kotlin sources against the framework, Connectivity and
  androidx jars of a previous build.
- The native code can be compiled with the tree's clang against `external/freerdp` headers
  (`android/gen/` holds the generated ones).

Logs: `adb logcat -s PcRemote PcRemote/FreeRDP`. FreeRDP's own log (WLog)
goes to the `PcRemote/FreeRDP` tag at INFO; a server that does not start says which step failed
under `PcRemote`. A failed start is retried for about half a minute (for example after a crash,
while Android brings the service back).

## Integration

- `local_manifest.xml`: `external/freerdp` (branch `pc`) and `packages/apps/PcRemote`.
- `device.mk`: `PRODUCT_PACKAGES += PcRemote` (pulls in the permission files below).
- `etc/privapp-permissions-pcremote.xml`: MODIFY_AUDIO_ROUTING, CAPTURE_AUDIO_OUTPUT,
  START_FOREGROUND_SERVICES_FROM_BACKGROUND (the service comes back on its own after a restart).
- `etc/default-permissions-pcremote.xml`: POST_NOTIFICATIONS and ACCESS_LOCAL_NETWORK.
- SELinux: the app runs as `platform_app` (platform certificate); listening on a TCP port above
  1024, injecting input, mirroring the display and registering an audio policy are binder calls
  or socket operations that domain already has. No policy changes.
- Settings: the System entry lives in our Settings fork (`RemoteDesktopPreferenceController`),
  opening `org.lineageos.pcremote.action.REMOTE_DESKTOP_SETTINGS`.

## License

Apache License 2.0, see [LICENSE](LICENSE). Copyright 2026 Mateus Seiboth. Third-party code keeps its own
license (see Credits).

## Credits

- [FreeRDP](https://github.com/FreeRDP/FreeRDP), Apache License 2.0, by the FreeRDP project and
  its contributors: the shadow server, RDP stack, codecs, channels and the MediaCodec encoder.
- BoringSSL by Google (the platform's), AOSP and LineageOS (Apache License 2.0), Jetpack Compose
  and Material 3 (Apache License 2.0), Material Symbols icons (Apache License 2.0).
