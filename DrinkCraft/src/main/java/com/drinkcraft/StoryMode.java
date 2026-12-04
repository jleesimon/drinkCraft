package com.drinkcraft;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Story mode: takes everyone through the whole game - Overworld, Nether, stronghold, End,
 * dragon - while the normal rounds keep rolling. The chapter decides which task pool the
 * next roll uses; the story beats (story legendaries and milestones) run on the
 * background-legendary machinery in the GameManager.
 *
 * Chapters only ever move forward on their own. Every trigger works even if the earlier
 * ones never happened (an op teleporting someone to the End in chapter 1 still works).
 */
public final class StoryMode {

    public enum Chapter {
        OVERWORLD("The Overworld", "Gear up - the Nether is waiting"),
        NETHER("The Nether", "Find a fortress and take its blaze rods"),
        HUNT("The Hunt", "Follow the eyes to the stronghold"),
        GATHERING("The Gathering", "Everyone to the End"),
        FIGHT("The Fight", "Slay the dragon");

        public final String title;
        public final String blurb;

        Chapter(String title, String blurb) {
            this.title = title;
            this.blurb = blurb;
        }

        /** Config key and command word: "overworld", "nether"... */
        public String key() {
            return name().toLowerCase(Locale.ROOT);
        }

        public static Chapter parse(String s) {
            if (s == null) return null;
            try {
                return valueOf(s.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                return null;
            }
        }

        boolean atLeast(Chapter other) {
            return ordinal() >= other.ordinal();
        }
    }

    /** What an entry in the GameManager's legendary list is. */
    public enum Kind {
        SIDE,      // a normal (voted) background legendary
        STORY,     // a story legendary: Legendary stakes, can't be skipped or stopped
        MILESTONE  // a story milestone: Epic stakes, untimed, one at a time
    }

    /**
     * The extra keys on a story task. needs: null, "fortress" or "stronghold".
     * team: null, "true" (Teams only, 2+ on every team) or "all" (same, and the whole team must do it).
     */
    public record Gate(String needs, String team) {
        public boolean teamAll() {
            return "all".equals(team);
        }
    }

    // ---- The beats (built in code, not from the config)
    public static final Task FORTRESS = new Task(Tier.LEGENDARY, TaskType.STRUCTURE, "fortress", 1, "Find a Nether fortress", 0, null);
    public static final Task STRONGHOLD = new Task(Tier.LEGENDARY, TaskType.STRUCTURE, "stronghold", 1, "Find the stronghold", 0, null);
    public static final Task DRAGON = new Task(Tier.LEGENDARY, TaskType.SLAY_DRAGON, null, 1, "Slay the dragon", 0, null);
    public static final Task M_NETHER = new Task(Tier.EPIC, TaskType.ENTER_NETHER, null, 1, "Enter the Nether", 0, null);
    public static final Task M_BLAZE = new Task(Tier.EPIC, TaskType.OBTAIN, "blaze_rod", 1, "Get a blaze rod", 0, null);
    public static final Task M_EYE = new Task(Tier.EPIC, TaskType.CRAFT, "ender_eye", 1, "Craft an eye of ender", 0, null);
    public static final Task M_PORTAL = new Task(Tier.EPIC, TaskType.OPEN_PORTAL, null, 1, "Open the End portal", 0, null);

    private final GameManager gm;

    // ---- Config
    private long netherFallbackMs, strongholdFallbackMs, huntSwitchMs, gatherMs;
    private int maxMinutes, scalingMinutes, sideMax, eyePlacedSips, endDeathSips, togetherDistance;
    private int speedFightRange, speed2Distance, speed3Distance;
    private boolean giveCompass, requireLiveDragon;
    private final Set<String> overworldExclude = new HashSet<>();
    private final Map<Chapter, Map<Tier, List<Task>>> pools = new EnumMap<>(Chapter.class);
    private final Map<Chapter, Map<Task, Gate>> gates = new EnumMap<>(Chapter.class); // per chapter: equal tasks in two chapters can differ

    // ---- State of the running story (reset at the end of every game)
    private boolean active;            // a story game is running (latched at /drink start)
    private boolean started;           // GO has happened
    private boolean finishing;         // the dragon is dead, the game is about to end
    private Chapter chapter = Chapter.OVERWORLD;
    private long goAt, chapterSince, fortressFoundAt, strongholdRevealedAt, gatheringAt;
    private boolean fortressDone, strongholdDone, dragonDead, portalOpened;
    private Task milestone;            // the milestone running right now (null = none)
    private boolean milestoneWaiting;  // ...not started yet: the running round has the same goal
    private final Set<Task> revealed = new HashSet<>();            // story legendaries already started
    private final ArrayDeque<Task> pending = new ArrayDeque<>();   // story legendaries waiting for an idle moment
    private Task revealing;            // the story legendary whose reveal animation is playing (null = none)

    public StoryMode(GameManager gm) {
        this.gm = gm;
        for (Chapter c : Chapter.values()) {
            Map<Tier, List<Task>> m = new EnumMap<>(Tier.class);
            for (Tier t : Tier.values()) m.put(t, new ArrayList<>());
            pools.put(c, m);
            gates.put(c, new HashMap<>());
        }
    }

    // ================================================================== config

