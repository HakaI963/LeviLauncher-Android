# Third-party notice: android-virtual-screen

This subtree contains code derived from **android-virtual-screen**
(`io.github.lejw0925.virtualscreen`, upstream checkout `/root/workspace/avs`),
released under the **PolyForm Noncommercial License 1.0.0** — see [LICENSE](LICENSE)
in this directory.

Required Notice: Copyright © 2026 蛮吉 (Mangi-11).

## Licence status (important)

LeviLauncher itself is Apache-2.0. **This derived subtree must not be used commercially.** It may
only be used, changed and distributed for noncommercial purposes as defined by the PolyForm
Noncommercial License 1.0.0. Anyone who redistributes a build containing
`app/src/main/java/org/levimc/launcher/core/vdisplay/` must pass on these terms and the notice
above.

## Derived files

All files below live in `app/src/main/java/org/levimc/launcher/core/vdisplay/` and carry the
header `Ported from android-virtual-screen (c) lejw0925, PolyForm Noncommercial 1.0.0 …`.

| LeviLauncher file | Upstream source |
| --- | --- |
| `VDisplayEngine.java` | `backend/PrivilegedDisplayEngine.kt`, `backend/VirtualScreenBackend.kt` (backend selection, display lifetime, wake/idle policy) |
| `VDisplayRootBackend.java` | `backend/RootBackend.kt` (su process, line-oriented JSON transport, timeouts) |
| `VDisplayLocalBackend.java` | `backend/PrivilegedDisplayEngine.kt` (`createVirtualDisplay` call shape), `backend/VirtualScreenBackend.kt` |
| `VDisplayFrameStore.java` | `backend/VirtualScreenFrameCapture.kt` (latest-frame retention) |
| `VDisplayMirrorView.java` | `ui/LiveDisplayView.kt` (compatibility renderer, gesture classification), `backend/VirtualScreenViewport.kt` (fit + coordinate mapping), `backend/VirtualScreenFrameTransform.kt` |
| `VDisplayWindow.java` | `ui/LiveDisplayView.kt` (host container), window plumbing re-written as plain Android Views |
| `VDisplayKeepAliveService.java` | `VirtualScreenForegroundService.kt`, `RuntimeNotification.kt` |
| `PrivilegedMain.java` | `backend/RootDisplayCommandMain.kt` |
| `PrivilegedEngine.java` | `backend/PrivilegedDisplayEngine.kt`, `backend/VirtualScreenAppRotation.kt` (rotation freeze), `backend/DisplayKeys.kt` (key whitelist behaviour) |
| `PrivilegedFrames.java` | `backend/VirtualScreenFrameCapture.kt`, `backend/VirtualScreenFrameCapturePolicy.kt` |
| `PrivilegedInput.java` | `backend/RootInputInjector.kt`, `backend/SwipePath.kt` |
| `RootShell.java` | `backend/RootBackend.kt` (`SuCommandMode`, `probeUid`, `detectSuCommandMode`) |
| `VirtualDisplayManager.java` | `core/VirtualScreenSessionManager.kt` (entry point, state reporting) |
| `VDisplaySettingsBinder.java` | new LeviLauncher glue (no upstream counterpart) |
| `VDisplayGameHost.java` | new LeviLauncher glue (upstream launched apps with `am start --display`) |
| `VDisplayGameBridge.java` | new LeviLauncher glue (upstream injected input in the privileged process) |

Resource and documentation files derived from the same upstream project:

| LeviLauncher file | Upstream source |
| --- | --- |
| `app/src/main/res/layout/view_vdisplay_settings.xml` | `ui/SettingsPages.kt` (card/row structure, re-created with LeviLauncher styles) |
| `docs/vdisplay-manifest.xml` | upstream `AndroidManifest.xml` foregound-service entry (trimmed) |

## Deliberately not ported

Shizuku and Stellar user services, tunnels (frpc/cloudflared), the MCP server, Compose UI, the
accessibility service, lease/approval machinery and all i18n assets. Only the root/su backend and
the app-created display path are used, and the settings UI is plain Android Views.
