package mtgmcp;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import forge.StaticData;
import forge.card.CardDb;
import forge.card.CardEdition;
import forge.card.MagicColor;
import forge.deck.Deck;
import forge.deck.DeckFormat;
import forge.deck.DeckSection;
import forge.deck.io.DeckSerializer;
import forge.game.GameFormat;
import forge.item.IPaperCard;
import forge.item.PaperCard;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Installed decks and catalog access share the main process's initialized Forge runtime. */
final class Decks {
    static final int MAX_DECK_BYTES = 256 * 1024;
    static final int DEFAULT_SEARCH_LIMIT = 25;
    private static final Gson JSON = new Gson();
    private static Catalog catalog;
    private static final Object CATALOG_LOCK = new Object();

    private static Catalog catalog() throws Exception {
        ForgeRuntime.initForge();
        if (catalog == null) catalog = new Catalog();
        return catalog;
    }

    static JsonObject search(JsonObject args) throws Exception {
        synchronized (CATALOG_LOCK) {
            JsonObject result = JSON.toJsonTree(catalog().search(args)).getAsJsonObject();
            int offset = number(args, "offset", 0);
            int count = result.getAsJsonArray("items").size();
            result.add("next_offset", offset + count < result.get("total").getAsInt()
                    ? JSON.toJsonTree(offset + count) : JsonNull.INSTANCE);
            return result;
        }
    }

    static JsonObject resolve(JsonArray rows) throws Exception {
        synchronized (CATALOG_LOCK) {
            return JSON.toJsonTree(catalog().resolve(rows)).getAsJsonObject();
        }
    }

    static JsonObject validate(Path candidate) throws Exception {
        synchronized (CATALOG_LOCK) {
            return JSON.toJsonTree(catalog().validate(candidate)).getAsJsonObject();
        }
    }

    static JsonObject list(JsonObject args) throws Exception {
        String scope = string(args, "scope", "my");
        String query = string(args, "query", "").toLowerCase(Locale.ROOT);
        String format = string(args, "format", "");
        var formats = new TreeSet<String>();
        var entries = new ArrayList<JsonObject>();
        for (var item : paths(scope).entrySet()) {
            String id = item.getKey();
            String collection = id.startsWith("precon/") ? "precon" : "my";
            String kind = collection.equals("precon") ? "commander" : id.substring(0, id.indexOf('/'));
            formats.add(kind);
            if (!format.isEmpty() && !format.equalsIgnoreCase(kind)) continue;
            if (!item.getValue().getFileName().toString().toLowerCase(Locale.ROOT).contains(query)) continue;
            JsonObject row = new JsonObject();
            row.addProperty("deck_id", id);
            row.addProperty("format", kind);
            row.addProperty("filename", item.getValue().getFileName().toString());
            if (!scope.equals("my")) row.addProperty("source", collection);
            entries.add(row);
        }
        JsonObject result = page(entries, number(args, "offset", 0), number(args, "limit", 30));
        result.add("formats", JSON.toJsonTree(formats));
        return result;
    }

    static JsonObject read(JsonObject args) throws Exception {
        String id = args.get("deck_id").getAsString();
        Path path = locate(id);
        byte[] raw = readBytes(path);
        DeckDocument document = new DeckDocument(raw);
        JsonObject result = new JsonObject();
        result.addProperty("deck_id", id);
        result.addProperty("deck_text", document.text().replace("\r\n", "\n").replace('\r', '\n'));
        result.addProperty("revision", revision(raw));
        result.add("section_card_counts", document.counts());
        result.addProperty("lobby_deck", id.startsWith("precon/") ? path.toString() : id);
        return result;
    }

    /** Resolve a parser view while preserving the user's original text and private sections. */
    static Deck loadDeck(Path path) throws Exception {
        synchronized (CATALOG_LOCK) {
            ForgeRuntime.initForge();
            DeckDocument document = new DeckDocument(readBytes(path));
            var canonical = new LinkedHashMap<Integer, String>();
            for (DeckDocument.Entry entry : document.entries()) {
                if (DeckSection.smartValueOf(entry.section()) == null) continue;
                PaperCard card = catalog().resolveCard(entry.name() + (entry.foil() ? "+" : ""),
                        entry.printing() == null ? "" : entry.printing());
                canonical.put(entry.index(), entry.quantity() + " " + CardDb.CardRequest.compose(card));
            }
            var parserText = new StringBuilder();
            boolean include = true;
            String[] lines = document.text().split("\\r\\n|\\r|\\n", -1);
            for (int index = 0; index < lines.length; index++) {
                String header = lines[index].strip();
                if (header.startsWith("[") && header.endsWith("]")) {
                    String section = header.substring(1, header.length() - 1);
                    include = section.equalsIgnoreCase("metadata") || DeckSection.smartValueOf(section) != null;
                }
                if (include) parserText.append(canonical.getOrDefault(index, lines[index])).append('\n');
            }
            // Mixed specified/unspecified editions make Forge redistribute basic-land art.
            // Give its parser fully resolved rows so explicit printings survive that normalization.
            Path parserCopy = Files.createTempFile(ForgeRuntime.profile(), "load-deck-", ".dck");
            try {
                Files.writeString(parserCopy, parserText, StandardCharsets.UTF_8);
                return DeckSerializer.fromFile(parserCopy.toFile());
            } finally {
                Files.deleteIfExists(parserCopy);
            }
        }
    }

