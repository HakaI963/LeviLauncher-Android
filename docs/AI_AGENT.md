# LeviLauncher MCP: agent guide

LeviLauncher is an Android launcher for Minecraft Bedrock Edition: it runs the game from
an imported APK inside the launcher, loads native `.so` mods into the game process, and
manages instances, worlds, packs and mods. This fork adds two things that matter to an AI
agent: the game now runs in its own `:game` process (a game crash no longer kills the
launcher; you land back on the home screen with a crash entry), and the launcher hosts an
authenticated MCP server, so a model can inspect and drive the whole loop - build a native
mod, install it, launch the game, read logs and frames, tap the game, resolve symbols and
offsets, iterate - without a human repeating each step.

Everything below is about that server. Human-facing setup for the virtual display is in
[VIRTUAL_DISPLAY.md](VIRTUAL_DISPLAY.md).

## What MCP is

MCP (Model Context Protocol) is a JSON-RPC 2.0 protocol between a client (your agent
runtime) and a server (this app). The client sends `initialize`, the server answers with a
protocol version, its capabilities and `serverInfo`, and returns a session id. The client
then sends `notifications/initialized`, asks for the tool catalogue with `tools/list`, and
runs one tool per call with `tools/call`. Every request is one HTTP POST carrying a JSON-RPC
object; notifications (no `id`) are accepted with an empty `202` and no body. Arguments are
JSON Schema validated by the caller, not the server: call `tools/list` and build arguments
from `inputSchema`.

### Transport of this server

| item | value |
|---|---|
| endpoint | `POST http://127.0.0.1:8780/mcp` (default port `8780`, changeable in Settings) |
| auth | `Authorization: Bearer <token>` on every request; wrong or missing token is `401` + `WWW-Authenticate: Bearer` |
| body | `Content-Type: application/json`, at most 1 MiB; anything else is `415`/`413` |
| protocol revisions | `2025-06-18` (default) and `2025-03-26` |
| session | returned as the `Mcp-Session-Id` response header after `initialize`; send it back on later calls; 30 min idle timeout, at most 16 sessions |
| responses | `application/json` by default; if `Accept` asks for `text/event-stream` and not `application/json`, the same single message is sent as one SSE event |
| also served | `GET /health` (JSON status; peer-restricted like the endpoint, no token needed when the peer is allowed), `GET /` browser landing page, `DELETE /mcp` returns `204` |
| network | binds loopback only; the LAN switch widens the listener and the peer check |

Every tool returns a JSON object. Success has `"ok": true`; failure is
`{"ok": false, "error": "..."}`. In MCP framing that object appears as a string inside
`result.content[0].text`, and `result.isError` mirrors `ok`. Read-only tools advertise
`annotations.readOnlyHint: true`; it is a hint for planning, not a permission system.

## Connect

1. On the phone: Settings -> Basic -> **MCP connect** (directly under the logcat overlay
   switch). Turn it on.
2. Open the MCP details screen ("MCP connection details"). It shows the endpoint, the bearer
   token with **Copy token** / **Rotate token**, the port with **Apply port**, an **Allow LAN
   access** switch and a live list of recent requests. Copy the token from there; treat it as
   a password. Rotating it invalidates any client that is already connected.
3. On the computer, forward the port over USB:
   ```sh
   adb forward tcp:8780 tcp:8780
   ```
4. Put the endpoint and token in the client configuration.

Claude Code / Codex-style `mcpServers` JSON:

```json
{
  "mcpServers": {
    "levilauncher": {
      "type": "http",
      "url": "http://127.0.0.1:8780/mcp",
      "headers": {
        "Authorization": "Bearer <token from Settings>"
      }
    }
  }
}
```

Notes:

- `adb forward` is per connection: rerun it after replugging USB or restarting adb.
- Same Wi-Fi without USB: enable the LAN switch, then use
  `http://<phone-ip>:8780/mcp`. The listener accepts any peer once LAN is on, so keep the
  token out of shell history (`export TOKEN=...`) and turn LAN off afterwards.
- The server is off by default and stays off across reboots until you turn it on again.
  If the app was in the background and the endpoint stopped answering, open Settings ->
  Basic and check the switch; the details screen shows the last error.

## Tool reference

