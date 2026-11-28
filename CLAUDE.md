# PcRemote: notes for agents

- Never run `m`/`lunch`/Soong here. Check Kotlin with `tools/typecheck.sh` (JVM at 1.5 GB) and
  the native code with the tree's clang against `external/freerdp` headers. No tests in this
  project (the user asked).
- Off by default: nothing may listen unless the user turned the switch on and set a password.
  Never store the password, only its NT hash (RemoteSettings, SAM file in no-backup storage).
- FreeRDP changes go to `external/freerdp` (our fork, branch `pc`), never copied here. The Soong
  modules there come from `android/gen-android-bp.py`; regenerate instead of editing by hand.
- The native subsystem is called from FreeRDP's threads: `pcremote_env()` attaches them once.
  Frames: the app pushes, the capture thread swaps and publishes; `shadow_subsystem_frame_update`
  blocks until clients take the frame.
- Android app processes have no HOME: FreeRDP code that asks for a home directory fails there
  (fixed for peer settings in the fork). A host run with `env -i` reproduces it.
- Logs: WLog is routed to logcat tag `PcRemote/FreeRDP` in `RemoteNative.init` (`route_wlog`).
- HSUM: the person is user 10; the service runs in their user. Use the default display unless a
  setting says otherwise.
- Tables over if/else (scancode map, button maps, status texts), small functions, names start
  with an English verb or prefix; domain nouns may be Portuguese.
- UI text: English in `res/values`, pt-BR in `res/values-pt`; what happened and what to do, no
  em dash, no design explanations.
- README in English ending with Credits. Commits: no AI attribution lines. Do not push.
