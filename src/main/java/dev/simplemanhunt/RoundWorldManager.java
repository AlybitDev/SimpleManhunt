package dev.simplemanhunt;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.WorldType;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Creates a brand-new overworld/nether/end world set for every manhunt round and
 * removes the previous round's worlds once nobody is inside them anymore.
 *
 * <p>Folder deletion is deliberately strict: a folder is only removed if it
 * carries the marker file written by this plugin when the world was created and
 * it is not currently loaded. Failed unloads/deletions stay queued and are
 * retried during the running server session.</p>
 */
public final class RoundWorldManager {

    public static final String WORLD_PREFIX = "smh_round_";
    private static final String OWNERSHIP_MARKER = ".simplemanhunt-round-world";
    private static final Pattern ROUND_DIRECTORY = Pattern.compile("^smh_round_(\\d+)(?:_nether|_end)?$");
    private static final long CLEANUP_RETRY_TICKS = 100L;

    private final SimpleManhuntPlugin plugin;
    private final File stateFile;
    private final SecureRandom random = new SecureRandom();

    /** Worlds that could not be unloaded yet (main-thread access only). */
    private final List<World> pendingUnloads = new ArrayList<>();
    /** Owned folders waiting to be deleted successfully. */
    private final Set<Path> pendingDeletes = ConcurrentHashMap.newKeySet();
    /** Folders whose asynchronous deletion is currently running. */
    private final Set<Path> deletingPaths = ConcurrentHashMap.newKeySet();

    private int lastRoundId;
    private RoundWorlds current;
    private BukkitTask cleanupTask;

    public RoundWorldManager(SimpleManhuntPlugin plugin) {
        this.plugin = plugin;
        this.stateFile = new File(plugin.getDataFolder(), "state.yml");
    }

    /**
     * Loads the round counter, queues leftover plugin-owned round worlds from an
     * earlier server run for deletion, and creates the first fresh world set.
     */
    public void initialize() {
        loadState();

        int highestStaleId = cleanupStaleWorlds();
        if (highestStaleId > lastRoundId) {
            lastRoundId = highestStaleId;
            saveState();
        }

        current = createFreshRound();
        cleanupTask = plugin.getServer().getScheduler().runTaskTimer(
                plugin, this::processPendingCleanup, CLEANUP_RETRY_TICKS, CLEANUP_RETRY_TICKS);
    }

    public void shutdown() {
        if (cleanupTask != null) {
            cleanupTask.cancel();
            cleanupTask = null;
        }
    }

    public RoundWorlds getCurrent() {
        return current;
    }

    /**
     * Creates a new three-world set with a random seed. The current world set is
     * left untouched until {@link #activateAndRetire(RoundWorlds)} is called.
     */
    public RoundWorlds createFreshRound() {
        int roundId = ++lastRoundId;
        saveState();

        long seed = random.nextLong();
        String baseName = WORLD_PREFIX + roundId;
        World overworld = null;
        World nether = null;
        World end = null;

        try {
            overworld = createWorld(baseName, World.Environment.NORMAL, seed);
            nether = createWorld(baseName + "_nether", World.Environment.NETHER, seed);
            end = createWorld(baseName + "_end", World.Environment.THE_END, seed);

            RoundWorlds round = new RoundWorlds(roundId, seed, overworld, nether, end);
            plugin.getLogger().info("Created manhunt world set #" + roundId + " with seed " + seed);
            return round;
        } catch (RuntimeException ex) {
            plugin.getLogger().log(Level.SEVERE, "Could not create the world set for round #" + roundId, ex);
            discardPartial(overworld);
            discardPartial(nether);
            discardPartial(end);
            throw ex;
        }
    }

    private World createWorld(String name, World.Environment environment, long seed) {
        WorldCreator creator = new WorldCreator(name)
                .environment(environment)
                .type(WorldType.NORMAL)
                .seed(seed)
                .generateStructures(true);

        World world = creator.createWorld();
        if (world == null) {
            throw new IllegalStateException("Server returned null while creating world '" + name + "'");
        }

        Path folder = normalize(world.getWorldFolder().toPath());
        try {
            Files.createDirectories(folder);
            Files.writeString(
                    folder.resolve(OWNERSHIP_MARKER),
                    name + System.lineSeparator(),
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE);
        } catch (IOException ex) {
            discardPartial(world);
            throw new IllegalStateException("Could not write ownership marker for world '" + name + "'", ex);
        }

        if (environment == World.Environment.THE_END) {
            prepareEndArrivalPlatform(world);
        }
        return world;
    }

