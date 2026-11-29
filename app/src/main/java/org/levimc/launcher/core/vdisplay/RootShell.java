/* Ported from android-virtual-screen (c) lejw0925, PolyForm Noncommercial 1.0.0 — see third_party/android-virtual-screen/LICENSE. Noncommercial use only. */
package org.levimc.launcher.core.vdisplay;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;

/**
 * {@code su} plumbing for the privileged helper, ported from {@code RootBackend}'s
 * {@code SuCommandMode} / {@code probeUid} helpers.
 *
 * <p>Magisk-style {@code su} accepts {@code su -c command}; the AOSP userdebug {@code su} accepts
 * {@code su 0 sh -c command}. The working form is probed once and kept.
 */
final class RootShell {

    private static final String[] SU_PATHS = {
            "/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su",
            "/system/sbin/su", "/vendor/bin/su", "/debug_ramdisk/su", "/data/local/bin/su",
            // KernelSU / APatch / Magisk shims
            "/data/adb/ksu/bin/su", "/data/adb/ksud", "/data/adb/ap/bin/su",
            "/data/adb/magisk/su", "/system/bin/ksu", "/system/bin/magisk",
    };
    private static final long PROBE_TTL_MS = 60_000L;

    enum Mode {
        C_FLAG,
        UID_COMMAND;

        String[] arguments(String command) {
            if (this == C_FLAG) return new String[]{"su", "-c", command};
            return new String[]{"su", "0", "sh", "-c", command};
        }
    }

    private static volatile boolean probed;
    private static volatile boolean granted;
    private static volatile long probedAt;
    private static volatile Mode mode;

    private RootShell() {
    }

    /** Cheap check: an {@code su} binary exists on the image. */
    static boolean rootLikely() {
        for (String path : SU_PATHS) {
            try {
                if (new File(path).exists()) return true;
            } catch (Throwable ignored) {
                // Ignore a single unreadable path.
            }
        }
        return false;
    }

    /** Real probe with a short cache so repeated starts do not re-prompt for root. */
    static synchronized boolean probeRoot() {
        long now = System.currentTimeMillis();
        if (probed && now - probedAt < PROBE_TTL_MS) return granted;
        granted = detect();
        probed = true;
        probedAt = now;
        if (!granted) mode = null;
        return granted;
    }

    static synchronized boolean isProbed() {
        return probed && granted;
    }

    private static boolean detect() {
        Mode[] candidates = Mode.values();
        for (Mode candidate : candidates) {
            try {
                Process process = new ProcessBuilder(candidate.arguments("id -u"))
                        .redirectErrorStream(true).start();
                try {
                    if (!process.waitFor(20, TimeUnit.SECONDS)) {
                        process.destroyForcibly();
                        continue;
                    }
                    if (process.exitValue() != 0) continue;
                    String output = readAll(process.getInputStream()).trim();
                    if ("0".equals(output)) {
                        mode = candidate;
                        return true;
                    }
                } finally {
                    closeQuietly(process);
                }
            } catch (Throwable ignored) {
                // Try the next command form.
            }
        }
        return false;
    }

    /** Starts a privileged command, keeping stdin open for a line protocol. */
    static Process start(String command) {
        Mode current = mode;
        if (current == null) {
            if (!probeRoot() || mode == null) throw new IllegalStateException("ROOT_PERMISSION_DENIED");
            current = mode;
        }
        try {
            ProcessBuilder builder = new ProcessBuilder(current.arguments(command));
            builder.redirectErrorStream(false);
            return builder.start();
        } catch (Throwable failure) {
            throw new IllegalStateException("ROOT_PROCESS_FAILED", failure);
        }
    }

    /** One-shot privileged command; returns its combined output. */
    static String run(String command, long timeoutMillis) {
        try {
            Process process = start(command);
            try {
                ByteArrayOutputStream sink = new ByteArrayOutputStream();
                Thread drain = new Thread(() -> {
                    try (InputStream in = process.getInputStream()) {
                        byte[] buffer = new byte[4096];
                        int read;
                        while ((read = in.read(buffer)) >= 0) {
                            if (sink.size() + read > 64_000) break;
                            sink.write(buffer, 0, read);
                        }
                    } catch (Throwable ignored) {
                        // Stream closed by the child.
                    }
                }, "vdisplay-shell-drain");
                drain.setDaemon(true);
                drain.start();
                if (!process.waitFor(Math.max(1, timeoutMillis), TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly();
                    return "";
                }
                drain.join(500);
                return sink.toString("UTF-8");
            } finally {
                closeQuietly(process);
            }
        } catch (Throwable failure) {
            return "";
        }
    }

    static String quote(String value) {
        if (value == null) return "''";
        return "'" + value.replace("'", "'\\''") + "'";
    }

    static void closeQuietly(Process process) {
        if (process == null) return;
        try {
            process.getInputStream().close();
        } catch (Throwable ignored) {
            // Already closed.
        }
        try {
            process.getErrorStream().close();
        } catch (Throwable ignored) {
            // Already closed.
        }
        try {
            process.getOutputStream().close();
        } catch (Throwable ignored) {
            // Already closed.
        }
        try {
            process.destroy();
        } catch (Throwable ignored) {
            // Already dead.
        }
    }

    private static String readAll(InputStream in) {
        try (InputStream stream = in) {
            ByteArrayOutputStream sink = new ByteArrayOutputStream();
            byte[] buffer = new byte[1024];
            int read;
            while ((read = stream.read(buffer)) >= 0) {
                if (sink.size() + read > 16_000) break;
                sink.write(buffer, 0, read);
            }
            return sink.toString("UTF-8");
        } catch (Throwable failure) {
            return "";
        }
    }
}
