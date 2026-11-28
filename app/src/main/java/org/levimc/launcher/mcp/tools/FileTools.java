package org.levimc.launcher.mcp.tools;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import org.levimc.launcher.mcp.AbstractMcpTool;
import org.levimc.launcher.mcp.McpJson;
import org.levimc.launcher.mcp.McpServerManager;
import org.levimc.launcher.mcp.McpToolRegistry;
import org.levimc.launcher.mcp.PathResolver;

/** File tools, every path confined to the roots reported by {@code list_roots}. */
public final class FileTools {
    private static final int MAX_TEXT_BYTES = 256 * 1024;
    private static final int MAX_BASE64_BYTES = 8 * 1024 * 1024;
    private static final int MAX_LIST_ENTRIES = 2000;
    private static final int BUFFER = 8192;

    private FileTools() {
    }

    /** Registers the file domain tools. */
    public static void register(McpToolRegistry registry, McpServerManager manager) {
        registry.add(new ListRoots(manager));
        registry.add(new ListFiles(manager));
        registry.add(new StatPath(manager));
        registry.add(new ReadFile(manager));
        registry.add(new ReadFileBase64(manager));
        registry.add(new WriteFile(manager));
        registry.add(new DeletePath(manager));
        registry.add(new MakeDir(manager));
        registry.add(new MovePath(manager));
        registry.add(new ZipPath(manager));
        registry.add(new UnzipArchive(manager));
    }

    // ---------------------------------------------------------------- helpers

    static JSONObject entryJson(File file, PathResolver resolver) {
        JSONObject entry = new JSONObject();
        McpJson.put(entry, "name", file.getName());
        McpJson.put(entry, "path", resolver.display(file));
        McpJson.put(entry, "type", file.isDirectory() ? "directory" : file.isFile() ? "file" : "other");
        McpJson.put(entry, "size", file.isFile() ? file.length() : 0L);
        McpJson.put(entry, "modified", file.lastModified());
        return entry;
    }

    static void collect(File dir, boolean recursive, int max, List<JSONObject> out, PathResolver resolver)
            throws IOException {
        File[] children = dir.listFiles();
        if (children == null) return;
        java.util.Arrays.sort(children, (left, right) -> left.getName().compareToIgnoreCase(right.getName()));
        for (File child : children) {
            if (out.size() >= max) return;
            out.add(entryJson(child, resolver));
            if (recursive && child.isDirectory()) collect(child, true, max, out, resolver);
        }
    }

    static String readText(File file, int maxBytes, JSONObject json) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[BUFFER];
            int total = 0;
            int read;
            while ((read = in.read(chunk)) > 0) {
                if (total + read > maxBytes) {
                    buffer.write(chunk, 0, Math.max(0, maxBytes - total));
                    McpJson.put(json, "truncated", true);
                    McpJson.put(json, "truncated_at_bytes", maxBytes);
                    break;
                }
                buffer.write(chunk, 0, read);
                total += read;
            }
            return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    // ------------------------------------------------------------------ tools

    /** {@code list_roots}. */
    static final class ListRoots extends AbstractMcpTool {
        ListRoots(McpServerManager manager) {
            super(manager, "list_roots",
                    "Lists the allowed roots every file path must stay inside: the launcher app "
                            + "root, each instance profile (files, mods, data, cache, metadata, game "
                            + "data), crash logs, internal files and cache, external media and files "
                            + "directories. Pass paths as @prefix/relative or as absolute paths.",
                    McpJson.schema(), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            PathResolver resolver = new PathResolver(context);
            JSONObject json = McpJson.ok();
            McpJson.put(json, "roots", resolver.describe());
            return json;
        }
    }

