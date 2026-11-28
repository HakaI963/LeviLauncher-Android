package org.levimc.launcher.core.gamebridge;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Minimal read only ELF64 reader used by the in game reverse engineering tools.
 *
 * <p>It exists so an agent can inspect a stripped Android {@code .so} from inside the launcher
 * without pulling the 342 MB file to a PC: symbol lookup, wildcard signature scanning, string search
 * and a segment/section summary. Everything is bounded on purpose — headers and section tables are
 * read into small buffers, symbol tables are streamed, and large scans walk the file in chunks with
 * a sliding overlap instead of loading it.
 *
 * <p>Signature patterns use the same mask format as the module template's
 * {@code gen_signatures.py}: lowercase/uppercase hex bytes separated by spaces, with {@code ??} for
 * a wildcard byte, for example {@code "7f 45 ?? 4c 0c"}. Only bytes inside executable
 * ({@code PF_X}) {@code PT_LOAD} segments are scanned, and every hit reports both the file offset
 * (what a hex editor and {@code gen_signatures.py} show) and the matching virtual address.
 */
public final class ElfTools implements Closeable {

    /** Maximum number of parsed ELF header sets kept in the cache. */
    private static final int CACHE_LIMIT = 4;
    /** Size of one streaming read chunk. */
    private static final int CHUNK_SIZE = 4 * 1024 * 1024;
    /** Hard cap for a fully buffered symbol table. */
    private static final long SYMBOL_TABLE_CAP = 64L * 1024 * 1024;
    /** Hard cap for a fully buffered string table. */
    private static final long STRING_TABLE_CAP = 64L * 1024 * 1024;
    /** Default page size used when a symbol is not covered by any program header. */
    private static final int DEFAULT_ALIGN = 0x1000;

    private static final String SYMBOL_TYPES = "NOTYPE,OBJECT,FUNC,SECTION,FILE,COMMON,TLS,IFUNC";
    private static final String SYMBOL_BINDINGS = "LOCAL,GLOBAL,WEAK";

