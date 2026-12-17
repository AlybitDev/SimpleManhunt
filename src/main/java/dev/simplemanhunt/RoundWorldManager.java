package dev.simplemanhunt;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.WorldType;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.logging.Level;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Creates a brand-new overworld/nether/end world set for every manhunt round and
 * removes the previous round's worlds once nobody is inside them anymore.
 */
public final class RoundWorldManager {

    public static final String WORLD_PREFIX = "smh_round_";
    private static final Pattern ROUND_DIRECTORY = Pattern.compile("^smh_round_(\\d+)(?:_nether|_end)?$");

    private final SimpleManhuntPlugin plugin;
    private final File stateFile;
    private final SecureRandom random = new SecureRandom();

    private int lastRoundId;
    private RoundWorlds current;

    public RoundWorldManager(SimpleManhuntPlugin plugin) {
        this.plugin = plugin;
        this.stateFile = new File(plugin.getDataFolder(), "state.yml");
    }

    /**
     * Loads the round counter, deletes leftover round worlds from an earlier server
     * run, and creates the first fresh world set for this run.
     */
    public void initialize() {
        loadState();

        int highestStaleId = cleanupStaleWorlds();
        if (highestStaleId > lastRoundId) {
            lastRoundId = highestStaleId;
            saveState();
        }

        current = createFreshRound();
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
     * Makes the freshly created round current and unloads/deletes the old one.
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
        File folder = world.getWorldFolder();

        if (!Bukkit.unloadWorld(world, false)) {
            plugin.getLogger().warning("Could not unload old round world '" + name + "'. Its folder was left on disk.");
            return;
        }

        deleteLater(folder.toPath());
    }

    /**
     * Removes a half-created world synchronously. This only happens if world
     * creation failed partway through.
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

    private void deleteLater(Path directory) {
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                deleteRecursively(directory);
            } catch (IOException ex) {
                plugin.getLogger().log(Level.WARNING, "Could not delete old world folder " + directory, ex);
            }
        });
    }

    /**
     * Looks for world folders left behind by a crash or an unclean shutdown.
     * Both the classic Spigot layout and Paper 26.x's per-dimension layout are
     * scanned. Loaded worlds are never touched.
     */
    private int cleanupStaleWorlds() {
        Set<Path> scanRoots = new LinkedHashSet<>();
        scanRoots.add(Bukkit.getWorldContainer().toPath().toAbsolutePath().normalize());

        for (World world : Bukkit.getWorlds()) {
            Path parent = world.getWorldFolder().toPath().toAbsolutePath().normalize().getParent();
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
                    staleDirectories.add(child.toAbsolutePath().normalize());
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
            plugin.getLogger().info("Removing stale manhunt world folder " + directory.getFileName());
            deleteLater(directory);
        }
        return highestId;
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