    /** {@code list_files}. */
    static final class ListFiles extends AbstractMcpTool {
        ListFiles(McpServerManager manager) {
            super(manager, "list_files",
                    "Lists one directory. Set recursive=true to walk subdirectories; the entry "
                            + "count is capped, and the result says when it was cut off.",
                    McpJson.schema(McpJson.props()
                            .requiredString("path", "directory path, @root/relative or absolute")
                            .bool("recursive", "walk subdirectories")
                            .integer("max_entries", "maximum entries to return", 1, MAX_LIST_ENTRIES)
                            .done(), "path"), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            PathResolver resolver = new PathResolver(context);
            File dir = resolver.resolve(requireString(arguments, "path"));
            if (!dir.exists()) return McpJson.error("not found: " + resolver.display(dir));
            if (!dir.isDirectory()) return McpJson.error("not a directory: " + resolver.display(dir));
            int max = clampedInt(arguments, "max_entries", 500, 1, MAX_LIST_ENTRIES);
            boolean recursive = boolArg(arguments, "recursive", false);
            List<JSONObject> entries = new ArrayList<>();
            collect(dir, recursive, max + 1, entries, resolver);
            JSONObject json = McpJson.ok();
            McpJson.put(json, "path", resolver.display(dir));
            McpJson.put(json, "recursive", recursive);
            McpJson.put(json, "count", Math.min(entries.size(), max));
            McpJson.put(json, "truncated", entries.size() > max);
            JSONArray array = new JSONArray();
            for (int i = 0; i < Math.min(entries.size(), max); i++) array.put(entries.get(i));
            McpJson.put(json, "entries", array);
            return json;
        }
    }

    /** {@code stat_path}. */
    static final class StatPath extends AbstractMcpTool {
        StatPath(McpServerManager manager) {
            super(manager, "stat_path",
                    "Metadata of one path: type, size, modified time, readability, writability and "
                            + "child count for directories.",
                    McpJson.schema(McpJson.props()
                            .requiredString("path", "path to inspect")
                            .done(), "path"), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            PathResolver resolver = new PathResolver(context);
            File file = resolver.resolve(requireString(arguments, "path"));
            JSONObject json = McpJson.ok();
            McpJson.put(json, "path", resolver.display(file));
            McpJson.put(json, "absolute_path", file.getAbsolutePath());
            McpJson.put(json, "exists", file.exists());
            McpJson.put(json, "type", file.isDirectory() ? "directory" : file.isFile() ? "file" : "other");
            McpJson.put(json, "size", file.length());
            McpJson.put(json, "modified", file.lastModified());
            McpJson.put(json, "readable", file.canRead());
            McpJson.put(json, "writable", file.canWrite());
            if (file.isDirectory()) {
                String[] children = file.list();
                McpJson.put(json, "children", children == null ? 0 : children.length);
            }
            return json;
        }
    }

    /** {@code read_file}. */
    static final class ReadFile extends AbstractMcpTool {
        ReadFile(McpServerManager manager) {
            super(manager, "read_file",
                    "Reads a UTF-8 text file, at most 256 KB. Use offset (1-based first line) and "
                            + "limit (line count) to page through big files; the result reports "
                            + "total_lines and whether it was truncated.",
                    McpJson.schema(McpJson.props()
                            .requiredString("path", "text file to read")
                            .integer("offset", "1-based first line", 1, null)
                            .integer("limit", "maximum lines", 1, 20000)
                            .done(), "path"), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            PathResolver resolver = new PathResolver(context);
            File file = resolver.resolve(requireString(arguments, "path"));
            if (!file.isFile()) return McpJson.error("not a file: " + resolver.display(file));
            JSONObject json = McpJson.ok();
            McpJson.put(json, "path", resolver.display(file));
            McpJson.put(json, "size", file.length());
            String text = readText(file, MAX_TEXT_BYTES, json);
            String[] lines = text.split("\n", -1);
            McpJson.put(json, "total_lines", lines.length);
            int offset = Math.max(1, intArg(arguments, "offset", 1));
            int limit = clampedInt(arguments, "limit", 2000, 1, 20000);
            int start = Math.min(offset - 1, lines.length);
            int end = Math.min(start + limit, lines.length);
            StringBuilder selected = new StringBuilder();
            for (int i = start; i < end; i++) {
                selected.append(lines[i]);
                if (i < end - 1) selected.append('\n');
            }
            McpJson.put(json, "offset", offset);
            McpJson.put(json, "limit", limit);
            McpJson.put(json, "returned_lines", end - start);
            McpJson.put(json, "content", selected.toString());
            return json;
        }
    }