    static Path locate(String id) throws IOException {
        Path path = paths("all").get(id);
        if (path == null || !Files.isRegularFile(path)) {
            throw new IllegalArgumentException("Unknown deck ID. Use forge_decks with scope to get a current ID.");
        }
        return path;
    }

    private static Map<String, Path> paths(String scope) throws IOException {
        if (!Set.of("my", "precon", "all").contains(scope)) {
            throw new IllegalArgumentException("Choose deck scope my, precon or all.");
        }
        Map<String, Path> result = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        if (!scope.equals("precon")) {
            Path root = ForgeRuntime.decks().toAbsolutePath().normalize();
            if (Files.isDirectory(root)) {
                Path realRoot = root.toRealPath();
                try (Stream<Path> files = Files.walk(root, 2)) {
                    for (Path path : files.filter(Files::isRegularFile).toList()) {
                        if (!path.getFileName().toString().endsWith(".dck") || root.relativize(path).getNameCount() != 2) continue;
                        if (!path.toRealPath().startsWith(realRoot)) continue;
                        result.put(root.relativize(path).toString().replace('\\', '/'), path);
                    }
                }
            }
        }
        if (!scope.equals("my")) {
            Path root = ForgeRuntime.install().resolve("res/quest/commanderprecons").toAbsolutePath().normalize();
            if (Files.isDirectory(root)) {
                Path realRoot = root.toRealPath();
                try (DirectoryStream<Path> files = Files.newDirectoryStream(root, "*.dck")) {
                    for (Path path : files) {
                        if (Files.isRegularFile(path) && path.toRealPath().startsWith(realRoot)) {
                            result.put("precon/" + path.getFileName(), path);
                        }
                    }
                }
            }
        }
        return result;
    }

    static byte[] readBytes(Path path) throws IOException {
        try (var input = Files.newInputStream(path)) {
            byte[] bytes = input.readNBytes(MAX_DECK_BYTES + 1);
            if (bytes.length > MAX_DECK_BYTES) throw new IllegalArgumentException("Deck exceeds the 256 KiB read limit.");
            return bytes;
        }
    }

