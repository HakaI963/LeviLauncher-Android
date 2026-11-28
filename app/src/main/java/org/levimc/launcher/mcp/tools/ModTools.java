package org.levimc.launcher.mcp.tools;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import org.levimc.launcher.core.mods.Mod;
import org.levimc.launcher.core.mods.ModManager;
import org.levimc.launcher.core.versions.GameVersion;
import org.levimc.launcher.mcp.AbstractMcpTool;
import org.levimc.launcher.mcp.Instances;
import org.levimc.launcher.mcp.McpJson;
import org.levimc.launcher.mcp.McpServerManager;
import org.levimc.launcher.mcp.McpToolRegistry;
import org.levimc.launcher.mcp.PathResolver;
import org.levimc.launcher.util.LauncherStorage;

/**
 * Native mod tools.
 *
 * <p>The launcher loads preloader mods from {@code minecraft/<profile>/mods/<mod id>/} with a
 * {@code manifest.json} pointing at one {@code .so}. The instance folder and the shared profile
 * folder are both used by the templates, so listing, installing and deploying look at both and
 * installs write to both.</p>
 */
public final class ModTools {
    private static final int BUFFER = 8192;
    private static final String MANIFEST = "manifest.json";

    private ModTools() {
    }

    /** Registers the mod domain tools. */
    public static void register(McpToolRegistry registry, McpServerManager manager) {
        registry.add(new ListMods(manager));
        registry.add(new ReadModManifest(manager));
        registry.add(new InstallLevipack(manager));
        registry.add(new ToggleMod(manager, true));
        registry.add(new ToggleMod(manager, false));
        registry.add(new DeleteMod(manager));
        registry.add(new DeployModSo(manager));
    }

    // ---------------------------------------------------------------- helpers

    /** Instance mods dir first, then the shared profile mods dir. */
    static List<File> modDirs(android.content.Context context, GameVersion version) {
        List<File> dirs = new ArrayList<>();
        File instanceMods = Instances.modsDir(version);
        if (instanceMods != null) dirs.add(instanceMods);
        File sharedMods = LauncherStorage.getProfileModsDir(context, LauncherStorage.SHARED_PROFILE_ID);
        if (sharedMods != null && !dirs.contains(sharedMods)) dirs.add(sharedMods);
        return dirs;
    }

    static JSONObject toJson(Mod mod) {
        JSONObject json = new JSONObject();
        McpJson.put(json, "id", mod.getId());
        McpJson.put(json, "display_name", mod.getDisplayName());
        McpJson.put(json, "version", mod.getVersion());
        McpJson.put(json, "author", mod.getAuthor());
        McpJson.put(json, "enabled", mod.isEnabled());
        McpJson.put(json, "order", mod.getOrder());
        McpJson.put(json, "entry", mod.getEntryPath());
        McpJson.put(json, "file", mod.getFileName());
        McpJson.put(json, "manifest", mod.getManifestPath());
        McpJson.put(json, "root", mod.getModRootPath());
        McpJson.put(json, "description", mod.getDescription());
        McpJson.put(json, "has_editable_config", mod.hasEditableConfig());
        JSONArray versions = new JSONArray();
        for (String value : mod.getMinecraftVersions()) versions.put(value);
        McpJson.put(json, "minecraft_versions", versions);
        return json;
    }

    private static String sanitizeId(String value) {
        if (value == null) return "";
        StringBuilder builder = new StringBuilder();
        for (char character : value.trim().toCharArray()) {
            boolean safe = Character.isLetterOrDigit(character) || character == '.' || character == '_'
                    || character == '-';
            builder.append(safe ? character : '_');
        }
        String result = builder.toString();
        while (result.endsWith(".")) result = result.substring(0, result.length() - 1);
        return result;
    }