    /**
     * Vanilla builds the obsidian arrival platform before the portal event fires,
     * which means it would end up in the server's default End instead of our
     * round End after we redirect the portal. Build it here instead so players
     * always arrive on solid ground at the standard End spawn coordinates
     * (x=100, z=0, standing at y=49 with obsidian at y=48).
     */
    private void prepareEndArrivalPlatform(World endWorld) {
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                endWorld.getBlockAt(100 + dx, 48, dz).setType(Material.OBSIDIAN, false);
                for (int y = 49; y <= 51; y++) {
                    endWorld.getBlockAt(100 + dx, y, dz).setType(Material.AIR, false);
                }
            }
        }
    }

    /**
     * Makes the freshly created round current and schedules retirement of the
     * old one. Retirement is tracked until every world is unloaded and every
     * owned folder is deleted, and is retried on a timer if an unload or delete
     * fails.
     */
    public void activateAndRetire(RoundWorlds next) {
        RoundWorlds old = current;
        current = next;
        if (old != null && old != next) {
            retire(old);
        }
    }

    private void retire(RoundWorlds old) {
        // Unload the side dimensions first, then the overworld.
        retireWorld(old.end());
        retireWorld(old.nether());
        retireWorld(old.overworld());
    }

    private void retireWorld(World world) {
        if (world == null) {
            return;
        }

        String name = world.getName();
        Path folder = normalize(world.getWorldFolder().toPath());
        World loaded = Bukkit.getWorld(name);

        if (loaded == null) {
            queueOwnedDelete(folder, name);
            return;
        }

        if (!Bukkit.unloadWorld(loaded, false)) {
            plugin.getLogger().warning("Could not unload old round world '" + name + "'. It will be retried.");
            if (!pendingUnloads.contains(loaded)) {
                pendingUnloads.add(loaded);
            }
            return;
        }

        queueOwnedDelete(folder, name);
    }

    /**
     * Removes a half-created world synchronously. This only happens if world
     * creation failed partway through, so the world is known to belong to this
     * plugin even if its marker was not written yet.
     */
    private void discardPartial(World world) {
        if (world == null) {
            return;
        }
        File folder = world.getWorldFolder();
        if (Bukkit.unloadWorld(world, false)) {
            try {
                deleteRecursively(folder.toPath());
            } catch (IOException ex) {
                plugin.getLogger().log(Level.WARNING, "Could not delete partial world folder " + folder, ex);
            }
        }
    }

    /**
     * Queues a folder for deletion only if it carries this plugin's ownership
     * marker matching the expected world name.
     */
    private void queueOwnedDelete(Path folder, String expectedWorldName) {
        Path normalized = normalize(folder);
        if (!isOwnedRoundFolder(normalized, expectedWorldName)) {
            plugin.getLogger().warning("Refusing to delete world folder '" + normalized
                    + "' because it does not carry a matching SimpleManhunt ownership marker.");
            return;
        }

        pendingDeletes.add(normalized);
        if (!isLoadedWorldFolder(normalized)) {
            startDelete(normalized);
        }
    }

    private void startDelete(Path directory) {
        Path normalized = normalize(directory);
        if (!deletingPaths.add(normalized)) {
            return;
        }

        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                if (!Files.exists(normalized)) {
                    pendingDeletes.remove(normalized);
                    return;
                }
                String expectedName = normalized.getFileName().toString();
                if (!isOwnedRoundFolder(normalized, expectedName)) {
                    plugin.getLogger().warning("Skipping deletion of unowned folder '" + normalized + "'.");
                    pendingDeletes.remove(normalized);
                    return;
                }
                deleteRecursively(normalized);
                pendingDeletes.remove(normalized);
            } catch (IOException ex) {
                plugin.getLogger().log(Level.WARNING,
                        "Could not delete old world folder '" + normalized + "'. It will be retried.", ex);
            } finally {
                deletingPaths.remove(normalized);
            }
        });
    }

    /**
     * Timer task that retries failed unloads and deletions for retired worlds.
     */
    private void processPendingCleanup() {
        if (!pendingUnloads.isEmpty()) {
            Iterator<World> iterator = pendingUnloads.iterator();
            while (iterator.hasNext()) {
                World queued = iterator.next();
                String name = queued.getName();
                Path folder = normalize(queued.getWorldFolder().toPath());
                World loaded = Bukkit.getWorld(name);

                if (loaded == null) {
                    iterator.remove();
                    queueOwnedDelete(folder, name);
                    continue;
                }
                if (!loaded.getPlayers().isEmpty()) {
                    continue;
                }
                if (Bukkit.unloadWorld(loaded, false)) {
                    iterator.remove();
                    queueOwnedDelete(folder, name);
                }
            }
        }

        if (!pendingDeletes.isEmpty()) {
            for (Path directory : new ArrayList<>(pendingDeletes)) {
                if (deletingPaths.contains(directory)) {
                    continue;
                }
                if (isLoadedWorldFolder(directory)) {
                    continue;
                }
                String expectedName = directory.getFileName().toString();
                if (!isOwnedRoundFolder(directory, expectedName)) {
                    plugin.getLogger().warning("Dropping deletion request for unowned folder '" + directory + "'.");
                    pendingDeletes.remove(directory);
                    continue;
                }
                startDelete(directory);
            }
        }
    }

    /**
     * Looks for world folders left behind by a crash or an unclean shutdown.
     * Both the classic Spigot layout and Paper 26.x's per-dimension layout are
     * scanned. Only plugin-owned folders (identified by the marker file) are
     * ever queued for deletion; matching folders without a marker are ignored
     * and simply reserve their round ID so a new world never collides with them.
     */
    private int cleanupStaleWorlds() {
        Set<Path> scanRoots = new LinkedHashSet<>();
        scanRoots.add(normalize(Bukkit.getWorldContainer().toPath()));

        for (World world : Bukkit.getWorlds()) {
            Path parent = normalize(world.getWorldFolder().toPath()).getParent();
            if (parent != null) {
                scanRoots.add(parent);
            }
        }

        Set<Path> staleDirectories = new LinkedHashSet<>();
        int highestId = lastRoundId;

        for (Path root : scanRoots) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(root)) {
                for (Path child : stream) {
                    if (!Files.isDirectory(child)) {
                        continue;
                    }
                    String directoryName = child.getFileName().toString();
                    Matcher matcher = ROUND_DIRECTORY.matcher(directoryName);
                    if (!matcher.matches()) {
                        continue;
                    }

                    int id = parseRoundId(matcher.group(1), highestId);
                    highestId = Math.max(highestId, id);

                    if (Bukkit.getWorld(directoryName) != null) {
                        continue;
                    }

                    Path normalized = normalize(child);
                    if (!isOwnedRoundFolder(normalized, directoryName)) {
                        plugin.getLogger().info("Skipping folder '" + directoryName
                                + "': it matches the round naming pattern but has no SimpleManhunt ownership marker.");
                        continue;
                    }
                    if (isLoadedWorldFolder(normalized)) {
                        continue;
                    }
                    staleDirectories.add(normalized);
                }
            } catch (IOException ex) {
                plugin.getLogger().log(Level.WARNING, "Could not scan " + root + " for old round worlds", ex);
            }
        }

        for (World world : Bukkit.getWorlds()) {
            Matcher matcher = ROUND_DIRECTORY.matcher(world.getName());
            if (matcher.matches()) {
                highestId = Math.max(highestId, parseRoundId(matcher.group(1), highestId));
            }
        }

        for (Path directory : staleDirectories) {
            plugin.getLogger().info("Queuing stale manhunt world folder for deletion: " + directory.getFileName());
            pendingDeletes.add(directory);
            startDelete(directory);
        }
        return highestId;
    }

    private boolean isOwnedRoundFolder(Path directory, String expectedWorldName) {
        if (directory == null) {
            return false;
        }
        Path marker = directory.resolve(OWNERSHIP_MARKER);
        if (!Files.isRegularFile(marker)) {
            return false;
        }
        try {
            return Files.readString(marker, StandardCharsets.UTF_8).trim().equals(expectedWorldName);
        } catch (IOException ex) {
            return false;
        }
    }

    private boolean isLoadedWorldFolder(Path directory) {
        Path normalized = normalize(directory);
        for (World world : Bukkit.getWorlds()) {
            if (normalize(world.getWorldFolder().toPath()).equals(normalized)) {
                return true;
            }
        }
        return false;
    }

    private static Path normalize(Path path) {
        return path.toAbsolutePath().normalize();
    }

    private static int parseRoundId(String raw, int fallback) {
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private static void deleteRecursively(Path directory) throws IOException {
        if (directory == null || !Files.exists(directory)) {
            return;
        }
        Files.walkFileTree(directory, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                if (exc != null) {
                    throw exc;
                }
                Files.deleteIfExists(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private void loadState() {
        if (!stateFile.isFile()) {
            return;
        }
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(stateFile);
        lastRoundId = Math.max(0, yaml.getInt("last-round-id", 0));
    }

    private void saveState() {
        try {
            File dataFolder = plugin.getDataFolder();
            if (!dataFolder.exists() && !dataFolder.mkdirs()) {
                throw new IOException("Could not create plugin data folder " + dataFolder);
            }
            YamlConfiguration yaml = new YamlConfiguration();
            yaml.set("last-round-id", lastRoundId);
            yaml.save(stateFile);
        } catch (IOException ex) {
            plugin.getLogger().log(Level.WARNING, "Could not save the manhunt round counter", ex);
        }
    }
}
