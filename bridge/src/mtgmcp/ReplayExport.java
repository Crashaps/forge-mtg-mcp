package mtgmcp;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import forge.game.GameLogEntry;
import forge.game.GameView;
import forge.game.card.CardView;
import forge.game.event.GameEvent;
import forge.game.event.GameEventGameOutcome;
import forge.game.event.GameEventTurnBegan;
import forge.game.player.PlayerView;
import forge.game.zone.ZoneType;
import forge.gamemodes.net.CompatibleObjectDecoder;
import forge.gamemodes.net.DeltaPacket;
import forge.gamemodes.net.NetworkChecksumUtil;
import forge.gamemodes.net.ProtocolGuiGame;
import forge.gamemodes.net.ProtocolMethod;
import forge.gamemodes.net.TrackableSerializer;
import forge.gamemodes.net.event.GuiGameEvent;
import forge.gamemodes.replay.ReplayReader;
import forge.trackable.TrackableCollection;
import forge.trackable.TrackableObject;
import forge.trackable.Tracker;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.serialization.ClassResolvers;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** Child-process decoder. Its typed result is consumed by Replays, never by the live game renderer. */
public final class ReplayExport {
    private static final Gson JSON = new Gson();

    private ReplayExport() { }

    /** ProtocolGuiGame supplies the concrete GUI surface; pausing prevents outbound protocol work. */
    private static final class View extends ProtocolGuiGame {
        final JsonArray lines = new JsonArray();
        final JsonArray turns = new JsonArray();
        final JsonArray events = new JsonArray();
        final JsonArray snapshots = new JsonArray();
        final JsonObject openingDecks = new JsonObject();
        int frame;
        int time;
        int gameEvents;
        int packetEvents;
        int formattedEntries;
        int previousTurn = -1;
        long textBytes;
        boolean outcomeSeen;
        String winner;

        View() { super(null); pause(); }

        @Override public void resetSync() { }

        @Override public void handleGameEvents(List<GameEvent> batch) {
            for (GameEvent event : batch) handleGameEvent(event);
        }

        @Override public void handleGameEvent(GameEvent event) {
            gameEvents++;
            var log = getGameView().getGameLog();
            int previousSize = log.size();
            log.getEventVisitor().recieve(event);
            if (event instanceof GameEventGameOutcome outcome) {
                outcomeSeen = true;
                winner = outcome.winningPlayerName();
            }
            if (log.size() <= previousSize) return;
            var entries = log.getAllEntries();
            for (GameLogEntry entry : entries.subList(previousSize, entries.size())) {
                if (entry.type().name().equals("TURN")) {
                    // A packet can contain several turns; its GameView already has the last one's state.
                    if (event instanceof GameEventTurnBegan began) turns.add(turnEntry(began, lines.size()));
                }
                JsonObject record = new JsonObject();
                record.addProperty("time_ms", time);
                record.addProperty("frame", frame);
                record.addProperty("type", entry.type().name());
                record.addProperty("message", entry.message());
                record.addProperty("line_offset", lines.size());
                events.add(record);
                formattedEntries++;
                line(entry.type().name(), entry.message());
            }
        }

        @Override protected void afterDeltaApplied() {
            GameView view = getGameView();
            if (view.getTurn() > 0 && view.getTurn() != previousTurn) {
                previousTurn = view.getTurn();
                snapshot("Turn " + previousTurn + " state");
                if (previousTurn == 1) captureOpeningDecks();
            }
        }

        void add(String text) {
            textBytes += text.getBytes(StandardCharsets.UTF_8).length;
            // Typed events and snapshots repeat some text, so stop before the JSON allocation becomes large.
            if (textBytes > Replays.MAX_OUTPUT / 3) throw new IllegalArgumentException("Decoded replay exceeds its output limit.");
            lines.add(text);
        }