    /** {@code read_file_base64}. */
    static final class ReadFileBase64 extends AbstractMcpTool {
        ReadFileBase64(McpServerManager manager) {
            super(manager, "read_file_base64",
                    "Reads any file as base64, at most 8 MB. Use it for binaries such as .so, "
                            + "images or .levipack archives.",
                    McpJson.schema(McpJson.props()
                            .requiredString("path", "file to read")
                            .integer("max_bytes", "byte limit", 1024, MAX_BASE64_BYTES)
                            .done(), "path"), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            PathResolver resolver = new PathResolver(context);
            File file = resolver.resolve(requireString(arguments, "path"));
            if (!file.isFile()) return McpJson.error("not a file: " + resolver.display(file));
            int max = clampedInt(arguments, "max_bytes", MAX_BASE64_BYTES, 1024, MAX_BASE64_BYTES);
            JSONObject json = McpJson.ok();
            McpJson.put(json, "path", resolver.display(file));
            McpJson.put(json, "size", file.length());
            try (InputStream in = new FileInputStream(file)) {
                ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                byte[] chunk = new byte[BUFFER];
                int total = 0;
                int read;
                while ((read = in.read(chunk)) > 0) {
                    if (total + read > max) {
                        buffer.write(chunk, 0, Math.max(0, max - total));
                        McpJson.put(json, "truncated", true);
                        break;
                    }
                    buffer.write(chunk, 0, read);
                    total += read;
                }
                byte[] bytes = buffer.toByteArray();
                McpJson.put(json, "returned_bytes", bytes.length);
                McpJson.put(json, "content_base64", Base64.encodeToString(bytes, Base64.NO_WRAP));
            }
            return json;
        }
    }

    /** {@code write_file}. */
    static final class WriteFile extends AbstractMcpTool {
        WriteFile(McpServerManager manager) {
            super(manager, "write_file",
                    "Writes a text or base64 payload to a file, creating parent directories. Pass "
                            + "exactly one of content or content_base64; set append=true to append.",
                    McpJson.schema(McpJson.props()
                            .requiredString("path", "destination file")
                            .string("content", "UTF-8 text")
                            .string("content_base64", "base64 bytes, used instead of content")
                            .bool("append", "append instead of overwrite")
                            .done(), "path"));
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            PathResolver resolver = new PathResolver(context);
            File file = resolver.resolve(requireString(arguments, "path"));
            String text = optionalString(arguments, "content");
            String base64 = optionalString(arguments, "content_base64");
            if (text == null && base64 == null) return McpJson.error("content or content_base64 is required");
            byte[] bytes = base64 != null ? Base64.decode(base64, Base64.DEFAULT) : text.getBytes(StandardCharsets.UTF_8);
            boolean append = boolArg(arguments, "append", false);
            File parent = file.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                return McpJson.error("cannot create directory: " + parent.getAbsolutePath());
            }
            try (OutputStream out = new FileOutputStream(file, append)) {
                out.write(bytes);
                out.flush();
            }
            JSONObject json = McpJson.ok();
            McpJson.put(json, "path", resolver.display(file));
            McpJson.put(json, "bytes_written", bytes.length);
            McpJson.put(json, "append", append);
            McpJson.put(json, "size", file.length());
            return json;
        }
    }

    /** {@code delete_path}. */
    static final class DeletePath extends AbstractMcpTool {
        DeletePath(McpServerManager manager) {
            super(manager, "delete_path",
                    "Deletes a file or directory. Requires confirm=true; deleting a non-empty "
                            + "directory additionally requires recursive=true.",
                    McpJson.schema(McpJson.props()
                            .requiredString("path", "file or directory to delete")
                            .bool("recursive", "delete directories with content")
                            .add("confirm", McpJson.bool("must be true"), true)
                            .done(), "path", "confirm"));
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            if (!boolArg(arguments, "confirm", false)) {
                return McpJson.error("confirm=true is required to delete");
            }
            PathResolver resolver = new PathResolver(context);
            File file = resolver.resolve(requireString(arguments, "path"));
            if (!file.exists()) return McpJson.error("not found: " + resolver.display(file));
            boolean recursive = boolArg(arguments, "recursive", false);
            if (file.isDirectory()) {
                String[] children = file.list();
                if (children != null && children.length > 0 && !recursive) {
                    return McpJson.error("directory is not empty, pass recursive=true");
                }
                if (!deleteRecursively(file)) return McpJson.error("could not delete everything under " + resolver.display(file));
            } else if (!file.delete()) {
                return McpJson.error("could not delete " + resolver.display(file));
            }
            JSONObject json = McpJson.ok();
            McpJson.put(json, "path", resolver.display(file));
            McpJson.put(json, "deleted", true);
            return json;
        }

