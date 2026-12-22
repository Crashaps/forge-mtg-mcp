package mtgmcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;


/** Commander preparation and validated saves, independent of any connected player's deck. */
final class CommanderDecks {
    private static final Pattern RESERVED = Pattern.compile(
            "^(CON|PRN|AUX|NUL|CONIN\\$|CONOUT\\$|COM[1-9Ãƒâ€šÃ‚Â¹Ãƒâ€šÃ‚Â²Ãƒâ€šÃ‚Â³]|LPT[1-9Ãƒâ€šÃ‚Â¹Ãƒâ€šÃ‚Â²Ãƒâ€šÃ‚Â³])(?:\\.|$)", Pattern.CASE_INSENSITIVE);
    private record Draft(JsonObject result, Path path, byte[] original, byte[] candidate) { }

    static JsonObject preview(JsonObject args) throws Exception {
        return prepare(args).result();
    }

    static synchronized JsonObject save(JsonObject args) throws Exception {
        if (Decks.string(args, "mode", "").equals("update") && !args.has("revision")) {
            throw new IllegalArgumentException("Update requires the current revision returned by forge_read_deck or preview.");
        }
        Draft draft = prepare(args);
        if (!draft.result().get("valid").getAsBoolean()) {
            throw new IllegalArgumentException("Commander deck validation failed:\n" + issuesText(draft.result().getAsJsonArray("issues")));
        }
        Path root = commanderRoot();
        Path work = ForgeRuntime.data().resolve(".forge-mcp").toAbsolutePath().normalize();
        checkRegularPath(work);
        Files.createDirectories(work);
        Path backup = null;
        try (FileChannel channel = FileChannel.open(work.resolve("commander.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock lock = acquireLock(channel)) {
            checkDestination(draft.path());
            Files.createDirectories(root);
            checkDestination(draft.path());
            boolean update = Decks.string(args, "mode", "").equals("update");
            if (update) {
                requireOriginal(draft);
                Path backups = work.resolve("deck-backups");
                checkRegularPath(backups);
                Files.createDirectories(backups);
                backup = backups.resolve(draft.path().getFileName() + "-" + Decks.revision(draft.original()).substring(0, 12)
                        + "-" + UUID.randomUUID() + ".dck");
                writeNew(backup, draft.original());
            } else if (Files.exists(draft.path())) {
                throw new IllegalArgumentException("A deck with that filename already exists in My Decks.");
            }
            Path stage = root.resolve(".forge-save-" + UUID.randomUUID() + ".tmp");
            try {
                writeNew(stage, draft.candidate());
                if (update) {
                    checkDestination(draft.path());
                    requireOriginal(draft);
                    Files.move(stage, draft.path(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } else {
                    // Creating the final link is an atomic no-clobber operation, including on Unix.
                    Files.createLink(draft.path(), stage);
                }
            } finally {
                Files.deleteIfExists(stage);
            }
        }
        JsonObject result = draft.result();
        result.addProperty("revision", Decks.revision(draft.candidate()));
        result.addProperty("lobby_deck", result.get("deck_id").getAsString());
        if (backup != null) result.addProperty("backup_path", backup.toString());
        return result;
    }

    private static String issuesText(JsonArray issues) {
        var result = new StringBuilder();
        for (JsonElement issue : issues) {
            if (!result.isEmpty()) result.append('\n');
            result.append(issue.getAsString());
        }
        return result.toString();
    }

    private static FileLock acquireLock(FileChannel channel) throws IOException, InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (true) {
            try {
                FileLock lock = channel.tryLock();
                if (lock != null) return lock;
            } catch (OverlappingFileLockException busy) {
                // Another save in this JVM owns the same operating-system lock.
            }
            if (System.nanoTime() >= deadline) {
                throw new IllegalArgumentException("Another Commander deck save is in progress. Retry the save.");
            }
            Thread.sleep(50);
        }
    }

    private static void writeNew(Path path, byte[] bytes) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) channel.write(buffer);
            channel.force(true);
        }
    }

    private static void requireOriginal(Draft draft) throws IOException {
        if (!Files.isRegularFile(draft.path()) || !Arrays.equals(Decks.readBytes(draft.path()), draft.original())) {
            throw new IllegalArgumentException("Deck revision changed. Read the current deck and retry your edits.");
        }
    }

    private static Path commanderRoot() {
        return ForgeRuntime.decks().resolve("commander").toAbsolutePath().normalize();
    }

