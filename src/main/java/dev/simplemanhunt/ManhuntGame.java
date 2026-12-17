package dev.simplemanhunt;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.EnderDragon;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.potion.PotionEffect;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import java.util.stream.Collectors;

/**
 * Holds the whole manhunt round state machine: waiting -> countdown -> active
 * -> cooldown -> fresh world -> waiting.
 */
public final class ManhuntGame {

    public static final String PREFIX = ChatColor.DARK_GRAY + "[" + ChatColor.AQUA + ChatColor.BOLD
            + "Manhunt" + ChatColor.DARK_GRAY + "] " + ChatColor.RESET;

    private static final int TELEPORT_RETRY_ATTEMPTS = 20;
    private static final long TELEPORT_RETRY_DELAY_TICKS = 2L;

    private final SimpleManhuntPlugin plugin;
    private final RoundWorldManager worlds;
    private final ManhuntGui gui;
    private final TrackingCompass trackingCompass;

    /** Assigned roles. Anyone missing from this map defaults to HUNTER. */
    private final Map<UUID, Role> roles = new HashMap<>();
    /** Runners who died or disconnected during the current round. */
    private final Set<UUID> eliminatedRunners = new HashSet<>();
    /** Players who joined after the countdown started; spectators until the reset. */
    private final Set<UUID> roundSpectators = new HashSet<>();
    /** Players currently being teleported by this plugin (bypasses the freeze). */
    private final Set<UUID> internalTeleports = new HashSet<>();

    private GameState state = GameState.WAITING;
    private int countdownRemaining;
    private int cooldownRemaining;
    private Winner lastWinner;
    private BukkitTask countdownTask;
    private BukkitTask cooldownTask;

    /** False only when a reset failed and the old world had to be reused. */
    private boolean freshWorldReady = true;
    /** Target world set while players are being moved during RESETTING. */
    private RoundWorlds pendingResetRound;
    /** True when the pending reset could not create a new world and reuses the current one. */
    private boolean pendingResetUsesExistingWorld;
    private int resetAttempt;
    private BukkitTask resetRetryTask;

    public ManhuntGame(SimpleManhuntPlugin plugin, RoundWorldManager worlds, ManhuntGui gui) {
        this.plugin = plugin;
        this.worlds = worlds;
        this.gui = gui;
        this.trackingCompass = new TrackingCompass(plugin, this);
        this.gui.attach(this);
    }

    public void initialize() {
        state = GameState.WAITING;
        freshWorldReady = true;
        trackingCompass.start();
    }

    public boolean isFreshWorldReady() {
        return freshWorldReady;
    }

    public boolean isTrackingCompass(ItemStack item) {
        return trackingCompass.isTrackingCompass(item);
    }

    // ------------------------------------------------------------------
    // Queries
    // ------------------------------------------------------------------

    public GameState getState() {
        return state;
    }

    public int getCountdownRemaining() {
        return countdownRemaining;
    }

    public int getCooldownRemaining() {
        return cooldownRemaining;
    }

    public Winner getLastWinner() {
        return lastWinner;
    }

    public RoundWorldManager getWorlds() {
        return worlds;
    }

    public Role getRole(UUID playerId) {
        return roles.getOrDefault(playerId, Role.HUNTER);
    }

    public boolean isRoundSpectator(Player player) {
        return roundSpectators.contains(player.getUniqueId());
    }

    public boolean isEliminatedRunner(UUID playerId) {
        return eliminatedRunners.contains(playerId);
    }

    public boolean isInternalTeleport(Player player) {
        return internalTeleports.contains(player.getUniqueId());
    }

    /**
     * Players are frozen while teams are being chosen and during the countdown.
     */
    public boolean isFrozen(Player player) {
        return state == GameState.WAITING || state == GameState.COUNTDOWN || state == GameState.RESETTING;
    }

    /**
     * True for eliminated runners and for people who joined after the round
     * started. They spectate until the world resets.
     */
    public boolean shouldBeRoundSpectator(Player player) {
        UUID id = player.getUniqueId();
        return roundSpectators.contains(id) || eliminatedRunners.contains(id);
    }

    public ChatColor usernameColor(Player player) {
        if (roundSpectators.contains(player.getUniqueId())) {
            return ChatColor.GRAY;
        }
        return getRole(player.getUniqueId()).color();
    }

    /** Legacy-formatted colored username, e.g. §9Steve or §cAlex. */
    public String displayName(Player player) {
        return usernameColor(player) + player.getName();
    }

