/* Ported from android-virtual-screen (c) lejw0925, PolyForm Noncommercial 1.0.0 — see third_party/android-virtual-screen/LICENSE. Noncommercial use only. */
package org.levimc.launcher.core.vdisplay;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * Entry point of the privileged helper process, ported from {@code RootDisplayCommandMain}.
 *
 * <p>Started by the launcher as {@code su -c "CLASSPATH=<apk> app_process /system/bin
 * org.levimc.launcher.core.vdisplay.PrivilegedMain"}. Requests are one JSON object per line on
 * stdin, replies one JSON object per line on stdout, and an {@code event} field marks unsolicited
 * lines. Closing stdin destroys the display this process owns.
 */
public final class PrivilegedMain {

    private static final int MAX_REQUEST_BYTES = 128_000;

    private PrivilegedMain() {
    }

    public static void main(String[] args) {
        if (android.os.Process.myUid() != 0) {
            emit(error("ROOT_REQUIRED"));
            return;
        }
        PrivilegedEngine engine = null;
        BufferedReader input = new BufferedReader(
                new InputStreamReader(System.in, StandardCharsets.UTF_8));
        try {
            engine = new PrivilegedEngine(PrivilegedMain::emit);
            String line;
            while ((line = input.readLine()) != null) {
                if (line.isEmpty()) continue;
                if (line.length() > MAX_REQUEST_BYTES) {
                    emit(error("INVALID_ARGUMENT"));
                    continue;
                }
                JSONObject request;
                try {
                    request = new JSONObject(line);
                } catch (Throwable malformed) {
                    emit(error("INVALID_ARGUMENT"));
                    continue;
                }
                long requestId = request.optLong("req", -1L);
                JSONObject reply;
                String op = request.optString("op", request.optString("action", ""));
                try {
                    if ("create".equals(op)) {
                        reply = engine.create(request);
                    } else {
                        request.put("action", op);
                        reply = engine.execute(request);
                    }
                } catch (Throwable failure) {
                    reply = error("ROOT_OPERATION_FAILED");
                }
                if (requestId > 0) {
                    try {
                        reply.put("req", requestId);
                    } catch (Throwable ignored) {
                        // The reply still goes out without an id.
                    }
                }
                emit(reply);
            }
        } catch (Throwable failure) {
            emit(error("HELPER_TERMINATED"));
        } finally {
            if (engine != null) {
                try {
                    engine.close();
                } catch (Throwable ignored) {
                    // Process is exiting anyway.
                }
            }
            System.exit(0);
        }
    }

    /** One reply or event line; frame payloads make lines large, so flush every time. */
    private static void emit(JSONObject message) {
        synchronized (PrivilegedMain.class) {
            try {
                System.out.println(message.toString());
                System.out.flush();
            } catch (Throwable ignored) {
                // Stdout closed: the launcher side already counted this as gone.
            }
        }
    }

    private static JSONObject error(String code) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", false).put("error", code);
        } catch (Throwable ignored) {
            // Constant keys cannot fail.
        }
        return out;
    }
}
