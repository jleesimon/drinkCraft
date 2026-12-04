package com.drinkcraft;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

/**
 * Any number of teams (2 to 8). When teams are on, the winner's whole team is safe
 * and every other team drinks. Teams are split at random, or players pick their own.
 */
public final class TeamManager {

    public enum Side {
        RED("Red Team", "R", NamedTextColor.RED),
        BLUE("Blue Team", "B", NamedTextColor.BLUE),
        GREEN("Green Team", "G", NamedTextColor.GREEN),
        YELLOW("Yellow Team", "Y", NamedTextColor.YELLOW),
        AQUA("Aqua Team", "A", NamedTextColor.AQUA),
        PINK("Pink Team", "P", NamedTextColor.LIGHT_PURPLE),
        ORANGE("Orange Team", "O", NamedTextColor.GOLD),
        WHITE("White Team", "W", NamedTextColor.WHITE);

        public final String label;
        public final String tag;
        public final NamedTextColor color;

        Side(String label, String tag, NamedTextColor color) {
            this.label = label;
            this.tag = tag;
            this.color = color;
        }

        public String id() {
            return name().toLowerCase(Locale.ROOT);
        }

        /** "red", "Red", "red team"... or null. */
        public static Side parse(String s) {
            if (s == null) return null;
            String k = s.trim().toUpperCase(Locale.ROOT).replace(" TEAM", "");
            for (Side side : values()) if (side.name().equals(k)) return side;
            return null;
        }
    }

    public static final int MAX_TEAMS = Side.values().length;

    private final Random random = new Random();
    private final Map<UUID, Side> sides = new HashMap<>();
    private final Map<Side, Integer> points = new HashMap<>();
    private final List<Side> active = new ArrayList<>();
    private boolean enabled;
    private boolean friendlyFire;

    public boolean enabled() {
        return enabled;
    }

    /** The first n team colours (what a game with n teams uses). */
    public static List<Side> firstN(int n) {
        List<Side> out = new ArrayList<>();
        for (int i = 0; i < Math.min(n, MAX_TEAMS); i++) out.add(Side.values()[i]);
        return out;
    }

    /** The teams in this game (only ones with players on them). */
    public List<Side> active() {
        return active;
    }

    /** Turn teams on and split these players randomly into {@code count} even teams. */
    public void enable(List<Player> players, int count) {
        enable(players, count, Map.of());
    }

    /**
     * Turn teams on. Players who picked a team keep it; everyone else is placed at random
     * on the smallest teams. Teams nobody ended up on are dropped.
     */
    public void enable(List<Player> players, int count, Map<UUID, Side> picks) {
        enabled = true;
        sides.clear();
        points.clear();
        List<Side> pool = firstN(Math.max(2, count));
        Map<Side, Integer> size = new HashMap<>();
        for (Side s : pool) size.put(s, 0);
        List<Player> rest = new ArrayList<>();
        for (Player p : players) {
            Side pick = picks.get(p.getUniqueId());
            if (pick != null && pool.contains(pick)) {
                sides.put(p.getUniqueId(), pick);
                size.merge(pick, 1, Integer::sum);
            } else {
                rest.add(p);
            }
        }
        Collections.shuffle(rest, random);
        for (Player p : rest) {
            Side smallest = smallest(pool, size);
            sides.put(p.getUniqueId(), smallest);
            size.merge(smallest, 1, Integer::sum);
        }
        active.clear();
        for (Side s : pool) if (size.get(s) > 0) active.add(s);
    }

    private Side smallest(List<Side> pool, Map<Side, Integer> size) {
        List<Side> best = new ArrayList<>();
        int min = Integer.MAX_VALUE;
        for (Side s : pool) {
            int n = size.getOrDefault(s, 0);
            if (n < min) {
                min = n;
                best.clear();
            }
            if (n == min) best.add(s);
        }
        return best.get(random.nextInt(best.size()));
    }

    public void disable() {
        enabled = false;
        sides.clear();
        points.clear();
        active.clear();
    }

    /** Side for this player, putting late joiners on the smallest team. */
    public Side sideOf(Player p) {
        if (!enabled || active.isEmpty()) return null;
        return sides.computeIfAbsent(p.getUniqueId(), id -> {
            Map<Side, Integer> size = new HashMap<>();
            for (Side s : active) size.put(s, 0);
            for (Side s : sides.values()) size.merge(s, 1, Integer::sum);
            return smallest(active, size);
        });
    }

    /** The team of this player (online or not), without placing them on one. Null = none. */
    public Side sideOf(UUID id) {
        return enabled ? sides.get(id) : null;
    }

    public void set(Player p, Side side) {
        sides.put(p.getUniqueId(), side);
        if (!active.contains(side)) {
            active.add(side);
            active.sort(null);
        }
    }

    public boolean sameTeam(Player a, Player b) {
        return enabled && sideOf(a) == sideOf(b);
    }

    public void addPoints(Side side, int amount) {
        if (side != null) points.merge(side, amount, Integer::sum);
    }