    private static String stripExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private static void copyTree(File source, File target) throws IOException {
        if (source.isDirectory()) {
            if (!target.exists() && !target.mkdirs()) throw new IOException("cannot create " + target);
            File[] children = source.listFiles();
            if (children != null) {
                for (File child : children) copyTree(child, new File(target, child.getName()));
            }
            return;
        }
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) throw new IOException("cannot create " + parent);
        try (InputStream in = new FileInputStream(source); OutputStream out = new FileOutputStream(target)) {
            byte[] buffer = new byte[BUFFER];
            int read;
            while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
        }
    }

    private static void deleteTree(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteTree(child);
        }
        file.delete();
    }

    // ------------------------------------------------------------------ tools

    /** {@code list_mods}. */
    static final class ListMods extends AbstractMcpTool {
        ListMods(McpServerManager manager) {
            super(manager, "list_mods",
                    "Lists the native mods of an instance: both the instance mods folder and the "
                            + "shared profile mods folder, with enabled state, entry library and "
                            + "manifest path.",
                    McpJson.schema(McpJson.props()
                            .string("instance_id", "instance to inspect; defaults to the selected one")
                            .done()), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            GameVersion version = Instances.find(context, optionalString(arguments, "instance_id"));
            if (version == null) return McpJson.error("instance not found");
            JSONArray array = new JSONArray();
            ModManager managerForVersion = ModManager.forVersion(version);
            for (Mod mod : managerForVersion.getMods()) {
                JSONObject entry = toJson(mod);
                McpJson.put(entry, "source", "instance");
                array.put(entry);
            }
            File sharedMods = LauncherStorage.getProfileModsDir(context, LauncherStorage.SHARED_PROFILE_ID);
            File instanceMods = version.modsDir;
            if (sharedMods != null && sharedMods.isDirectory() && !sharedMods.equals(instanceMods)) {
                File[] children = sharedMods.listFiles();
                if (children != null) {
                    java.util.Arrays.sort(children, (left, right) ->
                            left.getName().compareToIgnoreCase(right.getName()));
                    for (File child : children) {
                        if (!child.isDirectory()) continue;
                        File manifest = new File(child, MANIFEST);
                        if (!manifest.isFile()) continue;
                        JSONObject entry = new JSONObject();
                        McpJson.put(entry, "id", child.getName());
                        McpJson.put(entry, "root", child.getAbsolutePath());
                        McpJson.put(entry, "manifest", manifest.getAbsolutePath());
                        McpJson.put(entry, "source", "shared");
                        array.put(entry);
                    }
                }
            }
            JSONObject json = McpJson.ok();
            McpJson.put(json, "instance_id", version.getStorageProfileId());
            McpJson.put(json, "mods_dir", instanceMods == null ? "" : instanceMods.getAbsolutePath());
            McpJson.put(json, "count", array.length());
            McpJson.put(json, "mods", array);
            return json;
        }
    }

    /** {@code read_mod_manifest}. */
    static final class ReadModManifest extends AbstractMcpTool {
        ReadModManifest(McpServerManager manager) {
            super(manager, "read_mod_manifest",
                    "Reads the manifest.json of one mod (or of an explicit path) as text and as "
                            + "parsed JSON.",
                    McpJson.schema(McpJson.props()
                            .requiredString("mod_id", "mod folder name, or a path to a manifest.json")
                            .string("instance_id", "instance to look in; defaults to the selected one")
                            .done(), "mod_id"), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            String id = requireString(arguments, "mod_id");
            File manifest = null;
            if (id.endsWith(".json") || id.startsWith("@") || id.startsWith("/")) {
                manifest = new PathResolver(context).resolve(id);
            } else {
                GameVersion version = Instances.find(context, optionalString(arguments, "instance_id"));
                for (File dir : modDirs(context, version)) {
                    File candidate = new File(new File(dir, id), MANIFEST);
                    if (candidate.isFile()) {
                        manifest = candidate;
                        break;
                    }
                }
            }
            if (manifest == null || !manifest.isFile()) return McpJson.error("manifest not found for " + id);
            String text = readAll(manifest);
            JSONObject json = McpJson.ok();
            McpJson.put(json, "path", manifest.getAbsolutePath());
            McpJson.put(json, "content", text);
            try {
                McpJson.put(json, "manifest", new JSONObject(text));
            } catch (Exception error) {
                McpJson.put(json, "parse_error", "manifest is not valid JSON");
            }
            return json;
        }

        private String readAll(File file) throws IOException {
            try (InputStream in = new FileInputStream(file)) {
                java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
                byte[] chunk = new byte[BUFFER];
                int read;
                while ((read = in.read(chunk)) > 0) buffer.write(chunk, 0, read);
                return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
            }
        }
    }

    /** {@code install_levipack}. */
    static final class InstallLevipack extends AbstractMcpTool {
        InstallLevipack(McpServerManager manager) {
            super(manager, "install_levipack",
                    "Installs a .levipack/.mcmod/.zip mod package: extracts it, finds the mod root "
                            + "(manifest.json plus one .so) and copies it into the instance mods "
                            + "folder and the shared mods folder.",
                    McpJson.schema(McpJson.props()
                            .requiredString("path", "archive path")
                            .string("instance_id", "instance to install into; defaults to the selected one")
                            .string("mod_id", "override the target folder name")
                            .bool("both_dirs", "install into the shared mods folder too (default true)")
                            .bool("overwrite", "replace an existing folder with the same id (default false)")
                            .done(), "path"));
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            PathResolver resolver = new PathResolver(context);
            File archive = resolver.resolve(requireString(arguments, "path"));
            if (!archive.isFile()) return McpJson.error("not a file: " + resolver.display(archive));
            GameVersion version = Instances.find(context, optionalString(arguments, "instance_id"));
            if (version == null) return McpJson.error("instance not found");
            boolean overwrite = boolArg(arguments, "overwrite", false);
            boolean bothDirs = boolArg(arguments, "both_dirs", true);

            File staging = new File(context.getCacheDir(), "mcp_levipack_" + System.currentTimeMillis());
            if (!staging.mkdirs() && !staging.isDirectory()) return McpJson.error("cannot create a staging directory");
            try {
                int extracted = extract(archive, staging);
                if (extracted == 0) return McpJson.error("the archive is empty or is not a zip");
                File modRoot = findModRoot(staging);
                if (modRoot == null) {
                    return McpJson.error("no mod root found: one manifest.json and one .so are expected");
                }
                String name = optionalString(arguments, "mod_id");
                if (name == null) name = manifestName(modRoot);
                if (name == null) name = modRoot.equals(staging) ? stripExtension(archive.getName()) : modRoot.getName();
                String modId = sanitizeId(name);
                if (modId.isEmpty()) return McpJson.error("cannot derive a mod folder name");

                JSONArray installed = new JSONArray();
                List<File> targets = new ArrayList<>();
                File instanceMods = Instances.modsDir(version);
                if (instanceMods != null) targets.add(instanceMods);
                if (bothDirs) {
                    File sharedMods = LauncherStorage.getProfileModsDir(context, LauncherStorage.SHARED_PROFILE_ID);
                    if (sharedMods != null && !targets.contains(sharedMods)) targets.add(sharedMods);
                }
                for (File target : targets) {
                    File destination = new File(target, modId);
                    if (destination.exists()) {
                        if (!overwrite) {
                            McpJson.put(installed, new JSONObject().put("path", destination.getAbsolutePath())
                                    .put("installed", false).put("reason", "exists"));
                            continue;
                        }
                        deleteTree(destination);
                    }
                    copyTree(modRoot, destination);
                    McpJson.put(installed, new JSONObject().put("path", destination.getAbsolutePath())
                            .put("installed", true));
                }
                JSONObject json = McpJson.ok();
                McpJson.put(json, "mod_id", modId);
                McpJson.put(json, "archive", resolver.display(archive));
                McpJson.put(json, "files_extracted", extracted);
                McpJson.put(json, "targets", installed);
                try {
                    ModManager.forVersion(version).refreshMods();
                } catch (Throwable ignored) {
                }
                return json;
            } finally {
                deleteTree(staging);
            }
        }

        private int extract(File archive, File target) throws IOException {
            String rootPath = target.getCanonicalPath();
            int files = 0;
            try (ZipInputStream in = new ZipInputStream(new FileInputStream(archive))) {
                ZipEntry entry;
                while ((entry = in.getNextEntry()) != null) {
                    String name = entry.getName().replace('\\', '/');
                    if (name.isEmpty() || name.startsWith("__MACOSX")) continue;
                    File out = new File(target, name);
                    String canonical = out.getCanonicalPath();
                    if (!canonical.equals(rootPath) && !canonical.startsWith(rootPath + File.separator)) {
                        throw new IOException("unsafe entry in archive: " + name);
                    }
                    if (entry.isDirectory()) {
                        out.mkdirs();
                        continue;
                    }
                    File parent = out.getParentFile();
                    if (parent != null && !parent.exists()) parent.mkdirs();
                    try (OutputStream output = new FileOutputStream(out)) {
                        byte[] buffer = new byte[BUFFER];
                        int read;
                        while ((read = in.read(buffer)) > 0) output.write(buffer, 0, read);
                    }
                    files++;
                }
            }
            return files;
        }

        private File findModRoot(File staging) {
            if (isModRoot(staging)) return staging;
            File[] children = staging.listFiles();
            if (children == null) return null;
            List<File> candidates = new ArrayList<>();
            for (File child : children) {
                if (child.isDirectory() && isModRoot(child)) candidates.add(child);
            }
            if (candidates.size() == 1) return candidates.get(0);
            return candidates.isEmpty() ? null : candidates.get(0);
        }

        private boolean isModRoot(File dir) {
            if (!new File(dir, MANIFEST).isFile()) return false;
            File[] children = dir.listFiles();
            if (children == null) return false;
            for (File child : children) {
                if (child.isFile() && child.getName().toLowerCase(Locale.US).endsWith(".so")) return true;
            }
            return false;
        }

        private String manifestName(File modRoot) {
            try {
                File manifest = new File(modRoot, MANIFEST);
                byte[] bytes = new byte[(int) Math.min(manifest.length(), 65536)];
                try (InputStream in = new FileInputStream(manifest)) {
                    int read = in.read(bytes);
                    if (read <= 0) return null;
                    JSONObject json = new JSONObject(new String(bytes, 0, read, StandardCharsets.UTF_8));
                    String name = json.optString("name", "");
                    return name.isEmpty() ? null : name;
                }
            } catch (Exception error) {
                return null;
            }
        }
    }

    /** {@code enable_mod} / {@code disable_mod}. */
    static final class ToggleMod extends AbstractMcpTool {
        private final boolean enable;

        ToggleMod(McpServerManager manager, boolean enable) {
            super(manager, enable ? "enable_mod" : "disable_mod",
                    enable ? "Enables a native mod of an instance and persists mods_config.json."
                            : "Disables a native mod of an instance and persists mods_config.json.",
                    McpJson.schema(McpJson.props()
                            .requiredString("mod_id", "mod folder name")
                            .string("instance_id", "instance that owns the mod")
                            .done(), "mod_id"));
            this.enable = enable;
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            String modId = requireString(arguments, "mod_id");
            GameVersion version = Instances.find(context, optionalString(arguments, "instance_id"));
            if (version == null) return McpJson.error("instance not found");
            ModManager managerForVersion = ModManager.forVersion(version);
            boolean known = false;
            for (Mod mod : managerForVersion.getMods()) {
                if (mod.getId().equals(modId)) {
                    known = true;
                    break;
                }
            }
            if (!known) return McpJson.error("unknown mod: " + modId);
            managerForVersion.setModEnabled(modId, enable);
            JSONObject json = McpJson.ok();
            McpJson.put(json, "mod_id", modId);
            McpJson.put(json, "enabled", enable);
            McpJson.put(json, "instance_id", version.getStorageProfileId());
            return json;
        }
    }

    /** {@code delete_mod}. */
    static final class DeleteMod extends AbstractMcpTool {
        DeleteMod(McpServerManager manager) {
            super(manager, "delete_mod",
                    "Deletes a mod folder from an instance. Requires confirm=true; a mod that "
                            + "belongs to an installed package is refused by the launcher itself.",
                    McpJson.schema(McpJson.props()
                            .requiredString("mod_id", "mod folder name")
                            .string("instance_id", "instance that owns the mod")
                            .add("confirm", McpJson.bool("must be true"), true)
                            .done(), "mod_id", "confirm"));
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            if (!boolArg(arguments, "confirm", false)) return McpJson.error("confirm=true is required to delete");
            String modId = requireString(arguments, "mod_id");
            GameVersion version = Instances.find(context, optionalString(arguments, "instance_id"));
            if (version == null) return McpJson.error("instance not found");
            boolean deleted = ModManager.forVersion(version).deleteMod(modId);
            if (!deleted) return McpJson.error("the launcher refused to delete " + modId
                    + " (unknown mod, or it belongs to an installed package)");
            JSONObject json = McpJson.ok();
            McpJson.put(json, "mod_id", modId);
            McpJson.put(json, "deleted", true);
            return json;
        }
    }

    /** {@code deploy_mod_so}. */
    static final class DeployModSo extends AbstractMcpTool {
        DeployModSo(McpServerManager manager) {
            super(manager, "deploy_mod_so",
                    "Installs a freshly built mod: copies lib*.so into a new mod folder and writes "
                            + "manifest.json (type preload-native, entry = the library name). Use it "
                            + "while developing a native mod.",
                    McpJson.schema(McpJson.props()
                            .requiredString("so_path", "built .so library")
                            .string("name", "display name / folder name, defaults to the library name")
                            .string("instance_id", "instance to install into")
                            .string("author", "manifest author")
                            .string("version", "manifest version")
                            .bool("both_dirs", "install into the shared mods folder too (default false)")
                            .done(), "so_path"));
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            PathResolver resolver = new PathResolver(context);
            File library = resolver.resolve(requireString(arguments, "so_path"));
            if (!library.isFile()) return McpJson.error("not a file: " + resolver.display(library));
            GameVersion version = Instances.find(context, optionalString(arguments, "instance_id"));
            if (version == null) return McpJson.error("instance not found");
            String name = optionalString(arguments, "name");
            if (name == null) name = stripExtension(library.getName());
            String modId = sanitizeId(name);
            if (modId.isEmpty()) return McpJson.error("cannot derive a mod folder name");

            List<File> targets = new ArrayList<>();
            File instanceMods = Instances.modsDir(version);
            if (instanceMods != null) targets.add(instanceMods);
            if (boolArg(arguments, "both_dirs", false)) {
                File sharedMods = LauncherStorage.getProfileModsDir(context, LauncherStorage.SHARED_PROFILE_ID);
                if (sharedMods != null && !targets.contains(sharedMods)) targets.add(sharedMods);
            }
            JSONArray installed = new JSONArray();
            for (File target : targets) {
                File destination = new File(target, modId);
                if (!destination.exists() && !destination.mkdirs()) continue;
                File copied = new File(destination, library.getName());
                copyTree(library, copied);
                JSONObject manifest = new JSONObject();
                McpJson.put(manifest, "type", "preload-native");
                McpJson.put(manifest, "name", name);
                McpJson.put(manifest, "entry", library.getName());
                McpJson.put(manifest, "author", stringArg(arguments, "author", "Unknown"));
                McpJson.put(manifest, "version", stringArg(arguments, "version", "1.0.0"));
                McpJson.put(manifest, "icon", "");
                File manifestFile = new File(destination, MANIFEST);
                try (OutputStream out = new FileOutputStream(manifestFile)) {
                    out.write(manifest.toString().getBytes(StandardCharsets.UTF_8));
                }
                McpJson.put(installed, new JSONObject().put("path", destination.getAbsolutePath())
                        .put("manifest", manifestFile.getAbsolutePath()));
            }
            try {
                ModManager.forVersion(version).refreshMods();
            } catch (Throwable ignored) {
            }
            JSONObject json = McpJson.ok();
            McpJson.put(json, "mod_id", modId);
            McpJson.put(json, "so", resolver.display(library));
            McpJson.put(json, "targets", installed);
            return json;
        }
    }
}