    private static void checkRegularPath(Path path) throws IOException {
        Path absolute = path.toAbsolutePath().normalize();
        Path existing = absolute;
        while (existing != null && !Files.exists(existing, java.nio.file.LinkOption.NOFOLLOW_LINKS)) existing = existing.getParent();
        if (existing == null || !existing.toRealPath().equals(existing)) {
            throw new IllegalArgumentException("The save destination must use regular folders within the configured data directory.");
        }
    }

    private static void checkDestination(Path path) throws IOException {
        Path root = commanderRoot();
        if (!path.getParent().equals(root) || !path.equals(path.toAbsolutePath().normalize())) {
            throw new IllegalArgumentException("The save destination must be a regular file within My Decks/Commander.");
        }
        checkRegularPath(root);
        checkRegularPath(path);
        if (Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(path)) {
            throw new IllegalArgumentException("The save destination is not a regular deck file.");
        }
    }

    private static String validateName(String name) {
        if (name == null || name.isEmpty() || !name.equals(name.strip()) || name.length() > 100
                || name.endsWith(".") || Pattern.compile("[<>:\"/\\\\|?*\\x00-\\x1f]").matcher(name).find()
                || RESERVED.matcher(name).find() || name.toLowerCase(Locale.ROOT).endsWith(".dck")) {
            throw new IllegalArgumentException("Use a deck name of 1 to 100 characters valid as a Windows filename, without .dck.");
        }
        return name;
    }

    private static Draft prepare(JsonObject args) throws Exception {
        String mode = Decks.string(args, "mode", "");
        String id = Decks.string(args, "deck_id", null);
        String name = Decks.string(args, "name", null);
        String revision = Decks.string(args, "revision", null);
        JsonArray cards = args.has("cards") ? args.getAsJsonArray("cards") : null;
        JsonArray edits = args.has("edits") ? args.getAsJsonArray("edits") : null;
        Path path;
        byte[] original = null;
        DeckDocument document;
        JsonArray changes = new JsonArray();
        if (mode.equals("create")) {
            if (cards == null || id != null || edits != null || revision != null) {
                throw new IllegalArgumentException("Create requires a new name and cards.");
            }
            name = validateName(name);
            path = commanderRoot().resolve(name + ".dck");
            document = new DeckDocument(("[metadata]\nName=" + name + "\n[Commander]\n[Main]\n").getBytes(StandardCharsets.UTF_8));
            for (JsonElement element : cards) {
                JsonObject row = element.getAsJsonObject().deepCopy();
                row.addProperty("action", "add");
                changes.add(row);
            }
        } else if (mode.equals("clone") || mode.equals("update")) {
            if (id == null || cards != null || !(id.startsWith("commander/") || id.startsWith("precon/"))) {
                throw new IllegalArgumentException("Clone and update require a Commander deck ID and use edits, not cards.");
            }
            if (mode.equals("update") && (!id.startsWith("commander/") || name != null || edits == null || edits.isEmpty())) {
                throw new IllegalArgumentException("Update requires a My Decks Commander ID and at least one edit.");
            }
            if (mode.equals("clone") && revision != null) {
                throw new IllegalArgumentException("Clone takes a source deck ID and a new name.");
            }
            Path source = Decks.locate(id);
            path = mode.equals("update") ? source : commanderRoot().resolve(validateName(name) + ".dck");
            original = Decks.readBytes(source);
            document = new DeckDocument(original);
            if (mode.equals("clone")) document.setName(name);
            if (edits != null) changes = edits;
        } else {
            throw new IllegalArgumentException("Choose create, clone, or update.");
        }
        checkDestination(path);
        String sourceRevision = original == null ? null : Decks.revision(original);
        if (mode.equals("update") && revision != null && !revision.equals(sourceRevision)) {
            throw new IllegalArgumentException("Deck revision changed. Read the current deck and retry your edits.");
        }
        List<DeckDocument.Entry> before = document.entries();
        JsonArray issues = new JsonArray();
        if (!changes.isEmpty()) {
            JsonArray requests = new JsonArray();
            for (JsonElement element : changes) {
                JsonObject row = element.getAsJsonObject();
                JsonObject request = new JsonObject();
                request.add("name", row.get("name"));
                if (row.has("printing")) request.add("printing", row.get("printing"));
                requests.add(request);
            }
            JsonObject resolved = Decks.resolve(requests);
            resolved.getAsJsonArray("issues").forEach(issues::add);
            if (issues.isEmpty()) applyChanges(document, changes, resolved.getAsJsonArray("cards"), issues);
        }
        byte[] candidate = document.encode();
        if (candidate.length > Decks.MAX_DECK_BYTES) {
            throw new IllegalArgumentException("Deck exceeds the 256 KiB write limit.");
        }
        JsonObject validation = new JsonObject();
        if (issues.isEmpty()) {
            Path stage = Files.createTempFile(ForgeRuntime.profile(), "commander-preview-", ".dck");
            try {
                Files.write(stage, candidate);
                validation = Decks.validate(stage);
            } finally {
                Files.deleteIfExists(stage);
            }
            validation.getAsJsonArray("issues").forEach(issues::add);
            if (!normalizedCounts(document.counts()).equals(normalizedCounts(validation.getAsJsonObject("section_card_counts")))) {
                issues.add("The installed Forge reader loaded different section counts from the proposed deck.");
            }
        }
        if (!mode.equals("update") && Files.exists(path)) issues.add("A deck with that filename already exists in My Decks.");
        JsonObject result = new JsonObject();
        result.addProperty("mode", mode);
        result.addProperty("deck_id", "commander/" + path.getFileName());
        result.add("revision", sourceRevision == null ? JsonNull.INSTANCE : new JsonPrimitive(sourceRevision));
        result.addProperty("valid", issues.isEmpty());
        result.add("issues", issues);
        result.add("section_card_counts", document.counts());
        result.add("commanders", validation.has("commanders") ? validation.get("commanders") : new JsonArray());
        result.add("color_identity", validation.has("color_identity") ? validation.get("color_identity") : new JsonArray());
        result.add("cards", document.rows());
        result.add("diff", DeckDocument.diff(before, document.entries()));
        return new Draft(result, path, original, candidate);
    }