    public List<Player> getAliveRunners() {
        List<Player> result = new ArrayList<>();
        for (Player player : Bukkit.getOnlinePlayers()) {
            UUID id = player.getUniqueId();
            if (getRole(id) == Role.RUNNER && !eliminatedRunners.contains(id) && !roundSpectators.contains(id)) {
                result.add(player);
            }
        }
        result.sort((a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        return result;
    }

    public List<Player> getHunters() {
        List<Player> result = new ArrayList<>();
        for (Player player : Bukkit.getOnlinePlayers()) {
            UUID id = player.getUniqueId();
            if (getRole(id) == Role.HUNTER && !eliminatedRunners.contains(id) && !roundSpectators.contains(id)) {
                result.add(player);
            }
        }
        result.sort((a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        return result;
    }

    public Location overworldSpawn() {
        RoundWorlds current = worlds.getCurrent();
        World overworld = current != null ? current.overworld() : null;
        if (overworld == null) {
            overworld = Bukkit.getWorlds().get(0);
        }
        Location spawn = overworld.getSpawnLocation().clone();
        spawn.setYaw(0f);
        spawn.setPitch(0f);
        return spawn;
    }

    // ------------------------------------------------------------------
    // Identity / freeze helpers
    // ------------------------------------------------------------------

    public void applyIdentity(Player player) {
        String coloredName = displayName(player);
        player.setDisplayName(coloredName);
        player.setPlayerListName(coloredName);
    }

    /**
     * Teleports a player on behalf of the plugin, bypassing the freeze guard.
     *
     * @return true if Bukkit reports that the teleport succeeded
     */
    public boolean teleportInternal(Player player, Location destination) {
        UUID id = player.getUniqueId();
        internalTeleports.add(id);
        try {
            return player.teleport(destination);
        } finally {
            internalTeleports.remove(id);
        }
    }

    private boolean isInCurrentRoundOverworld(Player player) {
        RoundWorlds current = worlds.getCurrent();
        return current != null && current.overworld() != null && player.getWorld().equals(current.overworld());
    }

    /**
     * Teleports a player to the current round overworld. If another plugin
     * cancels the teleport, retries a few times instead of pretending the
     * placement succeeded.
     */
    private void placeInOverworldOrRetry(Player player, Location destination, String context) {
        if (teleportInternal(player, destination) || isInCurrentRoundOverworld(player)) {
            return;
        }
        plugin.getLogger().warning("Could not teleport " + player.getName() + " to the round world (" + context + "). Retrying.");
        scheduleTeleportRetry(player, destination.clone(), context, 1);
    }

    private void scheduleTeleportRetry(Player player, Location destination, String context, int attempt) {
        if (attempt > TELEPORT_RETRY_ATTEMPTS) {
            plugin.getLogger().severe("Giving up teleporting " + player.getName() + " after "
                    + TELEPORT_RETRY_ATTEMPTS + " attempts (" + context + ").");
            if (player.isOnline()) {
                message(player, "§cCould not teleport you into the manhunt world (" + context
                        + "). Please reconnect or contact an operator.");
            }
            return;
        }

        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!player.isOnline()) {
                return;
            }
            if (state == GameState.RESETTING) {
                // The reset flow re-places every online player once it finishes.
                return;
            }
            RoundWorlds current = worlds.getCurrent();
            if (current == null || destination.getWorld() == null || !destination.getWorld().equals(current.overworld())) {
                // The destination belongs to a retired round; drop the stale retry.
                return;
            }
            if (teleportInternal(player, destination) || isInCurrentRoundOverworld(player)) {
                return;
            }
            scheduleTeleportRetry(player, destination, context, attempt + 1);
        }, TELEPORT_RETRY_DELAY_TICKS);
    }

    public void freeze(Player player) {
        if (player.getGameMode() != GameMode.SPECTATOR) {
            player.setWalkSpeed(0f);
        }
        player.setFlySpeed(0f);
        player.setSprinting(false);
    }

    public void unfreezeSpeeds(Player player) {
        player.setWalkSpeed(0.2f);
        player.setFlySpeed(0.1f);
        if (player.getGameMode() != GameMode.SPECTATOR) {
            player.setSprinting(false);
            player.setAllowFlight(false);
            player.setFlying(false);
        }
    }

    private void resetPlayerState(Player player) {
        PlayerInventory inventory = player.getInventory();
        inventory.clear();
        inventory.setArmorContents(new ItemStack[4]);
        inventory.setItemInOffHand(null);

        player.setTotalExperience(0);
        player.setExp(0f);
        player.setLevel(0);
        for (PotionEffect effect : new ArrayList<>(player.getActivePotionEffects())) {
            player.removePotionEffect(effect.getType());
        }

        player.setFireTicks(0);
        player.setFallDistance(0f);
        player.setVelocity(new Vector(0, 0, 0));
        player.setFoodLevel(20);
        player.setSaturation(20f);
        player.setExhaustion(0f);
        player.setAbsorptionAmount(0.0);
        player.setRemainingAir(player.getMaximumAir());
        // Only switch when needed: on Spigot, changing game mode closes an open
        // inventory, and the operator may be looking at the team GUI right now.
        if (player.getGameMode() != GameMode.SURVIVAL) {
            player.setGameMode(GameMode.SURVIVAL);
        }
        player.setAllowFlight(false);
        player.setFlying(false);
        player.setInvulnerable(false);
        player.setWalkSpeed(0.2f);
        player.setFlySpeed(0.1f);

        double maxHealth = 20.0;
        AttributeInstance maxHealthAttribute = player.getAttribute(Attribute.MAX_HEALTH);
        if (maxHealthAttribute != null) {
            maxHealth = maxHealthAttribute.getValue();
        }
        player.setHealth(Math.max(1.0, maxHealth));
    }

    /**
     * Places a player in the waiting lobby without destroying their saved
     * inventory, experience or effects. State is only reset when an operator
     * explicitly starts a round or when the round-world reset happens.
     */
    private void prepareWaitingPlayer(Player player, boolean showTitle) {
        if (player.isDead()) {
            player.spigot().respawn();
        }
        if (player.getGameMode() != GameMode.SURVIVAL) {
            player.setGameMode(GameMode.SURVIVAL);
        }
        player.setFireTicks(0);
        player.setFallDistance(0f);
        player.setVelocity(new Vector(0, 0, 0));
        freeze(player);
        placeInOverworldOrRetry(player, overworldSpawn(), "lobby placement");
        applyIdentity(player);

        if (showTitle) {
            player.sendTitle("§b§lMANHUNT", "§7Waiting for an operator to start...", 10, 50, 10);
        }
    }

    /**
     * Turns a mid-round joiner into a spectator without clearing their saved
     * inventory, experience or effects.
     */
    private void makeRoundSpectator(Player player, String subtitle) {
        if (player.getGameMode() != GameMode.SPECTATOR) {
            player.setGameMode(GameMode.SPECTATOR);
        }
        unfreezeSpeeds(player);
        placeInOverworldOrRetry(player, overworldSpawn(), "spectator placement");
        applyIdentity(player);
        player.sendTitle("§7§lSPECTATOR", "§7" + subtitle, 10, 50, 10);
    }

    // ------------------------------------------------------------------
    // Join / quit / role selection
    // ------------------------------------------------------------------

    public void handleJoin(Player player) {
        UUID id = player.getUniqueId();
        trackingCompass.handleJoin(player);

        if (state == GameState.COUNTDOWN || state == GameState.ACTIVE || state == GameState.COOLDOWN) {
            roundSpectators.add(id);
            eliminatedRunners.remove(id);
            makeRoundSpectator(player, "You joined while the manhunt was in progress.");
            plugin.getLogger().info(player.getName() + " joined mid-round as a spectator.");
        } else if (state == GameState.RESETTING && pendingResetRound != null) {
            roundSpectators.remove(id);
            eliminatedRunners.remove(id);
            if (!placePlayerForReset(player, pendingResetRound, true) && resetRetryTask == null) {
                resetRetryTask = Bukkit.getScheduler().runTaskLater(
                        plugin, this::attemptResetPlacement, TELEPORT_RETRY_DELAY_TICKS);
            }
            gui.refreshOpenNextTick();
            return;
        } else {
            // WAITING: everyone defaults to Hunter. Roles chosen by the operator
            // earlier in the lobby are kept if a player reconnects before the start.
            roundSpectators.remove(id);
            eliminatedRunners.remove(id);
            prepareWaitingPlayer(player, true);
        }

        gui.refreshOpenNextTick();
    }

    public void handleQuit(Player player) {
        UUID id = player.getUniqueId();
        internalTeleports.remove(id);
        trackingCompass.handleQuit(player);

        if (state == GameState.COUNTDOWN || state == GameState.ACTIVE) {
            if (roundSpectators.remove(id)) {
                gui.refreshOpenNextTick();
                return;
            }

            if (getRole(id) == Role.RUNNER && !eliminatedRunners.contains(id)) {
                eliminatedRunners.add(id);
                String name = displayName(player);
                int remaining = getAliveRunners().size();

                if (state == GameState.ACTIVE) {
                    broadcast(name + " §cleft the game and was eliminated! §7Runners remaining: §c" + remaining);
                    if (remaining == 0) {
                        endRound(Winner.HUNTERS);
                    }
                } else if (remaining == 0) {
                    broadcast(name + " §cleft during the countdown. §7No runners remain!");
                    endRound(Winner.HUNTERS);
                } else {
                    broadcast(name + " §cleft during the countdown and was eliminated! §7Runners remaining: §c" + remaining);
                }
            }
        } else if (state == GameState.COOLDOWN) {
            roundSpectators.remove(id);
        }

        gui.refreshOpenNextTick();
    }

    public void toggleRole(UUID targetId, Player actor) {
        if (state != GameState.WAITING) {
            message(actor, "§cTeams are locked once the countdown starts.");
            actor.playSound(actor.getLocation(), Sound.UI_BUTTON_CLICK, 0.5f, 0.6f);
            return;
        }

        Player target = Bukkit.getPlayer(targetId);
        if (target == null) {
            message(actor, "§cThat player is no longer online.");
            gui.refreshOpen();
            return;
        }

        Role nextRole = getRole(targetId).other();
        roles.put(targetId, nextRole);
        applyIdentity(target);

        message(actor, "§7Set " + nextRole.color() + target.getName() + " §7to "
                + nextRole.color() + nextRole.label() + "§7.");
        if (!target.equals(actor)) {
            message(target, "§7You have been set to " + nextRole.color() + nextRole.label() + "§7.");
        }
        actor.playSound(actor.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, nextRole == Role.RUNNER ? 1.3f : 0.8f);
        gui.refreshOpen();
    }

    // ------------------------------------------------------------------
    // Starting / countdown
    // ------------------------------------------------------------------

    public boolean requestStart(CommandSender actor) {
        switch (state) {
            case COUNTDOWN -> {
                message(actor, "§eThe countdown is already running.");
                return false;
            }
            case ACTIVE -> {
                message(actor, "§cThe manhunt is already running.");
                return false;
            }
            case COOLDOWN -> {
                message(actor, "§eThe round has ended. A new world arrives in §c" + cooldownRemaining + "s§e.");
                return false;
            }
            case RESETTING -> {
                message(actor, "§eThe world is being reset. Please wait.");
                return false;
            }
            case WAITING -> {
                // Continue below.
            }
        }

        if (!freshWorldReady) {
            message(actor, "§cThe last world reset failed, so no fresh world is ready. Run §e/manhunt reset§c to try again.");
            return false;
        }
        if (Bukkit.getOnlinePlayers().isEmpty()) {
            message(actor, "§cNo players are online.");
            return false;
        }
        if (getAliveRunners().isEmpty()) {
            message(actor, "§cAssign at least one runner in the GUI (§e/manhunt gui§c) before starting.");
            return false;
        }
        if (!ensurePlayersInRoundWorld(actor)) {
            return false;
        }

        startCountdown();
        return true;
    }

    public void requestWorldReset(CommandSender actor) {
        if (state != GameState.WAITING) {
            message(actor, "§cA fresh world can only be generated while waiting for a manhunt to start.");
            return;
        }
        message(actor, "§eRegenerating the round world and resetting teams...");
        resetRound();
    }

    /**
     * Validates that every online player can actually be placed in the current
     * round overworld before the countdown resets their state. A teleport
     * cancelled by another plugin must not result in starting a round where a
     * player is still stranded in the lobby/default world.
     */
    private boolean ensurePlayersInRoundWorld(CommandSender actor) {
        RoundWorlds current = worlds.getCurrent();
        if (current == null || current.overworld() == null) {
            message(actor, "§cNo round world is loaded.");
            return false;
        }

        Location spawn = spawnOf(current.overworld());
        for (Player player : new ArrayList<>(Bukkit.getOnlinePlayers())) {
            if (player.getWorld().equals(current.overworld())) {
                continue;
            }
            freeze(player);
            if (!teleportInternal(player, spawn)) {
                message(actor, "§cCould not move §e" + player.getName()
                        + "§c into the round world. Try again or check other plugins.");
                return false;
            }
        }
        return true;
    }

    private void startCountdown() {
        cancelTasks();
        lastWinner = null;

        // The operator explicitly starts the round now, so this is the point
        // where participants get a clean inventory/health/effects state. Lobby
        // joins and mid-round spectator joins intentionally do not wipe state.
        for (Player player : new ArrayList<>(Bukkit.getOnlinePlayers())) {
            if (player.isDead()) {
                player.spigot().respawn();
            }
            resetPlayerState(player);
            freeze(player);
            applyIdentity(player);
        }

        state = GameState.COUNTDOWN;
        countdownRemaining = plugin.getCountdownSeconds();
        trackingCompass.giveToHunters();
        broadcast("§eManhunt starting in §c" + countdownRemaining + " §eseconds! §7Teams are locked.");
        showCountdown(countdownRemaining);

        countdownTask = Bukkit.getScheduler().runTaskTimer(plugin, this::countdownTick, 20L, 20L);
        gui.refreshOpen();
    }

    private void showCountdown(int seconds) {
        for (Player player : Bukkit.getOnlinePlayers()) {
            player.sendTitle("§e§l" + seconds, "§7Manhunt starts in...", 0, 25, 5);
            player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_HAT, 1f, 1f);
        }
    }