    static String revision(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static JsonObject page(List<? extends JsonElement> entries, int offset, int limit) {
        if (offset < 0 || limit < 1 || limit > 100) throw new IllegalArgumentException("Invalid page offset or limit.");
        int end = (int) Math.min(entries.size(), (long) offset + limit);
        JsonArray items = new JsonArray();
        for (int index = Math.min(offset, entries.size()); index < end; index++) items.add(entries.get(index));
        JsonObject result = new JsonObject();
        result.add("items", items);
        result.addProperty("total", entries.size());
        result.add("next_offset", end < entries.size() ? JSON.toJsonTree(end) : JsonNull.INSTANCE);
        return result;
    }

    static String string(JsonObject args, String key, String fallback) {
        return args.has(key) && !args.get(key).isJsonNull() ? args.get(key).getAsString() : fallback;
    }

    static int number(JsonObject args, String key, int fallback) {
        return args.has(key) ? args.get(key).getAsInt() : fallback;
    }

    private static final class Catalog {
        private static final Pattern DECK_ROW = Pattern.compile("([1-9][0-9]*)\\s+(.+)");
        private static final Comparator<PaperCard> PRINT_ORDER = Comparator
                .comparing(PaperCard::getName, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(PaperCard::getEdition)
                .thenComparing(PaperCard::getCollectorNumberSortingKey);

        private final StaticData data;
        private final CardDb cards;
        private final GameFormat commander;

        private Catalog() throws Exception {
            data = StaticData.instance();
            cards = data.getCommonCards();
            Path formats = Files.createDirectories(ForgeRuntime.profile().resolve("deck-formats"));
            commander = new GameFormat.Reader(ForgeRuntime.install().resolve("res/formats").toFile(), formats.toFile(), true)
                    .readAll().get("Commander");
            if (commander == null || commander.getBannedCardNames().isEmpty()) {
                throw new IllegalStateException("Installed Commander format and its banned-card list are unavailable.");
            }
        }

        private static List<String> colors(int bits) {
            return "WUBRG".chars().filter(letter -> (bits & MagicColor.fromName((char) letter)) != 0)
                    .mapToObj(letter -> Character.toString((char) letter)).toList();
        }

        private static String printing(PaperCard card) {
            String serialized = CardDb.CardRequest.compose(card);
            int separator = serialized.indexOf('|');
            return separator < 0 ? "" : serialized.substring(separator + 1);
        }

        private static String lower(String value) {
            return value.toLowerCase(Locale.ROOT);
        }

        private static Map<String, Object> cardInfo(PaperCard card) {
            return Map.of("name", CardDb.CardRequest.compose(card.getName(), card.isFoil()),
                    "printing", printing(card), "color_identity", colors(card.getRules().getColorIdentity().getColor()),
                    "mana_cost", card.getRules().getManaCost().toString(),
                    "type", card.getRules().getType().toString(), "rules_text", card.getRules().getOracleText());
        }

        private PaperCard resolveCard(String name, String requestedPrinting) {
            if (name.isBlank() || name.contains("|")) {
                throw new IllegalArgumentException("Supply a card name with its printing in a separate field.");
            }
            if (!requestedPrinting.isEmpty()) {
                String[] segments = requestedPrinting.split("\\|", -1);
                int position = 1;
                if (segments[0].isBlank()) {
                    throw new IllegalArgumentException("Unavailable printing for " + name + ": " + requestedPrinting);
                }
                if (position < segments.length && segments[position].matches("[0-9]{1,2}")) {
                    position++;
                }
                if (position < segments.length && segments[position].matches("\\[[^\\[\\]\\r\\n]+\\]")) {
                    position++;
                }
                if (position < segments.length && segments[position].startsWith("#") && !segments[position].equals("#")) {
                    position++;
                }
                if (position != segments.length) {
                    throw new IllegalArgumentException("Unavailable printing for " + name + ": " + requestedPrinting);
                }
            }
            String encoded = name + (requestedPrinting.isEmpty() ? "" : "|" + requestedPrinting);
            var request = CardDb.CardRequest.fromString(encoded);
            PaperCard card = cards.getCard(encoded);
            if (card == null) {
                card = data.getVariantCards().getCard(encoded);
            }
            if (card == null || card.getRules().isUnsupported()) {
                if (!requestedPrinting.isEmpty() && (cards.getRules(request.cardName, true) != null
                        || data.getVariantCards().getRules(request.cardName, true) != null)) {
                    throw new IllegalArgumentException("Unavailable printing for " + name + ": " + requestedPrinting);
                }
                throw new IllegalArgumentException("Unknown card: " + name);
            }
            if (!requestedPrinting.isEmpty()) {
                CardEdition edition = request.edition == null ? null : data.getCardEdition(request.edition);
                if (edition == null || !edition.getCode().equalsIgnoreCase(card.getEdition())
                        || (!IPaperCard.NO_COLLECTOR_NUMBER.equals(request.collectorNumber)
                            && !request.collectorNumber.equalsIgnoreCase(card.getCollectorNumber()))
                        || (request.artIndex != IPaperCard.NO_ART_INDEX && request.artIndex != card.getArtIndex())
                        || request.isFoil != card.isFoil()) {
                    throw new IllegalArgumentException("Unavailable printing for " + name + ": " + requestedPrinting);
                }
            }
            return card;
        }

        private Object search(JsonObject request) {
            String query = lower(request.get("query").getAsString().strip());
            int offset = request.has("offset") ? request.get("offset").getAsInt() : 0;
            int limit = number(request, "limit", DEFAULT_SEARCH_LIMIT);
            if (query.isEmpty()) {
                throw new IllegalArgumentException("Supply a card name.");
            }
            if (offset < 0 || limit < 1 || limit > 100) {
                throw new IllegalArgumentException("Search requires offset >= 0 and a limit of 1 to 100.");
            }
            PaperCard exact = cards.getCard(query);
            Collection<PaperCard> candidates;
            if (exact != null && !exact.getRules().isUnsupported()) {
                candidates = cards.getAllCards(exact.getRules());
            } else {
                data.ensureAllCardsLoaded();
                candidates = cards.getUniqueCards();
            }
            List<PaperCard> matches = candidates.stream()
                    .filter(card -> !card.getRules().isUnsupported())
                    .filter(card -> lower(card.getName()).contains(query)
                            || card.getAllSearchableNames().stream().anyMatch(name -> lower(name).contains(query)))
                    .sorted(Comparator.comparing((PaperCard card) -> !lower(card.getName()).startsWith(query))
                            .thenComparing(PRINT_ORDER))
                    .toList();
            return Map.of("total", matches.size(),
                    "items", matches.stream().skip(offset).limit(limit).map(Catalog::cardInfo).toList());
        }

        private Object resolve(JsonArray rows) {
            JsonArray resolved = new JsonArray();
            List<String> issues = new ArrayList<>();
            for (JsonElement element : rows) {
                JsonObject row = element.getAsJsonObject();
                try {
                    PaperCard card = resolveCard(row.get("name").getAsString(),
                            row.has("printing") ? row.get("printing").getAsString() : "");
                    resolved.add(JSON.toJsonTree(cardInfo(card)));
                } catch (IllegalArgumentException issue) {
                    issues.add(issue.getMessage());
                    resolved.add(JsonNull.INSTANCE);
                }
            }
            return Map.of("cards", resolved, "issues", issues);
        }

        private record Printing(String name, String edition, String collector, boolean foil) {
            Printing(PaperCard card) {
                this(card.getName(), card.getEdition(), card.getCollectorNumber(), card.isFoil());
            }
        }

        private Object validate(Path path) throws Exception {
            Map<DeckSection, Map<Printing, Integer>> specifiedPrints = new LinkedHashMap<>();
            Map<String, Integer> expectedCounts = new LinkedHashMap<>();
            var issues = new LinkedHashSet<String>();
            DeckSection section = null;
            for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                String row = line.replaceFirst("^\uFEFF", "").strip();
                if (row.startsWith("[") && row.endsWith("]")) {
                    section = DeckSection.smartValueOf(row.substring(1, row.length() - 1));
                } else if (section != null && !row.isEmpty() && !row.startsWith("#") && !row.startsWith(";")) {
                    var match = DECK_ROW.matcher(row);
                    if (!match.matches()) {
                        issues.add("Invalid row in [" + section + "]: " + row);
                        continue;
                    }
                    try {
                        int quantity = Integer.parseInt(match.group(1));
                        expectedCounts.merge(section.name(), quantity, Math::addExact);
                        String[] parts = match.group(2).split("\\|", 2);
                        String requestedPrinting = parts.length == 2 ? parts[1].strip() : "";
                        PaperCard card = resolveCard(parts[0].strip(), requestedPrinting);
                        if (!requestedPrinting.isEmpty()) {
                            specifiedPrints.computeIfAbsent(section, key -> new LinkedHashMap<>())
                                    .merge(new Printing(card), quantity, Math::addExact);
                        }
                    } catch (IllegalArgumentException | ArithmeticException issue) {
                        issues.add(issue.getMessage());
                    }
                }
            }
            if (!issues.isEmpty()) {
                return Map.of("issues", issues, "commanders", List.of(), "color_identity", List.of(),
                        "section_card_counts", expectedCounts);
            }

            Deck deck = Decks.loadDeck(path);
            if (deck == null) {
                throw new IllegalArgumentException("Forge could not read the staged deck.");
            }
            Map<String, Integer> counts = new LinkedHashMap<>();
            for (var entry : deck) {
                counts.put(entry.getKey().name(), entry.getValue().countAll());
                Map<Printing, Integer> requested = specifiedPrints.get(entry.getKey());
                if (requested != null) {
                    Map<Printing, Integer> actual = new LinkedHashMap<>();
                    entry.getValue().forEach(row -> actual.merge(new Printing(row.getKey()), row.getValue(), Integer::sum));
                    for (var row : requested.entrySet()) {
                        if (actual.getOrDefault(row.getKey(), 0) < row.getValue()) {
                            issues.add("Forge changed the requested printing in [" + entry.getKey() + "]: " + row.getKey());
                        }
                    }
                }
            }
            for (var entry : expectedCounts.entrySet()) {
                if (!entry.getValue().equals(counts.get(entry.getKey()))) {
                    issues.add("Forge loaded an unexpected card count in [" + entry.getKey() + "].");
                }
            }
            String structure = DeckFormat.Commander.getDeckConformanceProblem(deck);
            if (structure != null) {
                issues.add("Commander deck " + structure);
            }
            String formatProblem = commander.getDeckConformanceProblem(deck);
            if (formatProblem != null) {
                issues.add("Installed Commander format " + formatProblem);
            }
            var banned = commander.getBannedCardNames().stream()
                    .map(cards::getNormalizedName).map(Catalog::lower)
                    .collect(java.util.stream.Collectors.toSet());
            for (var entry : deck) {
                for (var row : entry.getValue()) {
                    String name = row.getKey().getName();
                    if (banned.contains(lower(cards.getNormalizedName(name)))) {
                        issues.add("Banned in Commander: " + name);
                    }
                }
            }
            int identity = 0;
            List<String> commanders = new ArrayList<>();
            for (PaperCard card : deck.getCommanders()) {
                commanders.add(card.getName());
                identity |= card.getRules().getColorIdentity().getColor();
            }
            return Map.of("issues", issues, "commanders", commanders, "color_identity", colors(identity),
                    "section_card_counts", counts);
        }

    }
}
