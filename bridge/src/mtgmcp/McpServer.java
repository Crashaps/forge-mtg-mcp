package mtgmcp;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonNull;
import com.google.gson.JsonParser;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * MCP server over stdio (newline-delimited JSON-RPC). Forge prints to System.out freely, so the real stdout is
 * kept for the protocol and System.out is pointed at stderr before Forge loads.
 */
public final class McpServer {
    private static final Gson GSON = new Gson();
    private static final String PHASES = "UNTAP, UPKEEP, DRAW, MAIN1, COMBAT_BEGIN, COMBAT_DECLARE_ATTACKERS, "
            + "COMBAT_DECLARE_BLOCKERS, COMBAT_FIRST_STRIKE_DAMAGE, COMBAT_DAMAGE, COMBAT_END, MAIN2, END_OF_TURN, CLEANUP";

    private final PrintStream out;
    private final Session session = new Session();
    private final Map<String, FutureTask<Void>> pending = new ConcurrentHashMap<>();
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "mcp-call");
        t.setDaemon(true);
        return t;
    });

    private McpServer(PrintStream out) {
        this.out = out;
    }

    public static void main(String[] args) throws Exception {
        PrintStream protocol = new PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), true, StandardCharsets.UTF_8);
        System.setOut(System.err);
        McpServer server = new McpServer(protocol);
        // Load Forge now, so the first forge_connect does not wait for it.
        new Thread(ForgeRuntime::initForge, "forge-init").start();
        Runtime.getRuntime().addShutdownHook(new Thread(server::close, "mcp-shutdown"));
        try {
            server.run();
        } finally {
            server.close();
        }
        System.exit(0);
    }

    private void run() throws Exception {
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        while ((line = in.readLine()) != null) {
            if (line.isBlank()) continue;
            JsonObject msg;
            try {
                JsonElement parsed = JsonParser.parseString(line);
                if (!parsed.isJsonObject()) {
                    reply(JsonNull.INSTANCE, null, error(-32600, "Expected a JSON-RPC request object."));
                    continue;
                }
                msg = parsed.getAsJsonObject();
            } catch (RuntimeException e) {
                reply(JsonNull.INSTANCE, null, error(-32700, "Invalid JSON."));
                continue;
            }
            if (!msg.has("jsonrpc") || !msg.get("jsonrpc").isJsonPrimitive()
                    || !msg.get("jsonrpc").getAsJsonPrimitive().isString()
                    || !"2.0".equals(msg.get("jsonrpc").getAsString())
                    || !msg.has("method") || !msg.get("method").isJsonPrimitive()
                    || !msg.get("method").getAsJsonPrimitive().isString()) {
                reply(msg.has("id") ? msg.get("id") : JsonNull.INSTANCE, null, error(-32600, "Invalid JSON-RPC request."));
                continue;
            }
            if ("notifications/cancelled".equals(msg.get("method").getAsString())) {
                JsonObject params = msg.has("params") && msg.get("params").isJsonObject()
                        ? msg.getAsJsonObject("params") : new JsonObject();
                if (params.has("requestId")) {
                    FutureTask<Void> task = pending.get(params.get("requestId").toString());
                    if (task != null) task.cancel(true);
                }
                continue;
            }
            String key = msg.has("id") ? msg.get("id").toString() : null;
            FutureTask<Void> task = new FutureTask<>(() -> {
                try { handle(msg); }
                finally { if (key != null) pending.remove(key); }
                return null;
            });
            if (key != null && pending.putIfAbsent(key, task) != null) {
                reply(msg.get("id"), null, error(-32600, "Request ID is already in use."));
                continue;
            }
            pool.execute(task);
        }
    }

    private void close() {
        pool.shutdownNow();
        Replays.close();
        session.close();
        ForgeRuntime.close();
    }

    private void handle(JsonObject msg) {
        JsonElement id = msg.get("id");
        String method = msg.get("method").getAsString();
        try {
            if (msg.has("params") && !msg.get("params").isJsonObject()) {
                if (id != null) reply(id, null, error(-32602, "Expected an object for params."));
                return;
            }
            JsonObject params = msg.has("params") ? msg.getAsJsonObject("params") : new JsonObject();
            JsonElement result = switch (method) {
                case "initialize" -> initialize(params);
                case "tools/list" -> toolList();
                case "tools/call" -> callTool(params);
                case "ping" -> new JsonObject();
                default -> null;
            };
            if (id == null) return; // notification
            if (result == null) {
                reply(id, null, error(-32601, "Method not found: " + method));
            } else {
                reply(id, result, null);
            }
        } catch (Exception e) {
            Log.info("error in " + method + ": " + e);
            if (id != null) reply(id, null, error(-32603, String.valueOf(e)));
        }
    }

    private synchronized void reply(JsonElement id, JsonElement result, JsonObject error) {
        JsonObject r = new JsonObject();
        r.addProperty("jsonrpc", "2.0");
        r.add("id", id);
        if (error != null) r.add("error", error);
        else r.add("result", result);
        out.println(GSON.toJson(r));
        out.flush();
    }

    private static JsonObject error(int code, String message) {
        JsonObject e = new JsonObject();
        e.addProperty("code", code);
        e.addProperty("message", message);
        return e;
    }

    private JsonObject initialize(JsonObject params) {
        JsonObject r = new JsonObject();
        String requested = params.has("protocolVersion") ? params.get("protocolVersion").getAsString() : "2025-06-18";
        r.addProperty("protocolVersion", Set.of("2024-11-05", "2025-03-26", "2025-06-18", "2025-11-25").contains(requested)
                ? requested : "2025-11-25");
        JsonObject caps = new JsonObject();
        caps.add("tools", new JsonObject());
        r.add("capabilities", caps);
        JsonObject info = new JsonObject();
        info.addProperty("name", "forge");
        info.addProperty("version", "0.2.0");
        r.add("serverInfo", info);
        r.addProperty("instructions", "Play Magic: The Gathering in Forge as a network client. Loop: forge_wait -> read the "
                + "DECISION -> forge_act with its number. Card ids are in brackets. Use forge_card to read card text before "
                + "you rely on it. Use forge_search_cards and forge_preview_commander_deck before forge_save_commander_deck. "
                + "Replay tools inspect recorded data and may include recorded hidden cards. "
                + "For passive local solo observation use forge_watch_sessions -> forge_watch, independently of the network session. "
                + "Do not connect, wait for decisions or act to watch. Observer card rules are in its snapshot; forge_card is network-only.");
        return r;
    }

    // ---- tools ----

    private record Tool(String name, String description, JsonObject schema, Boolean readOnly) {
        Tool(String name, String description, JsonObject schema) { this(name, description, schema, null); }
    }

    private static JsonObject schema(Object... props) {
        JsonObject s = new JsonObject();
        s.addProperty("type", "object");
        JsonObject p = new JsonObject();
        JsonArray required = new JsonArray();
        for (int i = 0; i < props.length; i += 4) {
            JsonObject prop = new JsonObject();
            String type = (String) props[i + 1];
            if (type.endsWith("[]")) {
                prop.addProperty("type", "array");
                JsonObject items = new JsonObject();
                items.addProperty("type", type.substring(0, type.length() - 2));
                prop.add("items", items);
            } else {
                prop.addProperty("type", type);
            }
            prop.addProperty("description", (String) props[i + 2]);
            p.add((String) props[i], prop);
            if ((Boolean) props[i + 3]) required.add((String) props[i]);
        }
        s.add("properties", p);
        s.add("required", required);
        return s;
    }

    private static final List<Tool> TOOLS = List.of(
            new Tool("forge_decks", "List the deck files in the Forge deck folder.",
                    deckListSchema()),
            new Tool("forge_connect", "Join a Forge network game that the user hosts. Sends the deck and marks the seat ready.",
                    schema("deck", "string", "Deck file name from forge_decks, or an absolute path.", true,
                            "host", "string", "Host address. Default: the Windows host of this WSL box.", false,
                            "port", "integer", "Host port. Default 36743.", false,
                            "name", "string", "Player name. Default Claude.", false)),
            new Tool("forge_wait", "Wait until Forge asks you something, then return new game events, chat, the board and the "
                    + "open DECISION. Priority on an empty stack is passed for you except at your stops (see forge_stops).",
                    schema("timeout_seconds", "integer", "How long to wait. Default 50.", false,
                            "with_state", "boolean", "Include the full board. Default true.", false)),
            new Tool("forge_act", "Answer the open decision. The DECISION text says which answers it accepts.",
                    schema("decision", "integer", "The decision number, from DECISION #n.", true,
                            "answer", "string", "For a prompt: 'ok', 'cancel', 'undo' (when cancel is Undo), 'card <id>', 'player <index>', or 'mana <W|U|B|R|G|C>' during payment, several joined by ';'. "
                                    + "For a dialog: indices like '0,2', 'yes'/'no', 'none', or 'i=n' pairs.", true)),
            new Tool("forge_state", "Return the full board: players, life, zones, stack, combat.", schema()),
            new Tool("forge_card", "Return the full rules text of visible cards.",
                    schema("ids", "integer[]", "Card ids from the board.", true)),
            new Tool("forge_stops", "Set the phases where you want priority on an empty stack. Phases: " + PHASES + ".",
                    schema("my_turn", "string[]", "Stops on your own turn. Default MAIN1, MAIN2.", false,
                            "opponent_turn", "string[]", "Stops on opponents' turns. Default none.", false,
                            "pass_on_own_stack", "boolean", "Pass by yourself when only your own spells are on the stack. Default true.", false,
                            "pass_on_abilities", "boolean", "Pass by yourself when the stack holds only abilities (triggers, activations), no spells. Default false.", false)),
            new Tool("forge_chat", "Send a chat message to the players.",
                    schema("message", "string", "The text.", true)),
            new Tool("forge_game", "Game control: concede, next_game, quit, disconnect.",
                    schema("action", "string", "One of concede, next_game, quit, disconnect.", true)),
            new Tool("forge_read_deck", "Read a saved or built-in deck, its section counts and current revision.",
                    strictSchema(schema("deck_id", "string", "Deck ID from forge_decks.", true)), true),
            new Tool("forge_search_cards", "Search installed card names and printings with their rules and color identity.",
                    pageSchema(schema("query", "string", "Case-insensitive card name. An exact name lists printings.", true),
                            Decks.DEFAULT_SEARCH_LIMIT, 50), true),
            new Tool("forge_preview_commander_deck", "Preview and validate a new, cloned or edited Commander deck without saving it.",
                    deckChangeSchema(), true),
            new Tool("forge_save_commander_deck", "Validate and save a Commander deck. Updates require the current revision.",
                    deckChangeSchema(), false),
            new Tool("forge_replays", "List recorded, imported and configured shared replays.",
                    pageSchema(schema("query", "string", "Filter match title or filename.", false), 20, 100), true),
            new Tool("forge_replay_overview", "Decode a recording and return its winner, elapsed time, turns and coverage.",
                    strictSchema(schema("replay_id", "string", "Replay ID from forge_replays.", true)), true),
            new Tool("forge_read_replay", "Read a page of recorded events and board snapshots, optionally for one global turn.",
                    replayReadSchema(), true),
            new Tool("forge_watch_sessions", "Find local solo games available for passive observation, without joining or controlling them.",
                    strictSchema(schema()), true),
            new Tool("forge_watch", "Read a local solo game's human-visible snapshot and independent event cursor. Never answers prompts or passes priority.",
                    watchSchema(), true));

    private JsonObject toolList() {
        JsonArray arr = new JsonArray();
        for (Tool t : TOOLS) {
            JsonObject o = new JsonObject();
            o.addProperty("name", t.name());
            o.addProperty("description", t.description());
            o.add("inputSchema", t.schema());
            if (t.readOnly() != null) {
                JsonObject annotations = new JsonObject();
                annotations.addProperty("readOnlyHint", t.readOnly());
                annotations.addProperty("destructiveHint", !t.readOnly());
                annotations.addProperty("openWorldHint", false);
                o.add("annotations", annotations);
            }
            arr.add(o);
        }
        JsonObject r = new JsonObject();
        r.add("tools", arr);
        return r;
    }

    private JsonObject callTool(JsonObject params) {
        String name = params.get("name").getAsString();
        JsonObject a = params.has("arguments") ? params.getAsJsonObject("arguments") : new JsonObject();
        String text;
        JsonObject structured = null;
        boolean isError = false;
        try {
            Tool definition = TOOLS.stream().filter(t -> t.name().equals(name)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Unknown tool " + name));
            boolean expandedDecks = name.equals("forge_decks")
                    && (a.has("scope") || a.has("query") || a.has("offset") || a.has("limit"));
            JsonObject inputSchema = definition.schema();
            if (inputSchema.has("additionalProperties")) {
                validate(inputSchema, a, "arguments");
            }

            structured = switch (name) {
                case "forge_decks" -> expandedDecks ? Decks.list(a) : null;
                case "forge_read_deck" -> Decks.read(a);
                case "forge_search_cards" -> Decks.search(a);
                case "forge_preview_commander_deck" -> CommanderDecks.preview(a);
                case "forge_save_commander_deck" -> CommanderDecks.save(a);
                case "forge_replays" -> Replays.list(a);
                case "forge_replay_overview" -> Replays.overview(a);
                case "forge_read_replay" -> Replays.read(a);
                case "forge_watch_sessions" -> LiveObserver.configured().sessions();
                case "forge_watch" -> LiveObserver.configured().watch(a);
                default -> null;
            };
            text = structured != null ? GSON.toJson(structured) : switch (name) {
                case "forge_decks" -> Session.listDecks(str(a, "format", "commander"));
                case "forge_connect" -> session.connect(str(a, "host", System.getenv().getOrDefault("FORGE_HOST", "localhost")), num(a, "port", 36743),
                        str(a, "name", "Claude"), str(a, "deck", null));
                case "forge_wait" -> session.waitForDecision(Math.max(0, Math.min(50, num(a, "timeout_seconds", 50))) * 1000L, bool(a, "with_state", true));
                case "forge_act" -> session.act(num(a, "decision", -1), str(a, "answer", ""));
                case "forge_state" -> session.state();
                case "forge_card" -> session.cards(ints(a, "ids"));
                case "forge_stops" -> session.stops(strs(a, "my_turn"), strs(a, "opponent_turn"),
                        a.has("pass_on_own_stack") ? a.get("pass_on_own_stack").getAsBoolean() : null,
                        a.has("pass_on_abilities") ? a.get("pass_on_abilities").getAsBoolean() : null);
                case "forge_chat" -> session.chat(str(a, "message", ""));
                case "forge_game" -> session.game(str(a, "action", ""));
                default -> throw new IllegalArgumentException("Unknown tool " + name);
            };
        } catch (Exception e) {
            Log.info(name + " failed: " + e);
            text = "Error: " + (e.getMessage() != null ? e.getMessage() : e.toString());
            isError = true;
        }
        JsonObject r = new JsonObject();
        JsonArray content = new JsonArray();
        JsonObject c = new JsonObject();
        c.addProperty("type", "text");
        c.addProperty("text", text);
        content.add(c);
        r.add("content", content);
        if (structured != null && !isError) r.add("structuredContent", structured);
        r.addProperty("isError", isError);
        return r;
    }

    private static JsonObject strictSchema(JsonObject schema) {
        schema.addProperty("additionalProperties", false);
        for (var entry : schema.getAsJsonObject("properties").entrySet()) {
            JsonObject prop = entry.getValue().getAsJsonObject();
            if ("string".equals(prop.get("type").getAsString())) {
                prop.addProperty("minLength", 1);
                prop.addProperty("maxLength", 1024);
            }
        }
        return schema;
    }

    private static JsonObject boundedInteger(long minimum, long maximum, String description) {
        JsonObject prop = new JsonObject();
        prop.addProperty("type", "integer");
        prop.addProperty("description", description);
        prop.addProperty("minimum", minimum);
        prop.addProperty("maximum", maximum);
        return prop;
    }

    private static JsonObject choices(String description, String... values) {
        JsonObject prop = new JsonObject();
        prop.addProperty("type", "string");
        prop.addProperty("description", description);
        JsonArray valuesJson = new JsonArray();
        for (String value : values) valuesJson.add(value);
        prop.add("enum", valuesJson);
        return prop;
    }

    private static JsonObject pageSchema(JsonObject schema, int defaultLimit, int maximum) {
        JsonObject props = schema.getAsJsonObject("properties");
        props.add("offset", boundedInteger(0, 1_000_000, "Zero-based offset, default 0."));
        props.add("limit", boundedInteger(1, maximum, "Page size, default " + defaultLimit + "."));
        return strictSchema(schema);
    }

    private static JsonObject deckListSchema() {
        JsonObject schema = schema("format", "string", "Deck sub-folder: commander (default) or constructed.", false,
                "query", "string", "Filter filenames; enables structured discovery.", false);
        schema.getAsJsonObject("properties").add("scope", choices("Collection, default my.", "my", "precon", "all"));
        return pageSchema(schema, 30, 100);
    }

    private static JsonObject deckChangeSchema() {
        JsonObject card = strictSchema(schema("section", "string", "Deck section.", true,
                "name", "string", "Exact card name; append + for foil.", true,
                "printing", "string", "Optional Forge printing suffix, such as WHO|[4].", false));
        card.getAsJsonObject("properties").add("section", choices("Deck section.", "Commander", "Main", "Sideboard"));
        card.getAsJsonObject("properties").add("quantity", boundedInteger(1, 250, "Number of copies."));
        card.getAsJsonArray("required").add("quantity");
        JsonObject edit = card.deepCopy();
        edit.getAsJsonObject("properties").add("action", choices("Ordered deck edit.", "add", "remove"));
        edit.getAsJsonArray("required").add("action");
        JsonObject schema = strictSchema(schema("mode", "string", "Create, clone or update.", true,
                "name", "string", "New deck filename without .dck.", false,
                "deck_id", "string", "Existing source deck ID.", false,
                "revision", "string", "Current revision required when saving an update.", false));
        JsonObject props = schema.getAsJsonObject("properties");
        props.add("mode", choices("Operation.", "create", "clone", "update"));
        for (String field : List.of("cards", "edits")) {
            JsonObject array = new JsonObject();
            array.addProperty("type", "array");
            array.addProperty("minItems", field.equals("cards") ? 1 : 0);
            array.addProperty("maxItems", 250);
            array.add("items", field.equals("cards") ? card : edit);
            props.add(field, array);
        }
        return schema;
    }

    private static JsonObject replayReadSchema() {
        JsonObject schema = pageSchema(schema("replay_id", "string", "Replay ID from forge_replays.", true), 40, 100);
        schema.getAsJsonObject("properties").add("turn", boundedInteger(0, 100_000, "Global turn; 0 selects opening events."));
        return schema;
    }

    private static JsonObject watchSchema() {
        JsonObject result = strictSchema(schema("session_id", "string", "Session UUID from forge_watch_sessions.", true));
        JsonObject properties = result.getAsJsonObject("properties");
        properties.add("after_seq", boundedInteger(0, Long.MAX_VALUE,
                "Last delivered observation sequence; omit for the latest snapshot only."));
        properties.add("limit", boundedInteger(1, 100, "Maximum event records. Default 40."));
        properties.add("timeout_seconds", boundedInteger(0, 20, "Wait at the cursor head, up to 20 seconds. Default 0."));
        return result;
    }

    private static void validate(JsonObject schema, JsonElement value, String path) {
        String type = schema.get("type").getAsString();
        boolean valid = switch (type) {
            case "object" -> value.isJsonObject();
            case "array" -> value.isJsonArray();
            case "string" -> value.isJsonPrimitive() && value.getAsJsonPrimitive().isString();
            case "integer" -> value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()
                    && value.getAsBigDecimal().stripTrailingZeros().scale() <= 0;
            case "boolean" -> value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean();
            default -> false;
        };
        if (!valid) throw new IllegalArgumentException(path + " must be " + type + ".");
        if (schema.has("enum")) {
            boolean match = false;
            for (JsonElement option : schema.getAsJsonArray("enum")) match |= option.equals(value);
            if (!match) throw new IllegalArgumentException(path + " is not a supported value.");
        }
        if (type.equals("object")) {
            JsonObject object = value.getAsJsonObject();
            JsonObject properties = schema.getAsJsonObject("properties");
            for (JsonElement required : schema.getAsJsonArray("required")) {
                if (!object.has(required.getAsString())) throw new IllegalArgumentException(path + "." + required.getAsString() + " is required.");
            }
            for (var entry : object.entrySet()) {
                if (!properties.has(entry.getKey())) throw new IllegalArgumentException("Unknown field " + path + "." + entry.getKey() + ".");
                validate(properties.getAsJsonObject(entry.getKey()), entry.getValue(), path + "." + entry.getKey());
            }
        } else if (type.equals("array")) {
            JsonArray array = value.getAsJsonArray();
            if ((schema.has("minItems") && array.size() < schema.get("minItems").getAsInt())
                    || (schema.has("maxItems") && array.size() > schema.get("maxItems").getAsInt())) {
                throw new IllegalArgumentException(path + " has an invalid number of items.");
            }
            for (int index = 0; index < array.size(); index++) validate(schema.getAsJsonObject("items"), array.get(index), path + "[" + index + "]");
        } else if (type.equals("string")) {
            int length = value.getAsString().length();
            if ((schema.has("minLength") && length < schema.get("minLength").getAsInt())
                    || (schema.has("maxLength") && length > schema.get("maxLength").getAsInt())) {
                throw new IllegalArgumentException(path + " has an invalid length.");
            }
        } else if (type.equals("integer")) {
            var number = value.getAsBigDecimal();
            if ((schema.has("minimum") && number.compareTo(schema.get("minimum").getAsBigDecimal()) < 0)
                    || (schema.has("maximum") && number.compareTo(schema.get("maximum").getAsBigDecimal()) > 0)) {
                throw new IllegalArgumentException(path + " is outside the supported range.");
            }
        }
    }

    private static String str(JsonObject a, String k, String def) {
        if (a.has(k) && !a.get(k).isJsonNull()) return a.get(k).getAsString();
        if (def == null) throw new IllegalArgumentException("Missing argument '" + k + "'.");
        return def;
    }

    private static int num(JsonObject a, String k, int def) {
        return a.has(k) && !a.get(k).isJsonNull() ? a.get(k).getAsInt() : def;
    }

    private static boolean bool(JsonObject a, String k, boolean def) {
        return a.has(k) && !a.get(k).isJsonNull() ? a.get(k).getAsBoolean() : def;
    }

    private static List<Integer> ints(JsonObject a, String k) {
        List<Integer> out = new ArrayList<>();
        if (a.has(k)) for (JsonElement e : a.getAsJsonArray(k)) out.add(e.getAsInt());
        return out;
    }

    private static List<String> strs(JsonObject a, String k) {
        if (!a.has(k) || a.get(k).isJsonNull()) return null;
        List<String> out = new ArrayList<>();
        for (JsonElement e : a.getAsJsonArray(k)) out.add(e.getAsString());
        return out;
    }
}
