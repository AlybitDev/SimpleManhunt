package dev.simplemanhunt;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * The operator team-selection GUI. Player heads occupy the top 45 slots and
 * clicking a head toggles that player between Hunter and Runner. The bottom
 * row contains an info item and the start/status item.
 */
public final class ManhuntGui {

    public static final int SIZE = 54;
    public static final int HEAD_SLOTS = 45;
    private static final int INFO_SLOT = 45;
    private static final int START_SLOT = 49;
    private static final String TITLE = "§8Manhunt Teams";
    private static final String ACTION_START = "start";

    private final SimpleManhuntPlugin plugin;
    private final NamespacedKey playerKey;
    private final NamespacedKey actionKey;
    private ManhuntGame game;

    public ManhuntGui(SimpleManhuntPlugin plugin) {
        this.plugin = plugin;
        this.playerKey = new NamespacedKey(plugin, "gui_player");
        this.actionKey = new NamespacedKey(plugin, "gui_action");
    }

    public void attach(ManhuntGame game) {
        this.game = game;
    }

    public void open(Player viewer) {
        if (game == null) {
            return;
        }
        ManhuntGuiHolder holder = new ManhuntGuiHolder();
        Inventory inventory = Bukkit.createInventory(holder, SIZE, TITLE);
        holder.setInventory(inventory);
        populate(inventory);
        viewer.openInventory(inventory);
        viewer.playSound(viewer.getLocation(), Sound.UI_BUTTON_CLICK, 0.4f, 1.4f);
    }

    public boolean isGui(Inventory inventory) {
        return inventory != null && inventory.getHolder() instanceof ManhuntGuiHolder;
    }

