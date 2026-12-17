package dev.simplemanhunt;

import org.bukkit.ChatColor;

public enum Role {
    HUNTER("Hunter", ChatColor.BLUE),
    RUNNER("Runner", ChatColor.RED);

    private final String label;
    private final ChatColor color;

    Role(String label, ChatColor color) {
        this.label = label;
        this.color = color;
    }

    public String label() {
        return label;
    }

    public ChatColor color() {
        return color;
    }

    public Role other() {
        return this == HUNTER ? RUNNER : HUNTER;
    }
}
