package org.levimc.launcher.core.gamebridge;

/**
 * Everything the launcher (main process) can ask the game process ({@code :game}) to do.
 *
 * <p>Implementations live in two places: {@link GameDeviceBridge} runs inside the game process and
 * touches the real activity, while {@link GameBridgeClient} runs in the launcher process and
 * forwards every call over a binder to that implementation.
 *
 * <p>Contract for all callers:
 * <ul>
 *     <li>No method ever throws for an expected failure: the fast default ({@code false},
 *     {@code null}, {@code -1} or an {@code {"ok":false}} JSON document) is returned instead.</li>
 *     <li>When the game is not running every call returns its fast default immediately, it must not
 *     block waiting for a game that may never appear.</li>
 *     <li>Methods backed by the UI thread (screenshot, input) are bounded to roughly one second;
 *     gestures may take as long as the gesture itself.</li>
 *     <li>All methods are safe to call from any thread.</li>
 * </ul>
 *
 * <p>The string returning reverse engineering helpers ({@code elf*}) return JSON text produced with
 * {@code org.json}; the MCP layer forwards it to the model unchanged.
 */
public interface GameBridge {

    /** True when a Minecraft activity is attached and alive in the game process. */
    boolean isGameRunning();

    /** Pid of the game process, or {@code -1} when unknown. */
    int getGamePid();

    /** True when the launcher currently holds a live connection to the game process. */
    boolean isBridgeAvailable();

    /** Captures the rendered game surface, downscaled to at most 1440 px on the long edge; null on failure. */
    android.graphics.Bitmap screenshot();

    /** Width/height in pixels of the game surface as {@code [w, h]}; null when unknown. */
    int[] surfaceSize();

    /** Taps once at {@code (x, y)} in surface pixels. */
    boolean tap(int x, int y);

    /** Drags from {@code (x1, y1)} to {@code (x2, y2)} over {@code durationMs} milliseconds. */
    boolean swipe(int x1, int y1, int x2, int y2, int durationMs);

    /** Presses and holds {@code (x, y)} for {@code durationMs} milliseconds. */
    boolean longPress(int x, int y, int durationMs);

    /** Sends one down/up key pair using an {@code android.view.KeyEvent} key code. */
    boolean key(int keyCode);

    /** Types {@code text} into the game's focused text box. */
    boolean text(String text);

    /** Returns the last {@code maxLines} logcat lines of the game process (capped at 2000). */
    String gameLogTail(int maxLines);

    /** Lists ELF symbols of {@code libPath} whose name matches {@code filter}, as JSON. */
    String elfSymbols(String libPath, String filter, int limit);

    /** Resolves one symbol (or a {@code 0x} address) to vaddr, file offset and size, as JSON. */
    String elfSymbolOffset(String libPath, String symbol);

    /** Scans the executable segments for a wildcard byte pattern, as JSON. */
    String elfScanSignature(String libPath, String hexPattern, int maxHits);

    /** Lists printable strings (>= 6 chars) matching {@code filter}, with offsets, as JSON. */
    String elfStrings(String libPath, String filter, int limit);

    /** Describes the program headers and the section table of {@code libPath}, as JSON. */
    String elfSegments(String libPath);
}
