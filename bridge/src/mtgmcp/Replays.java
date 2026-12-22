package mtgmcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.format.DateTimeFormatterBuilder;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** Recorded games are decoded in an owned JVM so they cannot alter a live game's Forge globals. */
final class Replays {
    static final long MAX_INPUT = 64L * 1024 * 1024;
    static final long MAX_OUTPUT = 16L * 1024 * 1024;
    private static final long MAX_LOG = 4L * 1024 * 1024;
    private static final long TIMEOUT_SECONDS = 45;
    private static final Object decodeLock = new Object();
    private static final Object workerLock = new Object();
    private static final Set<Process> workers = ConcurrentHashMap.newKeySet();
    private static volatile boolean closed;
    private static String cachedKey;
    private static JsonObject cached;

    private Replays() { }

    static JsonObject header(Path path) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(path)))) {
            if (in.readInt() != 0x46525031) throw new IOException("This file has no Forge replay header.");
            int format = in.readInt();
            String build = in.readUTF();
            long started = in.readLong();
            String title = in.readUTF();
            JsonObject result = new JsonObject();
            result.addProperty("title", title);
            result.addProperty("started_utc", new DateTimeFormatterBuilder().appendInstant(3).toFormatter()
                    .format(Instant.ofEpochMilli(started)));
            result.addProperty("replay_format", format);
            result.addProperty("forge_build", build);
            return result;
        } catch (EOFException e) {
            throw new IOException("Incomplete replay header.", e);
        }
    }

    private static Map<String, Path> paths() throws IOException {
        Map<String, Path> paths = new LinkedHashMap<>();
        Path root = ForgeRuntime.data().resolve("replays");
        discover(paths, "recorded", root, root);
        discover(paths, "imported", root.resolve("imported"), root);
        String shared = System.getProperty("forge.mcp.replayFiles",
                System.getenv().getOrDefault("FORGE_REPLAY_FILES", ""));
        for (String file : shared.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
            if (file.isBlank()) continue;
            Path path = Path.of(file).toRealPath();
            if (!Files.isRegularFile(path) || !path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".frp")) {
                throw new IllegalArgumentException("Shared replay files must be regular .frp files.");
            }
            String id = "shared/" + path.getFileName();
            if (paths.putIfAbsent(id, path) != null) {
                throw new IllegalArgumentException("Shared replay files must have distinct filenames: " + path.getFileName());
            }
        }
        return paths;
    }

    private static void discover(Map<String, Path> paths, String group, Path folder, Path boundary) throws IOException {
        if (!Files.isDirectory(folder) || !Files.isDirectory(boundary)) return;
        Path realBoundary = boundary.toRealPath();
        try (var files = Files.list(folder)) {
            for (Path file : files.sorted().toList()) {
                if (Files.isRegularFile(file) && file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".frp")
                        && file.toRealPath().startsWith(realBoundary)) {
                    paths.put(group + "/" + file.getFileName(), file.toRealPath());
                }
            }
        }
    }

    static JsonObject list(JsonObject args) throws Exception {
        String query = args.has("query") ? args.get("query").getAsString().toLowerCase(Locale.ROOT) : "";
        List<JsonObject> entries = new ArrayList<>();
        for (var entry : paths().entrySet()) {
            JsonObject item;
            try {
                item = header(entry.getValue());
                if (!query.isEmpty() && !(entry.getKey() + " " + item.get("title").getAsString())
                        .toLowerCase(Locale.ROOT).contains(query)) continue;
            } catch (IOException | IllegalArgumentException e) {
                if (!entry.getKey().toLowerCase(Locale.ROOT).contains(query)) continue;
                item = new JsonObject();
                item.addProperty("header_error", "Unreadable replay header.");
            }
            item.addProperty("replay_id", entry.getKey());
            entries.add(item);
        }
        entries.sort(Comparator.comparing((JsonObject item) -> item.has("started_utc")
                        ? item.get("started_utc").getAsString() : "")
                .thenComparing(item -> item.get("replay_id").getAsString()).reversed());
        return page(entries, number(args, "offset", 0, 0, 1_000_000), number(args, "limit", 20, 1, 100));
    }

    static JsonObject overview(JsonObject args) throws Exception {
        String id = required(args, "replay_id");
        JsonObject data = timeline(id);
        JsonObject result = data.getAsJsonObject("summary").deepCopy();
        result.addProperty("replay_id", id);
        result.add("turns", data.getAsJsonArray("turns").deepCopy());
        result.add("opening_decks", data.getAsJsonObject("opening_decks").deepCopy());
        result.addProperty("line_count", data.getAsJsonArray("lines").size());
        return result;
    }

    static JsonObject read(JsonObject args) throws Exception {
        String id = required(args, "replay_id");
        JsonObject data = timeline(id);
        JsonArray all = data.getAsJsonArray("lines");
        JsonArray turns = data.getAsJsonArray("turns");
        int start = 0;
        int end = all.size();
        Integer turn = args.has("turn") ? number(args, "turn", 0, 0, 100_000) : null;
        if (turn != null) {
            if (turn == 0) {
                if (!turns.isEmpty()) end = turns.get(0).getAsJsonObject().get("offset").getAsInt();
            } else {
                boolean found = false;
                for (int i = 0; i < turns.size(); i++) {
                    JsonObject entry = turns.get(i).getAsJsonObject();
                    if (entry.get("turn").getAsInt() != turn) continue;
                    start = entry.get("offset").getAsInt();
                    if (i + 1 < turns.size()) end = turns.get(i + 1).getAsJsonObject().get("offset").getAsInt();
                    found = true;
                    break;
                }
                if (!found) throw new IllegalArgumentException("Turn " + turn + " was not recorded. See forge_replay_overview for recorded turns.");
            }
        }
        int offset = number(args, "offset", 0, 0, 1_000_000);
        int limit = number(args, "limit", 40, 1, 100);
        int count = end - start;
        int first = Math.min(start + offset, end);
        int last = Math.min(first + limit, end);
        List<String> selected = new ArrayList<>();
        for (int i = first; i < last; i++) selected.add(all.get(i).getAsString());
        JsonObject result = new JsonObject();
        result.addProperty("replay_id", id);
        result.addProperty("title", data.getAsJsonObject("summary").get("title").getAsString());
        result.add("turn", turn == null ? JsonNull.INSTANCE : new com.google.gson.JsonPrimitive(turn));
        result.addProperty("offset", offset);
        result.addProperty("line_count", count);
        result.add("next_offset", offset + selected.size() < count
                ? new com.google.gson.JsonPrimitive(offset + selected.size()) : JsonNull.INSTANCE);
        result.addProperty("timeline", String.join("\n", selected));
        result.addProperty("recorded_data", true);
        result.addProperty("visibility_notice", "Recorded replay data can include names in hands and libraries.");
        return result;
    }

    private static JsonObject timeline(String id) throws Exception {
        synchronized (decodeLock) {
            if (closed) throw new IllegalStateException("Replay service is closed.");
            Path path = paths().get(id);
            if (path == null || !Files.isRegularFile(path)) {
                throw new IllegalArgumentException("Unknown replay ID. Use forge_replays to get a current ID.");
            }
            JsonObject header = header(path);
            if (header.get("replay_format").getAsInt() != 2) {
                throw new IllegalArgumentException("The decoder supports FRP1 format 2. This file uses "
                        + header.get("replay_format").getAsInt() + ".");
            }
            BasicFileAttributes before = Files.readAttributes(path, BasicFileAttributes.class);
            if (before.size() > MAX_INPUT) throw new IllegalArgumentException("Replay exceeds the 64 MiB read limit.");
            String key = path + "|" + before.lastModifiedTime() + "|" + before.size() + "|"
                    + ForgeRuntime.identity() + "|" + decoderIdentity();
            if (key.equals(cachedKey)) return cached;
            JsonObject result = decode(path);
            BasicFileAttributes after = Files.readAttributes(path, BasicFileAttributes.class);
            if (after.size() != before.size() || !after.lastModifiedTime().equals(before.lastModifiedTime())) {
                throw new IOException("The replay changed during decoding. Retry after the recording finishes.");
            }
            cachedKey = key;
            cached = result;
            return result;
        }
    }

    private static String decoderIdentity() throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        for (String name : List.of("ReplayExport.class", "ReplayExport$View.class", "ReplayExport$LimitedOutput.class")) {
            try (var input = Replays.class.getResourceAsStream(name)) {
                if (input == null) throw new IOException("Missing replay decoder class " + name);
                digest.update(input.readAllBytes());
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static JsonObject decode(Path path) throws Exception {
        Path work = Files.createTempDirectory("forge-replay-");
        Path output = work.resolve("replay.json");
        Path log = work.resolve("decoder.log");
        Process process = null;
        try {
            String java = Path.of(System.getProperty("java.home"), "bin",
                    System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win") ? "java.exe" : "java").toString();
            List<String> command = List.of(java, "-Djava.awt.headless=true", "-Dfile.encoding=UTF-8", "-Xmx512m",
                    "-Dforge.mcp.install=" + ForgeRuntime.install(), "-Dforge.mcp.data=" + ForgeRuntime.data(),
                    "-Dforge.mcp.decks=" + ForgeRuntime.decks(), "-Dforge.mcp.profile=" + work.resolve("profile"),
                    "-cp", absoluteClasspath(), "mtgmcp.ReplayExport", path.toString(), output.toString());
            synchronized (workerLock) {
                if (closed) throw new IOException("Replay decoding was cancelled.");
                process = new ProcessBuilder(command).directory(work.toFile()).redirectOutput(log.toFile())
                        .redirectErrorStream(true).start();
                workers.add(process);
            }
            process.getOutputStream().close();
            int timeout = Math.max(1, Math.min((int) TIMEOUT_SECONDS, Integer.getInteger("forge.mcp.replayTimeoutSeconds", (int) TIMEOUT_SECONDS)));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeout);
            while (!process.waitFor(100, TimeUnit.MILLISECONDS)) {
                if (closed) throw new IOException("Replay decoding was cancelled.");
                if (System.nanoTime() >= deadline) throw new IOException("Replay decoding timed out after " + timeout + " seconds.");
                if ((Files.exists(output) && Files.size(output) > MAX_OUTPUT) || Files.size(log) > MAX_LOG) {
                    throw new IOException("Replay decoder output exceeded its read limit.");
                }
            }
            if (Files.size(log) > MAX_LOG) throw new IOException("Replay decoder diagnostics exceeded the 4 MiB limit.");
            if (process.exitValue() != 0) {
                throw new IOException("Replay could not be decoded with " + ForgeRuntime.identity()
                        + ". Use the matching game build. " + logTail(log));
            }
            String decodingError;
            try (var diagnostics = Files.lines(log, StandardCharsets.UTF_8)) {
                decodingError = diagnostics.filter(line -> line.contains("[DeltaSync]")
                                && (line.contains("Error applying") || line.contains("Error creating")
                                || line.contains("CHECKSUM MISMATCH") || line.contains("Cannot apply")))
                        .findFirst().orElse(null);
            }
            if (decodingError != null) throw new IOException("Replay state could not be reconstructed. " + decodingError);
            if (!Files.isRegularFile(output) || Files.size(output) > MAX_OUTPUT) {
                throw new IOException("Decoded replay exceeds the 16 MiB read limit or returned no result.");
            }
            JsonObject result = JsonParser.parseString(Files.readString(output, StandardCharsets.UTF_8)).getAsJsonObject();
            if (!result.has("summary") || !result.has("turns") || !result.has("lines")) {
                throw new IOException("Replay decoder returned an incomplete result.");
            }
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Replay decoding was cancelled.", e);
        } finally {
            if (process != null) {
                terminate(process);
                workers.remove(process);
            }
            deleteWork(work);
        }
    }

    private static String absoluteClasspath() {
        List<String> paths = new ArrayList<>();
        for (String item : System.getProperty("java.class.path").split(java.util.regex.Pattern.quote(File.pathSeparator))) {
            paths.add(Path.of(item).toAbsolutePath().normalize().toString());
        }
        return String.join(File.pathSeparator, paths);
    }

    private static String logTail(Path log) throws IOException {
        try (var file = new java.io.RandomAccessFile(log.toFile(), "r")) {
            int size = (int) Math.min(file.length(), 2000);
            byte[] tail = new byte[size];
            file.seek(file.length() - size);
            file.readFully(tail);
            String text = new String(tail, StandardCharsets.UTF_8);
            return text.lines().filter(line -> line.startsWith("Replay decode failed:")).findFirst().orElse("Decoder failed.");
        }
    }

    private static void terminate(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        if (!process.isAlive()) return;
        boolean interrupted = Thread.interrupted();
        process.destroy();
        try {
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            interrupted = true;
            process.destroyForcibly();
            try {
                process.waitFor(2, TimeUnit.SECONDS);
            } catch (InterruptedException retry) {
                interrupted = true;
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private static void deleteWork(Path work) {
        // ForgeRuntime creates this one resource junction inside the owned worker profile.
        // Remove it directly before walking, including on Windows where junctions differ from symlinks.
        try {
            Files.deleteIfExists(work.resolve("profile/res"));
        } catch (IOException e) {
            Log.info("Could not remove replay resource link " + work + ": " + e.getMessage());
            return;
        }
        try {
            Path boundary = work.toRealPath();
            Files.walkFileTree(work, new java.nio.file.SimpleFileVisitor<>() {
                @Override public java.nio.file.FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs) throws IOException {
                    if (!directory.toRealPath().startsWith(boundary)) {
                        Files.delete(directory);
                        return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                    }
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
                @Override public java.nio.file.FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.deleteIfExists(file);
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
                @Override public java.nio.file.FileVisitResult postVisitDirectory(Path directory, IOException error) throws IOException {
                    if (error != null) throw error;
                    Files.deleteIfExists(directory);
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            Log.info("Could not remove replay working directory " + work + ": " + e.getMessage());
        }
    }

    static void close() {
        synchronized (workerLock) {
            closed = true;
            workers.forEach(Replays::terminate);
        }
    }

    private static String required(JsonObject args, String name) {
        if (!args.has(name) || args.get(name).isJsonNull() || args.get(name).getAsString().isBlank()) {
            throw new IllegalArgumentException("Missing argument '" + name + "'.");
        }
        return args.get(name).getAsString();
    }

    private static int number(JsonObject args, String name, int fallback, int min, int max) {
        int value = args.has(name) ? args.get(name).getAsInt() : fallback;
        if (value < min || value > max) throw new IllegalArgumentException(name + " must be between " + min + " and " + max + ".");
        return value;
    }

    private static JsonObject page(List<JsonObject> items, int offset, int limit) {
        JsonArray selected = new JsonArray();
        int end = Math.min(offset + limit, items.size());
        for (int i = offset; i < end; i++) selected.add(items.get(i));
        JsonObject result = new JsonObject();
        result.addProperty("total", items.size());
        result.add("next_offset", end < items.size() ? new com.google.gson.JsonPrimitive(end) : JsonNull.INSTANCE);
        result.add("items", selected);
        return result;
    }
}
