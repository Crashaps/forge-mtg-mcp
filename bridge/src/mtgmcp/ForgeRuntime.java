package mtgmcp;

import forge.StaticData;
import forge.gui.GuiBase;
import forge.localinstance.properties.ForgePreferences.FPref;
import forge.model.FModel;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarFile;

/** One configured engine and an isolated headless profile for this process. */
final class ForgeRuntime {
    private static Path install;
    private static Path data;
    private static Path decks;
    private static Path profile;
    private static boolean temporaryProfile;
    private static boolean initialized;
    private static HeadlessGui gui;
    private static String identity;

    private ForgeRuntime() { }

    private static String setting(String name, String environment, String fallback) {
        String value = System.getProperty("forge.mcp." + name);
        if (value == null || value.isBlank()) value = System.getenv(environment);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static synchronized void configure() {
        if (install != null) return;
        try {
            Path selected = Path.of(setting("install", "FORGE_INSTALL",
                    System.getenv().getOrDefault("FORGE_HOME", "."))).toAbsolutePath().normalize();
            if (!Files.isDirectory(selected.resolve("res"))) {
                throw new IllegalArgumentException("Set FORGE_INSTALL to a Forge or NeoForge installation containing res/.");
            }
            Path selectedData = Path.of(setting("data", "FORGE_DATA",
                    Files.isDirectory(selected.resolve("datos")) ? selected.resolve("datos").toString()
                            : Path.of(System.getProperty("user.home"), ".forge").toString())).toAbsolutePath().normalize();
            Path selectedDecks = Path.of(setting("decks", "FORGE_DECKS", selectedData.resolve("decks").toString()))
                    .toAbsolutePath().normalize();
            String requestedProfile = setting("profile", "FORGE_PROFILE", "");
            temporaryProfile = requestedProfile.isBlank();
            Path selectedProfile = temporaryProfile ? Files.createTempDirectory("forge-mcp-")
                    : Path.of(requestedProfile).toAbsolutePath().normalize();
            Files.createDirectories(selectedProfile);
            Path selectedInstall = selected.toRealPath();
            Path canonicalProfile = selectedProfile.toRealPath();
            if (canonicalProfile.equals(selectedInstall) || canonicalProfile.startsWith(selectedInstall.resolve("res"))) {
                throw new IllegalArgumentException("The headless profile must be separate from the installation and its resources.");
            }
            install = selectedInstall;
            data = selectedData;
            decks = selectedDecks;
            profile = canonicalProfile;
        } catch (IOException e) {
            throw new IllegalStateException("Could not prepare the Forge runtime: " + e.getMessage(), e);
        }
    }

    static Path install() { configure(); return install; }
    static Path data() { configure(); return data; }
    static Path decks() { configure(); return decks; }
    static Path profile() { configure(); return profile; }

    private static String directory(Path path) {
        return path.toString().replace('\\', '/') + "/";
    }

    private static void prepareProfile() throws Exception {
        Path resources = profile.resolve("res");
        Path expected = install.resolve("res").toRealPath();
        if (Files.exists(resources, LinkOption.NOFOLLOW_LINKS)) {
            if (!resources.toRealPath().equals(expected)) {
                throw new IllegalArgumentException("The headless profile's res link points to another installation.");
            }
        } else if (System.getProperty("os.name").startsWith("Windows")) {
            // An encoded command keeps spaces and shell metacharacters in configured paths literal.
            String script = "$ErrorActionPreference='Stop'; New-Item -ItemType Junction -Path '"
                    + resources.toString().replace("'", "''") + "' -Target '"
                    + expected.toString().replace("'", "''") + "' | Out-Null";
            String encoded = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
            Process process = new ProcessBuilder("powershell.exe", "-WindowStyle", "Hidden", "-NoLogo", "-NoProfile", "-NonInteractive",
                    "-EncodedCommand", encoded).redirectErrorStream(true).start();
            if (!process.waitFor(20, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor();
                throw new IOException("Timed out preparing the headless resource junction.");
            }
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (process.exitValue() != 0) throw new IOException("Could not create the resource junction: " + output);
        } else {
            Files.createSymbolicLink(resources, expected);
        }
        Properties properties = new Properties();
        properties.setProperty("userDir", directory(profile.resolve("user")));
        properties.setProperty("cacheDir", directory(profile.resolve("cache")));
        properties.setProperty("decksDir", directory(profile.resolve("decks")));
        properties.setProperty("cardPicsDir", directory(profile.resolve("cache/pics/cards")));
        try (var out = Files.newOutputStream(profile.resolve("forge.profile.properties"))) {
            properties.store(out, "Forge MCP headless profile");
        }
        System.setProperty("user.home", profile.toString());
        System.setProperty("neo.settingsFile", profile.resolve("neo.properties").toString());
    }

    static synchronized void initForge() {
        if (initialized) return;
        configure();
        try {
            prepareProfile();
            gui = new HeadlessGui();
            GuiBase.setInterface(gui);
            FModel.initialize(null, prefs -> {
                prefs.setPref(FPref.UI_LANGUAGE, "en-US");
                prefs.setPref(FPref.ENFORCE_DECK_LEGALITY, false);
                return null;
            });
            initialized = true;
            Log.info("Forge ready: " + StaticData.instance().getCommonCards().getUniqueCards().size()
                    + " cards; " + identity());
        } catch (Exception e) {
            throw new IllegalStateException("Could not initialize Forge: " + e.getMessage(), e);
        }
    }

    /** A cache identity includes the installed jar bytes, not just the often-generic GIT version. */
    static synchronized String identity() {
        if (identity != null) return identity;
        configure();
        try {
            String version = "Forge";
            Path neo = install.resolve("app/neo.jar");
            if (Files.isRegularFile(neo)) {
                try (JarFile jar = new JarFile(neo.toFile())) {
                    var entry = jar.getJarEntry("forge/neo/build.properties");
                    if (entry != null) {
                        Properties build = new Properties();
                        try (var in = jar.getInputStream(entry)) { build.load(in); }
                        version = "NeoForge " + build.getProperty("neoVersion", "unknown");
                    }
                }
            }
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            Path jars = Files.isDirectory(install.resolve("app")) ? install.resolve("app") : install;
            try (var files = Files.list(jars)) {
                for (Path file : files.filter(p -> p.getFileName().toString().endsWith(".jar"))
                        .sorted().toList()) {
                    hash.update(file.getFileName().toString().getBytes(StandardCharsets.UTF_8));
                    try (var in = Files.newInputStream(file)) {
                        byte[] buffer = new byte[64 * 1024];
                        int count;
                        while ((count = in.read(buffer)) != -1) hash.update(buffer, 0, count);
                    }
                }
            }
            identity = version + " " + HexFormat.of().formatHex(hash.digest());
            return identity;
        } catch (Exception e) {
            throw new IllegalStateException("Could not identify the Forge installation: " + e.getMessage(), e);
        }
    }

    private static Object neoBuild(String method, Class<?>[] types, Object... args) {
        try {
            return Class.forName("forge.neo.net.NetBuild").getMethod(method, types).invoke(null, args);
        } catch (ClassNotFoundException e) {
            return null;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("NeoForge build exchange failed", e);
        }
    }

    static String buildMessage() { return (String) neoBuild("message", new Class<?>[0]); }
    static String parseBuild(String message) { return (String) neoBuild("parse", new Class<?>[]{String.class}, message); }
    static boolean differentBuild(String build) {
        String mine = (String) neoBuild("id", new Class<?>[0]);
        return mine != null && Boolean.TRUE.equals(neoBuild("differs", new Class<?>[]{String.class, String.class}, mine, build));
    }

    private static void removeOwned(Path path) throws IOException {
        // Windows directory junctions can appear as directories even with NOFOLLOW_LINKS.
        // Check each real destination before enumerating it, rather than using Files.walk.
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) && path.toRealPath().startsWith(profile)) {
            try (var entries = Files.newDirectoryStream(path)) {
                for (Path entry : entries) removeOwned(entry);
            }
        }
        Files.deleteIfExists(path);
    }

    static synchronized void close() {
        if (gui != null) gui.close();
        if (!temporaryProfile || profile == null) return;
        try {
            // Remove this known resource link before walking the owned temporary profile.
            Path resources = profile.resolve("res");
            if (Files.exists(resources, LinkOption.NOFOLLOW_LINKS)) Files.delete(resources);
            removeOwned(profile);
        } catch (IOException e) {
            Log.info("Could not remove temporary profile " + profile + ": " + e.getMessage());
        }
    }
}
