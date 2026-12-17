package dev.simplemanhunt;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.scheduler.BukkitTask;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Gives every Hunter a tracking compass that points at the nearest living
 * Runner. When all living Runners are in another dimension, the compass points
 * at the portal in the Hunter's dimension that the Runners used to leave it.
 */
final class TrackingCompass {

    private static final long UPDATE_PERIOD_TICKS = 10L;

    private final SimpleManhuntPlugin plugin;
    private final ManhuntGame game;
    private final NamespacedKey compassKey;

    /**
     * For each Runner, the last portal they entered in each dimension. The key
     * is the origin world UUID and the value is the portal location in that
     * world.
     */
    private final Map<UUID, Map<UUID, Location>> portalEntries = new HashMap<>();
    /** Last target sent to each Hunter, so unchanged targets do not spam packets. */
    private final Map<UUID, Location> lastTargets = new HashMap<>();
    private BukkitTask updateTask;

    TrackingCompass(SimpleManhuntPlugin plugin, ManhuntGame game) {
        this.plugin = plugin;
        this.game = game;
        this.compassKey = new NamespacedKey(plugin, "tracking_compass");
    }

    void start() {
        if (updateTask != null) {
            return;
        }
        updateTask = Bukkit.getScheduler().runTaskTimer(
                plugin, this::updateOnlinePlayers, UPDATE_PERIOD_TICKS, UPDATE_PERIOD_TICKS);
    }

    void shutdown() {
        if (updateTask != null) {
            updateTask.cancel();
            updateTask = null;
        }
        clearRound();
    }

    /**
     * Removes any tracking compasses and portal history when a new round
     * begins, a round ends, or the plugin is reset/disabled.
     */
    void clearRound() {
        removeFromAllPlayers();
        portalEntries.clear();
        lastTargets.clear();
    }

    boolean isTrackingCompass(ItemStack item) {
        if (item == null || item.getType() != Material.COMPASS || !item.hasItemMeta()) {
            return false;
        }
        ItemMeta meta = item.getItemMeta();
        return meta != null && meta.getPersistentDataContainer().has(compassKey, PersistentDataType.BYTE);
    }

    void stripFrom(Player player) {
        if (player == null) {
            return;
        }
        PlayerInventory inventory = player.getInventory();
        for (int slot = 0; slot < inventory.getSize(); slot++) {
            if (isTrackingCompass(inventory.getItem(slot))) {
                inventory.setItem(slot, null);
            }
        }
        if (isTrackingCompass(player.getItemOnCursor())) {
            player.setItemOnCursor(null);
        }
    }

    void handleJoin(Player player) {
        stripFrom(player);
        forget(player.getUniqueId());
    }

    void handleQuit(Player player) {
        stripFrom(player);
        forget(player.getUniqueId());
    }

    void handleRunnerEliminated(Player player) {
        stripFrom(player);
        forget(player.getUniqueId());
    }

    void removeFromDrops(List<ItemStack> drops) {
        if (drops != null) {
            drops.removeIf(this::isTrackingCompass);
        }
    }

