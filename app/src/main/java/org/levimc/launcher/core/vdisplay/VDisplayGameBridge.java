/* Ported from android-virtual-screen (c) lejw0925, PolyForm Noncommercial 1.0.0 — see third_party/android-virtual-screen/LICENSE. Noncommercial use only. */
package org.levimc.launcher.core.vdisplay;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Thin adapter over the in-game bridge seam
 * {@code org.levimc.launcher.core.gamebridge.GameBridgeClient}.
 *
 * <p>The bridge lives in the {@code :game} process and is written by a different teammate, so
 * this adapter resolves it reflectively with a small set of accepted shapes instead of hard
 * coupling this feature to one exact signature. When the bridge is missing the game simply
 * receives no forwarded touch — the window stays visible and nothing crashes.
 */
final class VDisplayGameBridge {

    private static final String TAG = "VDisplayGameBridge";
    private static final String CLIENT_CLASS = "org.levimc.launcher.core.gamebridge.GameBridgeClient";

    private VDisplayGameBridge() {
    }

    static boolean tap(Context context, float x, float y) {
        Object client = client(context);
        if (client == null) return false;
        Object result = invoke(client, new String[]{"tap", "click", "touch"}, new Object[][]{
                {x, y},
                {x, y, 60},
                {Math.round(x), Math.round(y)},
                {Math.round(x), Math.round(y), 60},
        });
        return succeeded(result);
    }

    static boolean longPress(Context context, float x, float y, int durationMs) {
        Object client = client(context);
        if (client == null) return false;
        Object result = invoke(client, new String[]{"longPress", "long_press", "longClick"}, new Object[][]{
                {x, y, durationMs},
                {x, y},
                {Math.round(x), Math.round(y), durationMs},
                {Math.round(x), Math.round(y)},
        });
        return succeeded(result);
    }

    /** Swipes through a polyline in display coordinates. */
    static boolean swipe(Context context, List<Point> path, int durationMs) {
        if (path == null || path.isEmpty()) return false;
        Object client = client(context);
        if (client == null) return false;
        Point first = path.get(0);
        Point last = path.get(path.size() - 1);
        Object[] flat = flatten(path);
        List<Object[]> attempts = new ArrayList<>();
        attempts.add(new Object[]{flat, durationMs});
        if (flat.length >= 4) {
            Object[] four = {flat[0], flat[1], flat[flat.length - 2], flat[flat.length - 1], durationMs};
            attempts.add(four);
            attempts.add(new Object[]{flat[0], flat[1], flat[flat.length - 2], flat[flat.length - 1]});
        }
        attempts.add(new Object[]{first.x, first.y, last.x, last.y, durationMs});
        attempts.add(new Object[]{first.x, first.y, last.x, last.y});
        Object result = invoke(client, new String[]{"swipe", "drag", "gesture"}, attempts.toArray(new Object[0][]));
        return succeeded(result);
    }

    static boolean key(Context context, int keyCode) {
        Object client = client(context);
        if (client == null) return false;
        Object result = invoke(client, new String[]{"key", "keyEvent", "pressKey"},
                new Object[][]{{keyCode}, {keyCode, true}});
        return succeeded(result);
    }

    /** Screenshot of the game process, or null when the bridge cannot provide one yet. */
    static Bitmap screenshot(Context context, int timeoutMillis) {
        Object client = client(context);
        if (client == null) return null;
        Object result = invoke(client, new String[]{"screenshot", "captureScreenshot", "capture"},
                new Object[][]{{}, {timeoutMillis}});
        if (result instanceof Bitmap) return (Bitmap) result;
        if (result instanceof byte[]) {
            byte[] bytes = (byte[]) result;
            try {
                return BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            } catch (Throwable failure) {
                Log.w(TAG, "screenshot decode failed", failure);
            }
        }
        return null;
    }

    /** True when the bridge class is present in this build. */
    static boolean isAvailable() {
        return loadClass() != null;
    }

    // ------------------------------------------------------------------ reflection