    private void countdownTick() {
        if (state != GameState.COUNTDOWN) {
            cancelCountdownTask();
            return;
        }

        countdownRemaining--;
        if (countdownRemaining <= 0) {
            beginActive();
            return;
        }

        showCountdown(countdownRemaining);
        gui.refreshOpen();
    }

    private void beginActive() {
        if (state != GameState.COUNTDOWN) {
            return;
        }

        cancelCountdownTask();
        state = GameState.ACTIVE;
        countdownRemaining = 0;

        for (Player player : new ArrayList<>(Bukkit.getOnlinePlayers())) {
            UUID id = player.getUniqueId();
            if (roundSpectators.contains(id)) {
                player.setGameMode(GameMode.SPECTATOR);
                applyIdentity(player);
                unfreezeSpeeds(player);
                player.sendTitle("§7§lSPECTATING", "§7Wait for the next round to play.", 5, 40, 10);
            } else {
                if (player.isDead()) {
                    player.spigot().respawn();
                }
                if (player.getGameMode() != GameMode.SURVIVAL) {
                    player.setGameMode(GameMode.SURVIVAL);
                }
                applyIdentity(player);
                unfreezeSpeeds(player);
                player.sendTitle("§a§lGO!", "§7The manhunt has begun!", 0, 35, 10);
                player.playSound(player.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1f, 1f);
            }
        }

        trackingCompass.giveToHunters();

        int runners = getAliveRunners().size();
        int hunters = getHunters().size();
        broadcast("§a§lGO! §7The manhunt has begun. §9Hunters: " + hunters + " §8| §cRunners: " + runners);
        gui.refreshOpen();

        if (runners == 0) {
            endRound(Winner.HUNTERS);
        }
    }

