package dev.simplemanhunt;

import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

public final class ManhuntCommand implements TabExecutor {

    public static final String PERMISSION = "simplemanhunt.admin";
    private static final List<String> SUBCOMMANDS = List.of("gui", "start", "stop", "status", "reset");

    private final ManhuntGame game;
    private final ManhuntGui gui;

    public ManhuntCommand(ManhuntGame game, ManhuntGui gui) {
        this.game = game;
        this.gui = gui;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission(PERMISSION)) {
            sender.sendMessage(ManhuntGame.PREFIX + "§cYou do not have permission to manage manhunts.");
            return true;
        }

        if (args.length == 0) {
            if (sender instanceof Player player) {
                gui.open(player);
            } else {
                game.sendStatus(sender);
            }
            return true;
        }

        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "gui", "menu", "open", "teams" -> {
                if (sender instanceof Player player) {
                    gui.open(player);
                } else {
                    game.message(sender, "§cOnly players can open the team GUI.");
                }
            }
            case "start" -> game.requestStart(sender);
            case "stop", "cancel" -> game.forceStop(sender);
            case "status", "info" -> game.sendStatus(sender);
            case "reset" -> game.requestWorldReset(sender);
            default -> sender.sendMessage(ManhuntGame.PREFIX + "§cUsage: /" + label + " [gui|start|stop|status|reset]");
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission(PERMISSION) || args.length != 1) {
            return Collections.emptyList();
        }

        String prefix = args[0].toLowerCase(Locale.ROOT);
        List<String> matches = new ArrayList<>();
        for (String subcommand : SUBCOMMANDS) {
            if (subcommand.startsWith(prefix)) {
                matches.add(subcommand);
            }
        }
        return matches;
    }
}