    /**
     * Redraws every currently open manhunt GUI in place. Called whenever a
     * player joins/leaves, a role is toggled, or the game state changes.
     */
    public void refreshOpen() {
        if (game == null) {
            return;
        }
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            InventoryView view = viewer.getOpenInventory();
            if (view == null) {
                continue;
            }
            Inventory top = view.getTopInventory();
            if (isGui(top)) {
                populate(top);
            }
        }
    }

    /**
     * Schedules a refresh for the next tick. PlayerJoinEvent and PlayerQuitEvent
     * fire while the online player list is still being updated, so waiting one
     * tick guarantees a joining player is included and a leaving player is gone.
     */
    public void refreshOpenNextTick() {
        if (!plugin.isEnabled()) {
            return;
        }
        Bukkit.getScheduler().runTask(plugin, this::refreshOpen);
    }

    public void handleClick(Player viewer, int rawSlot) {
        if (game == null) {
            return;
        }
        Inventory top = viewer.getOpenInventory().getTopInventory();
        if (!isGui(top) || rawSlot < 0 || rawSlot >= top.getSize()) {
            return;
        }

        ItemStack item = top.getItem(rawSlot);
        if (item == null || item.getType() == Material.AIR) {
            return;
        }
        ItemMeta meta = item.getItemMeta();
        if (meta == null) {
            return;
        }

        PersistentDataContainer pdc = meta.getPersistentDataContainer();
        String action = pdc.get(actionKey, PersistentDataType.STRING);
        if (ACTION_START.equals(action)) {
            game.requestStart(viewer);
            return;
        }

        String uuidText = pdc.get(playerKey, PersistentDataType.STRING);
        if (uuidText == null) {
            return;
        }

        if (!(top.getHolder() instanceof ManhuntGuiHolder holder)) {
            return;
        }

        // Resolve the click against the UUID that was actually rendered in this
        // slot. A click that was clicked before a refresh can arrive after the
        // inventory changed; comparing both the recorded UUID and the current
        // item prevents it from toggling whoever moved into the slot.
        UUID renderedPlayer = holder.getRenderedPlayer(rawSlot);
        UUID currentItemPlayer;
        try {
            currentItemPlayer = UUID.fromString(uuidText);
        } catch (IllegalArgumentException ex) {
            refreshOpen();
            return;
        }

        if (renderedPlayer == null || !renderedPlayer.equals(currentItemPlayer)) {
            refreshOpen();
            return;
        }

        if (Bukkit.getPlayer(renderedPlayer) == null) {
            refreshOpen();
            return;
        }

        game.toggleRole(renderedPlayer, viewer);
    }

    private void populate(Inventory inventory) {
        inventory.clear();

        ItemStack filler = createFiller();
        for (int slot = 0; slot < SIZE; slot++) {
            inventory.setItem(slot, filler);
        }

        List<Player> players = new ArrayList<>(Bukkit.getOnlinePlayers());
        players.sort(Comparator.comparing(Player::getName, String.CASE_INSENSITIVE_ORDER));

        ManhuntGuiHolder holder = inventory.getHolder() instanceof ManhuntGuiHolder guiHolder
                ? guiHolder
                : null;

        if (holder == null) {
            // Defensive fallback for an unexpected custom inventory.
            int slot = 0;
            for (Player target : players) {
                if (slot >= HEAD_SLOTS) {
                    break;
                }
                inventory.setItem(slot++, createHead(target));
            }
            inventory.setItem(INFO_SLOT, createInfoItem());
            inventory.setItem(START_SLOT, createStartItem());
            return;
        }

        Set<UUID> onlineIds = new HashSet<>();
        for (Player target : players) {
            onlineIds.add(target.getUniqueId());
        }
        holder.retainPlayers(onlineIds);
        holder.clearRenderedPlayers();

        Set<Integer> usedSlots = new HashSet<>(holder.assignedSlots());
        for (Player target : players) {
            UUID targetId = target.getUniqueId();
            Integer assignedSlot = holder.getAssignedSlot(targetId);
            int slot;

            if (assignedSlot == null) {
                slot = 0;
                while (slot < HEAD_SLOTS && usedSlots.contains(slot)) {
                    slot++;
                }
                if (slot >= HEAD_SLOTS) {
                    // More than 45 online players: leave the remaining players
                    // unassigned until a slot is freed by someone leaving.
                    continue;
                }
                holder.assignSlot(targetId, slot);
                usedSlots.add(slot);
            } else {
                slot = assignedSlot;
            }

            inventory.setItem(slot, createHead(target));
            holder.recordRenderedPlayer(slot, targetId);
        }

        inventory.setItem(INFO_SLOT, createInfoItem());
        inventory.setItem(START_SLOT, createStartItem());
    }

    private ItemStack createFiller() {
        ItemStack item = new ItemStack(Material.BLACK_STAINED_GLASS_PANE);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(" ");
            item.setItemMeta(meta);
        }
        return item;
    }

    private ItemStack createHead(Player target) {
        ItemStack item = new ItemStack(Material.PLAYER_HEAD);
        ItemMeta rawMeta = item.getItemMeta();
        if (!(rawMeta instanceof SkullMeta meta)) {
            return item;
        }

        meta.setOwningPlayer(target);
        meta.setDisplayName(game.usernameColor(target) + target.getName());

        List<String> lore = new ArrayList<>();
        UUID targetId = target.getUniqueId();
        GameState state = game.getState();
        Role role = game.getRole(targetId);

        if (game.isRoundSpectator(target)) {
            lore.add("§7Role: §7Spectator");
            lore.add("§7Status: §8Joined mid-round");
        } else if (game.isEliminatedRunner(targetId)) {
            lore.add("§7Role: " + role.color() + role.label());
            lore.add("§7Status: §8Eliminated (Spectator)");
        } else {
            lore.add("§7Role: " + role.color() + role.label());
            String status = switch (state) {
                case WAITING -> "§aReady";
                case COUNTDOWN -> "§eCountdown";
                case ACTIVE -> "§aAlive";
                case COOLDOWN -> "§7Round over";
                case RESETTING -> "§7Resetting";
            };
            lore.add("§7Status: " + status);
        }

        lore.add("");
        if (state == GameState.WAITING) {
            Role nextRole = role.other();
            lore.add("§eClick to switch to " + nextRole.color() + nextRole.label());
        } else {
            lore.add("§8Teams are locked during the round.");
        }

        meta.setLore(lore);
        meta.getPersistentDataContainer().set(playerKey, PersistentDataType.STRING, targetId.toString());
        item.setItemMeta(meta);
        return item;
    }

    private ItemStack createInfoItem() {
        ItemStack item = new ItemStack(Material.BOOK);
        ItemMeta meta = item.getItemMeta();
        if (meta == null) {
            return item;
        }

        RoundWorlds current = game.getWorlds().getCurrent();
        int roundId = current != null ? current.roundId() : 0;
        String seed = current != null ? String.valueOf(current.seed()) : "?";

        meta.setDisplayName("§b§lSimple Manhunt");
        List<String> lore = new ArrayList<>();
        String stateText = stateLabel(game.getState());
        if (game.getState() == GameState.WAITING && !game.isFreshWorldReady()) {
            stateText = "World reset failed";
        }
        lore.add("§7State: §f" + stateText);
        lore.add("§7Round: §f#" + roundId);
        lore.add("§7Seed: §f" + seed);
        lore.add("");
        lore.add("§9Hunters: §f" + game.getHunters().size() + " §8| §cRunners: §f" + game.getAliveRunners().size());
        lore.add("");
        lore.add("§8Click a player head to switch");
        lore.add("§8between §9Hunter §8and §cRunner§8.");
        meta.setLore(lore);
        item.setItemMeta(meta);
        return item;
    }

    private ItemStack createStartItem() {
        ItemStack item = new ItemStack(Material.CLOCK);
        ItemMeta meta = item.getItemMeta();
        if (meta == null) {
            return item;
        }

        String name;
        List<String> lore = new ArrayList<>();
        boolean startButton = false;

        switch (game.getState()) {
            case WAITING -> {
                if (!game.isFreshWorldReady()) {
                    name = "§c§lWorld Reset Failed";
                    lore.add("§7A fresh world could not be generated.");
                    lore.add("§7Run §e/manhunt reset §7to try again.");
                } else {
                    name = "§a§lStart Manhunt";
                    lore.add("§7Click to start the countdown.");
                    lore.add("§7At least one " + ChatColor.RED + "Runner §7is required.");
                    startButton = true;
                }
            }
            case COUNTDOWN -> {
                name = "§e§lStarting in " + game.getCountdownRemaining() + "s";
                lore.add("§7The countdown is running...");
            }
            case ACTIVE -> {
                name = "§c§lManhunt in Progress";
                lore.add("§7Alive runners: §c" + game.getAliveRunners().size());
                lore.add("");
                lore.add("§8The round ends when every runner is eliminated");
                lore.add("§8or the Ender Dragon is defeated.");
            }
            case COOLDOWN -> {
                name = "§e§lNew world in " + game.getCooldownRemaining() + "s";
                lore.add("§7A fresh world with a new seed will be generated.");
            }
            default -> {
                name = "§7§lResetting world...";
                lore.add("§7Please wait.");
            }
        }

        meta.setDisplayName(name);
        meta.setLore(lore);
        if (startButton) {
            meta.getPersistentDataContainer().set(actionKey, PersistentDataType.STRING, ACTION_START);
        }
        item.setItemMeta(meta);
        return item;
    }

    private static String stateLabel(GameState state) {
        return switch (state) {
            case WAITING -> "Waiting for players";
            case COUNTDOWN -> "Countdown";
            case ACTIVE -> "Manhunt active";
            case COOLDOWN -> "Round over - resetting soon";
            case RESETTING -> "Generating new world";
        };
    }
}
