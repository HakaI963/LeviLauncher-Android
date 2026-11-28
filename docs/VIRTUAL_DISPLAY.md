# Virtual display

This fork can host Minecraft on a display owned by the launcher instead of on the phone's
own screen. The launcher then stays alive in the background while you (or an AI agent using
the MCP server) keep the game on a small window, switch to other apps, and come back.

The setting is under Settings -> Advanced, the same place as the other experiment switches.
The choice is remembered, and it is read when the game is launched: a game that is already
running stays on the display it started on, so change the mode and then relaunch.

## The three modes

| mode | what you see | when to use |
|---|---|---|
| **Fullscreen** | the game fills the phone screen, exactly like a normal launch | normal play; the default |
| **Small window** | the game runs in a window inside the launcher, the launcher stays around it | you want the launcher controls (mods, logs, settings) next to the game |
| **Floating window** | a draggable game window on top of other apps | the game keeps running while you use a browser, a chat app or a file manager |

There is also an **off** state: the game launches the ordinary fullscreen way and no virtual
display is created. Fullscreen mode also launches the game on the normal display - the
difference is that fullscreen mode keeps the launcher's presentation layer ready, so
switching to a window later does not restart anything.

## Requirements

| requirement | detail |
|---|---|
| Android version | Android 10 (API 29) or newer. The launcher itself runs on Android 9, but the virtual display does not exist there and the switch reports it as unsupported |
| display over other apps | needed for the floating window only; the launcher asks for it the first time you pick floating mode |
| root | **not required.** The display is created by the launcher for its own game activity |
| storage / RAM | unchanged from a normal launch; the game does not run twice |

## What "keeps running in the background" means

When a virtual display is active the launcher runs a foreground service with a permanent
notification. That is what keeps the process (and the display) alive while the launcher's
window is not in front. Consequences:

- The notification stays until you go back to fullscreen/off or close the game.
- Android may still stop the service under aggressive battery management, and some vendor
  ROMs kill any background app when you swipe it away. If the game disappears when you leave
  the launcher, exempt the launcher from battery optimisation.
- When the game process is killed, the launcher is not: you return to the home screen with a
  crash entry instead of losing the whole app.

## Root, and what happens without it

The primary path needs no privileges: the launcher creates the virtual display in-process
and owns the surface the game is drawn on. If a ROM refuses that path, the launcher tries a
privileged helper process, which needs a working `su`. Without root the fallback is simply
skipped, and the failure is reported as `DISPLAY_CREATE_FAILED` in the status, after which
the game falls back to a normal launch.

Also without root: mod loading, log reading and the ELF helpers all work. Root only affects
the virtual-display fallback and whatever your mods do themselves.

## Battery and performance

- A second display is composed by the system on top of the game's own rendering. Expect a
  small, steady extra cost while a window is active, and a bit more when the launcher mirrors
  frames for its preview.
- Window size is clamped to 640x360 minimum and 1920x1080 maximum. Small windows render
  faster and heat the phone less; a full-size floating window costs about as much as
  fullscreen.
- The frame preview is what costs the most when it is visible. Closing the preview (or
  leaving the launcher) reduces it.
- Long sessions on a phone that is also charging will get warm; that is the game, not the
  display layer.
- The game is never run twice: switching modes moves the same process, it does not start a
  second one.

## Troubleshooting

| symptom | cause | fix |
|---|---|---|
| switch is greyed out / `ANDROID_VERSION_UNSUPPORTED` | Android 9 or older | use fullscreen |
| picks small window, game still fullscreen | the game was already running, or the mode is fullscreen/off | stop the game and launch it again in the new mode |
| floating window does not appear | "display over other apps" not granted | grant it in system settings, then pick floating again |
| `DISPLAY_CREATE_FAILED` | the ROM refused the in-process display | try with root, or use fullscreen |
| `NO_VIRTUAL_DISPLAY` | no display could be created when the game was launched | relaunch from the launcher with the mode already set |
| `RESIZE_UNAVAILABLE` | the backend does not support resizing in the current mode | switch to floating, or use fullscreen/small window sizes as-is |
| game dies when leaving the launcher | battery optimisation killed the service | exempt the launcher from battery optimisation |
| `ROOT_PERMISSION_DENIED` | the privileged fallback was attempted and `su` refused | not required for the app-created display; ignore it unless you need the fallback |

## Licence

The virtual-display subtree under `third_party/android-virtual-screen/` is ported from
android-virtual-screen and stays under **PolyForm Noncommercial 1.0.0**: personal,
non-commercial use only. The rest of this fork (the MCP server, crash isolation, docs, CI)
is Apache-2.0 like upstream LeviLauncher.