    void giveToHunters() {
        for (Player hunter : game.getHunters()) {
            resetCompass(hunter);
        }
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (game.getRole(player.getUniqueId()) != Role.HUNTER || game.shouldBeRoundSpectator(player)) {
                stripFrom(player);
                forget(player.getUniqueId());
            }
        }
    }

    void handleRespawn(Player player) {
        if (!isActiveHunter(player)) {
            return;
        }
        resetCompass(player);
    }

    /**
     * Records the origin portal when a living Runner enters a portal inside the
     * current round world set. The portal location is snapped to the center of
     * the portal block so compasses point at the portal itself.
     */
    void recordPortalEntry(Player player, Location origin) {
        if (game.getState() != GameState.ACTIVE) {
            return;
        }
        UUID id = player.getUniqueId();
        if (game.getRole(id) != Role.RUNNER || game.shouldBeRoundSpectator(player)) {
            return;
        }
        if (origin == null || origin.getWorld() == null) {
            return;
        }

        World originWorld = origin.getWorld();
        Location portal = origin.clone();
        portal.setYaw(0f);
        portal.setPitch(0f);
        portal.setX(Math.floor(portal.getX()) + 0.5);
        portal.setZ(Math.floor(portal.getZ()) + 0.5);
        portalEntries.computeIfAbsent(id, ignored -> new HashMap<>()).put(originWorld.getUID(), portal);
    }

    private void updateOnlinePlayers() {
        GameState state = game.getState();
        if (state != GameState.COUNTDOWN && state != GameState.ACTIVE) {
            return;
        }

        Set<UUID> hunterIds = new HashSet<>();
        for (Player hunter : game.getHunters()) {
            hunterIds.add(hunter.getUniqueId());
        }

        for (Player player : Bukkit.getOnlinePlayers()) {
            UUID id = player.getUniqueId();
            if (hunterIds.contains(id)) {
                ensureSingleCompass(player);
                updateTarget(player);
            } else if (hasAnyTrackingCompass(player)) {
                stripFrom(player);
                lastTargets.remove(id);
            }
        }
    }

    private boolean isActiveHunter(Player player) {
        UUID id = player.getUniqueId();
        return game.getRole(id) == Role.HUNTER && !game.shouldBeRoundSpectator(player);
    }

    private void resetCompass(Player hunter) {
        stripFrom(hunter);
        addCompass(hunter);
        lastTargets.remove(hunter.getUniqueId());
        updateTarget(hunter);
    }

    private void ensureSingleCompass(Player hunter) {
        int count = 0;
        PlayerInventory inventory = hunter.getInventory();
        for (int slot = 0; slot < inventory.getSize(); slot++) {
            if (isTrackingCompass(inventory.getItem(slot))) {
                count++;
            }
        }
        if (isTrackingCompass(hunter.getItemOnCursor())) {
            count++;
        }
        if (count == 1) {
            return;
        }
        stripFrom(hunter);
        addCompass(hunter);
    }

    private boolean hasAnyTrackingCompass(Player player) {
        PlayerInventory inventory = player.getInventory();
        for (int slot = 0; slot < inventory.getSize(); slot++) {
            if (isTrackingCompass(inventory.getItem(slot))) {
                return true;
            }
        }
        return isTrackingCompass(player.getItemOnCursor());
    }

    private void addCompass(Player hunter) {
        PlayerInventory inventory = hunter.getInventory();
        ItemStack compass = createTrackingCompass();
        if (inventory.firstEmpty() == -1) {
            if (inventory.getItemInOffHand().getType() == Material.AIR) {
                inventory.setItemInOffHand(compass);
            }
        } else {
            inventory.addItem(compass);
        }
    }

    private ItemStack createTrackingCompass() {
        ItemStack compass = new ItemStack(Material.COMPASS);
        ItemMeta meta = compass.getItemMeta();
        if (meta != null) {
            meta.setDisplayName("§bRunner Tracker");
            meta.setLore(List.of(
                    "§7Points to the nearest §cRunner§7.",
                    "§7If they leave your dimension, points to the portal they went in."));
            meta.getPersistentDataContainer().set(compassKey, PersistentDataType.BYTE, (byte) 1);
            compass.setItemMeta(meta);
        }
        return compass;
    }

    private void updateTarget(Player hunter) {
        Location target = findTarget(hunter);
        if (target == null) {
            // No Runner in this dimension and no portal entry recorded here.
            target = hunter.getLocation().clone();
        }
        target.setYaw(0f);
        target.setPitch(0f);

        UUID id = hunter.getUniqueId();
        Location previous = lastTargets.get(id);
        if (previous != null && sameTarget(previous, target)) {
            return;
        }
        hunter.setCompassTarget(target);
        lastTargets.put(id, target.clone());
    }

    private Location findTarget(Player hunter) {
        World hunterWorld = hunter.getWorld();
        Location hunterLocation = hunter.getLocation();
        List<Player> runners = game.getAliveRunners();

        Player nearestRunner = null;
        double nearestRunnerDistance = Double.MAX_VALUE;
        for (Player runner : runners) {
            if (!runner.getWorld().equals(hunterWorld)) {
                continue;
            }
            double distance = runner.getLocation().distanceSquared(hunterLocation);
            if (distance < nearestRunnerDistance) {
                nearestRunnerDistance = distance;
                nearestRunner = runner;
            }
        }
        if (nearestRunner != null) {
            return nearestRunner.getLocation().clone();
        }

        Location nearestPortal = null;
        double nearestPortalDistance = Double.MAX_VALUE;
        UUID hunterWorldId = hunterWorld.getUID();
        for (Player runner : runners) {
            Map<UUID, Location> entries = portalEntries.get(runner.getUniqueId());
            if (entries == null) {
                continue;
            }
            Location portal = entries.get(hunterWorldId);
            if (portal == null || portal.getWorld() == null || !portal.getWorld().equals(hunterWorld)) {
                continue;
            }
            double distance = portal.distanceSquared(hunterLocation);
            if (distance < nearestPortalDistance) {
                nearestPortalDistance = distance;
                nearestPortal = portal;
            }
        }
        return nearestPortal != null ? nearestPortal.clone() : null;
    }

    private static boolean sameTarget(Location a, Location b) {
        if (a.getWorld() == null || b.getWorld() == null) {
            return a.getWorld() == b.getWorld()
                    && Double.compare(a.getX(), b.getX()) == 0
                    && Double.compare(a.getY(), b.getY()) == 0
                    && Double.compare(a.getZ(), b.getZ()) == 0;
        }
        return a.getWorld().getUID().equals(b.getWorld().getUID())
                && Double.compare(a.getX(), b.getX()) == 0
                && Double.compare(a.getY(), b.getY()) == 0
                && Double.compare(a.getZ(), b.getZ()) == 0;
    }

    private void removeFromAllPlayers() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            stripFrom(player);
        }
    }

    private void forget(UUID playerId) {
        portalEntries.remove(playerId);
        lastTargets.remove(playerId);
    }
}
