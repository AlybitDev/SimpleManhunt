package dev.simplemanhunt;

import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Marker holder for the team GUI. It also remembers which player was rendered
 * in each slot and which slot each online player has been assigned, so a stale
 * click cannot toggle a different player who later moved into that slot.
 */
public final class ManhuntGuiHolder implements InventoryHolder {

    private final Map<Integer, UUID> renderedPlayers = new HashMap<>();
    private final Map<UUID, Integer> slotsByPlayer = new HashMap<>();
    private Inventory inventory;

    public void setInventory(Inventory inventory) {
        this.inventory = inventory;
    }

    @Override
    public Inventory getInventory() {
        return inventory;
    }

    public void clearRenderedPlayers() {
        renderedPlayers.clear();
    }

    public void recordRenderedPlayer(int slot, UUID playerId) {
        renderedPlayers.put(slot, playerId);
    }

    public UUID getRenderedPlayer(int slot) {
        return renderedPlayers.get(slot);
    }

    public void retainPlayers(Set<UUID> onlinePlayerIds) {
        slotsByPlayer.keySet().retainAll(onlinePlayerIds);
    }

    public Integer getAssignedSlot(UUID playerId) {
        return slotsByPlayer.get(playerId);
    }

    public void assignSlot(UUID playerId, int slot) {
        slotsByPlayer.put(playerId, slot);
    }

    public Set<Integer> assignedSlots() {
        return Set.copyOf(slotsByPlayer.values());
    }
}