        private boolean deleteRecursively(File file) {
            if (file.isDirectory()) {
                File[] children = file.listFiles();
                if (children != null) {
                    for (File child : children) deleteRecursively(child);
                }
            }
            return file.delete();
        }
    }

    /** {@code make_dir}. */
    static final class MakeDir extends AbstractMcpTool {
        MakeDir(McpServerManager manager) {
            super(manager, "make_dir",
                    "Creates a directory and its parents.",
                    McpJson.schema(McpJson.props()
                            .requiredString("path", "directory to create")
                            .done(), "path"));
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            PathResolver resolver = new PathResolver(context);
            File dir = resolver.resolve(requireString(arguments, "path"));
            if (dir.isDirectory()) {
                JSONObject json = McpJson.ok();
                McpJson.put(json, "path", resolver.display(dir));
                McpJson.put(json, "created", false);
                return json;
            }
            if (!dir.mkdirs() && !dir.isDirectory()) {
                return McpJson.error("could not create " + resolver.display(dir));
            }
            JSONObject json = McpJson.ok();
            McpJson.put(json, "path", resolver.display(dir));
            McpJson.put(json, "created", true);
            return json;
        }
    }

    /** {@code move_path}. */
    static final class MovePath extends AbstractMcpTool {
        MovePath(McpServerManager manager) {
            super(manager, "move_path",
                    "Moves or renames a file or directory inside the allowed roots.",
                    McpJson.schema(McpJson.props()
                            .requiredString("from", "source path")
                            .requiredString("to", "destination path")
                            .bool("overwrite", "replace a destination file")
                            .done(), "from", "to"));
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            PathResolver resolver = new PathResolver(context);
            File source = resolver.resolve(requireString(arguments, "from"));
            File target = resolver.resolve(requireString(arguments, "to"));
            if (!source.exists()) return McpJson.error("not found: " + resolver.display(source));
            boolean overwrite = boolArg(arguments, "overwrite", false);
            if (target.exists()) {
                if (!overwrite) return McpJson.error("destination exists: " + resolver.display(target));
                if (!target.delete()) return McpJson.error("cannot replace " + resolver.display(target));
            }
            File parent = target.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                return McpJson.error("cannot create directory: " + parent.getAbsolutePath());
            }
            boolean moved = source.renameTo(target);
            if (!moved) {
                copyRecursively(source, target);
                deleteRecursively(source);
            }
            JSONObject json = McpJson.ok();
            McpJson.put(json, "from", resolver.display(source));
            McpJson.put(json, "to", resolver.display(target));
            McpJson.put(json, "renamed", moved);
            return json;
        }

        private void copyRecursively(File source, File target) throws IOException {
            if (source.isDirectory()) {
                if (!target.exists() && !target.mkdirs()) throw new IOException("cannot create " + target);
                File[] children = source.listFiles();
                if (children != null) {
                    for (File child : children) copyRecursively(child, new File(target, child.getName()));
                }
                return;
            }
            try (InputStream in = new FileInputStream(source); OutputStream out = new FileOutputStream(target)) {
                byte[] buffer = new byte[BUFFER];
                int read;
                while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
            }
        }

        private void deleteRecursively(File file) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) deleteRecursively(child);
            }
            file.delete();
        }
    }

