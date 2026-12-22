package mtgmcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Reads immutable, already perspective-filtered solo observations. Never accesses a game controller. */
final class LiveObserver {
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final long STALE_MILLIS = 15_000;
    private static final Set<String> TERMINAL = Set.of("finished", "closed");
    private final Path directory;
    private final Clock clock;

    LiveObserver(Path directory) { this(directory, Clock.systemUTC()); }
    LiveObserver(Path directory, Clock clock) {
        this.directory = directory.toAbsolutePath().normalize();
        this.clock = clock;
    }

    static LiveObserver configured() {
        String override = System.getProperty("forge.mcp.observer");
        if (override == null || override.isBlank()) override = System.getenv("FORGE_OBSERVER_DIR");
        return new LiveObserver(override == null || override.isBlank()
                ? ForgeRuntime.data().resolve("live-observer") : Path.of(override));
    }

    JsonObject sessions() {
        JsonArray sessions = new JsonArray();
        int invalid = 0;
        if (Files.exists(directory)) {
            try (var paths = Files.list(directory)) {
                List<JsonObject> rows = new ArrayList<>();
                for (Path path : paths.sorted().toList()) {
                    String filename = path.getFileName().toString();
                    if (!filename.endsWith(".json")) continue;
                    String id = filename.substring(0, filename.length() - 5);
                    if (!validId(id)) continue;
                    try {
                        JsonObject document = read(id);
                        JsonObject row = metadata(document);
                        JsonObject snapshot = document.getAsJsonObject("snapshot");
                        row.add("turn", snapshot.get("turn"));
                        row.add("phase", snapshot.get("phase"));
                        rows.add(row);
                    } catch (IllegalArgumentException ignored) { invalid++; }
                }
                rows.sort(Comparator.comparing((JsonObject row) -> row.get("updated_at").getAsString()).reversed());
                rows.forEach(sessions::add);
            } catch (Exception e) { throw failure("observation_unavailable"); }
        }
        JsonObject result = new JsonObject();
        result.addProperty("schema_version", 1);
        result.add("sessions", sessions);
        result.addProperty("invalid_count", invalid);
        if (invalid > 0) result.addProperty("warning", "Some invalid observation files were skipped.");
        if (sessions.isEmpty()) result.addProperty("message", "No solo observations are available. Start a local solo game with the observer enabled.");
        return result;
    }

