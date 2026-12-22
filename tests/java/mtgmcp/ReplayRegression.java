package mtgmcp;

import com.google.gson.JsonArray;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.event.GameEvent;
import forge.game.event.GameEventTurnBegan;
import forge.game.player.PlayerView;
import forge.gamemodes.net.ProtocolGuiGame;
import forge.trackable.TrackableProperty;
import forge.trackable.Tracker;

import forge.gamemodes.net.CompatibleObjectDecoder;
import forge.gamemodes.net.CompatibleObjectEncoder;
import forge.gamemodes.net.DeltaPacket;
import forge.gamemodes.net.event.GuiGameEvent;
import forge.gamemodes.replay.ReplayReader;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.serialization.ClassResolvers;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.Serializable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Regression probes for replay boundaries that a normal single-turn packet cannot cover. */
public final class ReplayRegression {
    public static void main(String[] args) {
        try {
            run(args);
            System.exit(0);
        } catch (Throwable error) {
            error.printStackTrace();
            System.exit(1);
        }
    }

    private static void run(String[] args) throws Exception {
        if (args[0].equals("cleanup")) {
            Path work = Path.of(args[1]);
            Path sentinel = Path.of(args[2]);
            byte[] original = Files.readAllBytes(sentinel);
            var method = Replays.class.getDeclaredMethod("deleteWork", Path.class);
            method.setAccessible(true);
            method.invoke(null, work);
            if (!java.util.Arrays.equals(original, Files.readAllBytes(sentinel))) {
                throw new AssertionError("Replay cleanup changed external resources");
            }
            if (Files.exists(work)) throw new AssertionError("Owned replay workspace was not removed");
            System.out.println("PASS: replay cleanup preserved external resource junction target");
            return;
        }
        ForgeRuntime.initForge();
        try {
            if (args[0].equals("checksum")) {
                corruptChecksum(Path.of(args[1]), Path.of(args[2]));
                return;
            }
            if (args[0].equals("worker-close")) {
                closeActiveWorker(Path.of(args[1]));
                return;
            }
            var rules = new GameRules(GameType.Commander);
            var match = new forge.game.Match(rules, List.of(), "Turn packet regression");
            Game game = new Game(List.of(), rules, match);
            var view = game.getView();
            view.initGameLog();
            var first = new PlayerView(1, new Tracker());
            first.set(TrackableProperty.Name, "First Player");
            var second = new PlayerView(2, new Tracker());
            second.set(TrackableProperty.Name, "Second Player");
            // A delta already has the packet's final state before its bundled events are visited.
            view.set(TrackableProperty.Turn, 2);
            view.set(TrackableProperty.PlayerTurn, second);
            Class<?> type = Class.forName("mtgmcp.ReplayExport$View");
            var constructor = type.getDeclaredConstructor();
            constructor.setAccessible(true);
            var gui = (ProtocolGuiGame) constructor.newInstance();
            gui.setGameView(view);
            var handle = type.getDeclaredMethod("handleGameEvents", List.class);
            handle.setAccessible(true);
            handle.invoke(gui, List.<GameEvent>of(new GameEventTurnBegan(first, 1), new GameEventTurnBegan(second, 2)));
            var field = type.getDeclaredField("turns");
            field.setAccessible(true);
            JsonArray turns = (JsonArray) field.get(gui);
            if (turns.size() != 2 || turns.get(0).getAsJsonObject().get("turn").getAsInt() != 1
                    || turns.get(1).getAsJsonObject().get("turn").getAsInt() != 2
                    || !turns.get(0).getAsJsonObject().get("player").getAsString().equals("First Player")) {
                throw new AssertionError("Bundled turn events lost their own turn/player identity: " + turns);
            }
            System.out.println("PASS: bundled turn events retain turns 1 and 2 and their respective players");
        } finally {
            ForgeRuntime.close();
        }
    }
    private static void corruptChecksum(Path input, Path output) throws Exception {
        var channel = new EmbeddedChannel(new CompatibleObjectDecoder(64 * 1024 * 1024,
                ClassResolvers.cacheDisabled(null)));
        var encoder = new CompatibleObjectEncoder(null);
        boolean mutated = false;
        try (var reader = ReplayReader.open(input.toFile());
             var header = new DataInputStream(Files.newInputStream(input));
             var out = new DataOutputStream(Files.newOutputStream(output))) {
            out.writeInt(header.readInt());
            out.writeInt(header.readInt());
            out.writeUTF(header.readUTF());
            out.writeLong(header.readLong());
            out.writeUTF(header.readUTF());
            while (reader.next()) {
                byte[] payload = reader.getPayload();
                if (!mutated) {
                    channel.writeInbound(Unpooled.buffer(payload.length + 4)
                            .writeInt(payload.length).writeBytes(payload));
                    Object message = channel.readInbound();
                    if (message instanceof GuiGameEvent event && event.getObjects().length == 1
                            && event.getObjects()[0] instanceof DeltaPacket packet && packet.hasChecksum()) {
                        var checksum = DeltaPacket.class.getDeclaredField("checksum");
                        checksum.setAccessible(true);
                        checksum.setInt(packet, packet.getChecksum() ^ 1);
                        var buffer = encoder.encodeToBuf((Serializable) event,
                                new UnpooledByteBufAllocator(false), 16 * 1024);
                        try {
                            buffer.skipBytes(4);
                            payload = new byte[buffer.readableBytes()];
                            buffer.readBytes(payload);
                        } finally {
                            buffer.release();
                        }
                        mutated = true;
                    }
                }
                out.writeInt(reader.getTimeMs());
                out.writeInt(payload.length);
                out.write(payload);
            }
        } finally {
            channel.finishAndReleaseAll();
        }
        if (!mutated) throw new AssertionError("Fixture contained no checksummed DeltaPacket");
        System.out.println("PASS: changed one checksum while retaining a decodable replay frame");
    }

    private static void closeActiveWorker(Path recording) throws Exception {
        Path replays = Files.createDirectories(ForgeRuntime.data().resolve("replays"));
        Files.copy(recording, replays.resolve("close.frp"));
        var request = new com.google.gson.JsonObject();
        request.addProperty("replay_id", "recorded/close.frp");
        var decoding = java.util.concurrent.CompletableFuture.runAsync(() -> {
            try {
                Replays.overview(request);
            } catch (Exception expected) {
                // Closing the MCP interrupts an active replay request.
            }
        });
        var field = Replays.class.getDeclaredField("workers");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        var workers = (java.util.Set<Process>) field.get(null);
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        Process worker = null;
        while (worker == null && System.nanoTime() < deadline) {
            worker = workers.stream().findFirst().orElse(null);
            Thread.sleep(10);
        }
        if (worker == null) throw new AssertionError("Replay worker was never observed running");
        Replays.close();
        decoding.get(10, java.util.concurrent.TimeUnit.SECONDS);
        if (worker.isAlive()) throw new AssertionError("Replay worker survived MCP shutdown");
        System.out.println("PASS: closing the MCP reaped its active replay worker");
    }

}
