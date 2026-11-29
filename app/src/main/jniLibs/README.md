# Native libraries

| file | why it is here |
|---|---|
| `libdiscord_partner_sdk.so` | Not used by our Java code (the fork builds with `-Plevi.noDiscord=true`), but **`libgxcore.so` has it as a `DT_NEEDED` dependency**: without it `dlopen("libgxcore.so")` fails with `library "libdiscord_partner_sdk.so" not found`, the gxcore bootstrap aborts and Minecraft never starts. Extracted from the official `LeviLauncher-v1.7.1-release.apk` (`lib/arm64-v8a/`); it is Discord's proprietary Social SDK, present only for personal, noncommercial use. If you build with the real Discord AAR (`./gradlew assembleDebug` without `-Plevi.noDiscord`), the AAR provides this library and this copy is redundant. |