`tools/list` is authoritative: it returns the live schemas, including descriptions and
enums. The tables below group the tools by task and give the arguments an agent normally
passes (optional arguments are marked `?`).

### Status and instances

| tool | args | returns | notes |
|---|---|---|---|
| `app_status` | - | process, pid, version, uptime, memory, game block, settings summary, tool count | start here; cheap |
| `get_capabilities` | - | `mcp`, `game_bridge`, `virtual_display`, `launcher_ui`, `root`, `device` blocks | decides what the rest of the run may use |
| `list_instances` | - | installed instances: id, version, path | instance ids are what `launch_game` takes |
| `get_instance` | `instance_id?` | one instance: version, storage dirs, native library | defaults to the selected instance |
| `instance_storage_paths` | `instance_id?` | the writable roots of that instance | use instead of guessing paths |
| `game_status` | `instance_id?` | game process state and the instance's library | survives a game crash |

### Launch control

| tool | args | returns | notes |
|---|---|---|---|
| `launch_game` | `instance_id?`, `mods_enabled?` | ok, launched instance | returns when the launch is accepted, not when the world loads |
| `stop_game` | - | ok | asks the game to finish; the launcher survives |
| `restart_game` | `instance_id?`, `mods_enabled?` | ok | stop then launch; needed after deploying a `.so` |

### Files

Paths are either `@root/relative` or absolute under a root. Roots come from `list_roots`:
`@app`, `@files`, `@cache`, `@crash_logs`, `@backups`, `@minecraft`, and per instance
`@profile:<id>`, `@mods:<id>`, `@data:<id>`, `@cache:<id>`, `@metadata:<id>`,
`@gamedata:<id>`, plus `@gamedata_shared`, `@gamedata_shared_internal`, `@media`,
`@ext_files`. `..` cannot escape a root.

| tool | args | returns | notes |
|---|---|---|---|
| `list_roots` | - | name, prefix, absolute path, exists | do this before any path-based call |
| `list_files` | `path`, `recursive?`, `max_entries?` | entries with name, size, mtime, kind | |
| `stat_path` | `path` | exists, size, mtime | use it to confirm a deploy |
| `read_file` | `path`, `offset?`, `limit?` | numbered text lines | UTF-8; `offset` is 1-based |
| `read_file_base64` | `path`, `max_bytes?` | base64 content | use for `.so`, APKs, images |
| `write_file` | `path`, `content?` / `content_base64?`, `append?` | bytes written | `content` is UTF-8; `content_base64` wins |
| `make_dir` | `path` | ok | |
| `move_path` | `from`, `to`, `overwrite?` | ok | rename or move inside the roots |
| `delete_path` | `path`, `recursive?`, `confirm` | ok | destructive: `confirm` must be `true` |
| `zip_path` | `path`, `destination_dir?`, `archive_name?` | archive path, entry count | for backups and `.levipack` checks |
| `unzip_archive` | `archive`, `destination?`, `overwrite?` | extracted entries | |

### Logs and diagnostics

| tool | args | returns | notes |
|---|---|---|---|
| `logcat_tail` | `pid?`, `tag?`, `priority?`, `max_lines?` | lines | `pid` is `launcher`, `game`, `all` or a number; `priority` is `V D I W E F` |
| `logcat_clear` | - | ok | |
| `read_gamelog` | `instance_id?`, `file?`, `limit?` | game log file lines | reads the instance's files on disk, so it works after a crash |
| `list_crash_logs` | `max_entries?` | crash files with time and size | launcher, game and native crashes |
| `read_crash_log` | `name?` / `path?`, `offset?`, `limit?` | numbered text lines | newest first from `list_crash_logs` |
| `read_mod_diag` | `instance_id?`, `limit?` | `levimod_diag.txt` contents | present only in mods built with `-DMOD_DEBUG_DIAG` |

### Mods