    private static Object client(Context context) {
        Class<?> type = loadClass();
        if (type == null || context == null) return null;
        try {
            for (Method method : type.getMethods()) {
                if (!java.lang.reflect.Modifier.isStatic(method.getModifiers())) continue;
                if (!"get".equals(method.getName()) && !"getInstance".equals(method.getName())) continue;
                Class<?>[] parameters = method.getParameterTypes();
                Object target = null;
                if (parameters.length == 0) {
                    target = method.invoke(null);
                } else if (parameters.length == 1 && parameters[0].isAssignableFrom(context.getClass())) {
                    target = method.invoke(null, context);
                }
                if (target != null) return target;
            }
        } catch (Throwable failure) {
            Log.w(TAG, "bridge lookup failed", failure);
        }
        return null;
    }

    private static Object invoke(Object target, String[] names, Object[][] attempts) {
        if (target == null) return null;
        for (String name : names) {
            for (Object[] args : attempts) {
                Method method = resolve(target.getClass(), name, args);
                if (method == null) continue;
                try {
                    return method.invoke(target, coerce(method, args));
                } catch (Throwable failure) {
                    Log.w(TAG, "bridge " + name + " failed", failure);
                }
            }
        }
        return null;
    }

    private static Method resolve(Class<?> type, String name, Object[] args) {
        for (Method method : type.getMethods()) {
            if (!method.getName().equals(name)) continue;
            Class<?>[] parameters = method.getParameterTypes();
            if (parameters.length != args.length) continue;
            boolean assignable = true;
            for (int i = 0; i < parameters.length; i++) {
                if (!accepts(parameters[i], args[i])) {
                    assignable = false;
                    break;
                }
            }
            if (assignable) return method;
        }
        return null;
    }

    private static boolean accepts(Class<?> parameter, Object argument) {
        if (argument == null) return !parameter.isPrimitive();
        if (parameter.isArray()) {
            return argument.getClass().isArray()
                    && parameter.getComponentType().isAssignableFrom(argument.getClass().getComponentType());
        }
        if (parameter.isPrimitive()) {
            return (parameter == float.class && (argument instanceof Number))
                    || (parameter == int.class && (argument instanceof Number))
                    || (parameter == long.class && (argument instanceof Number))
                    || (parameter == double.class && (argument instanceof Number))
                    || (parameter == boolean.class && (argument instanceof Boolean))
                    || (parameter == char.class && (argument instanceof Character));
        }
        return parameter.isAssignableFrom(argument.getClass());
    }

    private static Object[] coerce(Method method, Object[] args) {
        Class<?>[] parameters = method.getParameterTypes();
        Object[] out = new Object[args.length];
        for (int i = 0; i < args.length; i++) {
            Object value = args[i];
            Class<?> parameter = parameters[i];
            if (value instanceof Number && parameter.isPrimitive()) {
                Number number = (Number) value;
                if (parameter == float.class) out[i] = number.floatValue();
                else if (parameter == int.class) out[i] = number.intValue();
                else if (parameter == long.class) out[i] = number.longValue();
                else if (parameter == double.class) out[i] = number.doubleValue();
                else out[i] = value;
            } else if (parameter.isArray() && value != null && value.getClass().isArray()) {
                out[i] = convertArray((Object[]) value, parameter.getComponentType());
            } else {
                out[i] = value;
            }
        }
        return out;
    }

    private static Object convertArray(Object[] values, Class<?> component) {
        if (component == float.class) {
            float[] converted = new float[values.length];
            for (int i = 0; i < values.length; i++) converted[i] = ((Number) values[i]).floatValue();
            return converted;
        }
        if (component == int.class) {
            int[] converted = new int[values.length];
            for (int i = 0; i < values.length; i++) converted[i] = ((Number) values[i]).intValue();
            return converted;
        }
        return values;
    }

    private static Object[] flatten(List<Point> path) {
        Object[] values = new Object[path.size() * 2];
        for (int i = 0; i < path.size(); i++) {
            values[i * 2] = path.get(i).x;
            values[i * 2 + 1] = path.get(i).y;
        }
        return values;
    }

    private static boolean succeeded(Object result) {
        if (result == null) return false;
        if (result instanceof Boolean) return (Boolean) result;
        return true;
    }

    private static Class<?> loadClass() {
        ClassLoader loader = VDisplayGameBridge.class.getClassLoader();
        if (loader == null) return null;
        try {
            return Class.forName(CLIENT_CLASS, false, loader);
        } catch (Throwable failure) {
            return null;
        }
    }

    /** A point in display coordinates. */
    static final class Point {
        final float x;
        final float y;

        Point(float x, float y) {
            this.x = x;
            this.y = y;
        }
    }
}