    public int points(Side side) {
        return points.getOrDefault(side, 0);
    }

    public void resetPoints() {
        points.clear();
    }

    /** The team with the most points, or null on a tie. */
    public Side leader() {
        Side best = null;
        int top = Integer.MIN_VALUE;
        boolean tie = false;
        for (Side s : active) {
            int n = points(s);
            if (n > top) {
                top = n;
                best = s;
                tie = false;
            } else if (n == top) {
                tie = true;
            }
        }
        return tie ? null : best;
    }

    /** Who drinks when this team wins: "Blue Team" with two teams, "Every other team" with more. */
    public Component losersLabel(Side winner) {
        List<Side> others = new ArrayList<>(active);
        others.remove(winner);
        if (others.size() == 1) return Component.text(others.get(0).label, others.get(0).color, TextDecoration.BOLD);
        return Component.text("Every other team", NamedTextColor.GOLD, TextDecoration.BOLD);
    }

    /** Hitman: order players team by team (Red, Blue, Green, Red, Blue...) so each target is on another team. */
    public List<Player> interleave(List<Player> players) {
        Map<Side, List<Player>> by = new HashMap<>();
        for (Player p : players) by.computeIfAbsent(sideOf(p), k -> new ArrayList<>()).add(p);
        List<List<Player>> queues = new ArrayList<>();
        for (Side s : active) {
            List<Player> q = by.get(s);
            if (q == null) continue;
            Collections.shuffle(q, random);
            queues.add(q);
        }
        List<Player> out = new ArrayList<>();
        boolean any = true;
        while (any) {
            any = false;
            for (List<Player> q : queues) {
                if (!q.isEmpty()) {
                    out.add(q.remove(0));
                    any = true;
                }
            }
        }
        return out;
    }

    /** Would this Hitman ring (each player hunts the next) hand anyone a teammate as their target? */
    public boolean ringHasTeammates(List<Player> ring) {
        if (ring.size() < 2) return false;
        for (int i = 0; i < ring.size(); i++) {
            if (sideOf(ring.get(i)) == sideOf(ring.get((i + 1) % ring.size()))) return true;
        }
        return false;
    }

    /** config teams.friendly-fire: can teammates hurt each other? (Applied to the scoreboard teams.) */
    public void setFriendlyFire(boolean on) {
        friendlyFire = on;
    }

    /** Colour names on this scoreboard (nametags, tab list, sidebar). */
    public void applyTo(Scoreboard board, Iterable<? extends Player> online) {
        for (Side s : Side.values()) {
            String id = "dc_" + s.id();
            Team t = board.getTeam(id);
            if (!enabled || !active.contains(s)) {
                if (t != null) t.unregister();
                continue;
            }
            if (t == null) t = board.registerNewTeam(id);
            t.color(s.color);
            t.prefix(Component.text("[" + s.tag + "] ", s.color));
            t.setAllowFriendlyFire(friendlyFire); // teammates can't hurt each other (unless the config allows it)
            t.addEntry(s.label); // colours the team total line on the sidebar
        }
        if (!enabled) return;
        for (Player p : online) {
            Side s = sideOf(p);
            if (s == null) continue;
            Team t = board.getTeam("dc_" + s.id());
            if (t != null && !t.hasEntry(p.getName())) t.addEntry(p.getName());
        }
    }

    /** Into the save file: on or off, the teams in play, everyone's team by UUID (offline too) and the points. */
    void save(ConfigurationSection s) {
        s.set("enabled", enabled);
        List<String> act = new ArrayList<>();
        for (Side side : active) act.add(side.name());
        s.set("active", act);
        for (Map.Entry<UUID, Side> e : sides.entrySet()) s.set("sides." + e.getKey(), e.getValue().name());
        for (Map.Entry<Side, Integer> e : points.entrySet()) s.set("points." + e.getKey().name(), e.getValue());
    }

    /** Back from the save file. Players who are offline get their team when they rejoin (sideOf looks it up by UUID). */
    void load(ConfigurationSection s) {
        disable();
        if (s == null || !s.getBoolean("enabled")) return;
        enabled = true;
        for (String n : s.getStringList("active")) {
            Side side = Side.parse(n);
            if (side != null && !active.contains(side)) active.add(side);
        }
        ConfigurationSection sd = s.getConfigurationSection("sides");
        if (sd != null) {
            for (String k : sd.getKeys(false)) {
                Side side = Side.parse(sd.getString(k));
                if (side == null) continue;
                try {
                    sides.put(UUID.fromString(k), side);
                } catch (IllegalArgumentException ignored) {
                    // not a UUID: skip it
                }
            }
        }
        ConfigurationSection pt = s.getConfigurationSection("points");
        if (pt != null) {
            for (String k : pt.getKeys(false)) {
                Side side = Side.parse(k);
                if (side != null) points.put(side, pt.getInt(k));
            }
        }
    }

    public Component label(Player p) {
        Side s = sideOf(p);
        return s == null ? Component.empty() : Component.text(s.label, s.color);
    }
}