| tool | args | returns | notes |
|---|---|---|---|
| `list_mods` | `instance_id?` | mods: id, type, enabled, entry, target versions | |
| `read_mod_manifest` | `mod_id`, `instance_id?` | parsed `manifest.json` | `mod_id` may also be a manifest path |
| `install_levipack` | `path`, `instance_id?`, `mod_id?`, `both_dirs?`, `overwrite?` | installed mod id, target folders | `both_dirs` defaults to `true` |
| `deploy_mod_so` | `so_path`, `name?`, `instance_id?`, `author?`, `version?`, `both_dirs?` | mod id, destination | `both_dirs` defaults to `false` |
| `enable_mod` | `mod_id`, `instance_id?` | ok, `enabled: true` | persists `mods_config.json` |
| `disable_mod` | `mod_id`, `instance_id?` | ok, `enabled: false` | |
| `delete_mod` | `mod_id`, `instance_id?`, `confirm` | ok | destructive: `confirm` must be `true` |

### Content

| tool | args | returns | notes |
|---|---|---|---|
| `list_worlds` | `instance_id?` | world folder, level name, size | |
| `list_resource_packs` | `instance_id?` | folder, size, manifest version | |
| `list_behavior_packs` | `instance_id?` | folder, size, manifest version | |
| `delete_world` | `folder`, `instance_id?`, `confirm` | ok | destructive: `confirm` must be `true` |

### Settings

| tool | args | returns | notes |
|---|---|---|---|
| `get_settings` | - | feature flags and their values | includes the MCP and virtual-display switches |
| `set_setting` | `key`, `value` | ok, applied value | writes the same storage the Settings UI uses |

### Launcher UI

Coordinates are launcher-window pixels from `screenshot`. Key presses are Android key codes,
not names: `4` back, `3` home, `66` enter, `19`/`20` up/down.

| tool | args | returns | notes |
|---|---|---|---|
| `screenshot` | `max_width?`, `include_base64?`, `save_to?` | PNG bytes and/or a path | `include_base64` defaults to true; `save_to` also writes the file |
| `ui_tree` | `max_nodes?`, `only_clickable?` | visible views with ids, text and bounds | cheaper than a screenshot for dialogs |
| `tap` | `x`, `y` | ok | |
| `long_press` | `x`, `y`, `duration_ms?` | ok | |
| `swipe` | `x1`, `y1`, `x2`, `y2`, `duration_ms?` | ok | |
| `press_key` | `key_code` | ok | Android key code, integer |
| `input_text` | `text`, `replace?`, `view_id?` | ok | `replace` clears the field first; `view_id` targets one EditText |

### Game

Coordinates are surface pixels from `game_surface_size`. The bridge is only available while
a game activity is alive in `:game`; otherwise calls return `{"ok": false}` immediately.

| tool | args | returns | notes |
|---|---|---|---|
| `game_screenshot` | `max_width?`, `include_base64?` | PNG of the game surface | downscaled to at most 1440 px on the long edge before `max_width` |
| `game_tap` | `x`, `y` | ok | |
| `game_swipe` | `x1`, `y1`, `x2`, `y2`, `duration_ms?` | ok | |
| `game_key` | `key_code` | ok | Android key code, integer |
| `game_text` | `text` | ok | into the game's focused text box |
| `game_pid` | - | pid of `:game`, `-1` when not running | |
| `game_surface_size` | - | `[width, height]` of the game surface | coordinate space for `game_tap` |
| `game_log_tail` | `max_lines?` | last lines of the game process log | up to 2000 |

### ELF and reverse engineering

Run against `libminecraftpe.so` of the selected instance (`instance_id`) or an explicit
`lib_path`. Parsing happens in the `:game` process through the bridge, so these tools answer
only while the game process is alive (`game_bridge_unavailable` otherwise). The tool result
is `{ok, tool, lib_path, result: {...}}`, where `result` is the parser's own object.
Addresses are virtual addresses of the file as mapped, i.e. the same numbers `readelf` prints
- not process runtime addresses.

| tool | args | returns | notes |
|---|---|---|---|
| `elf_segments` | `lib_path?`, `instance_id?` | program headers and section table | start here: ranges tell you what is executable |
| `elf_symbols` | `filter?`, `limit?`, `lib_path?`, `instance_id?` | names, vaddr, size | `filter` is a substring match |
| `elf_symbol_offset` | `symbol`, `lib_path?`, `instance_id?` | symbol, vaddr, file offset, size | exact symbol name; symbol -> offset without compiling a probe |
| `elf_scan_signature` | `pattern`, `max_hits?`, `lib_path?`, `instance_id?` | hits with vaddr, plus match count | wildcard ARM64 bytes, see below |
| `elf_strings` | `filter?`, `limit?`, `lib_path?`, `instance_id?` | strings with vaddr | strings >= 6 chars |

