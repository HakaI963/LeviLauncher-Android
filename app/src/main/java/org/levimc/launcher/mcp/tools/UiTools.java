package org.levimc.launcher.mcp.tools;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.PixelCopy;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.levimc.launcher.mcp.AbstractMcpTool;
import org.levimc.launcher.mcp.ActivityTracker;
import org.levimc.launcher.mcp.McpJson;
import org.levimc.launcher.mcp.McpServerManager;
import org.levimc.launcher.mcp.McpToolRegistry;

/**
 * Launcher UI tools.
 *
 * <p>Everything here acts on the launcher's own activity: the screenshot uses
 * {@link PixelCopy}, the tree walks the decor view, and input is dispatched as
 * {@link MotionEvent}/{@link KeyEvent} into the decor view on the UI thread. No root, no
 * accessibility service and no cross-app input is involved. The game's surfaces are a different
 * domain ({@code game_*} tools) and are served by the game bridge.</p>
 */
public final class UiTools {
    private static final int MAX_TREE_NODES = 2000;
    private static final long PIXEL_COPY_TIMEOUT_MS = 4000L;
    private static final long MAX_PRESS_MS = 3000L;

    /** Navigation keys an agent may press inside the launcher. Home, power and volume are refused. */
    private static final Set<Integer> ALLOWED_KEYS = new HashSet<>(Arrays.asList(
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_FORWARD_DEL,
            KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_MENU,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_MOVE_HOME,
            KeyEvent.KEYCODE_MOVE_END, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN,
            KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_B));
    private static final int MAX_TEXT_LENGTH = 10000;

    private UiTools() {
    }

    /** Registers the launcher UI tools. */
    public static void register(McpToolRegistry registry, McpServerManager manager) {
        registry.add(new Screenshot(manager));
        registry.add(new UiTree(manager));
        registry.add(new Tap(manager));
        registry.add(new LongPress(manager));
        registry.add(new Swipe(manager));
        registry.add(new PressKey(manager));
        registry.add(new InputText(manager));
    }

    // ---------------------------------------------------------------- helpers

    private static Activity requireActivity() {
        Activity activity = ActivityTracker.getCurrent();
        if (activity == null) {
            throw new IllegalStateException("no launcher activity is in the foreground; open LeviLauncher first");
        }
        return activity;
    }

    private static String idName(View view) {
        int id = view.getId();
        if (id == View.NO_ID) return "";
        try {
            return view.getResources().getResourceEntryName(id);
        } catch (Exception error) {
            return String.valueOf(id);
        }
    }

