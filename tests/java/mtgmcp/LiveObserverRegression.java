package mtgmcp;

import com.google.gson.JsonObject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

/** Reader-only probe: no Forge initialization, game, network or GUI. */
public final class LiveObserverRegression {
    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        String id = args[1];
        LiveObserver observer = new LiveObserver(root);
        Path file = root.resolve(id + ".json");
        byte[] before = Files.readAllBytes(file);
        var modified = Files.getLastModifiedTime(file);
        JsonObject request = new JsonObject();
        request.addProperty("session_id", id);
        JsonObject snapshot = observer.watch(request);
        long last = snapshot.get("last_seq").getAsLong();
        check(snapshot.getAsJsonArray("events").isEmpty(), "attach must not drain history");
        check(snapshot.get("next_seq").getAsLong() == last, "attach cursor");
        request.addProperty("after_seq", last);
        request.addProperty("timeout_seconds", 20);
        AtomicReference<Throwable> result = new AtomicReference<>();
        Thread waiter = new Thread(() -> {
            try { observer.watch(request); result.set(new AssertionError("wait unexpectedly completed")); }
            catch (Throwable e) { result.set(e); }
        });
        waiter.start();
        Thread.sleep(200);
        check(observer.sessions().getAsJsonArray("sessions").size() == 1, "independent list while waiting");
        waiter.interrupt();
        waiter.join(2000);
        check(!waiter.isAlive() && result.get() instanceof InterruptedException, "cancellation must stop polling");
        check(java.util.Arrays.equals(before, Files.readAllBytes(file)), "reader changed document");
        check(modified.equals(Files.getLastModifiedTime(file)), "reader changed modification time");
        System.out.println("PASS: independent read-only observer and cancellation");
    }
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