    // ------------------------------------------------------------------
    // Active round events
    // ------------------------------------------------------------------

    public void handlePlayerDeath(PlayerDeathEvent event) {
        trackingCompass.removeFromDrops(event.getDrops());
        if (state != GameState.ACTIVE && state != GameState.COOLDOWN) {
            return;
        }

        Player player = event.getEntity();
        UUID id = player.getUniqueId();
        if (getRole(id) != Role.RUNNER) {
            // Hunters simply respawn normally.
            return;
        }
        if (roundSpectators.contains(id) || !eliminatedRunners.add(id)) {
            return;
        }
        trackingCompass.handleRunnerEliminated(player);

        if (state == GameState.ACTIVE) {
            int remaining = getAliveRunners().size();
            broadcast(displayName(player) + " §cwas eliminated! §7Runners remaining: §c" + remaining);

            for (Player online : Bukkit.getOnlinePlayers()) {
                online.sendTitle("§c§lRUNNER ELIMINATED",
                        "§7" + player.getName() + " §7is now spectating. §c" + remaining + " §7remaining.",
                        5, 40, 10);
                online.playSound(online.getLocation(), Sound.ENTITY_BLAZE_DEATH, 0.7f, 1.2f);
            }
            gui.refreshOpen();

            if (remaining == 0) {
                endRound(Winner.HUNTERS);
            }
        }

        scheduleRunnerSpectator(player);
    }