        void line(String type, String message) {
            String prefix = String.format(Locale.ROOT, "[%3d:%06.3f | frame %04d] %-22s ",
                    time / 60000, (time % 60000) / 1000.0, frame, type);
            String[] parts = message.strip().replace("\r", "").split("\n", -1);
            for (int i = 0; i < parts.length; i++) add((i == 0 ? prefix : "                                      ") + parts[i]);
        }

        void captureOpeningDecks() {
            for (PlayerView player : getGameView().getPlayers()) {
                Map<String, Integer> deck = new TreeMap<>();
                int expected = 0;
                for (ZoneType zone : new ZoneType[]{ZoneType.Command, ZoneType.Hand, ZoneType.Library}) {
                    expected += player.getZoneSize(zone);
                    var cards = player.getCards(zone);
                    if (cards == null) continue;
                    for (CardView card : cards) {
                        String name = card.getName();
                        if (name != null && !name.isBlank()) deck.merge(name, 1, Integer::sum);
                    }
                }
                if (!deck.isEmpty() && deck.values().stream().mapToInt(Integer::intValue).sum() == expected) {
                    openingDecks.add(player.getName(), JSON.toJsonTree(deck));
                }
            }
        }

        void snapshot(String label) {
            GameView view = getGameView();
            PlayerView active = view.getPlayerTurn();
            JsonObject snapshot = new JsonObject();
            snapshot.addProperty("time_ms", time);
            snapshot.addProperty("frame", frame);
            snapshot.addProperty("turn", view.getTurn());
            snapshot.addProperty("active_player", active == null ? "" : active.getName());
            snapshot.addProperty("phase", view.getPhase() == null ? "" : view.getPhase().name());
            snapshot.addProperty("line_offset", lines.size());
            JsonArray players = new JsonArray();
            line("STATE", label + " | " + (active == null ? "no active player" : active.getName()) + " | " + view.getPhase());
            for (PlayerView player : view.getPlayers()) {
                JsonObject state = new JsonObject();
                state.addProperty("name", player.getName());
                state.addProperty("life", player.getLife());
                state.addProperty("hand_size", player.getZoneSize(ZoneType.Hand));
                state.addProperty("library_size", player.getZoneSize(ZoneType.Library));
                JsonObject zones = new JsonObject();
                add(String.format(Locale.ROOT, "    %s | life %d | hand %d | library %d", player.getName(), player.getLife(),
                        player.getZoneSize(ZoneType.Hand), player.getZoneSize(ZoneType.Library)));
                for (ZoneType zone : new ZoneType[]{ZoneType.Command, ZoneType.Battlefield,
                        ZoneType.Hand, ZoneType.Graveyard, ZoneType.Exile}) {
                    var cards = player.getCards(zone);
                    if (cards == null || cards.isEmpty()) continue;
                    List<String> names = new ArrayList<>();
                    JsonArray namedCards = new JsonArray();
                    for (CardView card : cards) {
                        String name = card.getName();
                        if (name == null || name.isBlank()) continue;
                        JsonObject named = new JsonObject();
                        named.addProperty("id", card.getId());
                        named.addProperty("name", name);
                        named.addProperty("tapped", card.isTapped());
                        namedCards.add(named);
                        names.add(name + (zone == ZoneType.Battlefield && card.isTapped() ? " (tapped)" : ""));
                    }
                    zones.add(zone.name(), namedCards);
                    if (!names.isEmpty()) add("      " + zone.name() + ": " + String.join(", ", names));
                }
                state.add("zones", zones);
                players.add(state);
            }
            snapshot.add("players", players);
            snapshots.add(snapshot);
        }
    }

    static JsonObject turnEntry(GameEventTurnBegan event, int offset) {
        JsonObject turn = new JsonObject();
        turn.addProperty("turn", event.turnNumber());
        turn.addProperty("player", event.turnOwner() == null ? "" : event.turnOwner().getName());
        turn.addProperty("offset", offset);
        return turn;
    }

    private static void bindTracker(Object value, Tracker tracker) {
        if (value instanceof TrackableObject object && object.getTracker() == null) {
            object.setTracker(tracker);
            object.getProps().values().forEach(prop -> bindTracker(prop, tracker));
        } else if (value instanceof TrackableCollection<?> collection) {
            collection.forEach(item -> bindTracker(item, tracker));
        }
    }

