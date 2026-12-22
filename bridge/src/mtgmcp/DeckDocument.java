package mtgmcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;


/** Edits .dck rows while retaining original unedited text, printings and line endings. */
final class DeckDocument {
    private static final Pattern HEADER = Pattern.compile("^\\[([^\\]]+)]$");
    private static final Pattern CARD = Pattern.compile("(\\s*)(\\d+)(\\s+)([^\\r\\n]+?)(\\r\\n|\\r|\\n)?");
    private final boolean bom;
    private final String newline;
    private final List<String> lines = new ArrayList<>();

    record Entry(int index, String section, String name, int quantity, String printing, boolean foil) {
        JsonObject json() {
            JsonObject row = new JsonObject();
            row.addProperty("section", section);
            row.addProperty("name", name);
            row.addProperty("quantity", quantity);
            if (printing != null) row.addProperty("printing", printing);
            if (foil) row.addProperty("foil", true);
            return row;
        }
    }

    DeckDocument(byte[] raw) throws CharacterCodingException {
        String decoded = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw)).toString();
        bom = decoded.startsWith("\uFEFF");
        if (bom) decoded = decoded.substring(1);
        var endings = Pattern.compile("\\r\\n|\\r|\\n").matcher(decoded);
        newline = endings.find() ? endings.group() : "\n";
        var matcher = Pattern.compile("[^\\r\\n]*(?:\\r\\n|\\r|\\n)|[^\\r\\n]+$").matcher(decoded);
        while (matcher.find()) lines.add(matcher.group());
    }

    String text() { return String.join("", lines); }

    byte[] encode() {
        return ((bom ? "\uFEFF" : "") + text()).getBytes(StandardCharsets.UTF_8);
    }

    List<Entry> entries() {
        var entries = new ArrayList<Entry>();
        String section = null;
        for (int index = 0; index < lines.size(); index++) {
            var header = HEADER.matcher(lines.get(index).strip());
            if (header.matches()) {
                section = header.group(1);
                continue;
            }
            if (section == null || section.equalsIgnoreCase("metadata")) continue;
            var row = CARD.matcher(lines.get(index));
            if (!row.matches()) continue;
            String[] parts = row.group(4).strip().split("\\|", 2);
            String label = parts[0].strip();
            boolean foil = label.endsWith("+");
            entries.add(new Entry(index, section, foil ? label.substring(0, label.length() - 1).strip() : label,
                    Integer.parseInt(row.group(2)), parts.length == 2 ? parts[1] : null, foil));
        }
        return entries;
    }

    JsonArray rows() {
        JsonArray rows = new JsonArray();
        entries().forEach(entry -> rows.add(entry.json()));
        return rows;
    }

    JsonObject counts() {
        JsonObject result = new JsonObject();
        for (Entry entry : entries()) {
            int count = result.has(entry.section()) ? result.get(entry.section()).getAsInt() : 0;
            result.addProperty(entry.section(), Math.addExact(count, entry.quantity()));
        }
        return result;
    }

    void setName(String name) {
        int[] span = section("metadata");
        if (span == null) {
            lines.addAll(0, List.of("[metadata]" + newline, "Name=" + name + newline));
            return;
        }
        for (int index = span[0] + 1; index < span[1]; index++) {
            if (lines.get(index).matches("(?i)^\\s*Name\\s*=.*(?:\\r\\n|\\r|\\n)?$")) {
                lines.set(index, "Name=" + name + newline);
                return;
            }
        }
        insert(span[0] + 1, "Name=" + name);
    }

    private int[] section(String name) {
        int start = -1;
        for (int index = 0; index < lines.size(); index++) {
            var header = HEADER.matcher(lines.get(index).strip());
            if (!header.matches()) continue;
            if (start >= 0) return new int[]{start, index};
            if (header.group(1).equalsIgnoreCase(name)) start = index;
        }
        return start < 0 ? null : new int[]{start, lines.size()};
    }

    private void insert(int index, String text) {
        if (index > 0 && !lines.get(index - 1).endsWith("\n") && !lines.get(index - 1).endsWith("\r")) {
            lines.set(index - 1, lines.get(index - 1) + newline);
        }
        lines.add(index, text + newline);
    }

    private void changeQuantity(Entry entry, int quantity) {
        if (quantity == 0) {
            lines.remove(entry.index());
            return;
        }
        String line = lines.get(entry.index());
        var row = CARD.matcher(line);
        if (!row.matches()) throw new IllegalStateException("Deck row changed during preparation.");
        lines.set(entry.index(), line.substring(0, row.start(2)) + quantity + line.substring(row.end(2)));
    }

    void edit(String action, String section, String encodedName, int quantity, String printing, Set<String> aliases) {
        boolean foil = encodedName.endsWith("+");
        String name = foil ? encodedName.substring(0, encodedName.length() - 1) : encodedName;
        boolean matchFoil = foil || printing != null;
        var matches = entries().stream()
                .filter(entry -> entry.section().equalsIgnoreCase(section) && entry.name().equalsIgnoreCase(name))
                .filter(entry -> printing == null || aliases.contains(entry.printing()))
                .filter(entry -> !matchFoil || entry.foil() == foil).toList();
        if (action.equals("remove")) {
            if (matches.stream().mapToInt(Entry::quantity).sum() < quantity) {
                throw new IllegalArgumentException("Cannot remove " + quantity + " copies of " + name + " from [" + section + "].");
            }
            var replacements = new LinkedHashMap<Entry, Integer>();
            for (Entry entry : matches) {
                int removed = Math.min(quantity, entry.quantity());
                replacements.put(entry, entry.quantity() - removed);
                quantity -= removed;
                if (quantity == 0) break;
            }
            var affected = new ArrayList<>(replacements.keySet());
            affected.sort(Comparator.comparingInt(Entry::index).reversed());
            affected.forEach(entry -> changeQuantity(entry, replacements.get(entry)));
            return;
        }
        for (Entry entry : matches) {
            if (entry.foil() == foil && Objects.equals(entry.printing(), printing)) {
                changeQuantity(entry, Math.addExact(entry.quantity(), quantity));
                return;
            }
        }
        int[] span = section(section);
        if (span == null) {
            insert(lines.size(), "[" + section + "]");
            span = new int[]{lines.size() - 1, lines.size()};
        }
        insert(span[1], quantity + " " + name + (foil ? "+" : "") + (printing == null ? "" : "|" + printing));
    }

    private record Key(String section, String name, String printing, boolean foil) { }

    static JsonArray diff(List<Entry> before, List<Entry> after) {
        Map<Key, Integer> original = quantities(before);
        Map<Key, Integer> proposed = quantities(after);
        var keys = new TreeSet<Key>(Comparator.comparing(Key::section).thenComparing(Key::name)
                .thenComparing(Key::printing).thenComparing(Key::foil));
        keys.addAll(original.keySet());
        keys.addAll(proposed.keySet());
        JsonArray result = new JsonArray();
        for (Key key : keys) {
            int previous = original.getOrDefault(key, 0);
            int next = proposed.getOrDefault(key, 0);
            if (previous == next) continue;
            JsonObject row = new JsonObject();
            row.addProperty("section", key.section());
            row.addProperty("name", key.name());
            row.add("printing", key.printing().isEmpty() ? JsonNull.INSTANCE : new JsonPrimitive(key.printing()));
            row.addProperty("foil", key.foil());
            row.addProperty("before", previous);
            row.addProperty("after", next);
            result.add(row);
        }
        return result;
    }

    private static Map<Key, Integer> quantities(List<Entry> entries) {
        Map<Key, Integer> result = new LinkedHashMap<>();
        for (Entry entry : entries) {
            Key key = new Key(entry.section(), entry.name(), entry.printing() == null ? "" : entry.printing(), entry.foil());
            result.merge(key, entry.quantity(), Math::addExact);
        }
        return result;
    }
}
