package dev.simplemanhunt;

import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.logging.Level;

public final class SimpleManhuntPlugin extends JavaPlugin {

    private ManhuntGui gui;
    private RoundWorldManager worlds;
    private ManhuntGame game;

    @Override
    public void onEnable() {
        saveDefaultConfig();

        gui = new ManhuntGui(this);
        worlds = new RoundWorldManager(this);
        game = new ManhuntGame(this, worlds, gui);

        try {
            worlds.initialize();
        } catch (RuntimeException ex) {
            getLogger().log(Level.SEVERE, "Could not prepare the first manhunt world; disabling SimpleManhunt.", ex);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        game.initialize();

        getServer().getPluginManager().registerEvents(new ManhuntListener(game, gui), this);

        PluginCommand command = getCommand("manhunt");
        if (command != null) {
            ManhuntCommand executor = new ManhuntCommand(game, gui);
            command.setExecutor(executor);
            command.setTabCompleter(executor);
        } else {
            getLogger().warning("Command 'manhunt' is missing from plugin.yml!");
        }

        RoundWorlds current = worlds.getCurrent();
        getLogger().info("SimpleManhunt enabled. Round #" + current.roundId() + " seed: " + current.seed());
    }

    @Override
    public void onDisable() {
        if (game != null) {
            game.shutdown();
        }
        if (worlds != null) {
            worlds.shutdown();
        }
    }

    public ManhuntGui getGui() {
        return gui;
    }

    public RoundWorldManager getWorlds() {
        return worlds;
    }

    public ManhuntGame getGame() {
        return game;
    }

    public int getCountdownSeconds() {
        return clamp(getConfig().getInt("countdown-seconds", 10), 1, 60);
    }

    public int getResetCooldownSeconds() {
        return clamp(getConfig().getInt("reset-cooldown-seconds", 30), 1, 300);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