`pattern` is hex bytes with `??` wildcards, e.g. `1f 20 03 d5 ?? ?? ?? ?? fd 7b bf a1`.
Wildcard every PC-relative word (`BL`, `B`, `ADRP`, `ADR`, `LDR` literal, `B.cond`,
`CBZ/CBNZ`, `TBZ/TBNZ`) - that is what survives a code shift between game versions. The
scanner walks executable segments only and reports the hit count, so a pattern that matches
zero or several times is visible before you build anything.

### Virtual display

| tool | args | returns | notes |
|---|---|---|---|
| `vdisplay_status` | - | `mode`, `running`, `displayId`, `width`, `height`, `rootAvailable`, `privileged`, `mirror`, `gameRequested`, `overlayAttached`, `windowAttached`, `error` | `mode` is `OFF`, `FULLSCREEN`, `WINDOW` or `FLOATING` |
| `vdisplay_set_mode` | `mode` | ok, new mode | `off`, `fullscreen`, `window`, `floating` |
| `vdisplay_move` | `x`, `y` | ok | position of the floating/overlay window, screen pixels |
| `vdisplay_resize` | `width`, `height` | ok | the display clamps to 640x360 .. 1920x1080; `RESIZE_UNAVAILABLE` in modes without a window |
| `vdisplay_screenshot` | `max_width?`, `include_base64?` | PNG of the hosted display | works while the launcher stays in the background |