    private static final Map<String, CachedElf> CACHE =
            new LinkedHashMap<String, CachedElf>(4, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedElf> eldest) {
                    if (size() > CACHE_LIMIT) {
                        eldest.getValue().close();
                        return true;
                    }
                    return false;
                }
            };

    private ElfTools() {
    }

    /** Drops every cached ELF header set; call when the game version changes. */
    public static void clearCache() {
        synchronized (CACHE) {
            for (CachedElf cached : CACHE.values()) {
                cached.close();
            }
            CACHE.clear();
        }
    }

    /** Releases the cache; {@link ElfTools} is stateless otherwise. */
    @Override
    public void close() {
        clearCache();
    }

    // ------------------------------------------------------------------ symbols

    /**
     * Lists symbols whose name matches {@code filter}.
     *
     * <p>{@code filter == null} or empty lists every symbol. A filter starting with {@code re:} is a
     * regular expression, anything else is a case insensitive substring. The reflection symbols of
     * {@code .dynsym} come first, {@code .symtab} (when the library is not stripped) is appended.
     *
     * @param libPath path of the ELF file
     * @param filter  case insensitive substring, {@code re:pattern}, or {@code null}
     * @param limit   maximum number of symbol objects in the reply (1..2000, default 200)
     * @return JSON {@code {ok, symbols:[{name,value,valueHex,size,fileOffset,type,binding,shndx}],
     * total, truncated}}
     */
    public static String symbolsJson(String libPath, String filter, int limit) {
        JSONObject out = new JSONObject();
        int cap = clamp(limit, 200, 2000);
        try {
            ElfFile elf = open(libPath);
            NameFilter matcher = NameFilter.of(filter);
            List<SymbolEntry> entries = readSymbols(elf);
            JSONArray array = new JSONArray();
            int total = 0;
            boolean truncated = false;
            for (SymbolEntry entry : entries) {
                if (!matcher.matches(entry.name)) {
                    continue;
                }
                total++;
                if (array.length() >= cap) {
                    truncated = true;
                    continue;
                }
                JSONObject item = new JSONObject();
                item.put("name", entry.name);
                item.put("value", entry.value);
                item.put("valueHex", hex(entry.value));
                item.put("size", entry.size);
                item.put("fileOffset", entry.shndx == 0 ? -1L : elf.vaddrToOffset(entry.value));
                item.put("fileOffsetHex", entry.shndx == 0 ? "" : hex(elf.vaddrToOffset(entry.value)));
                item.put("type", symbolTypeName(entry.type));
                item.put("binding", symbolBindingName(entry.binding));
                item.put("shndx", entry.shndx);
                array.put(item);
            }
            out.put("ok", true);
            out.put("lib", elf.path);
            out.put("symbols", array);
            out.put("total", total);
            out.put("truncated", truncated);
            out.put("filter", filter == null ? "" : filter);
        } catch (Throwable t) {
            return error(out, t);
        }
        return out.toString();
    }

    /**
     * Resolves one symbol name to its address/offset, or one {@code 0x} address back to its symbols.
     *
     * @param libPath path of the ELF file
     * @param symbol  plain symbol name, or {@code 0x1234} to search by virtual address
     * @return JSON {@code {ok, name, vaddr, vaddrHex, fileOffset, size}} or
     * {@code {ok, vaddr, fileOffset, symbols:[...]}} for an address lookup
     */
    public static String symbolOffsetJson(String libPath, String symbol) {
        JSONObject out = new JSONObject();
        if (symbol == null || symbol.trim().isEmpty()) {
            return error(out, "empty symbol");
        }
        try {
            ElfFile elf = open(libPath);
            String query = symbol.trim();
            Long address = parseAddress(query);
            List<SymbolEntry> entries = readSymbols(elf);
            if (address != null) {
                JSONArray names = new JSONArray();
                for (SymbolEntry entry : entries) {
                    if (entry.value == address) {
                        JSONObject item = new JSONObject();
                        item.put("name", entry.name);
                        item.put("size", entry.size);
                        item.put("type", symbolTypeName(entry.type));
                        item.put("binding", symbolBindingName(entry.binding));
                        names.put(item);
                    }
                }
                out.put("ok", true);
                out.put("lib", elf.path);
                out.put("query", query);
                out.put("vaddr", address);
                out.put("vaddrHex", hex(address));
                out.put("fileOffset", elf.vaddrToOffset(address));
                out.put("fileOffsetHex", hex(elf.vaddrToOffset(address)));
                out.put("symbols", names);
                return out.toString();
            }
            SymbolEntry exact = null;
            SymbolEntry demangledMatch = null;
            for (SymbolEntry entry : entries) {
                if (entry.name.equals(query)) {
                    exact = entry;
                    break;
                }
                if (demangledMatch == null && entry.name.startsWith(query + "@")) {
                    demangledMatch = entry;
                }
            }
            if (exact == null && demangledMatch == null) {
                List<SymbolEntry> matches = new ArrayList<>();
                for (SymbolEntry entry : entries) {
                    if (entry.name.contains(query)) {
                        matches.add(entry);
                    }
                    if (matches.size() >= 20) {
                        break;
                    }
                }
                out.put("ok", false);
                out.put("lib", elf.path);
                out.put("query", query);
                out.put("error", "symbol not found");
                JSONArray suggestions = new JSONArray();
                for (SymbolEntry entry : matches) {
                    suggestions.put(entry.name);
                }
                out.put("candidates", suggestions);
                return out.toString();
            }
            SymbolEntry hit = exact != null ? exact : demangledMatch;
            long vaddr = hit.value;
            out.put("ok", true);
            out.put("lib", elf.path);
            out.put("query", query);
            out.put("name", hit.name);
            out.put("vaddr", vaddr);
            out.put("vaddrHex", hex(vaddr));
            out.put("fileOffset", hit.shndx == 0 ? -1L : elf.vaddrToOffset(vaddr));
            out.put("fileOffsetHex", hit.shndx == 0 ? "" : hex(elf.vaddrToOffset(vaddr)));
            out.put("size", hit.size);
            out.put("type", symbolTypeName(hit.type));
            out.put("binding", symbolBindingName(hit.binding));
            out.put("shndx", hit.shndx);
        } catch (Throwable t) {
            return error(out, t);
        }
        return out.toString();
    }

    // ----------------------------------------------------------------- scanning

    /**
     * Scans the executable segments for a wildcard byte pattern.
     *
     * @param libPath    path of the ELF file
     * @param hexPattern space separated hex bytes, {@code ??} as wildcard ({@code "7f 45 ?? 4c"})
     * @param maxHits    stop after this many hits (1..200, default 50)
     * @return JSON {@code {ok, hits:[{fileOffset,fileOffsetHex,vaddr,vaddrHex,contextHex,segment}],
     * truncated, scannedBytes, patternBytes}}
     */
    public static String scanSignatureJson(String libPath, String hexPattern, int maxHits) {
        JSONObject out = new JSONObject();
        int cap = clamp(maxHits, 50, 200);
        PatternMask mask;
        try {
            mask = PatternMask.parse(hexPattern);
        } catch (Throwable t) {
            return error(out, t);
        }
        if (mask.length == 0) {
            return error(out, "empty pattern");
        }
        JSONArray hits = new JSONArray();
        long scanned = 0;
        boolean truncated = false;
        RandomAccessFile raf = null;
        try {
            ElfFile elf = open(libPath);
            raf = new RandomAccessFile(elf.path, "r");
            List<Segment> execSegments = elf.executableSegments();
            if (execSegments.isEmpty()) {
                out.put("ok", false);
                out.put("lib", elf.path);
                out.put("error", "no executable PT_LOAD segment");
                return out.toString();
            }
            byte[] needle = mask.anchor();
            int anchorOffset = mask.anchorOffset;
            byte[] chunk = new byte[CHUNK_SIZE + mask.length + 64];
            for (Segment segment : execSegments) {
                if (truncated) {
                    break;
                }
                long segmentSize = (int) Math.min(segment.fileSize, raf.length() - segment.offset);
                if (segmentSize <= 0) {
                    continue;
                }
                long position = 0;
                int carry = 0;
                while (position < segmentSize) {
                    if (Thread.currentThread().isInterrupted()) {
                        truncated = true;
                        break;
                    }
                    int want = (int) Math.min(CHUNK_SIZE, segmentSize - position);
                    int read = readFully(raf, segment.offset + position, chunk, carry, want);
                    int available = carry + read;
                    if (available < mask.length) {
                        break;
                    }
                    int base = 0;
                    while (base + mask.length <= available) {
                        int found = indexOf(chunk, base, available, needle);
                        if (found < 0) {
                            break;
                        }
                        int candidate = found - anchorOffset;
                        if (candidate >= base && mask.matches(chunk, candidate)) {
                            long fileOffset = segment.offset + position - carry + candidate;
                            JSONObject hit = new JSONObject();
                            hit.put("fileOffset", fileOffset);
                            hit.put("fileOffsetHex", hex(fileOffset));
                            long vaddr = elf.offsetToVaddr(fileOffset);
                            hit.put("vaddr", vaddr);
                            hit.put("vaddrHex", hex(vaddr));
                            hit.put("contextHex", contextHex(raf, fileOffset, mask.length));
                            hit.put("segment", hex(segment.vaddr));
                            hits.put(hit);
                            if (hits.length() >= cap) {
                                truncated = true;
                                break;
                            }
                        }
                        base = candidate >= base ? candidate + 1 : found + 1;
                        if (base < 0) {
                            base = found + 1;
                        }
                    }
                    scanned += read;
                    if (truncated) {
                        break;
                    }
                    if (read < want) {
                        break;
                    }
                    int overlap = mask.length - 1;
                    carry = Math.min(overlap, available);
                    if (carry > 0) {
                        System.arraycopy(chunk, available - carry, chunk, 0, carry);
                    }
                    position += read;
                }
            }
            out.put("ok", true);
            out.put("lib", elf.path);
            out.put("pattern", mask.original);
            out.put("patternBytes", mask.length);
            out.put("wildcards", mask.wildcardCount());
            out.put("hits", hits);
            out.put("hitCount", hits.length());
            out.put("truncated", truncated);
            out.put("scannedBytes", scanned);
        } catch (Throwable t) {
            return error(out, t);
        } finally {
            closeQuietly(raf);
        }
        return out.toString();
    }

    // ------------------------------------------------------------------ strings

    /**
     * Lists printable ASCII strings of at least six characters that match {@code filter}.
     *
     * @param libPath path of the ELF file
     * @param filter  case insensitive substring, {@code re:pattern}, or {@code null} for everything
     * @param limit   maximum number of strings in the reply (1..5000, default 200)
     * @return JSON {@code {ok, strings:[{value,fileOffset,vaddr,length}], total, truncated}}
     */
    public static String stringsJson(String libPath, String filter, int limit) {
        JSONObject out = new JSONObject();
        int cap = clamp(limit, 200, 5000);
        NameFilter matcher = NameFilter.of(filter);
        JSONArray array = new JSONArray();
        long total = 0;
        boolean truncated = false;
        RandomAccessFile raf = null;
        try {
            ElfFile elf = open(libPath);
            raf = new RandomAccessFile(elf.path, "r");
            long size = raf.length();
            byte[] chunk = new byte[CHUNK_SIZE];
            StringBuilder current = new StringBuilder(96);
            long currentOffset = -1;
            long position = 0;
            while (position < size) {
                if (Thread.currentThread().isInterrupted()) {
                    truncated = true;
                    break;
                }
                int read = readFully(raf, position, chunk, 0, (int) Math.min(CHUNK_SIZE, size - position));
                if (read <= 0) {
                    break;
                }
                for (int i = 0; i < read; i++) {
                    byte b = chunk[i];
                    if (b >= 0x20 && b < 0x7f) {
                        if (current.length() == 0) {
                            currentOffset = position + i;
                        }
                        current.append((char) b);
                    } else {
                        if (current.length() >= 6 && matcher.matches(current)) {
                            total++;
                            if (array.length() < cap) {
                                JSONObject item = new JSONObject();
                                item.put("value", current.toString());
                                item.put("length", current.length());
                                item.put("fileOffset", currentOffset);
                                item.put("fileOffsetHex", hex(currentOffset));
                                long vaddr = elf.offsetToVaddr(currentOffset);
                                item.put("vaddr", vaddr);
                                item.put("vaddrHex", hex(vaddr));
                                array.put(item);
                            } else {
                                truncated = true;
                            }
                        }
                        current.setLength(0);
                    }
                }
                position += read;
                if (truncated && array.length() >= cap) {
                    // Keep scanning only to report a truthful `total` when the cap was reached.
                    if (total > cap * 8L) {
                        break;
                    }
                }
            }
            if (current.length() >= 6 && matcher.matches(current)) {
                total++;
                if (array.length() < cap) {
                    JSONObject item = new JSONObject();
                    item.put("value", current.toString());
                    item.put("length", current.length());
                    item.put("fileOffset", currentOffset);
                    item.put("fileOffsetHex", hex(currentOffset));
                    item.put("vaddr", elf.offsetToVaddr(currentOffset));
                    array.put(item);
                }
            }
            out.put("ok", true);
            out.put("lib", elf.path);
            out.put("strings", array);
            out.put("total", total);
            out.put("truncated", truncated || total > array.length());
            out.put("minLength", 6);
        } catch (Throwable t) {
            return error(out, t);
        } finally {
            closeQuietly(raf);
        }
        return out.toString();
    }

    // ----------------------------------------------------------------- segments

    /**
     * Summarises the program headers and the section table so offsets can be reasoned about.
     *
     * @param libPath path of the ELF file
     * @return JSON {@code {ok, lib, size, class, machine, entry, segments:[...], sections:[...],
     * text:{vaddr,fileOffset,size}}}
     */
    public static String segmentsJson(String libPath) {
        JSONObject out = new JSONObject();
        try {
            ElfFile elf = open(libPath);
            out.put("ok", true);
            out.put("lib", elf.path);
            out.put("size", elf.fileSize);
            out.put("elfClass", elf.is64 ? "ELF64" : "ELF32");
            out.put("littleEndian", elf.littleEndian);
            out.put("machine", elf.machine);
            out.put("type", elf.elfType);
            out.put("entry", elf.entry);
            out.put("entryHex", hex(elf.entry));

            JSONArray segments = new JSONArray();
            for (Segment segment : elf.segments) {
                JSONObject item = new JSONObject();
                item.put("index", segment.index);
                item.put("type", programTypeName(segment.type));
                item.put("flags", flagsName(segment.flags));
                item.put("vaddr", segment.vaddr);
                item.put("vaddrHex", hex(segment.vaddr));
                item.put("fileOffset", segment.offset);
                item.put("fileOffsetHex", hex(segment.offset));
                item.put("fileSize", segment.fileSize);
                item.put("memSize", segment.memSize);
                item.put("align", segment.align);
                segments.put(item);
            }
            out.put("segments", segments);

            JSONArray sections = new JSONArray();
            for (Section section : elf.sectionList()) {
                JSONObject item = new JSONObject();
                item.put("index", section.index);
                item.put("name", section.name);
                item.put("type", sectionTypeName(section.type));
                item.put("flags", sectionFlagsName(section.flags));
                item.put("vaddr", section.addr);
                item.put("vaddrHex", hex(section.addr));
                item.put("fileOffset", section.offset);
                item.put("fileOffsetHex", hex(section.offset));
                item.put("size", section.size);
                sections.put(item);
            }
            out.put("sections", sections);
            Section text = elf.section(".text");
            if (text != null) {
                JSONObject item = new JSONObject();
                item.put("vaddr", text.addr);
                item.put("vaddrHex", hex(text.addr));
                item.put("fileOffset", text.offset);
                item.put("fileOffsetHex", hex(text.offset));
                item.put("size", text.size);
                out.put("text", item);
            }
            out.put("vaddrToOffsetBias", hex(elf.biasFor(elf.entry)));
        } catch (Throwable t) {
            return error(out, t);
        }
        return out.toString();
    }

    // ------------------------------------------------------------------- engine

    private static ElfFile open(String libPath) throws IOException {
        if (libPath == null || libPath.trim().isEmpty()) {
            throw new IOException("libPath is required");
        }
        File file = new File(libPath.trim());
        if (!file.isFile()) {
            throw new IOException("not a file: " + libPath);
        }
        String key = file.getAbsolutePath() + "#" + file.length();
        synchronized (CACHE) {
            CachedElf cached = CACHE.get(key);
            if (cached != null) {
                return cached.elf;
            }
        }
        ElfFile parsed = ElfFile.parse(file);
        synchronized (CACHE) {
            CACHE.put(key, new CachedElf(parsed));
        }
        return parsed;
    }

    private static List<SymbolEntry> readSymbols(ElfFile elf) throws IOException {
        List<SymbolEntry> entries = new ArrayList<>();
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(elf.path, "r");
            for (Section section : elf.sectionList()) {
                if (section.type != SHT_DYNSYM && section.type != SHT_SYMTAB) {
                    continue;
                }
                Section strings = elf.sectionByIndex(section.link);
                if (strings == null || section.size <= 0 || section.size > SYMBOL_TABLE_CAP) {
                    continue;
                }
                byte[] strTab = readRange(raf, strings.offset, (int) Math.min(strings.size, STRING_TABLE_CAP));
                byte[] symTab = readRange(raf, section.offset, (int) section.size);
                int count = symTab.length / 24;
                for (int i = 0; i < count; i++) {
                    int base = i * 24;
                    int nameOffset = readInt(symTab, base, elf.littleEndian);
                    if (nameOffset <= 0 || nameOffset >= strTab.length) {
                        continue;
                    }
                    String name = readCString(strTab, nameOffset);
                    if (name.isEmpty()) {
                        continue;
                    }
                    int info = symTab[base + 4] & 0xff;
                    int shndx = readShort(symTab, base + 6, elf.littleEndian);
                    long value = readLong(symTab, base + 8, elf.littleEndian);
                    long size = readLong(symTab, base + 16, elf.littleEndian);
                    entries.add(new SymbolEntry(name, value, size, info & 0x0f, (info >> 4) & 0x0f, shndx));
                }
            }
        } finally {
            closeQuietly(raf);
        }
        return entries;
    }

    private static long readLong(byte[] data, int offset, boolean littleEndian) {
        long value = 0;
        if (littleEndian) {
            for (int i = 7; i >= 0; i--) {
                value = (value << 8) | (data[offset + i] & 0xffL);
            }
        } else {
            for (int i = 0; i < 8; i++) {
                value = (value << 8) | (data[offset + i] & 0xffL);
            }
        }
        return value;
    }

    private static int readInt(byte[] data, int offset, boolean littleEndian) {
        if (littleEndian) {
            return (data[offset] & 0xff)
                    | ((data[offset + 1] & 0xff) << 8)
                    | ((data[offset + 2] & 0xff) << 16)
                    | ((data[offset + 3] & 0xff) << 24);
        }
        return ((data[offset] & 0xff) << 24)
                | ((data[offset + 1] & 0xff) << 16)
                | ((data[offset + 2] & 0xff) << 8)
                | (data[offset + 3] & 0xff);
    }

    private static int readShort(byte[] data, int offset, boolean littleEndian) {
        if (littleEndian) {
            return (data[offset] & 0xff) | ((data[offset + 1] & 0xff) << 8);
        }
        return ((data[offset] & 0xff) << 8) | (data[offset + 1] & 0xff);
    }

    private static String readCString(byte[] data, int offset) {
        int end = offset;
        while (end < data.length && data[end] != 0) {
            end++;
        }
        return new String(data, offset, end - offset, StandardCharsets.UTF_8);
    }

    private static byte[] readRange(RandomAccessFile raf, long offset, int length) throws IOException {
        byte[] buffer = new byte[Math.max(0, length)];
        readFully(raf, offset, buffer, 0, buffer.length);
        return buffer;
    }

    private static int readFully(RandomAccessFile raf, long offset, byte[] buffer, int bufferOffset, int length)
            throws IOException {
        raf.seek(offset);
        int total = 0;
        while (total < length) {
            int read = raf.read(buffer, bufferOffset + total, length - total);
            if (read <= 0) {
                break;
            }
            total += read;
        }
        return total;
    }

    private static String contextHex(RandomAccessFile raf, long center, int length) {
        int before = 16;
        int after = 16;
        int total = before + length + after;
        byte[] buffer = new byte[total];
        long start = center - before;
        int filled = 0;
        if (start >= 0) {
            filled = readFully(raf, start, buffer, before, length + after);
            filled += before;
        } else {
            int shift = (int) -start;
            filled = readFully(raf, 0, buffer, before - shift, length + after);
            filled += before - shift;
        }
        StringBuilder sb = new StringBuilder(filled * 3);
        for (int i = 0; i < filled; i++) {
            if (i > 0) {
                sb.append(' ');
            }
            sb.append(String.format(Locale.US, "%02x", buffer[i] & 0xff));
        }
        return sb.toString();
    }

    private static int indexOf(byte[] haystack, int from, int limit, byte[] needle) {
        if (needle.length == 0) {
            return -1;
        }
        int last = limit - needle.length;
        outer:
        for (int i = Math.max(0, from); i <= last; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    private static int clamp(int value, int fallback, int max) {
        if (value <= 0) {
            return fallback;
        }
        return Math.min(value, max);
    }

    private static Long parseAddress(String text) {
        String value = text.trim();
        if (!value.startsWith("0x") && !value.startsWith("0X")) {
            return null;
        }
        try {
            return Long.parseLong(value.substring(2), 16);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String hex(long value) {
        return "0x" + Long.toHexString(value);
    }

    private static JSONObject error(JSONObject out, Throwable t) {
        try {
            out.put("ok", false);
            out.put("error", t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage()));
        } catch (JSONException ignored) {
            return new JSONObject();
        }
        return out;
    }

    private static String error(JSONObject out, String message) {
        try {
            out.put("ok", false);
            out.put("error", message);
        } catch (JSONException ignored) {
            return "{\"ok\":false}";
        }
        return out.toString();
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (IOException ignored) {
            // Nothing useful to do; the file is read only.
        }
    }

    private static String symbolTypeName(int type) {
        String[] names = SYMBOL_TYPES.split(",");
        return type >= 0 && type < names.length ? names[type] : "TYPE_" + type;
    }

    private static String symbolBindingName(int binding) {
        String[] names = SYMBOL_BINDINGS.split(",");
        return binding >= 0 && binding < names.length ? names[binding] : "BIND_" + binding;
    }

    private static String programTypeName(int type) {
        switch (type) {
            case PT_NULL: return "PT_NULL";
            case PT_LOAD: return "PT_LOAD";
            case PT_DYNAMIC: return "PT_DYNAMIC";
            case PT_INTERP: return "PT_INTERP";
            case PT_NOTE: return "PT_NOTE";
            case PT_PHDR: return "PT_PHDR";
            case PT_TLS: return "PT_TLS";
            case PT_GNU_EH_FRAME: return "PT_GNU_EH_FRAME";
            case PT_GNU_STACK: return "PT_GNU_STACK";
            case PT_GNU_RELRO: return "PT_GNU_RELRO";
            default: return "PT_" + Integer.toHexString(type);
        }
    }

    private static String sectionTypeName(int type) {
        switch (type) {
            case SHT_NULL: return "SHT_NULL";
            case SHT_PROGBITS: return "SHT_PROGBITS";
            case SHT_SYMTAB: return "SHT_SYMTAB";
            case SHT_STRTAB: return "SHT_STRTAB";
            case SHT_RELA: return "SHT_RELA";
            case SHT_HASH: return "SHT_HASH";
            case SHT_DYNAMIC: return "SHT_DYNAMIC";
            case SHT_NOTE: return "SHT_NOTE";
            case SHT_NOBITS: return "SHT_NOBITS";
            case SHT_REL: return "SHT_REL";
            case SHT_DYNSYM: return "SHT_DYNSYM";
            case SHT_INIT_ARRAY: return "SHT_INIT_ARRAY";
            case SHT_FINI_ARRAY: return "SHT_FINI_ARRAY";
            case SHT_GNU_HASH: return "SHT_GNU_HASH";
            case SHT_GNU_VERDEF: return "SHT_GNU_VERDEF";
            case SHT_GNU_VERNEED: return "SHT_GNU_VERNEED";
            case SHT_GNU_VERSYM: return "SHT_GNU_VERSYM";
            case SHT_ANDROID_REL: return "SHT_ANDROID_REL";
            case SHT_ANDROID_RELA: return "SHT_ANDROID_RELA";
            default: return "SHT_" + Integer.toHexString(type);
        }
    }

    private static String flagsName(int flags) {
        StringBuilder sb = new StringBuilder(3);
        sb.append((flags & 4) != 0 ? 'R' : '-');
        sb.append((flags & 2) != 0 ? 'W' : '-');
        sb.append((flags & 1) != 0 ? 'X' : '-');
        return sb.toString();
    }

    private static String sectionFlagsName(long flags) {
        StringBuilder sb = new StringBuilder();
        if ((flags & 2L) != 0) {
            sb.append('A');
        }
        if ((flags & 4L) != 0) {
            sb.append('X');
        }
        if ((flags & 1L) != 0) {
            sb.append('W');
        }
        if ((flags & 0x10L) != 0) {
            sb.append('M');
        }
        if ((flags & 0x20L) != 0) {
            sb.append('S');
        }
        return sb.length() == 0 ? "none" : sb.toString();
    }

    // ------------------------------------------------------------ ELF constants

    private static final int PT_NULL = 0;
    private static final int PT_LOAD = 1;
    private static final int PT_DYNAMIC = 2;
    private static final int PT_INTERP = 3;
    private static final int PT_NOTE = 4;
    private static final int PT_PHDR = 6;
    private static final int PT_TLS = 7;
    private static final int PT_GNU_EH_FRAME = 0x6474e550;
    private static final int PT_GNU_STACK = 0x6474e551;
    private static final int PT_GNU_RELRO = 0x6474e552;

    private static final int SHT_NULL = 0;
    private static final int SHT_PROGBITS = 1;
    private static final int SHT_SYMTAB = 2;
    private static final int SHT_STRTAB = 3;
    private static final int SHT_RELA = 4;
    private static final int SHT_HASH = 5;
    private static final int SHT_DYNAMIC = 6;
    private static final int SHT_NOTE = 7;
    private static final int SHT_NOBITS = 8;
    private static final int SHT_REL = 9;
    private static final int SHT_DYNSYM = 11;
    private static final int SHT_INIT_ARRAY = 14;
    private static final int SHT_FINI_ARRAY = 15;
    private static final int SHT_GNU_HASH = 0x6ffffff6;
    private static final int SHT_GNU_VERDEF = 0x6ffffffd;
    private static final int SHT_GNU_VERNEED = 0x6ffffffe;
    private static final int SHT_GNU_VERSYM = 0x6fffffff;
    private static final int SHT_ANDROID_REL = 0x60000001;
    private static final int SHT_ANDROID_RELA = 0x60000002;

    // ------------------------------------------------------------------ records

    /** One dynamic or static symbol. */
    private static final class SymbolEntry {
        final String name;
        final long value;
        final long size;
        final int type;
        final int binding;
        final int shndx;

        SymbolEntry(String name, long value, long size, int type, int binding, int shndx) {
            this.name = name;
            this.value = value;
            this.size = size;
            this.type = type;
            this.binding = binding;
            this.shndx = shndx;
        }
    }

    /** One program header. */
    private static final class Segment {
        final int index;
        final int type;
        final int flags;
        final long offset;
        final long vaddr;
        final long fileSize;
        final long memSize;
        final long align;

        Segment(int index, int type, int flags, long offset, long vaddr, long fileSize, long memSize, long align) {
            this.index = index;
            this.type = type;
            this.flags = flags;
            this.offset = offset;
            this.vaddr = vaddr;
            this.fileSize = fileSize;
            this.memSize = memSize;
            this.align = align;
        }
    }

    /** One section header. */
    private static final class Section {
        final int index;
        final String name;
        final int type;
        final long flags;
        final long addr;
        final long offset;
        final long size;
        final int link;

        Section(int index, String name, int type, long flags, long addr, long offset, long size, int link) {
            this.index = index;
            this.name = name;
            this.type = type;
            this.flags = flags;
            this.addr = addr;
            this.offset = offset;
            this.size = size;
            this.link = link;
        }
    }

    /** Parsed, cached image description of one ELF file. */
    private static final class ElfFile {
        final String path;
        final long fileSize;
        final boolean is64;
        final boolean littleEndian;
        final int machine;
        final int elfType;
        final long entry;
        final List<Segment> segments = new ArrayList<>();
        final List<Section> sections = new ArrayList<>();

        private ElfFile(String path, long fileSize, boolean is64, boolean littleEndian,
                        int machine, int elfType, long entry) {
            this.path = path;
            this.fileSize = fileSize;
            this.is64 = is64;
            this.littleEndian = littleEndian;
            this.machine = machine;
            this.elfType = elfType;
            this.entry = entry;
        }

        static ElfFile parse(File file) throws IOException {
            RandomAccessFile raf = null;
            try {
                raf = new RandomAccessFile(file, "r");
                long size = raf.length();
                if (size < 64) {
                    throw new IOException("file too small to be ELF: " + size + " bytes");
                }
                byte[] ident = new byte[64];
                if (readFully(raf, 0, ident, 0, 64) < 52) {
                    throw new IOException("truncated ELF header");
                }
                if ((ident[0] & 0xff) != 0x7f || ident[1] != 'E' || ident[2] != 'L' || ident[3] != 'F') {
                    throw new IOException("not an ELF file");
                }
                boolean is64 = ident[4] == 2;
                boolean littleEndian = ident[5] != 2;
                int elfType = readShort(ident, 16, littleEndian);
                int machine = readShort(ident, 18, littleEndian);
                long entry = is64 ? readLong(ident, 24, littleEndian) : readInt(ident, 24, littleEndian) & 0xffffffffL;
                long phoff = is64 ? readLong(ident, 32, littleEndian) : readInt(ident, 28, littleEndian) & 0xffffffffL;
                long shoff = is64 ? readLong(ident, 40, littleEndian) : readInt(ident, 32, littleEndian) & 0xffffffffL;
                int phentsize = readShort(ident, is64 ? 54 : 42, littleEndian);
                int phnum = readShort(ident, is64 ? 56 : 44, littleEndian);
                int shentsize = readShort(ident, is64 ? 58 : 46, littleEndian);
                int shnum = readShort(ident, is64 ? 60 : 48, littleEndian);
                int shstrndx = readShort(ident, is64 ? 62 : 50, littleEndian);

                ElfFile elfFile = new ElfFile(file.getAbsolutePath(), size, is64, littleEndian, machine, elfType, entry);

                if (phnum > 0 && phentsize >= 32 && phoff > 0 && phoff < size) {
                    int total = phnum * phentsize;
                    if (total > 0 && total < 4 * 1024 * 1024) {
                        byte[] table = readRange(raf, phoff, total);
                        for (int i = 0; i < phnum; i++) {
                            int base = i * phentsize;
                            if (base + phentsize > table.length) {
                                break;
                            }
                            int type = readInt(table, base, littleEndian);
                            int flags = is64
                                    ? readInt(table, base + 4, littleEndian)
                                    : readInt(table, base + 24, littleEndian);
                            long offset = is64 ? readLong(table, base + 8, littleEndian)
                                    : readInt(table, base + 4, littleEndian) & 0xffffffffL;
                            long vaddr = is64 ? readLong(table, base + 16, littleEndian)
                                    : readInt(table, base + 8, littleEndian) & 0xffffffffL;
                            long fileSize = is64 ? readLong(table, base + 32, littleEndian)
                                    : readInt(table, base + 16, littleEndian) & 0xffffffffL;
                            long memSize = is64 ? readLong(table, base + 40, littleEndian)
                                    : readInt(table, base + 20, littleEndian) & 0xffffffffL;
                            long align = is64 ? readLong(table, base + 48, littleEndian)
                                    : readInt(table, base + 28, littleEndian) & 0xffffffffL;
                            elfFile.segments.add(new Segment(i, type, flags, offset, vaddr, fileSize, memSize, align));
                        }
                    }
                }

                if (shnum > 0 && shentsize >= 40 && shoff > 0 && shoff < size) {
                    long total = (long) shnum * shentsize;
                    if (total > 0 && total < 64L * 1024 * 1024) {
                        byte[] table = readRange(raf, shoff, (int) total);
                        Section[] parsed = new Section[shnum];
                        for (int i = 0; i < shnum; i++) {
                            int base = i * shentsize;
                            if (base + shentsize > table.length) {
                                break;
                            }
                            int nameOffset = readInt(table, base, littleEndian);
                            int type = readInt(table, base + 4, littleEndian);
                            long flags = readLong(table, base + 8, littleEndian);
                            long addr = readLong(table, base + 16, littleEndian);
                            long offset = readLong(table, base + 24, littleEndian);
                            long sectionSize = readLong(table, base + 32, littleEndian);
                            int link = readInt(table, base + 40, littleEndian);
                            parsed[i] = new Section(i, "", type, flags, addr, offset, sectionSize, link);
                        }
                        String[] names = new String[shnum];
                        if (shstrndx > 0 && shstrndx < shnum && parsed[shstrndx] != null) {
                            Section strtab = parsed[shstrndx];
                            if (strtab.size > 0 && strtab.size < 16L * 1024 * 1024) {
                                byte[] strData = readRange(raf, strtab.offset, (int) strtab.size);
                                for (int i = 0; i < shnum; i++) {
                                    Section section = parsed[i];
                                    if (section == null) {
                                        continue;
                                    }
                                    if (section.nameOff < strData.length) {
                                        names[i] = readCString(strData, section.nameOff);
                                    }
                                }
                            }
                        }
                        for (int i = 0; i < shnum; i++) {
                            if (parsed[i] == null) {
                                continue;
                            }
                            Section section = parsed[i];
                            elfFile.sections.add(new Section(section.index,
                                    names[i] == null ? "" : names[i],
                                    section.type, section.flags, section.addr,
                                    section.offset, section.size, section.link));
                        }
                    }
                }

                if (elfFile.segments.isEmpty() && elfFile.sections.isEmpty()) {
                    throw new IOException("ELF has neither program headers nor sections");
                }
                return elfFile;
            } finally {
                closeQuietly(raf);
            }
        }

        List<Section> sectionList() {
            return sections;
        }

        Section section(String name) {
            for (Section section : sections) {
                if (name.equals(section.name)) {
                    return section;
                }
            }
            return null;
        }

        Section sectionByIndex(int index) {
            if (index < 0 || index >= sections.size()) {
                return null;
            }
            return sections.get(index);
        }

        List<Segment> executableSegments() {
            List<Segment> out = new ArrayList<>();
            for (Segment segment : segments) {
                if (segment.type == PT_LOAD && (segment.flags & 1) != 0 && segment.fileSize > 0) {
                    out.add(segment);
                }
            }
            if (out.isEmpty()) {
                for (Segment segment : segments) {
                    if (segment.type == PT_LOAD && segment.fileSize > 0) {
                        out.add(segment);
                    }
                }
            }
            return out;
        }

        long vaddrToOffset(long vaddr) {
            for (Segment segment : segments) {
                if (segment.type != PT_LOAD) {
                    continue;
                }
                if (vaddr >= segment.vaddr && vaddr < segment.vaddr + segment.fileSize) {
                    return segment.offset + (vaddr - segment.vaddr);
                }
            }
            for (Section section : sections) {
                if (section.type == SHT_NOBITS || section.size <= 0) {
                    continue;
                }
                if (vaddr >= section.addr && vaddr < section.addr + section.size) {
                    return section.offset + (vaddr - section.addr);
                }
            }
            return -1L;
        }

        long offsetToVaddr(long offset) {
            for (Segment segment : segments) {
                if (segment.type != PT_LOAD) {
                    continue;
                }
                if (offset >= segment.offset && offset < segment.offset + segment.fileSize) {
                    return segment.vaddr + (offset - segment.offset);
                }
            }
            for (Section section : sections) {
                if (section.type == SHT_NOBITS || section.size <= 0) {
                    continue;
                }
                if (offset >= section.offset && offset < section.offset + section.size) {
                    return section.addr + (offset - section.offset);
                }
            }
            return offset;
        }

        /** Constant vaddr-minus-file-offset of the segment containing {@code vaddr}; 0 when unknown. */
        long biasFor(long vaddr) {
            long offset = vaddrToOffset(vaddr);
            return offset < 0 ? 0 : vaddr - offset;
        }
    }

    /** One cached {@link ElfFile}. */
    private static final class CachedElf {
        final ElfFile elf;

        CachedElf(ElfFile elf) {
            this.elf = elf;
        }

        void close() {
            // Header snapshots hold no file handles, nothing to release today.
        }
    }

    /** Wildcard byte pattern parsed from the {@code gen_signatures.py} mask format. */
    private static final class PatternMask {
        final String original;
        final byte[] bytes;
        final boolean[] wildcard;
        final int length;
        final int anchorOffset;
        private final int[] anchorOffsets;

        private PatternMask(String original, byte[] bytes, boolean[] wildcard) {
            this.original = original;
            this.bytes = bytes;
            this.wildcard = wildcard;
            this.length = bytes.length;
            int bestStart = -1;
            int bestLength = 0;
            int runStart = -1;
            for (int i = 0; i <= bytes.length; i++) {
                boolean specified = i < bytes.length && !wildcard[i];
                if (specified) {
                    if (runStart < 0) {
                        runStart = i;
                    }
                } else if (runStart >= 0) {
                    int runLength = i - runStart;
                    if (runLength > bestLength) {
                        bestLength = runLength;
                        bestStart = runStart;
                    }
                    runStart = -1;
                }
            }
            if (bestStart < 0) {
                bestStart = 0;
                bestLength = 0;
            }
            this.anchorOffset = bestStart;
            int[] offsets = new int[bestLength];
            for (int i = 0; i < bestLength; i++) {
                offsets[i] = bestStart + i;
            }
            this.anchorOffsets = offsets;
        }

        static PatternMask parse(String hexPattern) throws IOException {
            if (hexPattern == null) {
                throw new IOException("pattern is required, e.g. \"7f 45 ?? 4c\"");
            }
            String trimmed = hexPattern.trim();
            if (trimmed.isEmpty()) {
                throw new IOException("pattern is required, e.g. \"7f 45 ?? 4c\"");
            }
            String[] tokens = trimmed.split("[\\s,]+");
            if (tokens.length > 4096) {
                throw new IOException("pattern too long: " + tokens.length + " bytes");
            }
            byte[] bytes = new byte[tokens.length];
            boolean[] wildcard = new boolean[tokens.length];
            for (int i = 0; i < tokens.length; i++) {
                String token = tokens[i];
                if ("??".equals(token) || "**".equals(token) || ".".equals(token)) {
                    wildcard[i] = true;
                    bytes[i] = 0;
                    continue;
                }
                String normalized = token.startsWith("0x") || token.startsWith("0X")
                        ? token.substring(2) : token;
                if (normalized.length() != 2) {
                    throw new IOException("bad byte '" + token + "' at index " + i + " (expect two hex digits or ??)");
                }
                try {
                    bytes[i] = (byte) Integer.parseInt(normalized, 16);
                } catch (NumberFormatException e) {
                    throw new IOException("bad hex byte '" + token + "' at index " + i);
                }
            }
            return new PatternMask(trimmed, bytes, wildcard);
        }

        int wildcardCount() {
            int count = 0;
            for (boolean flag : wildcard) {
                if (flag) {
                    count++;
                }
            }
            return count;
        }

        byte[] anchor() {
            if (anchorOffsets.length == 0) {
                return new byte[]{bytes[0]};
            }
            byte[] out = new byte[anchorOffsets.length];
            for (int i = 0; i < anchorOffsets.length; i++) {
                out[i] = bytes[anchorOffsets[i]];
            }
            return out;
        }

        boolean matches(byte[] data, int offset) {
            if (offset < 0 || offset + length > data.length) {
                return false;
            }
            for (int i = 0; i < length; i++) {
                if (!wildcard[i] && data[offset + i] != bytes[i]) {
                    return false;
                }
            }
            return true;
        }
    }

    /** Substring or {@code re:} regular expression matcher used by symbols and strings. */
    private static final class NameFilter {
        private final String substring;
        private final Pattern pattern;

        private NameFilter(String substring, Pattern pattern) {
            this.substring = substring;
            this.pattern = pattern;
        }

        static NameFilter of(String filter) {
            if (filter == null || filter.trim().isEmpty()) {
                return new NameFilter(null, null);
            }
            String value = filter.trim();
            if (value.startsWith("re:")) {
                try {
                    return new NameFilter(null, Pattern.compile(value.substring(3)));
                } catch (PatternSyntaxException e) {
                    return new NameFilter(value.substring(3), null);
                }
            }
            return new NameFilter(value.toLowerCase(Locale.US), null);
        }

        boolean matches(String value) {
            if (value == null) {
                return false;
            }
            if (pattern != null) {
                return pattern.matcher(value).find();
            }
            if (substring == null) {
                return true;
            }
            return value.toLowerCase(Locale.US).contains(substring);
        }

        boolean matches(CharSequence value) {
            return value != null && matches(value.toString());
        }
    }
}