    private void scheduleRunnerSpectator(Player player) {
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!player.isOnline()) {
                return;
            }
            if (state != GameState.COUNTDOWN && state != GameState.ACTIVE && state != GameState.COOLDOWN) {
                return;
            }
            if (!shouldBeRoundSpectator(player)) {
                return;
            }
            if (player.isDead()) {
                player.spigot().respawn();
            }
            scheduleSpectator(player);
        });
    }

    private void scheduleSpectator(Player player) {
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!player.isOnline()) {
                return;
            }
            if (state != GameState.COUNTDOWN && state != GameState.ACTIVE && state != GameState.COOLDOWN) {
                return;
            }
            if (!shouldBeRoundSpectator(player)) {
                return;
            }
            trackingCompass.stripFrom(player);
            if (player.getGameMode() != GameMode.SPECTATOR) {
                player.setGameMode(GameMode.SPECTATOR);
            }
            unfreezeSpeeds(player);
            placeInOverworldOrRetry(player, overworldSpawn(), "spectator placement");
            applyIdentity(player);
        });
    }

    public void handleRespawn(PlayerRespawnEvent event) {
        if (state != GameState.COUNTDOWN && state != GameState.ACTIVE && state != GameState.COOLDOWN) {
            return;
        }

        Player player = event.getPlayer();

        // Every respawn during a round, including hunters, stays inside the
        // current round's overworld. Without this, vanilla's default respawn
        // logic could place the player in the server's lobby world because the
        // round worlds are separate custom dimensions.
        event.setRespawnLocation(overworldSpawn());

        if (shouldBeRoundSpectator(player)) {
            scheduleSpectator(player);
            return;
        }

        // Hunters (and anyone else still playing) respawn normally in Survival.
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!player.isOnline()) {
                return;
            }
            if (state != GameState.COUNTDOWN && state != GameState.ACTIVE && state != GameState.COOLDOWN) {
                return;
            }
            if (!shouldBeRoundSpectator(player)) {
                if (player.getGameMode() != GameMode.SURVIVAL) {
                    player.setGameMode(GameMode.SURVIVAL);
                }
                applyIdentity(player);
                if (state == GameState.COUNTDOWN || state == GameState.ACTIVE) {
                    trackingCompass.handleRespawn(player);
                }
            }
        });
    }

    public void handleEntityDeath(EntityDeathEvent event) {
        if (state != GameState.ACTIVE) {
            return;
        }
        if (!(event.getEntity() instanceof EnderDragon)) {
            return;
        }

        RoundWorlds current = worlds.getCurrent();
        if (current == null || current.end() == null || !event.getEntity().getWorld().equals(current.end())) {
            return;
        }

        endRound(Winner.RUNNERS);
    }

    /**
     * Keeps Nether and End portals inside the current round's fresh world set.
     * Paper 26.x and Spigot both fire PlayerPortalEvent for these portals.
     */
    public void redirectPortal(PlayerPortalEvent event) {
        RoundWorlds current = worlds.getCurrent();
        if (current == null) {
            return;
        }

        Location from = event.getFrom();
        Location to = event.getTo();
        if (from == null || to == null || from.getWorld() == null || to.getWorld() == null) {
            return;
        }

        World fromWorld = from.getWorld();
        PlayerTeleportEvent.TeleportCause cause = event.getCause();
        boolean redirected = false;

        if (cause == PlayerTeleportEvent.TeleportCause.NETHER_PORTAL) {
            // The coordinates in 'to' are already scaled by vanilla for the
            // destination dimension; only the destination world is swapped.
            if (fromWorld.equals(current.overworld())) {
                Location destination = to.clone();
                destination.setWorld(current.nether());
                event.setTo(destination);
                redirected = true;
            } else if (fromWorld.equals(current.nether())) {
                Location destination = to.clone();
                destination.setWorld(current.overworld());
                event.setTo(destination);
                redirected = true;
            }
        } else if (cause == PlayerTeleportEvent.TeleportCause.END_PORTAL) {
            if (fromWorld.equals(current.overworld())) {
                Location destination = to.clone();
                destination.setWorld(current.end());
                event.setTo(destination);
                redirected = true;
            } else if (fromWorld.equals(current.end())) {
                event.setTo(overworldSpawn());
                redirected = true;
            }
        }

        if (redirected) {
            trackingCompass.recordPortalEntry(event.getPlayer(), from);
        }
    }

    // ------------------------------------------------------------------
    // Ending the round, cooldown and reset
    // ------------------------------------------------------------------

    public void endRound(Winner winner) {
        if (state != GameState.ACTIVE && state != GameState.COUNTDOWN) {
            return;
        }

        cancelCountdownTask();
        countdownRemaining = 0;
        lastWinner = winner;

        String title;
        String subtitle;
        Sound sound;
        if (winner == Winner.RUNNERS) {
            title = "§a§lRUNNERS WIN!";
            subtitle = "§7The Ender Dragon has been defeated.";
            sound = Sound.UI_TOAST_CHALLENGE_COMPLETE;
        } else {
            title = "§9§lHUNTERS WIN!";
            subtitle = "§7All runners have been eliminated.";
            sound = Sound.ENTITY_ENDER_DRAGON_GROWL;
        }

        beginCooldown(title, subtitle, sound);
    }

    private void beginCooldown(String title, String subtitle, Sound sound) {
        state = GameState.COOLDOWN;
        cooldownRemaining = plugin.getResetCooldownSeconds();
        trackingCompass.clearRound();

        for (Player player : Bukkit.getOnlinePlayers()) {
            player.sendTitle(title, subtitle + " §fResetting in §e" + cooldownRemaining + "s", 5, 50, 10);
            player.playSound(player.getLocation(), sound, 1f, 1f);
        }
        broadcast(title + " " + subtitle + " §7New world in §e" + cooldownRemaining + "s§7.");
        gui.refreshOpen();

        cooldownTask = Bukkit.getScheduler().runTaskTimer(plugin, this::cooldownTick, 20L, 20L);
    }

    private void cooldownTick() {
        if (state != GameState.COOLDOWN) {
            cancelCooldownTask();
            return;
        }

        cooldownRemaining--;
        if (cooldownRemaining <= 0) {
            cancelCooldownTask();
            resetRound();
            return;
        }

        if (cooldownRemaining <= 5) {
            for (Player player : Bukkit.getOnlinePlayers()) {
                player.sendTitle("", "§fNew world in §e" + cooldownRemaining + "s", 0, 25, 5);
            }
        } else if (cooldownRemaining == 10) {
            broadcast("§7Resetting to a new world in §e10 seconds§7.");
        }
        gui.refreshOpen();
    }

    private void resetRound() {
        if (state == GameState.RESETTING) {
            return;
        }
        state = GameState.RESETTING;
        cancelTasks();
        trackingCompass.clearRound();
        broadcast("§7Generating a new world...");

        RoundWorlds next = null;
        RuntimeException lastFailure = null;
        for (int attempt = 1; attempt <= 2 && next == null; attempt++) {
            try {
                next = worlds.createFreshRound();
            } catch (RuntimeException ex) {
                lastFailure = ex;
                plugin.getLogger().log(Level.SEVERE,
                        "World generation attempt " + attempt + " of 2 failed.", ex);
            }
        }

        boolean reuseExisting = next == null;
        RoundWorlds target = next != null ? next : worlds.getCurrent();
        if (target == null) {
            plugin.getLogger().log(Level.SEVERE,
                    "No round world is available. Disabling SimpleManhunt.", lastFailure);
            plugin.getServer().getPluginManager().disablePlugin(plugin);
            return;
        }

        if (reuseExisting) {
            plugin.getLogger().log(Level.SEVERE,
                    "Falling back to the existing world. Round starts will be disabled until /manhunt reset succeeds.",
                    lastFailure);
        }

        pendingResetRound = target;
        pendingResetUsesExistingWorld = reuseExisting;
        freshWorldReady = false;
        resetAttempt = 0;
        roles.clear();
        eliminatedRunners.clear();
        roundSpectators.clear();
        internalTeleports.clear();
        countdownRemaining = 0;
        cooldownRemaining = 0;

        attemptResetPlacement();
    }

    /**
     * Moves every online player into the pending round world. If a teleport is
     * cancelled, retries instead of publishing the new round while players are
     * still stranded in the old one.
     */
    private void attemptResetPlacement() {
        resetRetryTask = null;
        if (state != GameState.RESETTING || pendingResetRound == null) {
            return;
        }

        resetAttempt++;
        List<Player> failed = new ArrayList<>();
        for (Player player : new ArrayList<>(Bukkit.getOnlinePlayers())) {
            if (!placePlayerForReset(player, pendingResetRound, true)) {
                failed.add(player);
            }
        }

        if (failed.isEmpty()) {
            finishReset(pendingResetRound);
            return;
        }

        if (resetAttempt == 1 || resetAttempt % 20 == 0) {
            plugin.getLogger().warning("Could not move " + failed.size()
                    + " player(s) into the pending round world yet (attempt " + resetAttempt + "). Retrying.");
        }
        if (resetAttempt == 1) {
            for (Player player : failed) {
                message(player, "§eWaiting for the server to allow teleporting you into the new world...");
            }
        }

        resetRetryTask = Bukkit.getScheduler().runTaskLater(
                plugin, this::attemptResetPlacement, TELEPORT_RETRY_DELAY_TICKS);
    }

    private boolean placePlayerForReset(Player player, RoundWorlds target, boolean resetState) {
        if (player.isDead()) {
            try {
                player.spigot().respawn();
            } catch (RuntimeException ex) {
                plugin.getLogger().log(Level.WARNING,
                        "Could not respawn " + player.getName() + " during reset", ex);
            }
        }

        if (resetState) {
            resetPlayerState(player);
        } else if (player.getGameMode() != GameMode.SURVIVAL) {
            player.setGameMode(GameMode.SURVIVAL);
        }

        Location spawn = spawnOf(target.overworld());
        boolean teleported = teleportInternal(player, spawn);
        freeze(player);
        applyIdentity(player);

        // If the player is already inside the destination overworld, a
        // cancelled redundant teleport does not leave them stranded.
        return teleported || player.getWorld().equals(target.overworld());
    }

    private void finishReset(RoundWorlds target) {
        boolean fresh = !pendingResetUsesExistingWorld;
        pendingResetRound = null;
        pendingResetUsesExistingWorld = false;
        resetAttempt = 0;
        cancelResetRetryTask();

        if (fresh) {
            freshWorldReady = true;
            worlds.activateAndRetire(target);
        } else {
            freshWorldReady = false;
        }

        state = GameState.WAITING;
        for (Player player : new ArrayList<>(Bukkit.getOnlinePlayers())) {
            freeze(player);
            applyIdentity(player);
            if (fresh) {
                player.sendTitle("§b§lNEW MANHUNT", "§7Everyone is a Hunter. Waiting for an operator...", 10, 50, 10);
                player.playSound(player.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 0.8f, 1f);
            } else {
                player.sendTitle("§c§lWORLD RESET FAILED",
                        "§7Existing world reused. Run /manhunt reset to try again.", 10, 70, 10);
            }
        }

        if (fresh) {
            broadcast("§aA new world has been generated! §7Round §f#" + target.roundId() + " §7Seed: §f" + target.seed());
        } else {
            broadcast("§cCould not generate a new world! §7Teams were reset in the existing world (Round #"
                    + target.roundId() + "). Run §e/manhunt reset§7 to try again.");
        }
        gui.refreshOpen();
    }

    private Location spawnOf(World world) {
        Location spawn = world.getSpawnLocation().clone();
        spawn.setYaw(0f);
        spawn.setPitch(0f);
        return spawn;
    }

    public void forceStop(CommandSender actor) {
        switch (state) {
            case WAITING -> message(actor, "§7The manhunt has not started yet.");
            case COUNTDOWN -> {
                cancelTasks();
                countdownRemaining = 0;
                state = GameState.WAITING;
                trackingCompass.clearRound();

                // Anyone who joined during the aborted countdown was a
                // spectator. Return them to normal lobby players so the
                // operator can assign them a role again.
                Set<UUID> previousSpectators = new HashSet<>(roundSpectators);
                roundSpectators.clear();
                eliminatedRunners.clear();

                for (Player player : new ArrayList<>(Bukkit.getOnlinePlayers())) {
                    if (previousSpectators.contains(player.getUniqueId())) {
                        if (player.getGameMode() != GameMode.SURVIVAL) {
                            player.setGameMode(GameMode.SURVIVAL);
                        }
                        freeze(player);
                        placeInOverworldOrRetry(player, overworldSpawn(), "countdown cancellation placement");
                    }
                    applyIdentity(player);
                    freeze(player);
                    player.sendTitle("§c§lCOUNTDOWN CANCELLED", "§7Waiting for an operator to start...", 5, 35, 10);
                }
                broadcast("§cCountdown cancelled by an operator.");
                gui.refreshOpen();
            }
            case ACTIVE -> {
                broadcast("§cManhunt stopped by an operator.");
                beginCooldown("§c§lMANHUNT STOPPED", "§7The round was ended by an operator.", Sound.BLOCK_NOTE_BLOCK_PLING);
            }
            case COOLDOWN -> message(actor, "§eThe round is already ending. New world in §c" + cooldownRemaining + "s§e.");
            case RESETTING -> message(actor, "§eThe world is being reset. Please wait.");
        }
    }

    // ------------------------------------------------------------------
    // Messages / lifecycle
    // ------------------------------------------------------------------

    public void sendStatus(CommandSender sender) {
        RoundWorlds current = worlds.getCurrent();
        String round = current != null ? "#" + current.roundId() : "?";
        String seed = current != null ? String.valueOf(current.seed()) : "?";

        message(sender, "§7Status: §f" + state + " §8| §7Round: §f" + round + " §8| §7Seed: §f" + seed);

        List<Player> aliveRunners = getAliveRunners();
        String runnerNames = aliveRunners.isEmpty()
                ? "§7none"
                : aliveRunners.stream().map(this::displayName).collect(Collectors.joining("§7, "));

        switch (state) {
            case WAITING -> {
                if (!freshWorldReady) {
                    message(sender, "§cThe last world reset failed and the existing world was reused. "
                            + "Run §e/manhunt reset§c to generate a fresh world before starting.");
                } else {
                    message(sender, "§7Lobby: §9" + getHunters().size() + " Hunters §8| §c"
                            + aliveRunners.size() + " Runners §8| §7Use §e/manhunt gui§7 to pick teams.");
                }
            }
            case COUNTDOWN -> message(sender, "§eCountdown: §c" + countdownRemaining + "s §8| §cRunners: "
                    + runnerNames);
            case ACTIVE -> message(sender, "§aActive §8| §cAlive runners (" + aliveRunners.size() + "): "
                    + runnerNames + " §8| §9Hunters: " + getHunters().size());
            case COOLDOWN -> message(sender, "§7Winner: §f" + (lastWinner == null ? "?" : lastWinner.name().toLowerCase(Locale.ROOT))
                    + " §8| §7New world in §e" + cooldownRemaining + "s");
            case RESETTING -> message(sender, "§7Generating a fresh world...");
        }
    }

    public void broadcast(String message) {
        Bukkit.broadcastMessage(PREFIX + message);
    }

    public void message(CommandSender sender, String message) {
        sender.sendMessage(PREFIX + message);
    }

    private void cancelCountdownTask() {
        if (countdownTask != null) {
            countdownTask.cancel();
            countdownTask = null;
        }
    }

    private void cancelCooldownTask() {
        if (cooldownTask != null) {
            cooldownTask.cancel();
            cooldownTask = null;
        }
    }

    private void cancelResetRetryTask() {
        if (resetRetryTask != null) {
            resetRetryTask.cancel();
            resetRetryTask = null;
        }
    }

    private void cancelTasks() {
        cancelCountdownTask();
        cancelCooldownTask();
        cancelResetRetryTask();
    }

    /**
     * Called when the plugin is disabled. Cancels timers and releases frozen
     * players so the server is not left with immobile players after a reload.
     */
    public void shutdown() {
        cancelTasks();
        trackingCompass.shutdown();
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (state == GameState.WAITING || state == GameState.COUNTDOWN || state == GameState.RESETTING) {
                unfreezeSpeeds(player);
            }
        }
    }
}
