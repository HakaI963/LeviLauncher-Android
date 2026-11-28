package org.levimc.launcher.mcp;

import android.graphics.Bitmap;
import android.util.Base64;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;

/** Shared PNG encoding for the screenshot tools. */
public final class BitmapJson {
    private BitmapJson() {
    }

    /**
     * Encodes {@code bitmap} as PNG, optionally downscaled to {@code maxWidth}, and returns the
     * standard success object with {@code width}, {@code height} and {@code content_base64}.
     */
    public static JSONObject encode(Bitmap bitmap, int maxWidth, boolean includeBase64) {
        if (bitmap == null) return McpJson.error("no image");
        Bitmap scaled = bitmap;
        if (maxWidth > 0 && bitmap.getWidth() > maxWidth) {
            float ratio = (float) maxWidth / bitmap.getWidth();
            int height = Math.max(1, Math.round(bitmap.getHeight() * ratio));
            scaled = Bitmap.createScaledBitmap(bitmap, maxWidth, height, true);
        }
        JSONObject json = McpJson.ok();
        McpJson.put(json, "width", scaled.getWidth());
        McpJson.put(json, "height", scaled.getHeight());
        McpJson.put(json, "source_width", bitmap.getWidth());
        McpJson.put(json, "source_height", bitmap.getHeight());
        McpJson.put(json, "format", "png");
        if (!includeBase64) return json;
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        scaled.compress(Bitmap.CompressFormat.PNG, 100, buffer);
        byte[] bytes = buffer.toByteArray();
        McpJson.put(json, "size_bytes", bytes.length);
        McpJson.put(json, "content_base64", Base64.encodeToString(bytes, Base64.NO_WRAP));
        return json;
    }
}
