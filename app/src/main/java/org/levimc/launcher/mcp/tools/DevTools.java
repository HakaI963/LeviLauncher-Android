package org.levimc.launcher.mcp.tools;

import org.json.JSONObject;

import java.io.File;

import org.levimc.launcher.core.gamebridge.GameBridge;
import org.levimc.launcher.core.gamebridge.GameBridgeClient;
import org.levimc.launcher.core.versions.GameVersion;
import org.levimc.launcher.mcp.AbstractMcpTool;
import org.levimc.launcher.mcp.Instances;
import org.levimc.launcher.mcp.McpJson;
import org.levimc.launcher.mcp.McpServerManager;
import org.levimc.launcher.mcp.McpToolRegistry;
import org.levimc.launcher.mcp.PathResolver;

/**
 * Reverse-engineering helpers for {@code libminecraftpe.so}, delegated to the game bridge.
 *
 * <p>The bridge does the ELF parsing inside the game process, where the mapped library already
 * exists; these tools only resolve the library path, apply defaults and shape the result.</p>
 */
public final class DevTools {
    private static final int MAX_LIMIT = 500;

    private DevTools() {
    }

    /** Registers the reverse-engineering tools. */
    public static void register(McpToolRegistry registry, McpServerManager manager) {
        registry.add(new ElfSymbols(manager));
        registry.add(new ElfSymbolOffset(manager));
        registry.add(new ElfScanSignature(manager));
        registry.add(new ElfStrings(manager));
        registry.add(new ElfSegments(manager));
    }

    private static GameBridge bridge(McpServerManager manager) {
        GameBridge gameBridge = GameBridgeClient.get(manager.context());
        if (gameBridge == null) throw new IllegalStateException("game_bridge_unavailable");
        return gameBridge;
    }

    /** Resolves the library the agent asked for, defaulting to the selected instance's copy. */
    private static String libraryPath(McpServerManager manager, JSONObject arguments) {
        String explicit = arguments == null ? null : arguments.optString("lib_path", "");
        if (explicit != null && !explicit.isEmpty()) {
            File file = new PathResolver(manager.context()).resolve(explicit);
            return file.getAbsolutePath();
        }
        GameVersion version = Instances.find(manager.context(),
                arguments == null ? null : arguments.optString("instance_id", ""));
        String path = Instances.libMinecraftPePath(manager.context(), version);
        if (!new File(path).isFile()) {
            throw new IllegalStateException("libminecraftpe.so not found at " + path
                    + " (extract the instance libraries first, or pass lib_path)");
        }
        return path;
    }

    private static JSONObject wrap(String raw, String libPath, String tool) {
        JSONObject json = McpJson.ok();
        McpJson.put(json, "tool", tool);
        McpJson.put(json, "lib_path", libPath);
        if (raw == null) {
            McpJson.put(json, "result", JSONObject.NULL);
            return json;
        }
        try {
            McpJson.put(json, "result", new JSONObject(raw));
        } catch (Exception error) {
            McpJson.put(json, "result", raw);
        }
        return json;
    }

    /** {@code elf_symbols}. */
    static final class ElfSymbols extends AbstractMcpTool {
        ElfSymbols(McpServerManager manager) {
            super(manager, "elf_symbols",
                    "Lists symbols of libminecraftpe.so with an optional name filter, up to the "
                            + "given limit. Parsing happens in the game process through the bridge.",
                    McpJson.schema(McpJson.props()
                            .string("filter", "substring of the symbol name")
                            .integer("limit", "maximum symbols", 1, MAX_LIMIT)
                            .string("lib_path", "explicit library path")
                            .string("instance_id", "instance whose library is used")
                            .done()), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            String path = libraryPath(manager, arguments);
            String filter = optionalString(arguments, "filter");
            int limit = clampedInt(arguments, "limit", 200, 1, MAX_LIMIT);
            String raw = bridge(manager).elfSymbols(path, filter == null ? "" : filter, limit);
            return wrap(raw, path, name());
        }
    }

    /** {@code elf_symbol_offset}. */
    static final class ElfSymbolOffset extends AbstractMcpTool {
        ElfSymbolOffset(McpServerManager manager) {
            super(manager, "elf_symbol_offset",
                    "File offset and address of one symbol in libminecraftpe.so.",
                    McpJson.schema(McpJson.props()
                            .requiredString("symbol", "exact symbol name")
                            .string("lib_path", "explicit library path")
                            .string("instance_id", "instance whose library is used")
                            .done(), "symbol"), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            String path = libraryPath(manager, arguments);
            String raw = bridge(manager).elfSymbolOffset(path, requireString(arguments, "symbol"));
            return wrap(raw, path, name());
        }
    }

    /** {@code elf_scan_signature}. */
    static final class ElfScanSignature extends AbstractMcpTool {
        ElfScanSignature(McpServerManager manager) {
            super(manager, "elf_scan_signature",
                    "Scans libminecraftpe.so for a hex byte pattern (for example \"48 8B 05 ?? ?? "
                            + "?? ??\") and returns up to max_hits matches.",
                    McpJson.schema(McpJson.props()
                            .requiredString("pattern", "hex byte pattern, ?? wildcards allowed")
                            .integer("max_hits", "maximum matches", 1, MAX_LIMIT)
                            .string("lib_path", "explicit library path")
                            .string("instance_id", "instance whose library is used")
                            .done(), "pattern"), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            String path = libraryPath(manager, arguments);
            String pattern = requireString(arguments, "pattern");
            int maxHits = clampedInt(arguments, "max_hits", 32, 1, MAX_LIMIT);
            String raw = bridge(manager).elfScanSignature(path, pattern, maxHits);
            return wrap(raw, path, name());
        }
    }

    /** {@code elf_strings}. */
    static final class ElfStrings extends AbstractMcpTool {
        ElfStrings(McpServerManager manager) {
            super(manager, "elf_strings",
                    "Searches the printable strings of libminecraftpe.so with an optional filter.",
                    McpJson.schema(McpJson.props()
                            .string("filter", "substring to look for")
                            .integer("limit", "maximum strings", 1, MAX_LIMIT)
                            .string("lib_path", "explicit library path")
                            .string("instance_id", "instance whose library is used")
                            .done()), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            String path = libraryPath(manager, arguments);
            String filter = optionalString(arguments, "filter");
            int limit = clampedInt(arguments, "limit", 200, 1, MAX_LIMIT);
            String raw = bridge(manager).elfStrings(path, filter == null ? "" : filter, limit);
            return wrap(raw, path, name());
        }
    }

    /** {@code elf_segments}. */
    static final class ElfSegments extends AbstractMcpTool {
        ElfSegments(McpServerManager manager) {
            super(manager, "elf_segments",
                    "Lists the program headers (segments) of libminecraftpe.so with their virtual "
                            + "addresses, file offsets and sizes.",
                    McpJson.schema(McpJson.props()
                            .string("lib_path", "explicit library path")
                            .string("instance_id", "instance whose library is used")
                            .done()), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            String path = libraryPath(manager, arguments);
            String raw = bridge(manager).elfSegments(path);
            return wrap(raw, path, name());
        }
    }
}
