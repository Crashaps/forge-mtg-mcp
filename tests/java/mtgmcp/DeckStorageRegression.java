package mtgmcp;

import forge.deck.io.DeckStorage;

import java.nio.file.Path;

/** Verify a saved deck through the storage reader used by Forge's deck picker. */
public final class DeckStorageRegression {
    public static void main(String[] args) {
        try {
            ForgeRuntime.initForge();
            Path directory = Path.of(args[0]);
            var storage = new DeckStorage(directory.toFile(), directory.getParent().toString());
            var deck = storage.readAll().values().stream()
                    .filter(item -> item.getName().equals(args[1])).findFirst()
                    .orElseThrow(() -> new AssertionError("Saved deck was absent from DeckStorage"));
            if (!storage.objectsThatFailedToLoad.isEmpty()) {
                throw new AssertionError("DeckStorage failed files: " + storage.objectsThatFailedToLoad);
            }
            if (deck.getMain().countAll() != 99
                    || deck.getCommanders().stream().noneMatch(card -> card.getName().equals(args[2]))
                    || !deck.getMain().toNameLookup().containsKey(args[3])
                    || deck.getMain().toNameLookup().containsKey(args[4])) {
                throw new AssertionError("DeckStorage did not load the edited deck and expected commander");
            }
            System.out.println("PASS: DeckStorage loaded the saved edited Commander deck");
            ForgeRuntime.close();
            System.exit(0);
        } catch (Throwable error) {
            error.printStackTrace();
            System.exit(1);
        }
    }
}