    static JsonObject export(Path replay) throws Exception {
        long size = Files.size(replay);
        if (size > Replays.MAX_INPUT) throw new IOException("Replay exceeds the 64 MiB read limit.");
        JsonObject summary = Replays.header(replay);
        if (summary.get("replay_format").getAsInt() != 2) throw new IOException("Expected a Forge FRP1 v2 recording.");
        ForgeRuntime.initForge();
        var decoder = new CompatibleObjectDecoder((int) Replays.MAX_INPUT, ClassResolvers.cacheDisabled(null));
        var channel = new EmbeddedChannel(decoder);
        Map<String, Integer> counts = new TreeMap<>();
        Tracker tracker = null;
        View client = new View();
        long accountedBytes;
        try (var header = new DataInputStream(new BufferedInputStream(Files.newInputStream(replay)))) {
            header.readInt();
            header.readInt();
            String build = header.readUTF();
            header.readLong();
            String title = header.readUTF();
            accountedBytes = 20L + modifiedUtfSize(build) + modifiedUtfSize(title);
            client.add(title);
            client.add("Recording started: " + summary.get("started_utc").getAsString() + " | Forge build: " + build);
            client.add("Timestamps show elapsed recording time. State is sampled after applying turn-transition packets.");
            client.add("Recorded data can include names in hands and libraries.");
            client.add("The outcome log's match timer is not initialized during replay; the overview uses recorded timestamps.");
            client.add("");
        }
        try (ReplayReader reader = ReplayReader.open(replay.toFile())) {
            while (reader.next()) {
                client.frame++;
                if (reader.getTimeMs() < client.time) throw new IOException("Replay frame timestamps moved backwards.");
                client.time = reader.getTimeMs();
                byte[] payload = reader.getPayload();
                accountedBytes += 8L + payload.length;
                channel.writeInbound(Unpooled.buffer(payload.length + 4).writeInt(payload.length).writeBytes(payload));
                Object message = channel.readInbound();
                if (!(message instanceof GuiGameEvent event)) {
                    throw new IOException("Frame " + client.frame + " did not decode to a GUI event.");
                }
                ProtocolMethod method = event.getMethod();
                counts.merge(method.name(), 1, Integer::sum);
                Object[] args = event.getEncodedObjects() == null ? event.getObjects()
                        : TrackableSerializer.decodeArgs(event.getEncodedObjects(), tracker);
                switch (method) {
                    case setGameView -> {
                        GameView view = (GameView) args[0];
                        tracker = new Tracker();
                        decoder.setTracker(tracker);
                        bindTracker(view, tracker);
                        view.initGameLog();
                        client.setGameView(view);
                        client.previousTurn = -1;
                        summary.addProperty("game_type", view.getGameType().name());
                        client.add("Game type: " + view.getGameType());
                    }
                    case openView -> bindTracker(args[0], tracker);
                    case applyDelta -> {
                        if (client.getGameView() == null) throw new IOException("Replay delta arrived before its game view.");
                        DeltaPacket packet = (DeltaPacket) args[0];
                        if (packet.hasEvents()) client.packetEvents += packet.getEvents().size();
                        client.applyDelta(packet);
                        // The normal client logs a failed checksum and asks its host for a resync.
                        // An offline replay has no host, so that state cannot be repaired silently.
                        if (packet.hasChecksum() && packet.getChecksum() != NetworkChecksumUtil.computeSampledChecksum(
                                client.getGameView(), packet.getChecksumProperties(), null)) {
                            throw new IOException("Replay state checksum mismatch at frame " + client.frame
                                    + ", sequence " + packet.getSequenceNumber() + ".");
                        }
                    }
                    case finishGame -> client.line("FINISH", "Forge notified the replay client that the game finished.");
                    default -> { }
                }
            }
        } finally {
            channel.finishAndReleaseAll();
        }
        if (size != accountedBytes) throw new IOException("Incomplete replay frame: accounted for " + accountedBytes + " of " + size + " bytes.");
        if (client.gameEvents != client.packetEvents) {
            throw new IOException("Recovered " + client.gameEvents + " of " + client.packetEvents + " bundled game events.");
        }
        GameView view = client.getGameView();
        if (view == null) throw new IOException("Replay contains no recorded game view.");
        client.add("");
        client.snapshot("Final recorded state");
        summary.addProperty("winner", client.winner == null || client.winner.isBlank()
                ? view.getWinningPlayerName() : client.winner);
        summary.addProperty("outcome_event_recorded", client.outcomeSeen);
        summary.addProperty("complete_recording", client.outcomeSeen);
        if (!client.outcomeSeen) summary.addProperty("warning", "The recording has no game outcome and may have ended before the game finished.");
        summary.addProperty("global_turn", view.getTurn());
        summary.addProperty("elapsed_ms", client.time);
        summary.addProperty("recording_elapsed", String.format(Locale.ROOT, "%dm %06.3fs", client.time / 60000, (client.time % 60000) / 1000.0));
        summary.addProperty("duration_notice", "Elapsed time comes from recorded frame timestamps, independently of the outcome log timer.");
        summary.addProperty("frame_count", client.frame);
        summary.addProperty("event_count", client.gameEvents);
        summary.addProperty("formatted_entry_count", client.formattedEntries);
        summary.addProperty("accounted_bytes", accountedBytes);
        summary.addProperty("coverage", String.format(Locale.ROOT, "Decoded %d frames covering all %d bytes, %d game events, and %d formatted log entries.",
                client.frame, size, client.gameEvents, client.formattedEntries));
        summary.addProperty("decoder_runtime", ForgeRuntime.identity());
        summary.addProperty("recorded_data", true);
        summary.addProperty("visibility_notice", "Recorded replay data can include names in hands and libraries.");
        summary.add("packet_methods", JSON.toJsonTree(counts));
        JsonObject result = new JsonObject();
        result.add("summary", summary);
        result.add("turns", client.turns);
        result.add("lines", client.lines);
        result.add("events", client.events);
        result.add("snapshots", client.snapshots);
        result.add("opening_decks", client.openingDecks);
        return result;
    }