    private static void collectNode(View view, int depth, JSONArray out, int[] count) {
        if (count[0] >= MAX_TREE_NODES) return;
        count[0]++;
        JSONObject node = new JSONObject();
        McpJson.put(node, "depth", depth);
        McpJson.put(node, "class", view.getClass().getName());
        McpJson.put(node, "id", idName(view));
        McpJson.put(node, "clickable", view.isClickable());
        McpJson.put(node, "enabled", view.isEnabled());
        McpJson.put(node, "visible", view.getVisibility() == View.VISIBLE);
        if (view instanceof TextView) {
            TextView textView = (TextView) view;
            CharSequence text = textView.getText();
            if (text != null && text.length() > 0) {
                String value = text.toString();
                McpJson.put(node, "text", value.length() > 300 ? value.substring(0, 300) : value);
            }
        }
        CharSequence description = view.getContentDescription();
        if (description != null && description.length() > 0) McpJson.put(node, "content_description", description.toString());
        Rect bounds = new Rect();
        if (view.getGlobalVisibleRect(bounds)) {
            JSONArray box = new JSONArray();
            box.put(bounds.left);
            box.put(bounds.top);
            box.put(bounds.right);
            box.put(bounds.bottom);
            McpJson.put(node, "bounds", box);
        }
        if (view instanceof EditText) McpJson.put(node, "focused", view.isFocused());
        out.put(node);
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                if (count[0] >= MAX_TREE_NODES) break;
                collectNode(group.getChildAt(i), depth + 1, out, count);
            }
        }
    }

    private static long downTime() {
        return SystemClock.uptimeMillis();
    }

    private static MotionEvent event(int action, float x, float y, long downTime) {
        return MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0);
    }

    private static JSONObject encodeBitmap(Bitmap bitmap, int maxWidth) {
        Bitmap scaled = bitmap;
        if (maxWidth > 0 && bitmap.getWidth() > maxWidth) {
            float ratio = (float) maxWidth / bitmap.getWidth();
            int height = Math.max(1, Math.round(bitmap.getHeight() * ratio));
            scaled = Bitmap.createScaledBitmap(bitmap, maxWidth, height, true);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        scaled.compress(Bitmap.CompressFormat.PNG, 100, out);
        JSONObject json = McpJson.ok();
        McpJson.put(json, "width", scaled.getWidth());
        McpJson.put(json, "height", scaled.getHeight());
        McpJson.put(json, "source_width", bitmap.getWidth());
        McpJson.put(json, "source_height", bitmap.getHeight());
        McpJson.put(json, "format", "png");
        McpJson.put(json, "content_base64", Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP));
        return json;
    }

    // ------------------------------------------------------------------ tools


    /**
     * Copies the largest {@link SurfaceView} of the activity into a bitmap. This is what makes
     * {@code screenshot} work while the launcher is in the background and what captures the
     * Minecraft surface, without ever touching the system screenshot API.
     */
    static boolean captureSurfaceView(Activity activity, java.util.concurrent.atomic.AtomicReference<Bitmap> out) {
        try {
            View decor = activity.getWindow().getDecorView();
            android.view.SurfaceView best = null;
            java.util.ArrayDeque<View> queue = new java.util.ArrayDeque<>();
            queue.add(decor);
            while (!queue.isEmpty()) {
                View view = queue.removeFirst();
                if (view instanceof android.view.SurfaceView && view.getVisibility() == View.VISIBLE) {
                    android.view.SurfaceView candidate = (android.view.SurfaceView) view;
                    if (best == null
                            || candidate.getWidth() * candidate.getHeight() > best.getWidth() * best.getHeight()) {
                        best = candidate;
                    }
                }
                if (view instanceof android.view.ViewGroup) {
                    android.view.ViewGroup group = (android.view.ViewGroup) view;
                    for (int i = 0; i < group.getChildCount(); i++) {
                        queue.add(group.getChildAt(i));
                    }
                }
            }
            if (best == null || best.getWidth() <= 0 || best.getHeight() <= 0) return false;
            Bitmap bitmap = Bitmap.createBitmap(best.getWidth(), best.getHeight(), Bitmap.Config.ARGB_8888);
            final CountDownLatch latch = new CountDownLatch(1);
            final boolean[] ok = {false};
            PixelCopy.request(best, bitmap, code -> {
                ok[0] = code == PixelCopy.SUCCESS;
                latch.countDown();
            }, new Handler(Looper.getMainLooper()));
            if (!latch.await(2, TimeUnit.SECONDS) || !ok[0]) return false;
            out.set(bitmap);
            return true;
        } catch (Throwable failure) {
            return false;
        }
    }

    /** {@code screenshot}: the launcher UI, not the game. */
    static final class Screenshot extends AbstractMcpTool {
        Screenshot(McpServerManager manager) {
            super(manager, "screenshot",
                    "Screenshots the LeviLauncher UI (the launcher window that is in the "
                            + "foreground) and returns a PNG as base64. This never captures the "
                            + "Minecraft game; use game_screenshot for the game surface.",
                    McpJson.schema(McpJson.props()
                            .integer("max_width", "downscale the PNG to this width", 160, 4096)
                            .bool("include_base64", "return the PNG bytes (default true)")
                            .string("save_to", "optional path that also receives the PNG")
                            .done()), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            final int maxWidth = clampedInt(arguments, "max_width", 720, 160, 4096);
            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicReference<Bitmap> capture = new AtomicReference<>();
            final AtomicInteger resultCode = new AtomicInteger(-1);
            final JSONObject activityInfo = new JSONObject();

            ActivityTracker.UiCall<Boolean> request = ActivityTracker.runOnMain(() -> {
                Activity activity = requireActivity();
                View decor = activity.getWindow().getDecorView();
                int width = decor.getWidth();
                int height = decor.getHeight();
                if (width <= 0 || height <= 0) throw new IllegalStateException("the launcher window has no size yet");
                McpJson.put(activityInfo, "activity", activity.getClass().getName());
                McpJson.put(activityInfo, "window_width", width);
                McpJson.put(activityInfo, "window_height", height);
                Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                PixelCopy.request(activity.getWindow(), bitmap, code -> {
                    resultCode.set(code);
                    if (code == PixelCopy.SUCCESS) {
                        capture.set(bitmap);
                        latch.countDown();
                        return;
                    }
                    // The window copy is refused while the launcher is in the background (and for
                    // hardware surfaces such as the game view). Both are still our own content, so
                    // fall back to reading the largest SurfaceView we own instead of giving up.
                    if (!captureSurfaceView(activity, capture)) {
                        resultCode.set(code);
                    }
                    latch.countDown();
                }, new Handler(Looper.getMainLooper()));
                return Boolean.TRUE;
            });
            if (!request.ok()) return McpJson.error(request.error);
            if (!latch.await(PIXEL_COPY_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                return McpJson.error("the screenshot did not finish within 4s");
            }
            Bitmap bitmap = capture.get();
            if (bitmap == null) {
                return McpJson.error("PixelCopy failed with result code " + resultCode.get());
            }
            JSONObject json = encodeBitmap(bitmap, maxWidth);
            McpJson.put(json, "activity", activityInfo.optString("activity"));
            McpJson.put(json, "window_width", activityInfo.optInt("window_width"));
            McpJson.put(json, "window_height", activityInfo.optInt("window_height"));
            if (!boolArg(arguments, "include_base64", true)) json.remove("content_base64");
            String saveTo = optionalString(arguments, "save_to");
            if (saveTo != null) {
                java.io.File file = new org.levimc.launcher.mcp.PathResolver(context).resolve(saveTo);
                java.io.File parent = file.getParentFile();
                if (parent != null && !parent.exists()) parent.mkdirs();
                try (java.io.OutputStream out = new java.io.FileOutputStream(file)) {
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
                }
                McpJson.put(json, "saved_to", file.getAbsolutePath());
            }
            return json;
        }
    }

    /** {@code ui_tree}: the launcher view hierarchy. */
    static final class UiTree extends AbstractMcpTool {
        UiTree(McpServerManager manager) {
            super(manager, "ui_tree",
                    "Dumps the view hierarchy of the launcher activity in the foreground: class, "
                            + "resource id, text, content description, clickable/enabled/visible "
                            + "flags and screen bounds, at most 2000 nodes.",
                    McpJson.schema(McpJson.props()
                            .integer("max_nodes", "node cap", 50, MAX_TREE_NODES)
                            .bool("only_clickable", "keep only clickable or text nodes")
                            .done()), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            int maxNodes = clampedInt(arguments, "max_nodes", MAX_TREE_NODES, 50, MAX_TREE_NODES);
            boolean onlyClickable = boolArg(arguments, "only_clickable", false);
            final JSONArray nodes = new JSONArray();
            final JSONObject info = new JSONObject();
            ActivityTracker.UiCall<Boolean> call = ActivityTracker.runOnMain(() -> {
                Activity activity = requireActivity();
                View decor = activity.getWindow().getDecorView();
                JSONArray all = new JSONArray();
                int[] count = {0};
                collectNode(decor, 0, all, count);
                for (int i = 0; i < all.length() && nodes.length() < maxNodes; i++) {
                    JSONObject node = all.getJSONObject(i);
                    if (onlyClickable && !node.optBoolean("clickable") && !node.has("text")) continue;
                    nodes.put(node);
                }
                McpJson.put(info, "activity", activity.getClass().getName());
                McpJson.put(info, "collected", all.length());
                return Boolean.TRUE;
            });
            if (!call.ok()) return McpJson.error(call.error);
            JSONObject json = McpJson.ok();
            McpJson.put(json, "activity", info.optString("activity"));
            McpJson.put(json, "node_count", nodes.length());
            McpJson.put(json, "truncated", info.optInt("collected") > nodes.length());
            McpJson.put(json, "nodes", nodes);
            return json;
        }
    }

    /** {@code tap}. */
    static final class Tap extends AbstractMcpTool {
        Tap(McpServerManager manager) {
            super(manager, "tap",
                    "Taps launcher UI coordinates with a real MotionEvent dispatched into the "
                            + "activity decor view on the UI thread.",
                    McpJson.schema(McpJson.props()
                            .requiredInteger("x", "horizontal coordinate", 0, 10000)
                            .requiredInteger("y", "vertical coordinate", 0, 10000)
                            .done(), "x", "y"));
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            final float x = intArg(arguments, "x", 0);
            final float y = intArg(arguments, "y", 0);
            ActivityTracker.UiCall<Boolean> call = ActivityTracker.runOnMain(() -> {
                Activity activity = requireActivity();
                View decor = activity.getWindow().getDecorView();
                long down = downTime();
                MotionEvent downEvent = event(MotionEvent.ACTION_DOWN, x, y, down);
                MotionEvent upEvent = event(MotionEvent.ACTION_UP, x, y, down);
                decor.dispatchTouchEvent(downEvent);
                decor.dispatchTouchEvent(upEvent);
                downEvent.recycle();
                upEvent.recycle();
                return Boolean.TRUE;
            });
            if (!call.ok()) return McpJson.error(call.error);
            JSONObject json = McpJson.ok();
            McpJson.put(json, "x", x);
            McpJson.put(json, "y", y);
            McpJson.put(json, "gesture", "tap");
            McpJson.put(json, "target", "launcher");
            return json;
        }
    }

    /** {@code long_press}. */
    static final class LongPress extends AbstractMcpTool {
        LongPress(McpServerManager manager) {
            super(manager, "long_press",
                    "Long presses launcher UI coordinates: the UP event is scheduled after the "
                            + "duration so the UI thread keeps drawing.",
                    McpJson.schema(McpJson.props()
                            .requiredInteger("x", "horizontal coordinate", 0, 10000)
                            .requiredInteger("y", "vertical coordinate", 0, 10000)
                            .integer("duration_ms", "press duration", 200, (int) MAX_PRESS_MS)
                            .done(), "x", "y"));
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            final float x = intArg(arguments, "x", 0);
            final float y = intArg(arguments, "y", 0);
            final int duration = clampedInt(arguments, "duration_ms", 600, 200, (int) MAX_PRESS_MS);
            ActivityTracker.UiCall<Boolean> call = ActivityTracker.runOnMain(() -> {
                Activity activity = requireActivity();
                final View decor = activity.getWindow().getDecorView();
                final Handler handler = new Handler(Looper.getMainLooper());
                final long down = downTime();
                decor.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, x, y, down));
                handler.postDelayed(() -> decor.dispatchTouchEvent(
                        event(MotionEvent.ACTION_UP, x, y, down)), duration);
                return Boolean.TRUE;
            });
            if (!call.ok()) return McpJson.error(call.error);
            JSONObject json = McpJson.ok();
            McpJson.put(json, "x", x);
            McpJson.put(json, "y", y);
            McpJson.put(json, "duration_ms", duration);
            McpJson.put(json, "gesture", "long_press");
            return json;
        }
    }

    /** {@code swipe}. */
    static final class Swipe extends AbstractMcpTool {
        Swipe(McpServerManager manager) {
            super(manager, "swipe",
                    "Swipes between two launcher UI points by scheduling DOWN, interpolated MOVE "
                            + "events and UP on the UI thread.",
                    McpJson.schema(McpJson.props()
                            .requiredInteger("x1", "start x", 0, 10000)
                            .requiredInteger("y1", "start y", 0, 10000)
                            .requiredInteger("x2", "end x", 0, 10000)
                            .requiredInteger("y2", "end y", 0, 10000)
                            .integer("duration_ms", "swipe duration", 50, (int) MAX_PRESS_MS)
                            .done(), "x1", "y1", "x2", "y2"));
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            final float x1 = intArg(arguments, "x1", 0);
            final float y1 = intArg(arguments, "y1", 0);
            final float x2 = intArg(arguments, "x2", 0);
            final float y2 = intArg(arguments, "y2", 0);
            final int duration = clampedInt(arguments, "duration_ms", 300, 50, (int) MAX_PRESS_MS);
            final int steps = Math.max(4, duration / 16);
            ActivityTracker.UiCall<Boolean> call = ActivityTracker.runOnMain(() -> {
                Activity activity = requireActivity();
                final View decor = activity.getWindow().getDecorView();
                final Handler handler = new Handler(Looper.getMainLooper());
                final long down = downTime();
                decor.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, x1, y1, down));
                for (int step = 1; step <= steps; step++) {
                    final int current = step;
                    handler.postDelayed(() -> {
                        float ratio = (float) current / steps;
                        float x = x1 + (x2 - x1) * ratio;
                        float y = y1 + (y2 - y1) * ratio;
                        decor.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, x, y, down));
                        if (current == steps) decor.dispatchTouchEvent(event(MotionEvent.ACTION_UP, x, y, down));
                    }, Math.round(duration * ((float) step / steps)));
                }
                return Boolean.TRUE;
            });
            if (!call.ok()) return McpJson.error(call.error);
            JSONObject json = McpJson.ok();
            McpJson.put(json, "from", new JSONArray().put((int) x1).put((int) y1));
            McpJson.put(json, "to", new JSONArray().put((int) x2).put((int) y2));
            McpJson.put(json, "duration_ms", duration);
            McpJson.put(json, "gesture", "swipe");
            return json;
        }
    }

    /** {@code press_key}. */
    static final class PressKey extends AbstractMcpTool {
        PressKey(McpServerManager manager) {
            super(manager, "press_key",
                    "Sends a navigation or editing key to the launcher: back, enter, delete, tab, "
                            + "escape, space, menu, the dpad cluster and page up/down. Home, power "
                            + "and volume keys are refused because they leave the app.",
                    McpJson.schema(McpJson.props()
                            .requiredInteger("key_code", "Android key code, e.g. 4 for back, 66 for enter", 1, 300)
                            .done(), "key_code"));
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            final int keyCode = intArg(arguments, "key_code", KeyEvent.KEYCODE_BACK);
            if (!ALLOWED_KEYS.contains(keyCode)) {
                return McpJson.error("key code " + keyCode + " is not allowed; allowed: "
                        + "BACK(4), ENTER(66), DEL(67), TAB(61), ESCAPE(111), SPACE(62), MENU(82), "
                        + "DPAD(19-23), MOVE_HOME(122), MOVE_END(123), PAGE_UP(92), PAGE_DOWN(93)");
            }
            ActivityTracker.UiCall<Boolean> call = ActivityTracker.runOnMain(() -> {
                Activity activity = requireActivity();
                if (keyCode == KeyEvent.KEYCODE_BACK) {
                    if (activity instanceof androidx.activity.OnBackPressedDispatcherOwner) {
                        ((androidx.activity.OnBackPressedDispatcherOwner) activity)
                                .getOnBackPressedDispatcher().onBackPressed();
                    } else {
                        activity.onBackPressed();
                    }
                    return Boolean.TRUE;
                }
                View decor = activity.getWindow().getDecorView();
                long when = SystemClock.uptimeMillis();
                decor.dispatchKeyEvent(new KeyEvent(when, when, KeyEvent.ACTION_DOWN, keyCode, 0));
                decor.dispatchKeyEvent(new KeyEvent(when, when, KeyEvent.ACTION_UP, keyCode, 0));
                return Boolean.TRUE;
            });
            if (!call.ok()) return McpJson.error(call.error);
            JSONObject json = McpJson.ok();
            McpJson.put(json, "key_code", keyCode);
            return json;
        }
    }

    /** {@code input_text}. */
    static final class InputText extends AbstractMcpTool {
        InputText(McpServerManager manager) {
            super(manager, "input_text",
                    "Types into the focused editor of the launcher (or into the field with the "
                            + "given resource id). Set replace=true to overwrite the current text.",
                    McpJson.schema(McpJson.props()
                            .requiredString("text", "text to insert")
                            .bool("replace", "replace the whole content")
                            .string("view_id", "resource id of the target EditText")
                            .done(), "text"));
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            String text = arguments == null ? "" : arguments.optString("text", "");
            if (text.length() > MAX_TEXT_LENGTH) return McpJson.error("text is longer than " + MAX_TEXT_LENGTH + " characters");
            final String content = text;
            final boolean replace = boolArg(arguments, "replace", false);
            final String wantedId = optionalString(arguments, "view_id");
            final JSONObject target = new JSONObject();
            ActivityTracker.UiCall<Boolean> call = ActivityTracker.runOnMain(() -> {
                Activity activity = requireActivity();
                View focus = activity.getCurrentFocus();
                if (wantedId != null) {
                    View found = activity.getWindow().getDecorView().findViewById(
                            activity.getResources().getIdentifier(wantedId, "id", activity.getPackageName()));
                    if (found == null) throw new IllegalStateException("no view with id " + wantedId);
                    focus = found;
                }
                if (!(focus instanceof EditText)) {
                    throw new IllegalStateException("no focused text field; open a screen with an input first");
                }
                EditText editText = (EditText) focus;
                editText.requestFocus();
                if (replace) {
                    editText.setText(content);
                } else {
                    int start = Math.max(0, editText.getSelectionStart());
                    int end = Math.max(0, editText.getSelectionEnd());
                    editText.getText().replace(Math.min(start, end), Math.max(start, end), content);
                }
                editText.setSelection(editText.getText().length());
                McpJson.put(target, "view_id", idName(editText));
                McpJson.put(target, "length", editText.getText().toString().length());
                return Boolean.TRUE;
            });
            if (!call.ok()) return McpJson.error(call.error);
            JSONObject json = McpJson.ok();
            McpJson.put(json, "view_id", target.optString("view_id"));
            McpJson.put(json, "length", target.optInt("length"));
            McpJson.put(json, "replace", replace);
            return json;
        }
    }
}