    /** The story: settings (the task pools come in through setPools). */
    public void configure(FileConfiguration cfg) {
        netherFallbackMs = Math.max(1, cfg.getInt("story.nether-fallback-minutes", 25)) * 60_000L;
        strongholdFallbackMs = Math.max(1, cfg.getInt("story.stronghold-fallback-minutes", 20)) * 60_000L;
        huntSwitchMs = Math.max(1, cfg.getInt("story.hunt-switch-minutes", 10)) * 60_000L;
        gatherMs = Math.max(1, cfg.getInt("story.gather-minutes", 10)) * 60_000L;
        maxMinutes = Math.max(0, cfg.getInt("story.max-minutes", 0));
        scalingMinutes = Math.max(1, cfg.getInt("story.scaling-minutes", 150));
        sideMax = Math.max(0, cfg.getInt("story.side-legendaries-max", 2));
        eyePlacedSips = Math.max(0, cfg.getInt("story.eye-placed-sips", 1));
        endDeathSips = Math.max(0, cfg.getInt("story.end-death-sips", 3));
        giveCompass = cfg.getBoolean("story.give-compass", true);
        requireLiveDragon = cfg.getBoolean("story.require-live-dragon", true);
        togetherDistance = Math.max(1, cfg.getInt("story.together-distance", 5));
        Challenge.togetherDistance = togetherDistance; // TEAM_TRAVEL
        speedFightRange = Math.max(0, cfg.getInt("story.speed.fight-range", 50));
        speed2Distance = Math.max(speedFightRange, cfg.getInt("story.speed.speed-2-distance", 300));
        speed3Distance = Math.max(speed2Distance, cfg.getInt("story.speed.speed-3-distance", 1000));
        overworldExclude.clear();
        for (String s : cfg.getStringList("story.overworld-exclude")) overworldExclude.add(s.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * Build every chapter's pool. Chapter 1 is the classic pool minus story.overworld-exclude
     * plus story.tasks.overworld; the others are just their story.tasks list.
     */
    public void setPools(Map<Tier, List<Task>> classic, Map<Chapter, Map<Tier, List<Task>>> storyTasks,
                         Map<Chapter, Map<Task, Gate>> storyGates) {
        for (Chapter c : Chapter.values()) {
            Map<Tier, List<Task>> m = pools.get(c);
            for (Tier t : Tier.values()) {
                List<Task> list = m.get(t);
                list.clear();
                if (c == Chapter.OVERWORLD) {
                    for (Task task : classic.get(t)) {
                        if (!overworldExclude.contains(task.name().trim().toLowerCase(Locale.ROOT))) list.add(task);
                    }
                }
                Map<Tier, List<Task>> extra = storyTasks.get(c);
                if (extra != null && extra.get(t) != null) list.addAll(extra.get(t));
            }
            gates.get(c).clear();
            if (storyGates.get(c) != null) gates.get(c).putAll(storyGates.get(c));
        }
    }

    public Map<Tier, List<Task>> pool() {
        return pools.get(chapter);
    }

    public Map<Tier, List<Task>> pool(Chapter c) {
        return pools.get(c);
    }

    /** The needs/team keys of this task in that chapter (null = none). */
    public Gate gate(Chapter c, Task t) {
        return gates.get(c).get(t);
    }

    /** Was this task marked "team: all" in the current chapter? (For the whole-team Challenge rules.) */
    public boolean teamAll(Task t) {
        Gate g = gate(chapter, t);
        return g != null && g.teamAll();
    }

    public int maxMinutes() { return maxMinutes; }
    public int scalingMinutes() { return scalingMinutes; }
    public int sideMax() { return sideMax; }
    public int eyePlacedSips() { return eyePlacedSips; }
    public int endDeathSips() { return endDeathSips; }
    public boolean giveCompass() { return giveCompass; }
    public boolean requireLiveDragon() { return requireLiveDragon; }
    public int togetherDistance() { return togetherDistance; }
    public int speedFightRange() { return speedFightRange; }
    public int speed2Distance() { return speed2Distance; }
    public int speed3Distance() { return speed3Distance; }
    public Set<String> overworldExclude() { return overworldExclude; }

    // =================================================================== state

    public boolean active() { return active; }
    public boolean started() { return started; }
    public Chapter chapter() { return chapter; }
    public boolean fortressDone() { return fortressDone; }
    public boolean strongholdDone() { return strongholdDone; }
    public boolean portalOpened() { return portalOpened; }
    public boolean dragonDead() { return dragonDead; }

    /** /drink start in story mode: a fresh story, waiting for GO. */
    public void begin() {
        reset();
        active = true;
    }

    /** End of a game (or the server stopping): forget everything. */
    public void reset() {
        active = started = finishing = false;
        chapter = Chapter.OVERWORLD;
        goAt = chapterSince = fortressFoundAt = strongholdRevealedAt = gatheringAt = 0;
        fortressDone = strongholdDone = dragonDead = portalOpened = false;
        milestone = null;
        milestoneWaiting = false;
        revealed.clear();
        pending.clear();
        revealing = null;
        resetEndState();
    }

    /** The game was paused for this long: push every story clock back so no time is lost. */
    public void shift(long d) {
        if (goAt != 0) goAt += d;
        if (chapterSince != 0) chapterSince += d;
        if (fortressFoundAt != 0) fortressFoundAt += d;
        if (strongholdRevealedAt != 0) strongholdRevealedAt += d;
        if (gatheringAt != 0) gatheringAt += d;
    }

    /** GO: the opening is over. Chapter 1 begins and the first milestone starts. */
    public void onGo() {
        if (!active || started) return;
        started = true;
        long now = System.currentTimeMillis();
        goAt = now;
        chapterSince = now;
        // (the opening normally revealed the fortress already)
        if (!fortressDone && !revealed.contains(FORTRESS) && !gm.storyBeatActive(FORTRESS)) queueReveal(FORTRESS);
        Player inNether = null;
        for (Player p : gm.participants()) {
            if (p.getWorld().getEnvironment() == World.Environment.NETHER) inNether = p;
        }
        if (inNether != null) {
            GameManager.broadcast(Component.text("Milestone \"" + M_NETHER.name() + "\" skipped - "
                    + inNether.getName() + " is already there.", NamedTextColor.GRAY));
        } else {
            startMilestone(M_NETHER);
        }
        GameManager.broadcast(Component.text("★ Story: ", NamedTextColor.GOLD, TextDecoration.BOLD)
                .append(Component.text(chapter.title + " - " + chapter.blurb + ".", NamedTextColor.YELLOW)
                        .decoration(TextDecoration.BOLD, false)));
        gm.storyChanged();
    }

    // ==================================================================== tick

    /** Every half-second while a story game runs (never while paused): chapter triggers and fallbacks. */
    public void tick(List<Player> ps) {
        if (!active || !started || finishing) return;
        long now = System.currentTimeMillis();
        int n = ps.size(), over = 0, nether = 0, end = 0;
        for (Player p : ps) {
            switch (p.getWorld().getEnvironment()) {
                case NORMAL -> over++;
                case NETHER -> nether++;
                case THE_END -> end++;
                default -> { }
            }
        }
        // Anyone in the End: the gathering starts, whatever chapter it was
        if (end > 0 && !chapter.atLeast(Chapter.GATHERING)) enterGathering();
        startWaitingMilestone();
        if (n == 0) return;
        if (chapter == Chapter.GATHERING && (end == n || now - gatheringAt >= gatherMs)) setChapter(Chapter.FIGHT);
        if (!chapter.atLeast(Chapter.HUNT) && strongholdRevealedAt != 0
                && (over * 2 >= n || now - strongholdRevealedAt >= huntSwitchMs)) setChapter(Chapter.HUNT);
        if (chapter == Chapter.OVERWORLD && (nether * 2 >= n || now - goAt >= netherFallbackMs)) setChapter(Chapter.NETHER);
        // Nobody followed the eyes in time: reveal the stronghold anyway
        if (fortressFoundAt != 0 && !strongholdDone && !chapter.atLeast(Chapter.GATHERING)
                && !revealed.contains(STRONGHOLD) && !pending.contains(STRONGHOLD) && !STRONGHOLD.equals(revealing)
                && now - fortressFoundAt >= strongholdFallbackMs) {
            GameManager.broadcast(Component.text("Time's moving on - the hunt for the stronghold begins.", NamedTextColor.GOLD));
            queueReveal(STRONGHOLD);
        }
        endTick(ps);
    }

    /** The first participant arrived in the End (polled from tick, or called straight from a teleport event). */
    public void onArrivedInEnd(Player p) {
        if (!active || !started || finishing || chapter.atLeast(Chapter.GATHERING)) return;
        enterGathering();
    }

    private void enterGathering() {
        setChapter(Chapter.GATHERING);
        if (milestone != null) {
            gm.endStoryBeat(milestone); // the portal is clearly open
            milestone = null;
        }
        milestoneWaiting = false;
        if (!dragonDead && !gm.storyBeatActive(DRAGON)) {
            // Straight to the dragon: anything else the story was waiting on is closed, no drinks
            pending.clear();
            gm.endStoryBeat(FORTRESS);
            gm.endStoryBeat(STRONGHOLD);
            if (!DRAGON.equals(revealing)) { // (its reveal may already be playing)
                revealed.remove(DRAGON);
                queueReveal(DRAGON);
            }
        }
    }

    private void setChapter(Chapter c) {
        if (c == chapter) return;
        long now = System.currentTimeMillis();
        chapter = c;
        chapterSince = now;
        if (c == Chapter.GATHERING) gatheringAt = now;
        if (c.atLeast(Chapter.GATHERING)) stopBannedRule();
        gm.endSideLegendariesNotIn(pool(c).get(Tier.LEGENDARY));
        gm.storyChanged();
        int number = c.ordinal() + 1;
        Effects.title(Component.text("Chapter " + number + ": " + c.title, NamedTextColor.GOLD, TextDecoration.BOLD),
                Component.text(c.blurb, NamedTextColor.WHITE), 10, 70, 20);
        Effects.sound(c == Chapter.FIGHT ? Sound.ENTITY_ENDER_DRAGON_GROWL : Sound.UI_TOAST_CHALLENGE_COMPLETE, 1f);
        GameManager.broadcast(Component.text("★ Chapter " + number + ": " + c.title + " ", NamedTextColor.GOLD, TextDecoration.BOLD)
                .append(Component.text("- " + c.blurb + ". The tasks change from the next roll.", NamedTextColor.GRAY)
                        .decoration(TextDecoration.BOLD, false)));
    }

    /** Rule cards that don't work in the End stop when the gathering begins. */
    private void stopBannedRule() {
        String id = gm.rules().ruleId();
        if (id == null) return;
        if (id.equals("pacifist") || id.equals("no_sprinting") || id.equals("no_jumping") || id.equals("touch_grass")) {
            gm.rules().stop();
            GameManager.broadcast(Component.text("The rule \"" + RuleEngine.nameOf(id) + "\" is lifted for the End.", NamedTextColor.LIGHT_PURPLE));
        }
    }

    // =================================================================== beats

    /** Queue a story legendary: the GameManager reveals it the next time the game is idle. */
    private void queueReveal(Task t) {
        if (revealed.contains(t) || pending.contains(t) || t.equals(revealing) || gm.storyBeatActive(t)) return;
        pending.add(t);
    }

    /** The GameManager started this story legendary's reveal animation. */
    public void revealStarted(Task t) {
        revealing = t;
    }

    /** That animation reached its last step, or was cut short. */
    public void revealEnded() {
        revealing = null;
    }

    public boolean hasPendingReveal() {
        return !pending.isEmpty();
    }

    /** The next story legendary to reveal (null = none). Anything the story has moved past is dropped. */
    public Task nextReveal() {
        while (!pending.isEmpty()) {
            Task t = pending.poll();
            if (!t.equals(revealing) && revealWanted(t)) return t; // (one already playing isn't played again)
        }
        return null;
    }

    /** Is this story legendary still worth starting (checked again when its reveal animation ends)? */
    public boolean revealWanted(Task t) {
        if (!active || finishing) return false;
        if (t.equals(FORTRESS) && fortressDone) return false;
        if (t.equals(STRONGHOLD) && strongholdDone) return false;
        if (t.equals(DRAGON) && dragonDead) return false;
        return t.equals(DRAGON) || !chapter.atLeast(Chapter.GATHERING);
    }

    /** The GameManager started this story legendary. */
    public void onRevealed(Task t) {
        revealed.add(t);
        if (t.equals(STRONGHOLD) && strongholdRevealedAt == 0) strongholdRevealedAt = System.currentTimeMillis();
    }

    /** A story legendary or milestone was won (after the drinks). winner may be null when skipped. */
    public void onBeatComplete(Task t, Kind kind, Player winner) {
        if (!active || kind == Kind.SIDE) return;
        if (t.equals(FORTRESS)) afterFortress(winner);
        else if (t.equals(STRONGHOLD)) afterStronghold(winner);
        else if (t.equals(DRAGON)) afterDragon(winner);
        else if (kind == Kind.MILESTONE) afterMilestone(t);
    }

    private void afterFortress(Player winner) {
        if (fortressDone) return;
        fortressDone = true;
        fortressFoundAt = System.currentTimeMillis();
        if (winner != null) announceFind(winner, "a fortress");
        startMilestone(M_BLAZE);
        gm.storyChanged();
    }

    private void afterStronghold(Player winner) {
        if (strongholdDone) return;
        strongholdDone = true;
        if (winner != null) announceFind(winner, "the stronghold");
        if (!dragonDead) queueReveal(DRAGON);
        gm.storyChanged();
    }

    private void afterDragon(Player winner) {
        if (dragonDead) return;
        dragonDead = true;
        if (winner != null) gm.noteDragonKill(winner);
        finish();
    }

    private void afterMilestone(Task m) {
        if (m.equals(milestone)) milestone = null;
        if (m.equals(M_BLAZE)) {
            startMilestone(M_EYE);
        } else if (m.equals(M_EYE)) {
            if (!strongholdDone) queueReveal(STRONGHOLD);
            startMilestone(M_PORTAL);
        } else if (m.equals(M_PORTAL)) {
            portalOpened = true;
        }
        gm.storyChanged();
    }

    private void announceFind(Player winner, String what) {
        Location l = winner.getLocation();
        GameManager.broadcast(Component.text(winner.getName(), NamedTextColor.GREEN, TextDecoration.BOLD)
                .append(Component.text(" found " + what + " at " + l.getBlockX() + ", " + l.getBlockY() + ", " + l.getBlockZ()
                        + " (" + worldLabel(l.getWorld()) + ").", NamedTextColor.GOLD)));
    }

    private static String worldLabel(World w) {
        return switch (w.getEnvironment()) {
            case NETHER -> "the Nether";
            case THE_END -> "the End";
            default -> "the Overworld";
        };
    }

    /** Start a milestone (ending any other one quietly). Skipped if someone already has the item. */
    private void startMilestone(Task m) {
        if (finishing || dragonDead || chapter.atLeast(Chapter.GATHERING)) return;
        if (milestone != null) gm.endStoryBeat(milestone); // at most one at a time
        milestone = null;
        milestoneWaiting = false;
        if (m.equals(M_PORTAL) && portalOpened) return; // already open: nothing left to win
        if (m.equals(M_EYE) && portalOpened) {
            GameManager.broadcast(Component.text("Milestone \"" + m.name() + "\" skipped - the End portal is already open.", NamedTextColor.GRAY));
            afterMilestone(m);
            return;
        }
        // Already have it (or what it's for): skip ahead. A blaze rod is also done with once it's powder or an eye.
        Material[] items = m.equals(M_BLAZE) ? new Material[]{Material.BLAZE_ROD, Material.BLAZE_POWDER, Material.ENDER_EYE}
                : m.equals(M_EYE) ? new Material[]{Material.ENDER_EYE} : new Material[0];
        for (Player p : gm.participants()) {
            for (Material item : items) {
                if (!p.getInventory().contains(item)) continue;
                GameManager.broadcast(Component.text("Milestone \"" + m.name() + "\" skipped - "
                        + p.getName() + " already has " + (item == Material.BLAZE_POWDER ? "blaze powder"
                        : item == Material.ENDER_EYE && m.equals(M_BLAZE) ? "an eye of ender" : "one") + ".", NamedTextColor.GRAY));
                afterMilestone(m);
                return;
            }
        }
        milestone = m;
        if (gm.roundOverlaps(m)) {
            // The running round wants the same item: one craft would win both, so the milestone waits for it
            milestoneWaiting = true;
            return;
        }
        gm.startStoryBeat(m, Kind.MILESTONE);
    }

    /** A milestone that was waiting for a round with the same goal starts once that round is over. */
    private void startWaitingMilestone() {
        if (!milestoneWaiting || milestone == null) return;
        if (gm.storyBeatActive(milestone)) {
            milestoneWaiting = false;
            return;
        }
        if (gm.roundOverlaps(milestone)) return;
        startMilestone(milestone); // (checked again: the round may have handed someone the item)
    }

    private void finish() {
        if (finishing) return;
        finishing = true;
        pending.clear();
        GameManager.broadcast(Component.text("The dragon is dead - that's the story told! Finishing up...",
                NamedTextColor.GOLD, TextDecoration.BOLD));
        gm.scheduleStoryEnd();
    }

    // ======================================================= End mechanics hooks

    /** An eye of ender went into a portal frame: everyone who'd lose to the placer drinks. Call for EVERY eye, the last one too. */
    public void onEyePlaced(Player placer) {
        if (!active || !started || placer == null || eyePlacedSips <= 0 || gm.paused()) return;
        String punishment = eyePlacedSips == 1 ? "Take a sip" : "Take " + eyePlacedSips + " sips";
        List<Player> losers = gm.losersFor(placer);
        GameManager.broadcast(Component.text(placer.getName(), NamedTextColor.GREEN, TextDecoration.BOLD)
                .append(Component.text(" placed an eye of ender! " + (losers.isEmpty() ? "" : "Everyone else: " + punishment),
                        NamedTextColor.LIGHT_PURPLE)));
        for (Player p : losers) {
            gm.giveDrink(p, Tier.EPIC, punishment, eyePlacedSips,
                    Component.text(placer.getName() + " placed an eye", NamedTextColor.GRAY));
        }
    }

    /** The eye that completed the End portal (after onEyePlaced for it): wins the "Open the End portal" milestone. */
    public void onPortalOpened(Player placer) {
        if (!active) return;
        portalOpened = true;
        if (placer != null && M_PORTAL.equals(milestone)) gm.storyWin(M_PORTAL, Kind.MILESTONE, placer);
    }

    /** The ender dragon died, credited to this player (null = nobody): they win "Slay the dragon" and the game ends. */
    public void onDragonKilled(Player credited) {
        if (!active || dragonDead) return;
        pending.remove(DRAGON);
        if (credited != null && gm.storyWin(DRAGON, Kind.STORY, credited)) return; // -> onBeatComplete -> afterDragon
        gm.endStoryBeat(DRAGON);
        afterDragon(null);
    }

    // ---- End state (reset with the story)
    private Location portal;           // the Overworld spot the first End traveller left from (inside the portal)
    private Location respawnSpot;      // a safe spot next to it: where End deaths come back
    private final Map<UUID, Location> lastGround = new HashMap<>(); // last on-ground spot in the Overworld (until the portal is known)
    private final Set<UUID> compassGiven = new HashSet<>();
    private final Set<UUID> boosted = new HashSet<>();              // has the catch-up speed right now
    private final Set<UUID> endRespawns = new HashSet<>();          // died in the End: the next respawn is at the portal
    private final Map<UUID, Double> dragonDamage = new HashMap<>();
    private UUID lastDragonHitter;
    private long lastDragonHitAt;
    private Boolean dragonKilledBefore; // DragonBattle's "previously killed" when first looked at (the /kill backstop)
    private int barTicks;               // counts story ticks: the portal arrow goes out on every 4th

    /** The End world the story is heading for (null = the server has none). */
    private World endWorld() {
        for (World w : Bukkit.getWorlds()) if (w.getEnvironment() == World.Environment.THE_END) return w;
        return null;
    }

    /**
     * Someone went through an End portal (PlayerTeleportEvent, cause END_PORTAL). The first trip from the
     * Overworld records the portal and a safe respawn spot next to it; then it counts as arriving in the End.
     */
    public void onEndPortal(Player p, Location from, Location to) {
        if (!active || !started || finishing) return;
        if (to == null || to.getWorld() == null || to.getWorld().getEnvironment() != World.Environment.THE_END) return;
        if (portal == null && from != null && from.getWorld() != null
                && from.getWorld().getEnvironment() == World.Environment.NORMAL) {
            portal = from.clone();
            respawnSpot = findRespawnSpot(p, from);
            if (respawnSpot == null) Bukkit.getLogger().info("Story: no safe respawn spot next to the End portal - End deaths respawn normally.");
            lastGround.clear();
        }
        onArrivedInEnd(p);
    }

    /** Next to the portal, never in it: the player's last footing if it's close, else the nearest safe block within 3. */
    private Location findRespawnSpot(Player p, Location from) {
        Location ground = lastGround.get(p.getUniqueId());
        if (ground != null && ground.getWorld().equals(from.getWorld()) && ground.distanceSquared(from) <= 36) {
            Block b = ground.getBlock();
            if (!b.isPassable()) b = b.getRelative(BlockFace.UP); // standing on a slab/frame top: the feet are in the block
            if (safeFeet(b)) return standOn(b, from);
        }
        Block c = from.getBlock();
        Block best = null;
        double bestD = Double.MAX_VALUE;
        for (int dx = -3; dx <= 3; dx++) {
            for (int dy = -3; dy <= 3; dy++) {
                for (int dz = -3; dz <= 3; dz++) {
                    Block b = c.getRelative(dx, dy, dz);
                    if (!safeFeet(b)) continue;
                    double d = dx * dx + dy * dy * 2 + dz * dz; // prefer the same level
                    if (d < bestD) {
                        bestD = d;
                        best = b;
                    }
                }
            }
        }
        return best == null ? null : standOn(best, from);
    }

    /** Feet here: a solid, non-lava floor and two free blocks that aren't portal or lava. */
    private static boolean safeFeet(Block feet) {
        Block floor = feet.getRelative(BlockFace.DOWN), head = feet.getRelative(BlockFace.UP);
        if (!floor.getType().isSolid() || floor.getType() == Material.LAVA || floor.getType() == Material.MAGMA_BLOCK) return false;
        for (Block b : new Block[]{feet, head}) {
            Material m = b.getType();
            if (!b.isPassable() || m == Material.END_PORTAL || m == Material.LAVA || m == Material.FIRE || m == Material.NETHER_PORTAL) return false;
        }
        return true;
    }

    private static Location standOn(Block feet, Location facing) {
        Location l = feet.getLocation().add(0.5, 0, 0.5);
        l.setYaw(facing.getYaw());
        l.setPitch(0);
        return l;
    }

    /** Is a death right now an End death (kept inventory, End death tax, back at the portal)? */
    public boolean inEndFight(Player p) {
        return active && started && chapter.atLeast(Chapter.GATHERING)
                && p.getWorld().getEnvironment() == World.Environment.THE_END;
    }

    /** A participant died in the End: their next respawn is at the portal (if one was recorded). */
    public void onEndDeath(Player p) {
        if (respawnSpot != null) endRespawns.add(p.getUniqueId());
    }

    /** Where this respawn should be (null = the normal spot). Only once per End death. */
    public Location respawnFor(Player p) {
        if (!endRespawns.remove(p.getUniqueId()) || respawnSpot == null || !active) return null;
        return respawnSpot.clone();
    }

    /** No hurting the dragon or the crystals until everyone has had the chance to get there. */
    public boolean dragonProtected() {
        return active && started && !finishing && chapter == Chapter.GATHERING;
    }

    /** Someone hurt the dragon: remember it for the kill credit. */
    public void noteDragonDamage(Player p, double amount) {
        if (!active || amount <= 0) return;
        dragonDamage.merge(p.getUniqueId(), amount, Double::sum);
        lastDragonHitter = p.getUniqueId();
        lastDragonHitAt = System.currentTimeMillis();
    }

    /** Who killed the dragon: its killer, else the last to hit it within 10 s, else whoever did the most damage. */
    public Player dragonCredit(Player killer) {
        if (killer != null && killer.isOnline()) return killer;
        if (lastDragonHitter != null && System.currentTimeMillis() - lastDragonHitAt <= 10_000) {
            Player p = Bukkit.getPlayer(lastDragonHitter);
            if (p != null) return p;
        }
        Player best = null;
        double top = 0;
        for (Map.Entry<UUID, Double> e : dragonDamage.entrySet()) {
            Player p = Bukkit.getPlayer(e.getKey());
            if (p != null && e.getValue() > top) {
                top = e.getValue();
                best = p;
            }
        }
        return best;
    }

    /** End crystals still standing near the main island (DESTROY_CRYSTAL only rolls while > 0). */
    public int crystalsLeft() {
        World end = endWorld();
        if (end == null) return 0;
        int n = 0;
        for (org.bukkit.entity.EnderCrystal c : end.getEntitiesByClass(org.bukkit.entity.EnderCrystal.class)) {
            Location l = c.getLocation();
            if (!c.isDead() && l.getX() * l.getX() + l.getZ() * l.getZ() <= 150 * 150) n++;
        }
        return n;
    }

    /** Is the ender dragon alive (DRAGON_DAMAGE only rolls while it is)? */
    public boolean dragonAlive() {
        if (dragonDead) return false;
        World end = endWorld();
        if (end == null) return false;
        try {
            org.bukkit.boss.DragonBattle battle = end.getEnderDragonBattle();
            if (battle != null && battle.getEnderDragon() != null) return !battle.getEnderDragon().isDead();
        } catch (Throwable ignored) {
            // no dragon battle on this server - look for the entity instead
        }
        for (org.bukkit.entity.EnderDragon d : end.getEntitiesByClass(org.bukkit.entity.EnderDragon.class)) {
            if (!d.isDead()) return true;
        }
        return false;
    }

    /** Every story tick, after the chapter triggers: footing, the /kill backstop, compass, arrow, catch-up speed. */
    private void endTick(List<Player> ps) {
        // Until the portal is known: where everyone in the Overworld last stood on solid ground
        if (portal == null) {
            for (Player p : ps) {
                if (p.getWorld().getEnvironment() != World.Environment.NORMAL || !p.isOnGround() || p.isDead()) continue;
                Location l = p.getLocation();
                if (l.getBlock().getType() == Material.END_PORTAL) continue;
                lastGround.put(p.getUniqueId(), l);
            }
        }
        dragonBackstop();
        if (!chapter.atLeast(Chapter.GATHERING)) return;
        // The arrow goes out every 2 seconds (about as long as an action bar message stays up), so
        // round progress messages on the action bar still get seen in between
        boolean sendArrow = barTicks++ % 4 == 0;
        for (Player p : ps) {
            if (p.isDead()) continue;
            World w = p.getWorld();
            if (w.getEnvironment() == World.Environment.THE_END) {
                stopBoost(p);
                continue;
            }
            if (giveCompass && !compassGiven.contains(p.getUniqueId())) {
                compassGiven.add(p.getUniqueId());
                if (!p.getInventory().contains(Material.COMPASS)) {
                    p.getInventory().addItem(new ItemStack(Material.COMPASS)); // (full inventory: no compass, the arrow still works)
                    p.sendMessage(Component.text("[DrinkCraft] Here's a compass - it points at the End portal.", NamedTextColor.LIGHT_PURPLE));
                }
            }
            if (portal == null) {
                stopBoost(p);
                continue;
            }
            Location here = p.getLocation();
            Location target;
            String prefix;
            double dist;
            if (w.equals(portal.getWorld())) {
                p.setCompassTarget(portal);
                target = portal;
                dist = here.distance(portal); // same world
                prefix = "⌖ End portal  ";
            } else if (w.getEnvironment() == World.Environment.NETHER) {
                // The Overworld portal, in Nether blocks: get there, then go back through
                target = new Location(w, portal.getX() / 8, here.getY(), portal.getZ() / 8);
                dist = Math.hypot(target.getX() - here.getX(), target.getZ() - here.getZ());
                prefix = "⌖ Back to the Overworld - the End portal is ";
            } else {
                stopBoost(p);
                if (sendArrow) p.sendActionBar(Component.text("⌖ The End portal is in " + HitmanMode.worldName(portal.getWorld()), NamedTextColor.LIGHT_PURPLE));
                continue;
            }
            Component bar = Component.text(prefix, NamedTextColor.LIGHT_PURPLE)
                    .append(Component.text(HitmanMode.arrow(here, target) + " " + (int) dist + "m"
                            + (w.getEnvironment() == World.Environment.NETHER ? " (Nether)" : ""), NamedTextColor.WHITE, TextDecoration.BOLD));
            // Catch-up speed: sprint towards the portal, faster the further away (never on top of other Speed)
            int level = HitmanMode.speedLevel(dist, speedFightRange, speed2Distance, speed3Distance);
            if (level > 0 && otherSpeed(p)) level = 0;
            if (level > 0 || boosted.contains(p.getUniqueId())) {
                if (HitmanMode.chaseSpeed(p, here, target, level, 45)) {
                    boosted.add(p.getUniqueId());
                    bar = bar.append(Component.text("  » SPEED " + "I".repeat(level), NamedTextColor.AQUA, TextDecoration.BOLD));
                } else {
                    boosted.remove(p.getUniqueId());
                }
            }
            if (sendArrow) p.sendActionBar(bar);
        }
    }

    /** A Speed effect from something else (a potion, Zoomies): visible, or longer than the boost's 1.5 s. */
    private static boolean otherSpeed(Player p) {
        org.bukkit.potion.PotionEffect e = p.getPotionEffect(org.bukkit.potion.PotionEffectType.SPEED);
        return e != null && (e.getDuration() > 30 || e.hasParticles());
    }

    private void stopBoost(Player p) {
        if (boosted.remove(p.getUniqueId())) HitmanMode.dropChaseSpeed(p);
    }

    /**
     * An op's /kill removes the dragon without a death event. The dragon battle still records it, so a
     * change from "never killed" to "killed" ends the story as well (credited as usual).
     */
    private void dragonBackstop() {
        if (dragonDead) return;
        World end = endWorld();
        if (end == null) return;
        boolean killed;
        try {
            org.bukkit.boss.DragonBattle battle = end.getEnderDragonBattle();
            if (battle == null) return;
            killed = battle.hasBeenPreviouslyKilled();
        } catch (Throwable t) {
            return;
        }
        if (dragonKilledBefore == null) {
            dragonKilledBefore = killed;
            return;
        }
        if (killed && !dragonKilledBefore) onDragonKilled(dragonCredit(null));
    }

    /** Forget the recorded portal etc. and restore anything changed on players (speed). */
    private void resetEndState() {
        for (UUID id : boosted) {
            Player p = Bukkit.getPlayer(id);
            if (p != null) HitmanMode.dropChaseSpeed(p);
        }
        boosted.clear();
        portal = null;
        respawnSpot = null;
        lastGround.clear();
        compassGiven.clear();
        endRespawns.clear();
        dragonDamage.clear();
        lastDragonHitter = null;
        lastDragonHitAt = 0;
        dragonKilledBefore = null;
    }

    // ============================================================ save / restore

    /** Every story beat. revealed, pending and the milestone only ever hold these, so they're saved by name. */
    private static final List<Task> BEATS = List.of(FORTRESS, STRONGHOLD, DRAGON, M_NETHER, M_BLAZE, M_EYE, M_PORTAL);

    private static Task beat(String name) {
        for (Task t : BEATS) if (t.name().equals(name)) return t;
        return null;
    }

    /**
     * The story's part of the save file. Kept: active, started, finishing, chapter, fortressDone,
     * strongholdDone, dragonDead, portalOpened, the clocks goAt/chapterSince/fortressFoundAt/
     * strongholdRevealedAt/gatheringAt (as ms before ref, -1 = not yet: the server may be down for
     * hours, so wall-clock times would fire every fallback at once), revealed, pending, the milestone
     * (+ waiting), portal and respawnSpot (world + xyz) and compassGiven.
     * A story legendary that is running or mid-reveal goes to the front of pending, so restoring
     * reveals it again the normal way (its progress starts over).
     * Not kept, all rebuilt within a tick or two: lastGround (only used until the portal is known),
     * the catch-up speed, End respawn flags, dragon damage for the kill credit, the /kill backstop's
     * first look, barTicks.
     * ref = the moment the clocks stopped at: now, or when the game was paused.
     */
    void save(ConfigurationSection s, long ref) {
        s.set("active", active);
        s.set("started", started);
        s.set("finishing", finishing);
        s.set("chapter", chapter.name());
        s.set("go-ago", ago(goAt, ref));
        s.set("chapter-ago", ago(chapterSince, ref));
        s.set("fortress-found-ago", ago(fortressFoundAt, ref));
        s.set("stronghold-revealed-ago", ago(strongholdRevealedAt, ref));
        s.set("gathering-ago", ago(gatheringAt, ref));
        s.set("fortress-done", fortressDone);
        s.set("stronghold-done", strongholdDone);
        s.set("dragon-dead", dragonDead);
        s.set("portal-opened", portalOpened);
        List<String> rev = new ArrayList<>();
        for (Task t : revealed) rev.add(t.name());
        s.set("revealed", rev);
        List<String> queue = new ArrayList<>(gm.storyBeatNames(Kind.STORY));
        if (revealing != null && !queue.contains(revealing.name())) queue.add(revealing.name());
        for (Task t : pending) if (!queue.contains(t.name())) queue.add(t.name());
        s.set("pending", queue);
        if (milestone != null) s.set("milestone", milestone.name());
        s.set("milestone-waiting", milestoneWaiting);
        saveLoc(s, "portal", portal);
        saveLoc(s, "respawn-spot", respawnSpot);
        List<String> given = new ArrayList<>();
        for (UUID id : compassGiven) given.add(id.toString());
        s.set("compass-given", given);
    }

    /** Back from the save file (see save). The clocks are rebuilt from now. */
    void load(ConfigurationSection s, long now) {
        reset();
        active = s.getBoolean("active", true);
        started = s.getBoolean("started");
        finishing = s.getBoolean("finishing");
        Chapter c = Chapter.parse(s.getString("chapter"));
        chapter = c == null ? Chapter.OVERWORLD : c;
        goAt = at(s.getLong("go-ago", -1), now);
        chapterSince = at(s.getLong("chapter-ago", -1), now);
        fortressFoundAt = at(s.getLong("fortress-found-ago", -1), now);
        strongholdRevealedAt = at(s.getLong("stronghold-revealed-ago", -1), now);
        gatheringAt = at(s.getLong("gathering-ago", -1), now);
        fortressDone = s.getBoolean("fortress-done");
        strongholdDone = s.getBoolean("stronghold-done");
        dragonDead = s.getBoolean("dragon-dead");
        portalOpened = s.getBoolean("portal-opened");
        for (String n : s.getStringList("revealed")) {
            Task t = beat(n);
            if (t != null) revealed.add(t);
        }
        for (String n : s.getStringList("pending")) {
            Task t = beat(n);
            if (t != null && !pending.contains(t)) pending.add(t);
        }
        // The milestone always comes back as "waiting": the next story tick starts it through
        // startMilestone, which first checks whether someone already has the item
        milestone = beat(s.getString("milestone"));
        milestoneWaiting = milestone != null;
        portal = loadLoc(s, "portal");
        respawnSpot = loadLoc(s, "respawn-spot");
        for (String id : s.getStringList("compass-given")) {
            try {
                compassGiven.add(UUID.fromString(id));
            } catch (IllegalArgumentException ignored) {
                // not a UUID: skip it
            }
        }
    }

    /** The chapter, for the "Game restored" line: "Chapter 2: The Nether". */
    public String chapterLabel() {
        return "Chapter " + (chapter.ordinal() + 1) + ": " + chapter.title;
    }

    private static long ago(long at, long ref) {
        return at == 0 ? -1 : Math.max(0, ref - at);
    }

    private static long at(long ago, long now) {
        return ago < 0 ? 0 : now - ago;
    }

    private static void saveLoc(ConfigurationSection s, String key, Location l) {
        if (l == null || l.getWorld() == null) return;
        s.set(key + ".world", l.getWorld().getName());
        s.set(key + ".x", l.getX());
        s.set(key + ".y", l.getY());
        s.set(key + ".z", l.getZ());
        s.set(key + ".yaw", (double) l.getYaw());
    }

    /** null if it wasn't saved or its world is gone (the story copes with no portal). */
    private static Location loadLoc(ConfigurationSection s, String key) {
        String name = s.getString(key + ".world");
        if (name == null) return null;
        World w = Bukkit.getWorld(name);
        if (w == null) {
            Bukkit.getLogger().warning("[DrinkCraft] Restore: the world '" + name + "' is gone - the story's " + key + " is forgotten.");
            return null;
        }
        Location l = new Location(w, s.getDouble(key + ".x"), s.getDouble(key + ".y"), s.getDouble(key + ".z"));
        l.setYaw((float) s.getDouble(key + ".yaw"));
        return l;
    }

    // ============================================================ what may roll

    /** Story rules on top of the normal checks: can this task roll right now? */
    public boolean playable(Task t, List<Player> ps) {
        boolean end = chapter.atLeast(Chapter.GATHERING);
        switch (t.type()) {
            case ENTER_NETHER, ENTER_END, OPEN_PORTAL, SLAY_DRAGON -> { return false; }
            case ARENA -> {
                if (chapter != Chapter.OVERWORLD || !allIn(ps, World.Environment.NORMAL)) return false;
            }
            case HITMAN -> {
                if (end || !sameWorld(ps)) return false;
            }
            case BOSS -> {
                if (end) return false;
            }
            case DESTROY_CRYSTAL -> {
                if (chapter != Chapter.FIGHT || crystalsLeft() <= 0) return false;
            }
            case DRAGON_DAMAGE -> {
                if (chapter != Chapter.FIGHT || !dragonAlive()) return false;
            }
            case MODIFIER -> {
                if (("swap".equals(t.target()) || "gather".equals(t.target())) && (end || !sameWorld(ps))) return false;
            }
            case RULE -> {
                String r = t.target();
                if (end && ("pacifist".equals(r) || "no_sprinting".equals(r) || "no_jumping".equals(r))) return false;
                if ("touch_grass".equals(r) && chapter != Chapter.OVERWORLD && chapter != Chapter.HUNT) return false;
                if ("no_eye_contact".equals(r) && chapter != Chapter.FIGHT) return false;
            }
            default -> { }
        }
        // One action never completes two tasks: nothing that shares the running milestone's goal
        // (e.g. "Get 3 more blaze rods" while the milestone is "Get a blaze rod")
        if (milestone != null && overlaps(t, milestone)) return false;
        Gate g = gate(chapter, t);
        if (g != null) {
            if ("fortress".equals(g.needs()) && !fortressDone) return false;
            if ("stronghold".equals(g.needs()) && !strongholdDone) return false;
            if (g.team() != null && !gm.teamTasksPlayable()) return false;
        }
        return true;
    }

    /** Can this milestone share its goal with a round task at all (an item to get or craft)? */
    static boolean canOverlap(Task milestone) {
        return milestone.target() != null
                && (milestone.type() == TaskType.OBTAIN || milestone.type() == TaskType.CRAFT);
    }

    /** Would one action complete both this round task and this milestone (the same item to get or craft)? */
    static boolean overlaps(Task t, Task milestone) {
        return canOverlap(milestone) && t.target() != null
                && (t.type() == TaskType.OBTAIN || t.type() == TaskType.CRAFT)
                && Task.matchPattern(t.target(), milestone.target());
    }

    private static boolean allIn(List<Player> ps, World.Environment env) {
        for (Player p : ps) if (p.getWorld().getEnvironment() != env) return false;
        return true;
    }

    private static boolean sameWorld(List<Player> ps) {
        for (Player p : ps) if (!p.getWorld().equals(ps.get(0).getWorld())) return false;
        return true;
    }

    // ================================================================ commands

    /** /drink story next - force the next beat or chapter. Returns what happened, or an error starting with "!". */
    public String next() {
        if (!active) return "!Story mode isn't running.";
        if (!started) {
            if (gm.openingPending()) return "!Wait for GO first.";
            onGo(); // the opening was cancelled: start the story now
            return "Started the story (chapter 1).";
        }
        if (finishing) return "!The game is already finishing.";
        if (chapter == Chapter.OVERWORLD) {
            setChapter(Chapter.NETHER);
            return "Moved on to chapter 2.";
        }
        if (!fortressDone) {
            pending.remove(FORTRESS);
            revealed.add(FORTRESS);
            gm.endStoryBeat(FORTRESS);
            GameManager.broadcast(Component.text("\"" + FORTRESS.name() + "\" was skipped by an operator - no drinks.", NamedTextColor.GRAY));
            afterFortress(null);
            return "Skipped the fortress.";
        }
        if (milestone != null && (milestone.equals(M_BLAZE) || milestone.equals(M_EYE))) {
            Task m = milestone;
            gm.endStoryBeat(m);
            milestone = null;
            GameManager.broadcast(Component.text("Milestone \"" + m.name() + "\" was skipped by an operator - no drinks.", NamedTextColor.GRAY));
            afterMilestone(m);
            return "Skipped the milestone \"" + m.name() + "\".";
        }
        if (!revealed.contains(STRONGHOLD) && !strongholdDone) {
            if (STRONGHOLD.equals(revealing)) return "!The stronghold legendary is being revealed right now.";
            if (pending.contains(STRONGHOLD)) return "!The stronghold legendary is queued - it's revealed as soon as the current round ends.";
            queueReveal(STRONGHOLD);
            return "The stronghold legendary is revealed as soon as the game is idle.";
        }
        if (!chapter.atLeast(Chapter.HUNT)) {
            setChapter(Chapter.HUNT);
            return "Moved on to chapter 3.";
        }
        if (!strongholdDone) {
            gm.endStoryBeat(STRONGHOLD);
            GameManager.broadcast(Component.text("\"" + STRONGHOLD.name() + "\" was skipped by an operator - no drinks.", NamedTextColor.GRAY));
            afterStronghold(null);
            return "Skipped the stronghold.";
        }
        if (!chapter.atLeast(Chapter.GATHERING)) {
            enterGathering();
            return "Moved on to chapter 4.";
        }
        if (chapter == Chapter.GATHERING) {
            setChapter(Chapter.FIGHT);
            return "Moved on to chapter 5.";
        }
        return "!Nothing left to skip - only the dragon stands between you and the end.";
    }

    /** /drink story phase <chapter> - jump to a chapter, forward or back. */
    public String setPhase(String name) {
        Chapter c = Chapter.parse(name);
        if (c == null) return "!Chapter must be one of: overworld, nether, hunt, gathering, fight.";
        if (!active) return "!Story mode isn't running.";
        if (!started && gm.openingPending()) return "!Wait for GO first.";
        if (finishing) return "!The game is already finishing.";
        if (!started) onGo(); // the opening was cancelled: start the story now
        if (c == chapter) return "!It's already " + c.title + ".";
        boolean back = !c.atLeast(chapter);
        if (c.atLeast(Chapter.GATHERING) && !chapter.atLeast(Chapter.GATHERING)) enterGathering();
        setChapter(c);
        // (a testing/recovery tool: only the task pool moves back, the beats stay where they were)
        return "Chapter set to " + c.title + "." + (back
                ? " Story beats are not rewound - /drink story next advances them." : "");
    }

    /** The sidebar header: "★ Story: The Nether". */
    public String sidebarHeader() {
        return "★ Story: " + chapter.title;
    }

    /** /drink story - where the story is. */
    public void sendStatus(CommandSender to) {
        if (!active) {
            to.sendMessage(Component.text("No story game is running. Next game's mode: "
                    + (gm.storyNext() ? "STORY" : "CLASSIC") + " (/drink mode).", NamedTextColor.GRAY));
            return;
        }
        long now = System.currentTimeMillis();
        to.sendMessage(Component.text("★ Story - chapter " + (chapter.ordinal() + 1) + ": " + chapter.title,
                NamedTextColor.GOLD, TextDecoration.BOLD));
        if (!started) {
            to.sendMessage(Component.text("  Waiting for GO.", NamedTextColor.GRAY));
            return;
        }
        List<String> story = gm.storyBeatNames(Kind.STORY);
        List<String> ms = gm.storyBeatNames(Kind.MILESTONE);
        to.sendMessage(Component.text("  Story legendary: " + (story.isEmpty() ? "-" : String.join(", ", story))
                + (pending.isEmpty() ? "" : "  (up next: " + pending.peek().name() + ")"), NamedTextColor.YELLOW));
        String msText = !ms.isEmpty() ? String.join(", ", ms)
                : milestoneWaiting && milestone != null ? milestone.name() + " (starts when the current round ends)" : "-";
        to.sendMessage(Component.text("  Milestone: " + msText, NamedTextColor.YELLOW));
        to.sendMessage(Component.text("  Found: fortress " + (fortressDone ? "yes" : "no") + ", stronghold "
                + (strongholdDone ? "yes" : "no") + ", portal " + (portalOpened ? "open" : "closed"), NamedTextColor.WHITE));
        String timer = switch (chapter) {
            case OVERWORLD -> "the Nether opens anyway in " + left(goAt + netherFallbackMs, now);
            case NETHER -> strongholdRevealedAt != 0
                    ? "the hunt starts anyway in " + left(strongholdRevealedAt + huntSwitchMs, now)
                    : !fortressDone ? "waiting for the fortress"
                    : pending.contains(STRONGHOLD) || STRONGHOLD.equals(revealing) ? "the stronghold legendary is revealed as soon as the game is idle"
                    : "the stronghold is revealed anyway in " + left(fortressFoundAt + strongholdFallbackMs, now);
            case HUNT -> "waiting for someone to reach the End";
            case GATHERING -> "the fight starts anyway in " + left(gatheringAt + gatherMs, now);
            case FIGHT -> "kill the dragon to end the game";
        };
        to.sendMessage(Component.text("  Next: " + timer, NamedTextColor.GRAY));
        int over = 0, nether = 0, end = 0;
        for (Player p : gm.participants()) {
            switch (p.getWorld().getEnvironment()) {
                case NETHER -> nether++;
                case THE_END -> end++;
                default -> over++;
            }
        }
        to.sendMessage(Component.text("  Players: Overworld " + over + "  |  Nether " + nether + "  |  End " + end, NamedTextColor.GRAY));
    }

    private static String left(long at, long now) {
        int s = (int) Math.max(0, (at - now) / 1000);
        return String.format("%d:%02d", s / 60, s % 60);
    }
}