    /** {@code zip_path}. */
    static final class ZipPath extends AbstractMcpTool {
        ZipPath(McpServerManager manager) {
            super(manager, "zip_path",
                    "Zips a file or directory into a .zip archive. When destination_dir is omitted "
                            + "the archive is written next to the source.",
                    McpJson.schema(McpJson.props()
                            .requiredString("path", "file or directory to zip")
                            .string("destination_dir", "directory that receives the archive")
                            .string("archive_name", "archive file name, defaults to <name>.zip")
                            .done(), "path"));
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            PathResolver resolver = new PathResolver(context);
            File source = resolver.resolve(requireString(arguments, "path"));
            if (!source.exists()) return McpJson.error("not found: " + resolver.display(source));
            String destinationDir = optionalString(arguments, "destination_dir");
            File targetDir = destinationDir == null
                    ? (source.isDirectory() ? source.getParentFile() : source.getParentFile())
                    : resolver.resolve(destinationDir);
            if (targetDir == null) return McpJson.error("cannot resolve the destination directory");
            if (!targetDir.exists() && !targetDir.mkdirs()) {
                return McpJson.error("cannot create " + targetDir.getAbsolutePath());
            }
            String archiveName = optionalString(arguments, "archive_name");
            if (archiveName == null) archiveName = source.getName() + ".zip";
            if (!archiveName.toLowerCase(java.util.Locale.US).endsWith(".zip")) archiveName += ".zip";
            File archive = new File(targetDir, archiveName);
            int[] count = {0};
            try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(archive))) {
                if (source.isDirectory()) {
                    File[] children = source.listFiles();
                    if (children != null) {
                        for (File child : children) addEntry(out, source, child, count);
                    }
                } else {
                    addEntry(out, source.getParentFile(), source, count);
                }
            }
            JSONObject json = McpJson.ok();
            McpJson.put(json, "archive", resolver.display(archive));
            McpJson.put(json, "entries", count[0]);
            McpJson.put(json, "size", archive.length());
            return json;
        }

        private void addEntry(ZipOutputStream out, File root, File file, int[] count) throws IOException {
            String relative = root.toURI().relativize(file.toURI()).getPath();
            if (file.isDirectory()) {
                File[] children = file.listFiles();
                if (children != null) {
                    for (File child : children) addEntry(out, root, child, count);
                }
                return;
            }
            out.putNextEntry(new ZipEntry(relative));
            try (InputStream in = new FileInputStream(file)) {
                byte[] buffer = new byte[BUFFER];
                int read;
                while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
            }
            out.closeEntry();
            count[0]++;
        }
    }

    /** {@code unzip_archive}. */
    static final class UnzipArchive extends AbstractMcpTool {
        UnzipArchive(McpServerManager manager) {
            super(manager, "unzip_archive",
                    "Extracts a .zip/.levipack/.mcmod archive into a destination directory. Entry "
                            + "paths that would escape the destination are refused.",
                    McpJson.schema(McpJson.props()
                            .requiredString("archive", "archive to extract")
                            .string("destination", "target directory, defaults to a sibling folder")
                            .bool("overwrite", "replace existing files")
                            .done(), "archive"));
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            PathResolver resolver = new PathResolver(context);
            File archive = resolver.resolve(requireString(arguments, "archive"));
            if (!archive.isFile()) return McpJson.error("not a file: " + resolver.display(archive));
            String destination = optionalString(arguments, "destination");
            File target = destination == null
                    ? new File(archive.getParentFile(), stripExtension(archive.getName()))
                    : resolver.resolve(destination);
            if (!target.exists() && !target.mkdirs()) {
                return McpJson.error("cannot create " + target.getAbsolutePath());
            }
            boolean overwrite = boolArg(arguments, "overwrite", true);
            String rootPath = target.getCanonicalPath();
            int files = 0;
            try (ZipInputStream in = new ZipInputStream(new FileInputStream(archive))) {
                ZipEntry entry;
                while ((entry = in.getNextEntry()) != null) {
                    String name = entry.getName().replace('\\', '/');
                    if (name.isEmpty() || name.startsWith("__MACOSX")) continue;
                    File out = new File(target, name);
                    if (!out.getCanonicalPath().startsWith(rootPath + File.separator)
                            && !out.getCanonicalPath().equals(rootPath)) {
                        return McpJson.error("unsafe entry in archive: " + name);
                    }
                    if (entry.isDirectory()) {
                        out.mkdirs();
                        continue;
                    }
                    File parent = out.getParentFile();
                    if (parent != null && !parent.exists()) parent.mkdirs();
                    if (out.exists() && !overwrite) continue;
                    try (OutputStream output = new FileOutputStream(out)) {
                        byte[] buffer = new byte[BUFFER];
                        int read;
                        while ((read = in.read(buffer)) > 0) output.write(buffer, 0, read);
                    }
                    files++;
                }
            }
            JSONObject json = McpJson.ok();
            McpJson.put(json, "archive", resolver.display(archive));
            McpJson.put(json, "destination", resolver.display(target));
            McpJson.put(json, "files", files);
            return json;
        }

        private String stripExtension(String name) {
            int dot = name.lastIndexOf('.');
            return dot > 0 ? name.substring(0, dot) : name;
        }
    }
}