    JsonObject watch(JsonObject arguments) throws InterruptedException {
        String id = arguments.get("session_id").getAsString();
        if (!validId(id)) throw failure("invalid_session_id");
        Long after = arguments.has("after_seq") ? arguments.get("after_seq").getAsLong() : null;
        int limit = arguments.has("limit") ? arguments.get("limit").getAsInt() : 40;
        int seconds = arguments.has("timeout_seconds") ? arguments.get("timeout_seconds").getAsInt() : 0;
        if ((after != null && after < 0) || limit < 1 || limit > 100 || seconds < 0 || seconds > 20) {
            throw failure("invalid_observation_arguments");
        }
        long deadline = System.nanoTime() + seconds * 1_000_000_000L;
        JsonObject document;
        boolean timedOut = false;
        while (true) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Observation cancelled.");
            document = read(id);
            long last = document.getAsJsonObject("events").get("last_seq").getAsLong();
            if (after != null && after > last) throw failure("invalid_cursor");
            if (after == null || after != last || seconds == 0 || stale(document)
                    || document.has("capture_error") || TERMINAL.contains(document.get("status").getAsString())) break;
            long left = deadline - System.nanoTime();
            if (left <= 0) { timedOut = true; break; }
            Thread.sleep(Math.min(100, Math.max(1, left / 1_000_000L)));
        }
        JsonObject result = metadata(document);
        JsonObject stream = document.getAsJsonObject("events");
        long first = stream.get("first_seq").getAsLong();
        long last = stream.get("last_seq").getAsLong();
        long next = after == null ? last : after;
        JsonArray page = new JsonArray();
        if (after != null) {
            for (JsonElement element : stream.getAsJsonArray("items")) {
                JsonObject event = element.getAsJsonObject();
                long seq = event.get("seq").getAsLong();
                if (seq > after && page.size() < limit) { page.add(event); next = seq; }
            }
        }
        result.add("snapshot_seq", document.get("snapshot_seq"));
        result.add("snapshot", document.get("snapshot"));
        result.add("events", page);
        result.addProperty("first_available_seq", first);
        result.addProperty("last_seq", last);
        result.addProperty("next_seq", next);
        result.addProperty("gap", after != null && after < first - 1);
        result.addProperty("more", next < last);
        result.addProperty("timed_out", timedOut);
        return result;
    }

    private JsonObject metadata(JsonObject document) {
        JsonObject result = new JsonObject();
        for (String key : List.of("schema_version", "session_id", "status", "updated_at", "heartbeat_at", "perspective")) {
            result.add(key, document.get(key));
        }
        result.addProperty("stale", stale(document));
        if (document.has("capture_error")) result.add("capture_error", document.get("capture_error"));
        return result;
    }

    private boolean stale(JsonObject document) {
        return clock.millis() - Instant.parse(document.get("heartbeat_at").getAsString()).toEpochMilli() > STALE_MILLIS;
    }

    private JsonObject read(String id) {
        try {
            Path file = directory.resolve(id + ".json");
            if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) throw failure("unknown_session");
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                    || !file.toRealPath().getParent().equals(directory.toRealPath())) throw failure("invalid_observation");
            byte[] bytes;
            try (InputStream input = Files.newInputStream(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                bytes = input.readNBytes(MAX_BYTES + 1);
            }
            if (bytes.length > MAX_BYTES) throw failure("invalid_observation");
            JsonElement value = JsonParser.parseString(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
            if (!value.isJsonObject()) throw failure("invalid_observation");
            JsonObject document = value.getAsJsonObject();
            validate(document, id);
            return document;
        } catch (IllegalArgumentException e) {
            if ("unknown_session".equals(e.getMessage()) || "invalid_observation".equals(e.getMessage())
                    || "unsupported_observation_schema".equals(e.getMessage())) throw e;
            throw failure("invalid_observation");
        } catch (Exception e) { throw failure("observation_unavailable"); }
    }

    private static void validate(JsonObject document, String id) {
        object(document, "schema_version session_id status updated_at heartbeat_at perspective snapshot_seq snapshot events", "capture_error");
        if (integer(document, "schema_version", 1, Long.MAX_VALUE) != 1) throw failure("unsupported_observation_schema");
        if (!text(document, "session_id", 36).equals(id)) throw failure("invalid_observation");
        if (!Set.of("waiting", "running", "finished", "closed").contains(text(document, "status", 16))) throw failure("invalid_observation");
        Instant.parse(text(document, "updated_at", 64));
        Instant.parse(text(document, "heartbeat_at", 64));
        if (document.has("capture_error") && !Set.of("capture_failed", "oversize", "publication_failed")
                .contains(text(document, "capture_error", 32))) throw failure("invalid_observation");
        JsonObject perspective = obj(document, "perspective");
        object(perspective, "player_id mode name", "");
        long human = integer(perspective, "player_id", 0, Integer.MAX_VALUE);
        if (!text(perspective, "mode", 32).equals("local_player")) throw failure("invalid_observation");
        text(perspective, "name", 1024);
        JsonObject stream = obj(document, "events");
        object(stream, "first_seq last_seq items", "");
        long first = integer(stream, "first_seq", 1, Long.MAX_VALUE);
        long last = integer(stream, "last_seq", 0, Long.MAX_VALUE);
        if (integer(document, "snapshot_seq", 0, Long.MAX_VALUE) != last) throw failure("invalid_observation");
        JsonArray items = array(stream, "items", 4096);
        if ((items.isEmpty() && (first != 1 || last != 0)) || (!items.isEmpty() && last - first != items.size() - 1)) throw failure("invalid_observation");
        long expected = first;
        for (JsonElement element : items) {
            JsonObject event = asObject(element);
            object(event, "seq kind", "text");
            if (integer(event, "seq", 1, Long.MAX_VALUE) != expected++) throw failure("invalid_observation");
            if (!Set.of("state", "started", "finished", "closed", "snapshot_error").contains(text(event, "kind", 32))) throw failure("invalid_observation");
            if (event.has("text")) text(event, "text", 4096);
        }
        validateSnapshot(obj(document, "snapshot"), human);
    }

    private static void validateSnapshot(JsonObject snapshot, long human) {
        object(snapshot, "turn phase players stack combat truncated", "active_player_id priority_player_id");
        integer(snapshot, "turn", 0, Integer.MAX_VALUE);
        text(snapshot, "phase", 128);
        optionalId(snapshot, "active_player_id"); optionalId(snapshot, "priority_player_id");
        flag(snapshot, "truncated");
        Set<Long> seenPlayers = new java.util.HashSet<>();
        for (JsonElement value : array(snapshot, "players", 32)) {
            JsonObject player = asObject(value);
            object(player, "player_id name is_ai life lost counters mana zone_counts zones", "");
            long playerId = integer(player, "player_id", 0, Integer.MAX_VALUE);
            if (!seenPlayers.add(playerId)) throw failure("invalid_observation");
            text(player, "name", 1024); flag(player, "is_ai"); flag(player, "lost");
            if ((playerId == human) == player.get("is_ai").getAsBoolean()) throw failure("invalid_observation");
            integer(player, "life", Integer.MIN_VALUE, Integer.MAX_VALUE);
            counters(obj(player, "counters"));
            JsonObject mana = obj(player, "mana"); object(mana, "W U B R G C", "");
            for (String color : mana.keySet()) integer(mana, color, 0, Integer.MAX_VALUE);
            JsonObject counts = obj(player, "zone_counts");
            object(counts, "hand library battlefield graveyard exile command", "");
            for (String zone : counts.keySet()) integer(counts, zone, 0, Integer.MAX_VALUE);
            JsonObject zones = obj(player, "zones");
            object(zones, "battlefield graveyard exile command", playerId == human ? "hand" : "");
            for (String zone : zones.keySet()) for (JsonElement card : array(zones, zone, 4096)) validateCard(asObject(card), zone);
        }
        if (!seenPlayers.isEmpty() && !seenPlayers.contains(human)) throw failure("invalid_observation");
        for (JsonElement value : array(snapshot, "stack", 1024)) {
            JsonObject item = asObject(value);
            object(item, "id is_ability is_trigger target_player_ids target_card_ids", "activating_player_id source");
            integer(item, "id", 0, Integer.MAX_VALUE); flag(item, "is_ability"); flag(item, "is_trigger");
            optionalId(item, "activating_player_id");
            if (item.has("source")) validateCard(obj(item, "source"), null);
            ids(item, "target_player_ids"); ids(item, "target_card_ids");
        }
        JsonObject combat = obj(snapshot, "combat"); object(combat, "attacks", "");
        for (JsonElement value : array(combat, "attacks", 4096)) {
            JsonObject attack = asObject(value);
            object(attack, "attacker_id blocker_ids", "defender_player_id defender_card_id");
            integer(attack, "attacker_id", 0, Integer.MAX_VALUE);
            optionalId(attack, "defender_player_id"); optionalId(attack, "defender_card_id"); ids(attack, "blocker_ids");
        }
    }

    private static void validateCard(JsonObject card, String expectedZone) {
        object(card, "id zone visible face_down tapped token damage counters", "name cost type power toughness rules");
        integer(card, "id", 0, Integer.MAX_VALUE);
        String zone = text(card, "zone", 128);
        if (!Set.of("hand", "battlefield", "graveyard", "exile", "command", "stack").contains(zone)
                || (expectedZone != null && !expectedZone.equals(zone))) throw failure("invalid_observation");
        flag(card, "visible"); flag(card, "face_down"); flag(card, "tapped"); flag(card, "token");
        integer(card, "damage", 0, Integer.MAX_VALUE); counters(obj(card, "counters"));
        for (String identity : List.of("name", "cost", "type", "power", "toughness", "rules")) {
            if (card.has(identity)) {
                if (!card.get("visible").getAsBoolean() || card.get("face_down").getAsBoolean()) throw failure("invalid_observation");
                if (identity.equals("power") || identity.equals("toughness")) integer(card, identity, Integer.MIN_VALUE, Integer.MAX_VALUE);
                else text(card, identity, identity.equals("rules") ? 65_536 : 4096);
            }
        }
    }

    private static void counters(JsonObject counters) {
        if (counters.size() > 256) throw failure("invalid_observation");
        for (String key : counters.keySet()) {
            if (key.length() > 128) throw failure("invalid_observation");
            integer(counters, key, 0, Integer.MAX_VALUE);
        }
    }
    private static void ids(JsonObject object, String key) {
        for (JsonElement value : array(object, key, 4096)) number(value, 0, Integer.MAX_VALUE);
    }
    private static void optionalId(JsonObject object, String key) { if (object.has(key)) integer(object, key, 0, Integer.MAX_VALUE); }
    private static JsonObject obj(JsonObject object, String key) { return asObject(object.get(key)); }
    private static JsonObject asObject(JsonElement value) {
        if (value == null || !value.isJsonObject()) throw failure("invalid_observation");
        return value.getAsJsonObject();
    }
    private static JsonArray array(JsonObject object, String key, int maximum) {
        JsonElement value = object.get(key);
        if (value == null || !value.isJsonArray() || value.getAsJsonArray().size() > maximum) throw failure("invalid_observation");
        return value.getAsJsonArray();
    }
    private static String text(JsonObject object, String key, int maximum) {
        JsonElement value = object.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()
                || value.getAsString().length() > maximum) throw failure("invalid_observation");
        return value.getAsString();
    }
    private static void flag(JsonObject object, String key) {
        JsonElement value = object.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) throw failure("invalid_observation");
    }
    private static long integer(JsonObject object, String key, long minimum, long maximum) { return number(object.get(key), minimum, maximum); }
    private static long number(JsonElement value, long minimum, long maximum) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) throw failure("invalid_observation");
        try {
            long result = value.getAsBigDecimal().longValueExact();
            if (result < minimum || result > maximum) throw failure("invalid_observation");
            return result;
        } catch (ArithmeticException e) { throw failure("invalid_observation"); }
    }
    private static void object(JsonObject object, String required, String optional) {
        Set<String> allowed = new java.util.HashSet<>();
        for (String key : required.split(" ")) if (!key.isEmpty()) { allowed.add(key); if (!object.has(key)) throw failure("invalid_observation"); }
        for (String key : optional.split(" ")) if (!key.isEmpty()) allowed.add(key);
        if (!allowed.containsAll(object.keySet())) throw failure("invalid_observation");
    }
    private static boolean validId(String id) {
        try { return id != null && UUID.fromString(id).toString().equals(id); }
        catch (IllegalArgumentException e) { return false; }
    }
    private static IllegalArgumentException failure(String code) { return new IllegalArgumentException(code); }
}