    private static JsonObject normalizedCounts(JsonObject counts) {
        JsonObject result = new JsonObject();
        for (var entry : counts.entrySet()) {
            if (forge.deck.DeckSection.smartValueOf(entry.getKey()) != null && entry.getValue().getAsInt() != 0) {
                result.add(entry.getKey().toLowerCase(Locale.ROOT), entry.getValue());
            }
        }
        return result;
    }

    private static void applyChanges(DeckDocument document, JsonArray changes, JsonArray resolved, JsonArray issues) throws Exception {
        if (changes.size() != resolved.size()) throw new IllegalStateException("Forge did not resolve every requested card.");
        for (int index = 0; index < changes.size(); index++) {
            JsonObject row = changes.get(index).getAsJsonObject();
            JsonObject card = resolved.get(index).getAsJsonObject();
            String action = row.get("action").getAsString();
            String section = row.get("section").getAsString();
            if (!Set.of("Commander", "Main", "Sideboard").contains(section) || !Set.of("add", "remove").contains(action)) {
                throw new IllegalArgumentException("Choose a valid edit action and deck section.");
            }
            int quantity = row.get("quantity").getAsInt();
            if (quantity < 1 || quantity > 250) throw new IllegalArgumentException("Card quantity must be between 1 and 250.");
            String name = card.get("name").getAsString();
            String printing = action.equals("add") || row.has("printing") ? card.get("printing").getAsString() : null;
            Set<String> aliases = new HashSet<>();
            aliases.add(printing);
            if (action.equals("remove") && row.has("printing")) {
                aliases.clear();
                String baseName = name.endsWith("+") ? name.substring(0, name.length() - 1) : name;
                var candidates = document.entries().stream()
                        .filter(entry -> entry.section().equalsIgnoreCase(section) && entry.name().equalsIgnoreCase(baseName)).toList();
                JsonArray originals = new JsonArray();
                for (DeckDocument.Entry entry : candidates) {
                    JsonObject original = new JsonObject();
                    original.addProperty("name", entry.name() + (entry.foil() ? "+" : ""));
                    if (entry.printing() != null) original.addProperty("printing", entry.printing());
                    originals.add(original);
                }
                JsonObject originalCards = Decks.resolve(originals);
                if (!originalCards.getAsJsonArray("issues").isEmpty()) {
                    originalCards.getAsJsonArray("issues").forEach(issues::add);
                    return;
                }
                for (int original = 0; original < candidates.size(); original++) {
                    JsonObject found = originalCards.getAsJsonArray("cards").get(original).getAsJsonObject();
                    if (found.get("name").getAsString().equals(name) && found.get("printing").getAsString().equals(printing)) {
                        aliases.add(candidates.get(original).printing());
                    }
                }
            }
            document.edit(action, section, name, quantity, printing, aliases);
        }
    }
}