See [Virtual display](#virtual-display) for how the modes behave.

## The native-mod development loop

This is the loop the fork exists for. All paths are relative to the root names from
`list_roots` unless stated otherwise. The mod layout itself is defined by the LeviLauncher
mod templates (`README.md`, `Custom Block Integration/INSTRUCTIONS.md`,
`HOW_TO_UPDATE.md` in the template folder):

```
<Mod>/
  manifest.json      type=preload-native, name, entry, minecraft_versions
  <entry>.so         the preload-native library (export PLGetModRegistration)
  config/config.json
  BUILD_ID.txt
```

A `.levipack` is a ZIP containing exactly that one folder. Nothing else is allowed: no packs,
no PNGs, no UI JSON, no APK edits. The launcher unpacks it into both mod locations:

```
/sdcard/Android/media/org.levimc.launcher/minecraft/com.mojang.minecraftpe/mods/<Mod>/
/sdcard/Android/media/org.levimc.launcher/minecraft/<version>/mods/<Mod>/
```

### Step by step

1. **Look before touching.** `get_capabilities` then `list_instances`. Note the instance id,
   whether the game and the bridge are up, and the `device.sdk` value (the virtual display
   needs Android 10+). Root only matters for the virtual-display fallback, never for mod
   loading.
2. **Get the game process up.** The `elf_*` tools parse `libminecraftpe.so` inside the `:game`
   process through the bridge, so they answer only while that process is alive:
   `launch_game` (or use a game that is already running). Without it they fail with
   `game_bridge_unavailable`.
3. **Resolve the hook target without a probe build.** With the game up: `elf_segments` to see
   the executable range, `elf_symbols` to find a candidate symbol (or `elf_strings` to find a
   string the function references), `elf_symbol_offset` to turn the symbol into
   vaddr/file offset/size, and `elf_scan_signature` to check that a wildcard prologue matches
   exactly once. The template's `gen_signatures.py` does the same offline; here you can do it
   on the phone before compiling anything.
4. **Deploy.** Either `deploy_mod_so` for a rebuilt library, or `install_levipack` for a
   fresh `.levipack`. Check `stat_path` on the archive and on the installed folder
   (`@mods:<id>/<mod>` and `@minecraft/<version>/mods/<mod>`) to confirm both copies have the
   size you expect; the launcher's mod manager reads the same manifest the template ships.
5. **Restart into the new code.** `restart_game` (or `stop_game` then `launch_game`). The mod
   is loaded by the game process at startup, so a running game does not pick it up.
6. **Observe.** `logcat_tail` for the launcher side, `read_gamelog`/`game_log_tail` for the
   game process, `game_screenshot` for what the player would see, and `read_mod_diag` for the
   mod's own breadcrumbs (only in builds compiled with `-DMOD_DEBUG_DIAG`). `game_status`
   tells you whether the process is still alive between checks.
7. **Drive the game.** `game_surface_size` once, then `game_tap` / `game_swipe` /
   `game_key` / `game_text`. Coordinates are surface pixels, so re-read the size after a
   resolution or display-mode change.
8. **Read the crash if it died.** `list_crash_logs` for the newest entry, `read_crash_log`
   for the text. A native crash appears as a game crash, and the launcher stays usable, so
   you can read the log and redeploy without touching the phone, then go back to step 3.

### Worked example

`initialize` and the session header (trimmed):

```json
{"jsonrpc":"2.0","id":1,"method":"initialize",
 "params":{"protocolVersion":"2025-06-18","clientInfo":{"name":"agent","version":"1.0"}}}
```

```json
{"jsonrpc":"2.0","id":1,
 "result":{"protocolVersion":"2025-06-18",
  "capabilities":{"tools":{"listChanged":false}},
  "serverInfo":{"name":"levilauncher","version":"1.7.1"}}}
```

```
Mcp-Session-Id: 3f1c1a62-...
```

Make sure the game process is up, then check a signature:

```json
{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{
  "name":"elf_scan_signature",
  "arguments":{"pattern":"fd 7b bf a1 ?? ?? ?? ?? ?? ?? ?? ??",
               "max_hits":8}}}
```

Response (trimmed; the tool payload is a JSON string inside `content[0].text`, and the ELF
parser's own object is nested under `result`):

```json
{"jsonrpc":"2.0","id":2,"result":{"isError":false,"content":[{"type":"text",
  "text":"{\"ok\":true,\"tool\":\"elf_scan_signature\",\"lib_path\":\".../libminecraftpe.so\",\"result\":{\"ok\":true,\"patternBytes\":12,\"wildcards\":8,\"hitCount\":1,\"hits\":[{\"vaddrHex\":\"0x989f0b8\",\"fileOffsetHex\":\"0x989f0b8\"}],\"truncated\":false}}"}]}}
```

Deploy, restart, observe:

```json
{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{
  "name":"install_levipack",
  "arguments":{"path":"@app/downloads/BlueCube-1.0.0-arm64-v8a.levipack"}}}
```

```json
{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{
  "name":"restart_game","arguments":{"instance_id":"1.26.66.1"}}}
```

```json
{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{
  "name":"game_log_tail","arguments":{"max_lines":200}}}
```

Crash triage: `list_crash_logs` then `read_crash_log` with the newest `name`. Typical
entries: a `SIGSEGV` inside `libminecraftpe.so` after `load()` means a hook landed on the
wrong address (rerun `elf_scan_signature`; the template's rule is that a pattern must match
exactly once); a clean boot with no feature is usually the build-ID gate in the creative
inventory path, not a crash - check `read_mod_diag` and the log line from `load()`.

## Virtual display

The launcher can host Minecraft on a display it owns instead of the phone's screen. Three
modes: `FULLSCREEN` (the normal case, the game takes the phone screen), `WINDOW` (game in a
small window inside the launcher) and `FLOATING` (game window over other apps). The launcher
keeps running in the background as a foreground service, which is what lets an agent keep
calling tools while the human uses the phone.

Facts that decide whether you can use it:

- It needs Android 10 (API 29) or newer. On Android 9 the mode is reported as unsupported
  (`ANDROID_VERSION_UNSUPPORTED`) and the game launches normally.
- It does **not** need root. The display is created by the launcher for its own game
  activity; the privileged `su` path is only a fallback for ROMs that refuse the in-process
  display. `rootAvailable` tells you whether that fallback exists.
- `FLOATING` needs the "display over other apps" permission. Without it the overlay is not
  attached; `overlayAttached` stays `false`.
- Window size is clamped to 640x360 .. 1920x1080.

Agent usage: `vdisplay_status` first; if the error is `DISPLAY_CREATE_FAILED` or
`NO_VIRTUAL_DISPLAY`, stay on `fullscreen`. `vdisplay_set_mode` switches, `vdisplay_move` and
`vdisplay_resize` place and size the window, `vdisplay_screenshot` reads the display. Input
tools keep working: `game_tap`/`game_swipe` are surface-relative, so a resize changes the
coordinate space, not the tool - re-read `game_surface_size` after a resize.

## Safety rules

- `delete_path`, `delete_world` and `delete_mod` are destructive and irreversible from the
  agent side. They also require `confirm: true`; do not send it until the human has agreed.
  Say exactly which path, world folder or mod id will go.
- `delete_path` with `recursive: true` removes whole trees; a mod folder is not a backup.
- Never touch a path outside the roots reported by `list_roots`. Absolute paths that resolve
  outside every root are rejected; do not try to work around that with symlinks or `..`.
- The bearer token is a password. Do not print it in a report, a commit, a log or a chat
  message. Do not rotate it while a client is connected: rotation invalidates the old token
  and the client starts failing with `401`.
- Do not enable LAN unless the human asked for it. Loopback plus `adb forward` is the default.
- `stop_game` while the player is in a world is a rude interruption; `restart_game` only
  after you deployed something.
- Installing a `.levipack` with extra files (packs, PNGs, edits to game files) is rejected by
  design; do not invent a "fixed" archive by editing the game.

## Troubleshooting

| symptom | likely cause | what to do |
|---|---|---|
| connection refused on `127.0.0.1:8780` | MCP switch off, or the phone app was killed | turn the switch on in Settings -> Basic -> MCP connect; rerun `adb forward` |
| `adb forward` says `cannot bind listener` | port used by another forward | `adb forward --remove tcp:8780`, then forward again, or change the port in the MCP details screen |
| port busy in the details screen | another process (or a second launcher build) owns 8780 | change the port, or stop the other server; the manager reports it as last error instead of crashing |
| `401 unauthorized` | token wrong, or rotated after the client started | copy the token again from the details screen; restart the client |
| `403 forbidden` | peer is not loopback and LAN is off | enable LAN, or connect over `adb forward` |
| `-32600 unknown or expired session` | session id not sent back, or 30 min idle | re-run `initialize` and keep the `Mcp-Session-Id` header |
| `isError: true` with `game_not_running` | game not launched, or the `:game` process died | `game_status`, then `list_crash_logs` |
| game bridge unavailable | the game activity is gone (crash, stop, screen off long enough) | `launch_game` again; the launcher itself is still alive |
| `elf_*` fail with `game_bridge_unavailable` | the `:game` process is not running, and ELF parsing runs there | launch the game, then retry; the file is parsed from the instance, not from memory |
| `virtual_display_unavailable` | this build has no virtual-display subsystem, or the class is missing | use `fullscreen`; nothing else depends on it |
| `ANDROID_VERSION_UNSUPPORTED` | device is Android 9 | use `fullscreen`; mod loading and the RE tools work without the virtual display |
| no root (`rootAvailable: false`) | the app-created display needs no root | nothing to fix: window and floating modes still work; only the ROM fallback is unavailable |
| `DISPLAY_CREATE_FAILED` / `NO_VIRTUAL_DISPLAY` | ROM refused the app-created display, no root fallback | stay on `fullscreen`, or use root |
| `overlayAttached` stays false | "display over other apps" not granted | grant it, then set `floating` again |
| `path is outside every allowed root` | absolute path outside the reported roots | use `@root/relative` from `list_roots` |
| signature scan returns 0 hits | pattern from another game version, or wrong wildcarding | wildcard every PC-relative word; drop to a shorter window; check `elf_segments` that you are scanning `.text` |
| signature scan returns several hits | pattern too short or not unique | extend the pattern, or disambiguate with `elf_symbols`/`elf_strings` (strings referenced by the function) |
| `.levipack` install fails | extra files in the archive, or a bad manifest | one folder, `manifest.json` + `.so` + `config/config.json` + `BUILD_ID.txt`, `type: preload-native` |

## Planned, not implemented

Nothing in this section exists yet; `tools/list` will not show it. It is listed so an agent
does not spend a turn looking for it:

- No tool drives the Xbox/Microsoft account flows (login needs a human).
- No tool edits `.brarchive` payloads or JSON inside the game package; that stays in the
  mod's own code.
- No tool changes the virtual display's density or DPI.