    private static int modifiedUtfSize(String value) throws IOException {
        var bytes = new java.io.ByteArrayOutputStream();
        try (var data = new java.io.DataOutputStream(bytes)) { data.writeUTF(value); }
        return bytes.size() - 2;
    }

    private static final class LimitedOutput extends FilterOutputStream {
        long count;
        LimitedOutput(OutputStream out) { super(out); }
        @Override public void write(int value) throws IOException {
            if (++count > Replays.MAX_OUTPUT) throw new IOException("Decoded replay exceeds the 16 MiB read limit.");
            out.write(value);
        }
        @Override public void write(byte[] bytes, int offset, int length) throws IOException {
            count += length;
            if (count > Replays.MAX_OUTPUT) throw new IOException("Decoded replay exceeds the 16 MiB read limit.");
            out.write(bytes, offset, length);
        }
    }

    public static void main(String[] args) {
        System.setOut(System.err);
        int status = 0;
        try {
            if (args.length != 2) throw new IllegalArgumentException("Usage: ReplayExport <input.frp> <output.json>");
            Path input = Path.of(args[0]).toRealPath();
            Path output = Path.of(args[1]).toAbsolutePath().normalize();
            if (Files.exists(output) && Files.isSameFile(input, output)) throw new IOException("Replay output must be a separate file.");
            JsonObject data = export(input);
            try (var writer = new OutputStreamWriter(new LimitedOutput(Files.newOutputStream(output)), StandardCharsets.UTF_8)) {
                JSON.toJson(data, writer);
            }
        } catch (Throwable e) {
            System.err.println("Replay decode failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            status = 1;
        } finally {
            ForgeRuntime.close();
        }
        System.exit(status);
    }
}
