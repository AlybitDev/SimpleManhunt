package dev.simplemanhunt;

import org.bukkit.World;

/**
 * The three dimensions belonging to one manhunt round.
 */
public record RoundWorlds(int roundId, long seed, World overworld, World nether, World end) {
}
