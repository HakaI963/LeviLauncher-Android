package org.levimc.launcher.mcp;

import android.util.Log;

import org.json.JSONObject;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.levimc.launcher.settings.FeatureSettings;

/**
 * Reflective read/write bridge to {@link FeatureSettings}.
 *
 * <p>The MCP layer must expose every persisted launcher preference without editing the class
 * that owns them, so this bridge enumerates the bean's getters at runtime: {@code isFoo()} and
 * {@code getFoo()} become the property {@code foo}, and {@code setFoo(value)} writes it (which
 * persists through {@code autoSave()}). Unknown names are rejected, so an agent cannot poke at
 * arbitrary methods.</p>
 */
public final class SettingsBridge {
    private static final String TAG = "McpSettingsBridge";

    private SettingsBridge() {
    }

    private static FeatureSettings settings() {
        return FeatureSettings.getInstance();
    }

    /** Property name to current value, sorted by name. */
    public static Map<String, Object> properties() {
        Map<String, Object> result = new LinkedHashMap<>();
        FeatureSettings featureSettings = settings();
        if (featureSettings == null) return result;
        List<String> names = new ArrayList<>();
        for (Method method : featureSettings.getClass().getDeclaredMethods()) {
            String property = propertyOfGetter(method);
            if (property != null) names.add(property);
        }
        Collections.sort(names);
        for (String name : names) {
            Object value = read(featureSettings, name);
            if (value != null) result.put(name, value);
        }
        return result;
    }

    /** Current settings as JSON. */
    public static JSONObject asJson() {
        JSONObject json = new JSONObject();
        for (Map.Entry<String, Object> entry : properties().entrySet()) {
            McpJson.put(json, entry.getKey(), entry.getValue());
        }
        return json;
    }

    /** Names of the writable properties. */
    public static List<String> writableNames() {
        List<String> result = new ArrayList<>();
        FeatureSettings featureSettings = settings();
        if (featureSettings == null) return result;
        for (Method method : featureSettings.getClass().getDeclaredMethods()) {
            if (!method.getName().startsWith("set") || method.getParameterCount() != 1) continue;
            String property = decapitalize(method.getName().substring(3));
            if (property.isEmpty()) continue;
            if (!result.contains(property)) result.add(property);
        }
        Collections.sort(result);
        return result;
    }

    /** Reads one property, or {@code null} when it does not exist. */
    public static Object read(String property) {
        return read(settings(), property);
    }

    /**
     * Writes one property and lets {@code FeatureSettings} persist it.
     *
     * @return {@code true} when the value was applied
     */
    public static boolean write(String property, Object value) {
        FeatureSettings featureSettings = settings();
        if (featureSettings == null || property == null) return false;
        String setterName = "set" + capitalize(property.trim());
        for (Method method : featureSettings.getClass().getDeclaredMethods()) {
            if (!method.getName().equals(setterName) || method.getParameterCount() != 1) continue;
            Class<?> type = method.getParameterTypes()[0];
            Object converted = coerce(type, value);
            if (converted == null) return false;
            try {
                method.setAccessible(true);
                method.invoke(featureSettings, converted);
                return true;
            } catch (Exception error) {
                Log.w(TAG, "cannot write setting " + property, error);
                return false;
            }
        }
        return false;
    }

    /** {@code true} when {@code property} names a persisted setting. */
    public static boolean exists(String property) {
        return property != null && (read(property) != null || writableNames().contains(property));
    }

    // --------------------------------------------------------------- internals

    private static Object read(FeatureSettings target, String property) {
        if (target == null || property == null) return null;
        String suffix = capitalize(property);
        for (String prefix : new String[]{"is", "get"}) {
            try {
                Method method = target.getClass().getMethod(prefix + suffix);
                if (method.getParameterCount() != 0) continue;
                method.setAccessible(true);
                Object value = method.invoke(target);
                if (value == null) return null;
                if (value instanceof Boolean || value instanceof String || value instanceof Number) return value;
                return String.valueOf(value);
            } catch (NoSuchMethodException missing) {
                // try the next prefix
            } catch (Exception error) {
                Log.w(TAG, "cannot read setting " + property, error);
                return null;
            }
        }
        return null;
    }

    private static String propertyOfGetter(Method method) {
        if (method.getParameterCount() != 0) return null;
        Class<?> returns = method.getReturnType();
        boolean simple = returns == boolean.class || returns == Boolean.class || returns == String.class
                || returns == int.class || returns == Integer.class;
        if (!simple) return null;
        String name = method.getName();
        if (name.equals("getInstance") || name.equals("getClass")) return null;
        if (name.startsWith("is") && name.length() > 2) return decapitalize(name.substring(2));
        if (name.startsWith("get") && name.length() > 3) return decapitalize(name.substring(3));
        return null;
    }

    private static Object coerce(Class<?> type, Object value) {
        if (value == null) return null;
        if (type == boolean.class || type == Boolean.class) {
            if (value instanceof Boolean) return value;
            String text = String.valueOf(value).trim().toLowerCase(Locale.US);
            if ("true".equals(text) || "1".equals(text) || "on".equals(text) || "yes".equals(text)) return true;
            if ("false".equals(text) || "0".equals(text) || "off".equals(text) || "no".equals(text)) return false;
            return null;
        }
        if (type == String.class) return String.valueOf(value);
        if (type == int.class || type == Integer.class) {
            try {
                return Integer.valueOf(String.valueOf(value).trim());
            } catch (NumberFormatException error) {
                return null;
            }
        }
        if (type.isEnum()) {
            for (Object constant : type.getEnumConstants()) {
                if (String.valueOf(constant).equalsIgnoreCase(String.valueOf(value).trim())) return constant;
            }
            return null;
        }
        return null;
    }

    private static String capitalize(String value) {
        if (value == null || value.isEmpty()) return "";
        return Character.toUpperCase(value.charAt(0)) + value.substring(1);
    }

    private static String decapitalize(String value) {
        if (value == null || value.isEmpty()) return "";
        return Character.toLowerCase(value.charAt(0)) + value.substring(1);
    }
}
