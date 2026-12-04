package com.drinkcraft;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.Sound;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.entity.Player;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.scoreboard.Criteria;
import org.bukkit.scoreboard.DisplaySlot;
import org.bukkit.scoreboard.Objective;
import org.bukkit.scoreboard.Scoreboard;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

public final class GameManager {

    private enum State { IDLE, SPINNING, ACTIVE }

    private final DrinkCraft plugin;
    private final Logger log;
    private final Random random = new Random();

    // ---- Config
    private final Map<Tier, List<Task>> pool = new EnumMap<>(Tier.class);
    private final Map<Tier, Tier.Settings> tierSettings = new EnumMap<>(Tier.class);
    private boolean timeoutEnabled;
    private String timeoutPunishment;
    private int timeoutSips;
    private int taskRollFrames;
    private boolean legendaryBackground;   // legendaries run in the background instead of as rounds
    private boolean legendaryAutoStart;
    private long legendaryIntervalMs;      // a new legendary is added this often
    private int legendaryMaxActive;
    private int legendaryStartCount;       // how many the opening reveals
    private double lastOneChance;          // 0-1, for tasks where "last one drinks" fits
    private int lastOneMinPlayers;
    private int fireStreak;                // wins in a row to be "on fire"
    private int fireExtraSips;
    private int fireBreakerPoints;
    private boolean deathTax;
    private int deathTaxSips;
    private int rulePenaltySips;

    // ---- Normal round
    private State state = State.IDLE;
    private Task current;
    private Challenge round;
    private int noRepeatPercent;           // a task can't come back until this % of its tier has been played
    private final Map<Tier, java.util.ArrayDeque<Task>> recent = new EnumMap<>(Tier.class);
    private int roundSeconds;
    private long roundEndsAt;
    private long roundStartedAt;
    private boolean lastOneRound;          // everyone has to do it; the LAST one drinks
    private final Set<UUID> finished = new LinkedHashSet<>();

    // ---- Modifiers / streaks
    private int doubleRounds;              // next N rounds: drinks doubled
    private int reverseRounds;             // next N rounds: the WINNER drinks (for double points)
    private UUID buddyA, buddyB;           // drinking buddies: when one drinks, so does the other
    private long buddiesUntil;
    private String streakKey;              // who is on a streak: a player id, or "team:RED" in Teams
    private String streakName;             // their name (or the team's) for messages
    private int streakCount;

    private final TeamManager teams = new TeamManager();
    private final RuleEngine rules = new RuleEngine(this::ruleBroken);
    private final HitmanMode hitman;
    private final BossMode boss = new BossMode();
    private final ArenaMode arena = new ArenaMode();
    private final StoryMode story = new StoryMode(this);
    private boolean storyNext;             // /drink mode: the NEXT game is a story game
    private boolean storyActive;           // this game is a story game (latched at /drink start)
    private int gamesStarted;              // counts /drink start games (so a delayed end can't hit the next game)
    private boolean teamsFriendlyFire;     // config teams.friendly-fire
    private LuckyBlocks luckyBlocks;

    public LuckyBlocks luckyBlocks() {
        if (luckyBlocks == null) luckyBlocks = new LuckyBlocks(plugin);
        return luckyBlocks;
    }

    // Turbo round: several simple tasks at once, each its own race
    private static final class TurboSub {
        final Challenge challenge;
        boolean done;
        TurboSub(Challenge challenge) { this.challenge = challenge; }
        Task task() { return challenge.task(); }
    }
    private final List<TurboSub> turbo = new ArrayList<>();
    private int turboSeconds;

    // "A Regular Task": last one gets a debuff instead of a drink
    private boolean debuffRound;
    private int debuffSeconds;

    // Heads or tails
    private volatile boolean coinOpen;     // read from the async chat thread
    private final Map<UUID, Boolean> coinCalls = new HashMap<>();
    private int coinSeconds;
    private int arenaWarningSeconds, arenaRadius, arenaFightSeconds;
    private long arenaFightAt;
    private int arenaLastCount;
    // Chat questions (maths, trivia, unscramble, typing)
    private volatile Set<String> chatAnswers;   // accepted answers, normalised; read from the async chat thread
    private String chatQuestion;                // what's shown on screen
    private String chatHint;                    // the line under it
    private String chatAnswerShown;             // revealed if nobody gets it
    private record Trivia(String question, List<String> answers) {}
    private final List<Trivia> triviaBank = new ArrayList<>();
    private final List<String> wordBank = new ArrayList<>();
    private final List<String> phraseBank = new ArrayList<>();
    private int triviaIndex, wordIndex, phraseIndex;
    private int chatRoundSeconds;
    private BukkitTask pollTask;
    private BukkitTask spinTask;
    private int autoSeconds;               // auto-roll delay after a task ends (0 = off)
    private int configAutoSeconds = 3;     // what /drink start turns on
    private long idleSince;                // when the game last became idle (0 = busy)
    private final BossBar bossBar = BossBar.bossBar(Component.empty(), 1f, BossBar.Color.YELLOW, BossBar.Overlay.PROGRESS);

    // ---- Background legendary
    /** One running legendary challenge with its own boss bar. */
    private static final class ActiveLegendary {
        final Challenge challenge;
        final StoryMode.Kind kind;     // a normal side legendary, or a story legendary / milestone
        long startedAt = System.currentTimeMillis();
        final BossBar bar = BossBar.bossBar(Component.empty(), 1f, BossBar.Color.YELLOW, BossBar.Overlay.PROGRESS);
        ActiveLegendary(Challenge challenge, StoryMode.Kind kind) { this.challenge = challenge; this.kind = kind; }
        Task task() { return challenge.task(); }
        boolean side() { return kind == StoryMode.Kind.SIDE; }
    }
    private final List<ActiveLegendary> legendaries = new ArrayList<>();
    private boolean sessionStarted;        // legendaries only start cycling after the first spin of the night
    private boolean firstLegendShown;      // the night's first legendary gets its own reveal

    // ---- /drink start: scaling odds, and the opening that ends with GO on the first task
    private long gameStartedAt;            // 0 = no game started with /drink start
    private int gameLengthMinutes;         // hard cap on a game (0 = no limit)
    private long gameEndsAt;               // when the hard cap ends the game (0 = none)
    private int lastWarnedMinute = -1;
    private final Map<UUID, Location> swapOrigins = new HashMap<>(); // body swap: where to send people back
    private long swapReturnAt;
    private boolean scaling;
    private int scalingMinutes;
    private final Map<Tier, Integer> lateWeights = new EnumMap<>(Tier.class);
    private boolean openingPending;        // the first roll finishes the intro
    private int easyRounds;                // the first few rolls of a game only use tasks marked early: true
    private int rollsThisGame;
    private int rollsSinceMystery;         // random rolls since the last ??? (one is forced every mystery-every rolls)
    private int mysteryEvery = 10;
    private int compassOffDistance = 25;   // compasses stop tracking within this many blocks
    private final Set<Task> earlyTasks = new java.util.HashSet<>();
    private final Map<Task, List<String>> taskBiomes = new HashMap<>(); // tasks that only roll in certain biomes
    private final Set<Task> storyEarly = new java.util.HashSet<>();      // the same two keys on story tasks
    private final Map<Task, List<String>> storyBiomes = new HashMap<>();
    private String startBiome;             // biome the game started in, e.g. "desert" (null = no game)
    private boolean lockUntilGo;
    private boolean lobbyEnabled;          // config: hold everyone in adventure mode until a game starts
    private boolean lobby;                 // true until the first task of a game is rolled
    private boolean gatherOnStart;         // /drink start teleports everyone into a ring
    private boolean circleAtSpawn;         // ...around the world spawn (otherwise around the host)
    private boolean frozen;                // ...and holds them on their spot until GO

    // ---- Vote to pause
    private boolean paused;
    private boolean pausePending;          // vote passed mid-animation: pause as soon as it ends
    private long pausedAt;
    private boolean voteIsResume;
    private final Set<UUID> pauseVotes = new LinkedHashSet<>();
    private long voteExpiresAt;
    private int pauseVotePercent;
    private final Map<UUID, GameMode> lockedModes = new HashMap<>(); // players held in adventure until GO
    private boolean fxRunning;             // a legendary reveal is playing outside of a spin
    private BukkitTask fxTask;
    private long nextLegendaryAt;
    private BukkitTask backgroundTask;

    // ---- Session scores
    private final Map<UUID, PlayerStats> stats = new HashMap<>();
    private Scoreboard scoreboard;
    private Objective objective;      // sidebar: points
    private Objective sipObjective;   // tab list: sips

    public GameManager(DrinkCraft plugin) {
        this.plugin = plugin;
        this.log = plugin.getLogger();
        this.hitman = new HitmanMode(plugin);
    }

    public HitmanMode hitman() {
        return hitman;
    }

    /** Lowercase, drop punctuation, collapse spaces - so "The End!" matches "the end". */
    private static String normalise(String s) {
        return s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9\\- ]", "").replaceAll("\\s+", " ").trim();
    }

    /** Safe to call from the chat thread. */
    public boolean isCorrectAnswer(String message) {
        Set<String> answers = chatAnswers;
        return answers != null && answers.contains(normalise(message));
    }

    /** Someone typed the right answer (main thread). */
    public void chatCorrect(Player p) {
        if (paused || state != State.ACTIVE || current == null || !current.type().isChat() || !isParticipant(p)) return;
        broadcast(Component.text(p.getName() + " got it: ", NamedTextColor.GRAY)
                .append(Component.text(chatAnswerShown, NamedTextColor.WHITE, TextDecoration.BOLD)));
        onFinish(p);
    }

    public RuleEngine rules() {
        return rules;
    }

    public TeamManager teams() {
        return teams;
    }

    private PlayerStats stat(Player p) {
        PlayerStats s = stats.computeIfAbsent(p.getUniqueId(), id -> new PlayerStats(p.getName()));
        s.name = p.getName();
        return s;
    }

    // ================================================================== config

    public void loadConfig() {
        plugin.reloadConfig();
        FileConfiguration cfg = plugin.getConfig();
        taskRollFrames = Math.max(5, cfg.getInt("task-roll-frames", 16));
        timeoutEnabled = cfg.getBoolean("timeout.everyone-drinks", true);
        timeoutPunishment = cfg.getString("timeout.punishment", "Take a sip");
        timeoutSips = Math.max(0, cfg.getInt("timeout.sips", 1));
        legendaryBackground = cfg.getBoolean("legendary.background", true);
        legendaryAutoStart = cfg.getBoolean("legendary.auto-start", true);
        legendaryIntervalMs = Math.max(1, cfg.getInt("legendary.interval-minutes", 30)) * 60_000L;
        legendaryMaxActive = Math.max(1, cfg.getInt("legendary.max-active", 3));
        legendaryStartCount = Math.max(1, cfg.getInt("legendary.start-count", 1));
        legendVoteSeconds = Math.max(0, cfg.getInt("legendary.vote-seconds", 10));
        mysteryEvery = Math.max(0, cfg.getInt("mystery-every", 10));
        compassOffDistance = Math.max(0, cfg.getInt("compass-off-distance", 25));
        Effects.smallTitles = cfg.getBoolean("small-titles", true);
        hitman.configure(cfg.getBoolean("hitman.teleport", false),
                cfg.getInt("hitman.min-distance", 40), cfg.getInt("hitman.radius", 120),
                cfg.getBoolean("hitman.zone", false), cfg.getInt("hitman.zone-min-radius", 25),
                cfg.getInt("hitman.zone-shrink-seconds", 300), cfg.getInt("hitman.pulse-seconds", 0),
                cfg.getBoolean("hitman.speed-when-chasing", true),
                cfg.getInt("hitman.fight-range", 15), cfg.getInt("hitman.speed-2-distance", 50),
                cfg.getInt("hitman.speed-3-distance", 100), cfg.getInt("hitman.heartbeat-range", 0));
        loadChatBanks(cfg);
        turboSeconds = Math.max(30, cfg.getInt("turbo.seconds", 120));
        debuffSeconds = Math.max(10, cfg.getInt("regular-task.debuff-seconds", 180));
        coinSeconds = Math.max(5, cfg.getInt("coin-flip.seconds", 10));
        arenaWarningSeconds = Math.max(0, cfg.getInt("arena.warning-seconds", 5));
        arenaRadius = Math.max(2, cfg.getInt("arena.radius", 8));
        arenaFightSeconds = Math.max(20, cfg.getInt("arena.fight-seconds", 90));
        if (cfg.getBoolean("disable-locator-bar", true)) disableLocatorBar();
        lastOneChance = Math.max(0, Math.min(100, cfg.getInt("last-one.chance-percent", 35))) / 100.0;
        lastOneMinPlayers = Math.max(2, cfg.getInt("last-one.min-players", 3));
        lastOneCutPercent = Math.max(0, Math.min(90, cfg.getInt("last-one.time-cut-percent", 50)));
        lastOneMinSeconds = Math.max(5, cfg.getInt("last-one.min-seconds", 20));
        fireStreak = Math.max(2, cfg.getInt("on-fire.streak", 3));
        fireExtraSips = Math.max(0, cfg.getInt("on-fire.extra-sips", 2));
        fireBreakerPoints = Math.max(0, cfg.getInt("on-fire.breaker-bonus-points", 2));
        deathTax = cfg.getBoolean("death-tax.enabled", true);
        deathTaxSips = Math.max(0, cfg.getInt("death-tax.sips", 1));
        rulePenaltySips = Math.max(0, cfg.getInt("rules.penalty-sips", 1));
        rules.configure(cfg.getInt("rules.cooldown-seconds", 5), null);
        noRepeatPercent = Math.max(0, Math.min(100, cfg.getInt("no-repeat-percent", 75)));
        recent.clear();

        scaling = cfg.getBoolean("scaling.enabled", true);
        scalingMinutes = Math.max(1, cfg.getInt("scaling.minutes", 90));
        lockUntilGo = cfg.getBoolean("start.lock-until-go", true);
        easyRounds = Math.max(0, cfg.getInt("start.easy-rounds", 3));
        gameLengthMinutes = Math.max(0, cfg.getInt("game.length-minutes", 90));
        endAfterLegendaries = Math.max(0, cfg.getInt("game.end-after-legendaries", 3));
        Effects.introPace = Math.max(0.25, Math.min(4.0, cfg.getDouble("start.intro-pace", 1.0)));
        earlyTasks.clear();
        taskBiomes.clear();
        lobbyEnabled = cfg.getBoolean("lobby.adventure-until-start", true);
        lobbyZoneRadius = Math.max(0, cfg.getInt("lobby.zone-radius", 10));
        lobbyBorder = null;
        pauseVotePercent = Math.max(1, Math.min(100, cfg.getInt("pause.vote-percent", 50)));
        gatherOnStart = cfg.getBoolean("start.gather-in-circle", true);
        circleAtSpawn = !"starter".equalsIgnoreCase(cfg.getString("start.circle-at", "spawn"));
        lateWeights.clear();
        tierSettings.clear();
        for (Tier t : Tier.values()) {
            String base = "tiers." + t.name().toLowerCase(Locale.ROOT) + ".";
            lateWeights.put(t, Math.max(0, cfg.getInt(base + "late-weight", cfg.getInt(base + "weight", 10))));
            tierSettings.put(t, new Tier.Settings(
                    Math.max(0, cfg.getInt(base + "weight", 10)),
                    Math.max(10, cfg.getInt(base + "round-time-seconds", 600)),
                    cfg.getString(base + "punishment", "Take a sip"),
                    Math.max(0, cfg.getInt(base + "sips", 1)),
                    Math.max(0, cfg.getInt(base + "points", 1)),
                    cfg.getString(base + "last-one-punishment", cfg.getString(base + "punishment", "Take a sip")),
                    Math.max(0, cfg.getInt(base + "last-one-sips", cfg.getInt(base + "sips", 1)))));
        }

        pool.clear();
        for (Tier t : Tier.values()) pool.put(t, new ArrayList<>());
        ConfigurationSection tasks = cfg.getConfigurationSection("tasks");
        if (tasks == null) {
            log.warning("No 'tasks' section in config.yml!");
        } else {
            for (String key : tasks.getKeys(false)) {
                Tier tier;
                try {
                    tier = Tier.parse(key);
                } catch (IllegalArgumentException e) {
                    log.warning("Unknown tier '" + key + "' under tasks - use common/uncommon/rare/epic/legendary/mystery");
                    continue;
                }
                int i = 0;
                for (Map<?, ?> m : tasks.getMapList(key)) {
                    i++;
                    try {
                        Task t = parseTask(tier, m);
                        if (tier == Tier.LEGENDARY && legendaryBackground && !backgroundSafe(t.type())) {
                            throw new IllegalArgumentException(t.type() + " can't run as a background legendary");
                        }
                        pool.get(tier).add(t);
                        if ("true".equalsIgnoreCase(String.valueOf(m.get("early")))) earlyTasks.add(t);
                        Object biome = m.get("biome");
                        if (biome != null) {
                            List<String> words = new ArrayList<>();
                            if (biome instanceof List<?> list) for (Object o : list) words.add(String.valueOf(o).toLowerCase(Locale.ROOT));
                            else words.add(biome.toString().toLowerCase(Locale.ROOT));
                            taskBiomes.put(t, words);
                        }
                    } catch (Exception e) {
                        log.warning("Skipping " + key + " task #" + i + ": " + e.getMessage());
                    }
                }
            }
        }
        StringBuilder sb = new StringBuilder("Loaded tasks:");
        for (Tier t : Tier.values()) sb.append(' ').append(t.display()).append('=').append(pool.get(t).size());
        log.info(sb.toString());
        teamsFriendlyFire = cfg.getBoolean("teams.friendly-fire", false);
        teams.setFriendlyFire(teamsFriendlyFire);
        if (scoreboard != null && teams.enabled()) teams.applyTo(scoreboard, Bukkit.getOnlinePlayers()); // a reload mid-game
        loadStory(cfg);

        configAutoSeconds = Math.max(1, cfg.getInt("auto-spin-seconds", 3));
        startBackgroundTicker();
    }

    /**
     * story: settings and story.tasks.<chapter>.<tier> pools. Only the pools are rebuilt here, so a
     * /drink reload mid-game keeps the chapter and the beats (the StoryMode holds those).
     */
    private void loadStory(FileConfiguration cfg) {
        story.configure(cfg);
        storyEarly.clear();
        storyBiomes.clear();
        Map<StoryMode.Chapter, Map<Tier, List<Task>>> chapterTasks = new EnumMap<>(StoryMode.Chapter.class);
        Map<StoryMode.Chapter, Map<Task, StoryMode.Gate>> chapterGates = new EnumMap<>(StoryMode.Chapter.class);
        int total = 0;
        for (StoryMode.Chapter c : StoryMode.Chapter.values()) {
            Map<Tier, List<Task>> byTier = new EnumMap<>(Tier.class);
            Map<Task, StoryMode.Gate> gates = new HashMap<>();
            chapterTasks.put(c, byTier);
            chapterGates.put(c, gates);
            ConfigurationSection sec = cfg.getConfigurationSection("story.tasks." + c.key());
            if (sec == null) continue;
            for (String key : sec.getKeys(false)) {
                Tier tier;
                try {
                    tier = Tier.parse(key);
                } catch (IllegalArgumentException e) {
                    log.warning("Unknown tier '" + key + "' under story.tasks." + c.key());
                    continue;
                }
                List<Task> list = byTier.computeIfAbsent(tier, t -> new ArrayList<>());
                int i = 0;
                for (Map<?, ?> m : sec.getMapList(key)) {
                    i++;
                    try {
                        Task t = parseTask(tier, m);
                        if (tier == Tier.LEGENDARY && legendaryBackground && !backgroundSafe(t.type())) {
                            throw new IllegalArgumentException(t.type() + " can't run as a background legendary");
                        }
                        String needs = m.get("needs") == null ? null : m.get("needs").toString().trim().toLowerCase(Locale.ROOT);
                        if (needs != null && !needs.equals("fortress") && !needs.equals("stronghold")) {
                            throw new IllegalArgumentException("needs must be fortress or stronghold, not '" + needs + "'");
                        }
                        String team = m.get("team") == null ? null : m.get("team").toString().trim().toLowerCase(Locale.ROOT);
                        if (team != null && !team.equals("true") && !team.equals("all")) {
                            if (!team.equals("false")) throw new IllegalArgumentException("team must be true or all, not '" + team + "'");
                            team = null;
                        }
                        if (team == null && t.type().isTeamOnly()) team = "true";
                        list.add(t);
                        total++;
                        if (needs != null || team != null) gates.putIfAbsent(t, new StoryMode.Gate(needs, team));
                        // (kept apart from the classic side maps, so story entries never change a classic game)
                        if ("true".equalsIgnoreCase(String.valueOf(m.get("early")))) storyEarly.add(t);
                        Object biome = m.get("biome");
                        if (biome != null && !storyBiomes.containsKey(t)) {
                            List<String> words = new ArrayList<>();
                            if (biome instanceof List<?> l) for (Object o : l) words.add(String.valueOf(o).toLowerCase(Locale.ROOT));
                            else words.add(biome.toString().toLowerCase(Locale.ROOT));
                            storyBiomes.put(t, words);
                        }
                    } catch (Exception e) {
                        log.warning("Skipping story." + c.key() + " " + key + " task #" + i + ": " + e.getMessage());
                    }
                }
            }
        }
        story.setPools(pool, chapterTasks, chapterGates);
        log.info("Loaded story tasks: " + total);
    }

    private void loadChatBanks(FileConfiguration cfg) {
        chatRoundSeconds = Math.max(10, cfg.getInt("chat.round-seconds", 25));
        triviaBank.clear();
        for (Map<?, ?> m : cfg.getMapList("chat.trivia")) {
            Object q = m.get("q"), a = m.get("a");
            if (q == null || a == null) continue;
            List<String> answers = new ArrayList<>();
            if (a instanceof List<?> list) for (Object o : list) answers.add(String.valueOf(o));
            else answers.add(String.valueOf(a));
            if (!answers.isEmpty()) triviaBank.add(new Trivia(q.toString(), answers));
        }
        wordBank.clear();
        wordBank.addAll(cfg.getStringList("chat.words"));
        phraseBank.clear();
        phraseBank.addAll(cfg.getStringList("chat.phrases"));
        if (triviaBank.isEmpty()) triviaBank.add(new Trivia("Which mob explodes?", List.of("creeper")));
        if (wordBank.isEmpty()) wordBank.addAll(List.of("creeper", "diamond", "pickaxe"));
        if (phraseBank.isEmpty()) phraseBank.addAll(List.of("never dig straight down"));
        Collections.shuffle(triviaBank, random);
        Collections.shuffle(wordBank, random);
        Collections.shuffle(phraseBank, random);
        triviaIndex = wordIndex = phraseIndex = 0;
    }

    /**
     * Turns off Minecraft's own locator bar (the strip on the XP bar that points at other
     * players), so nobody can be tracked for free. The rule is saved with the world.
     */
    @SuppressWarnings("unchecked")
    private void disableLocatorBar() {
        try {
            org.bukkit.GameRule<Boolean> rule =
                    (org.bukkit.GameRule<Boolean>) org.bukkit.GameRule.class.getField("LOCATOR_BAR").get(null);
            for (org.bukkit.World w : Bukkit.getWorlds()) w.setGameRule(rule, false);
        } catch (Throwable t) {
            // Different API on this version: fall back to the command
            try {
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "gamerule locator_bar false");
            } catch (Throwable ignored) {
                log.warning("Couldn't turn off the locator bar - run /gamerule locator_bar false yourself.");
            }
        }
    }

    public ArenaMode arena() {
        return arena;
    }

    /** Round-only modes that don't make sense running in the background. */
    private static boolean backgroundSafe(TaskType type) {
        return switch (type) {
            case HITMAN, ARENA, TURBO, REGULAR, COINFLIP, JUMPSCARE, GIFT, MATH, TRIVIA, UNSCRAMBLE, TYPING, DIE, BOSS, RULE, MODIFIER,
                 OPEN_PORTAL, SLAY_DRAGON -> false; // (the last two are story beats, never configured tasks)
            default -> true;
        };
    }

    private Task parseTask(Tier tier, Map<?, ?> m) {
        Object typeObj = m.get("type");
        if (typeObj == null) throw new IllegalArgumentException("missing 'type'");
        TaskType type = TaskType.valueOf(typeObj.toString().trim().toUpperCase(Locale.ROOT));

        String target = Task.normalise(m.get("target") == null ? null : m.get("target").toString());
        int amount = Math.max(1, toInt(m.get("amount"), 1));
        if (type == TaskType.REACH_Y_BELOW || type == TaskType.REACH_Y_ABOVE) {
            if (m.get("y") == null) throw new IllegalArgumentException(type + " needs a 'y' value");
            amount = toInt(m.get("y"), 0); // Y level can be negative
        }
        if (type.needsTarget() && target == null) {
            throw new IllegalArgumentException(type + " needs a 'target'");
        }
        if (type == TaskType.TURBO && m.get("amount") == null) amount = 3; // tasks at once
        if (type == TaskType.RULE) {
            if (!RuleEngine.RULES.containsKey(target)) {
                throw new IllegalArgumentException("unknown rule '" + target + "' - use one of " + RuleEngine.RULES.keySet());
            }
            if (m.get("amount") == null) amount = 10; // minutes
        } else if (type == TaskType.MODIFIER) {
            if (!MODIFIERS.containsKey(target)) {
                throw new IllegalArgumentException("unknown modifier '" + target + "' - use one of " + MODIFIERS.keySet());
            }
            if (m.get("amount") == null) amount = target.equals("buddies") || target.equals("gift") ? 10 : 3; // rounds or minutes
        } else if (target != null && !target.contains("*") && !target.equals("any") && !target.equals("hostile")) {
            validateTarget(type, target);
        }
        String name = m.get("name") != null ? m.get("name").toString() : autoName(type, target, amount);

        // "Last one drinks": on by default where it fits, or set last-one: true/false/<percent> on the task
        double lastOne = lastOneFits(tier, type, target) ? lastOneChance : 0;
        Object lo = m.get("last-one");
        if (lo != null) {
            String v = lo.toString().trim().toLowerCase(Locale.ROOT);
            if (v.equals("true")) lastOne = lastOneChance;
            else if (v.equals("false")) lastOne = 0;
            else lastOne = Math.max(0, Math.min(100, toInt(v, 0))) / 100.0;
        }
        if (!backgroundSafe(type)) lastOne = 0;

        // Time of day: sleeping only makes sense near night unless the config says otherwise
        String time = m.get("time") != null ? m.get("time").toString().trim().toLowerCase(Locale.ROOT)
                : (type == TaskType.SLEEP ? "night" : null);
        if (time != null && !time.equals("night") && !time.equals("day")) time = null;
        return new Task(tier, type, target, amount, name, lastOne, time);
    }

    /** Quick things everyone can do at once - good candidates for "last one drinks". */
    private static boolean lastOneFits(Tier tier, TaskType type, String target) {
        if (tier != Tier.COMMON && tier != Tier.UNCOMMON && tier != Tier.MYSTERY) return false;
        return switch (type) {
            case OBTAIN, CRAFT, EAT, BREAK, PLACE, SLEEP, REACH_Y_BELOW, REACH_Y_ABOVE, FISH, BREED,
                 JUMP, SNEAK, STAND_ON, RIDE, WEAR, ON_FIRE, TRAVEL, EVAPORATE, BARTER -> true;
            case KILL -> !"player".equals(target);
            default -> false;
        };
    }

    /** id -> { name, what it does }. */
    public static final Map<String, String[]> MODIFIERS = new java.util.LinkedHashMap<>();
    static {
        MODIFIERS.put("double", new String[]{"Double trouble", "Drinks are DOUBLED for the next %d rounds"});
        MODIFIERS.put("zoomies", new String[]{"Zoomies", "Everyone gets speed and jump boost for %d minutes"});
        MODIFIERS.put("moon", new String[]{"Moon gravity", "Floaty jumps and slow falling for %d minutes"});
        MODIFIERS.put("swap", new String[]{"Body swap", "Everyone swaps places for 1 minute, then goes back"});
        MODIFIERS.put("gather", new String[]{"Family reunion", "Everyone is teleported to one player"});
        MODIFIERS.put("buddies", new String[]{"Drinking buddies", "Two players are linked for %d minutes: when one drinks, so does the other"});
        MODIFIERS.put("cheers", new String[]{"Cheers!",
                "For 10 seconds, every 10 blocks ANYONE breaks = 1 sip for EVERYONE"});
        MODIFIERS.put("lucky_block", new String[]{"Lucky block", "Everyone got a Lucky Block. Place it, break it... good luck"});
        MODIFIERS.put("swap_held", new String[]{"Hot swap", "Whatever you were holding just went to someone else"});
        MODIFIERS.put("gift", new String[]{"Gift time", "For %d minutes, every task you complete gives you a free random item"});
        MODIFIERS.put("double_time", new String[]{"Double time", "Night falls and the whole world runs at 2x speed for %d minutes"});
        MODIFIERS.put("shrink", new String[]{"Honey, I shrunk the players", "Everyone is half size for %d minutes"});
    }

    private void validateTarget(TaskType type, String target) {
        NamespacedKey key = NamespacedKey.minecraft(target);
        boolean ok = switch (type) {
            case KILL, TAME, BREED, RIDE, BOSS, ANGER -> Registry.ENTITY_TYPE.get(key) != null;
            case DRAGON_DAMAGE -> target.equals("melee") || target.equals("arrow") || target.equals("bed");
            case STRUCTURE -> {
                boolean found;
                try {
                    found = Registry.STRUCTURE.get(key) != null;
                } catch (Throwable t) {
                    found = true; // can't check on this server - let it through
                }
                yield found;
            }
            case OBTAIN, CRAFT, EAT, BREAK, PLACE, FISH, STAND_ON, WEAR, ENCHANT, USE, HANDOFF -> Material.matchMaterial(target) != null;
            default -> true;
        };
        if (!ok) throw new IllegalArgumentException("unknown " + type + " target '" + target + "'");
    }

    private static int toInt(Object o, int def) {
        if (o == null) return def;
        try {
            return Integer.parseInt(o.toString().trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static String autoName(TaskType type, String target, int amount) {
        String what = target == null ? "" : target.replace("*", "any ").replace('_', ' ').trim();
        String n = amount > 1 ? amount + " " : "";
        return switch (type) {
            case OBTAIN -> "Get " + n + what;
            case CRAFT -> "Craft " + n + what;
            case KILL -> "Kill " + n + what;
            case EAT -> "Eat " + what;
            case BREAK -> "Break " + n + what;
            case PLACE -> "Place " + n + what;
            case FISH -> "Catch " + n + "fish";
            case TAME -> "Tame an animal";
            case BREED -> "Breed animals";
            case SLEEP -> "Sleep in a bed";
            case ENTER_NETHER -> "Enter the Nether";
            case ENTER_END -> "Enter the End";
            case REACH_Y_BELOW -> "Get below Y=" + amount;
            case REACH_Y_ABOVE -> "Climb above Y=" + amount;
            case TRAVEL -> "Travel " + amount + " blocks";
            case STAND_ON -> "Stand on " + what;
            case ON_FIRE -> "Set yourself on fire";
            case RIDE -> "Ride a " + what;
            case WEAR -> "Wear " + n + what;
            case HEALTH_BELOW -> "Get down to " + amount + " heart" + (amount == 1 ? "" : "s");
            case LEVEL -> "Reach level " + amount;
            case STACK -> "Get " + amount + " more of any one item";
            case UNIQUE -> "Hold " + amount + " different items";
            case HITMAN -> "Hitman";
            case ARENA -> "Arena";
            case JUMPSCARE -> "Jumpscare";
            case GIFT -> "???";
            case ANVIL_KILL -> "Kill a mob with a falling anvil";
            case RETURN_TO_SENDER -> "Return to sender: kill a ghast with its own fireball";
            case MLG -> "MLG water bucket from " + amount + " blocks";
            case CURE -> "Cure a zombie villager";
            case GOLEM -> "Build an iron, snow or copper golem";
            case STRUCTURE -> "Find a " + what;
            case LOOT_CHEST -> "Find a " + what + " chest";
            case COLLECT_SET -> "Collect the set";
            case MINE_SET -> "Mine the set";
            case TRADE -> "Trade with villagers " + amount + " times";
            case LONGSHOT -> "Hit something with an arrow from " + amount + " blocks";
            case BIG_FALL -> "Survive a " + amount + "-block fall";
            case SIPS -> "Be the first to drink " + amount + " sips";
            case WIN_ROUNDS -> "Win " + amount + " rounds";
            case DRY_SPELL -> "Take no drinks for " + amount + " minutes";
            case LOW_HEALTH -> "Survive " + amount + " minutes on 3 hearts or less";
            case TURBO -> "Turbo round";
            case REGULAR -> "A Regular Task";
            case COINFLIP -> "Heads or tails";
            case BOSS -> "Kill the " + what;
            case DIE -> "First to die wins";
            case JUMP -> "Jump " + amount + " times";
            case SNEAK -> "Crouch " + amount + " times";
            case MATH -> "Quick maths";
            case TRIVIA -> "Trivia";
            case UNSCRAMBLE -> "Unscramble the word";
            case TYPING -> "Typing race";
            case ENCHANT -> "any".equals(target) ? "Enchant an item" : "Enchant " + what;
            case RULE -> "Rule card: " + RuleEngine.nameOf(target);
            case MODIFIER -> MODIFIERS.containsKey(target) ? MODIFIERS.get(target)[0] : "Modifier";
            case OPEN_PORTAL -> "Open the End portal";
            case SLAY_DRAGON -> "Slay the dragon";
            case DRAGON_DAMAGE -> "Deal " + amount + " damage to the dragon"
                    + (target == null || target.equals("any") ? "" : " (" + target + ")");
            case DESTROY_CRYSTAL -> "Destroy " + (amount > 1 ? amount + " end crystals" : "an end crystal");
            case BARTER -> "Barter with a piglin";
            case ANGER -> "Get a " + what + " angry at you";
            case PEARL -> "Throw an ender pearl " + amount + "+ blocks";
            case BED_BOMB -> "Blow up a bed and live";
            case EVAPORATE -> "Pour water in the Nether";
            case USE -> "Use " + what;
            case HANDOFF -> "Throw " + what + " to a teammate";
            case AVENGER -> "Avenge a teammate";
            case TEAM_TRAVEL -> "Travel " + amount + " blocks together";
        };
    }

    /** The pool the next roll uses: the classic pool, or in a story game the current chapter's. */
    public Map<Tier, List<Task>> getPool() {
        return activePool();
    }

    private Map<Tier, List<Task>> activePool() {
        return storyActive ? story.pool() : pool;
    }

    public Tier.Settings settings(Tier t) {
        return tierSettings.get(t);
    }

    public boolean legendaryIsBackground() {
        return legendaryBackground;
    }

    private int totalTasks() {
        int n = 0;
        for (List<Task> l : activePool().values()) n += l.size();
        return n;
    }

    // ============================================================== scoreboard

    public void setupScoreboard() {
        scoreboard = Bukkit.getScoreboardManager().getNewScoreboard();
        // Sidebar: total sips for the night (no cap). Tab list: points.
        objective = scoreboard.registerNewObjective("sips", Criteria.DUMMY,
                Component.text("Total sips", NamedTextColor.GOLD, TextDecoration.BOLD));
        objective.setDisplaySlot(DisplaySlot.SIDEBAR);
        sipObjective = scoreboard.registerNewObjective("points", Criteria.DUMMY,
                Component.text("Points", NamedTextColor.YELLOW));
        sipObjective.setDisplaySlot(DisplaySlot.PLAYER_LIST);
        legendLines.clear();
        teams.applyTo(scoreboard, Bukkit.getOnlinePlayers());
        for (Player p : Bukkit.getOnlinePlayers()) onJoin(p);
        refreshTeamScores();
    }

    private void refreshScore(Player p) {
        if (objective == null) return;
        PlayerStats st = stat(p);
        if (teams.enabled()) {
            objective.getScore(p.getName()).resetScore(); // Teams: the sidebar shows only the team totals
            refreshTeamScores();
        } else {
            objective.getScore(p.getName()).setScore(st.sips);
        }
        sipObjective.getScore(p.getName()).setScore(st.points);
    }

    private void refreshTeamScores() {
        if (objective == null || !teams.enabled()) return;
        // Team lines on the sidebar: the team's total sips
        Map<TeamManager.Side, Integer> total = new EnumMap<>(TeamManager.Side.class);
        for (Player p : Bukkit.getOnlinePlayers()) {
            TeamManager.Side side = teams.sideOf(p);
            if (side != null) total.merge(side, stat(p).sips, Integer::sum);
        }
        for (TeamManager.Side side : teams.active()) {
            objective.getScore(side.label).setScore(total.getOrDefault(side, 0));
        }
    }

    public void onJoin(Player p) {
        stat(p);
        setShrunk(p, false); // never still half size from an earlier shrink
        if (scoreboard != null) {
            p.setScoreboard(scoreboard);
            if (teams.enabled()) teams.applyTo(scoreboard, List.of(p));
        }
        refreshScore(p);
        if (state == State.ACTIVE) p.showBossBar(bossBar);
        updateLegendaryBars(); // legendaries are listed on the sidebar
        rules.show(p);
        if (teamPicking) sendTeamButtons(p); // joined while teams are being picked
        offerRestore(p);
        if (openingPending && lockUntilGo) {
            lock(p); // joined during the intro
        } else if (paused) {
            lock(p); // joined during a pause
        } else if (lobby && p.getGameMode() != GameMode.CREATIVE) {
            lock(p);
            enterLobbyZone(p);
            p.sendMessage(Component.text("[DrinkCraft] ", NamedTextColor.DARK_AQUA)
                    .append(Component.text("Waiting for the game to start. You're in adventure mode until the first task.",
                            NamedTextColor.YELLOW)));
            p.sendMessage(Component.text("[DrinkCraft] ", NamedTextColor.DARK_AQUA)
                    .append(Component.text("Tip: you get ONE skip per game. Type ", NamedTextColor.GRAY))
                    .append(Component.text("/skip", NamedTextColor.AQUA, TextDecoration.BOLD))
                    .append(Component.text(" to reroll a task you hate.", NamedTextColor.GRAY)));
        }
    }

    public void onQuit(Player p) {
        restoreHelmet(p); // never log out still wearing the jumpscare pumpkin
        unlock(p); // don't leave anyone stuck in adventure mode
        setShrunk(p, false); // ...or half size
        p.hideBossBar(bossBar);
        p.hideBossBar(legendBar);
        rules.hide(p);
        if (state == State.ACTIVE && current != null && current.type() == TaskType.ARENA && arena.isAlive(p)) {
            arena.onQuit(p);
            Bukkit.getScheduler().runTask(plugin, this::checkArenaEnd);
        }
        if (state == State.ACTIVE && current != null && current.type() == TaskType.HITMAN && !hitman.onQuit(p)) {
            endRound();
            broadcast(Component.text("Not enough players left for Hitman - round cancelled.", NamedTextColor.GRAY));
        }
        if (state == State.ACTIVE && lastOneRound) {
            Bukkit.getScheduler().runTask(plugin, this::checkLastOne); // after they've actually left
        }
    }

    // ================================================================ spinning

    /** Weighted rarity roll over tiers that have tasks (Legendary is skipped when it runs in the background). */
    private Tier rollTier() {
        int total = 0;
        for (Tier t : Tier.values()) {
            if (rollable(t)) total += weightNow(t);
        }
        if (total <= 0) return null;
        int r = random.nextInt(total);
        for (Tier t : Tier.values()) {
            if (!rollable(t)) continue;
            r -= weightNow(t);
            if (r < 0) return t;
        }
        return null;
    }

    /**
     * A tier's weight right now. With scaling on, it slides from "weight" at the start of
     * the game to "late-weight" over scaling.minutes, so easy tiers come up early and the
     * hard ones take over later.
     */
    public int weightNow(Tier t) {
        int start = tierSettings.get(t).weight();
        if (!scaling || gameStartedAt == 0) return start;
        double f = Math.min(1.0, (System.currentTimeMillis() - gameStartedAt) / (scalingMinutesNow() * 60_000.0));
        return (int) Math.round(start + (lateWeights.getOrDefault(t, start) - start) * f);
    }

    /** How far through the scaling the game is, 0-100 (or -1 when it isn't running). */
    public int scalingPercent() {
        if (!scaling || gameStartedAt == 0) return -1;
        return (int) Math.min(100, (System.currentTimeMillis() - gameStartedAt) * 100 / (scalingMinutesNow() * 60_000L));
    }

    /** A story game is longer, so its odds scale over story.scaling-minutes instead. */
    private int scalingMinutesNow() {
        return storyActive ? story.scalingMinutes() : scalingMinutes;
    }

    // ------------------------------------------------- held until the first GO

    public boolean locked(Player p) {
        return lockedModes.containsKey(p.getUniqueId());
    }

    /** Held on their spot (the starting circle) until GO. Looking around is still fine. */
    public boolean frozen(Player p) {
        return frozen && locked(p);
    }

    private void lock(Player p) {
        if (!isParticipant(p) || locked(p)) return;
        lockedModes.put(p.getUniqueId(), p.getGameMode());
        p.setGameMode(GameMode.ADVENTURE);
    }

    /** The mode to give back. Someone who was already in adventure (e.g. after a restart) gets the server default. */
    private static GameMode restoreMode(GameMode saved) {
        if (saved != GameMode.ADVENTURE) return saved;
        GameMode def = Bukkit.getDefaultGameMode();
        return def == GameMode.ADVENTURE || def == GameMode.SPECTATOR ? GameMode.SURVIVAL : def;
    }

    private void unlock(Player p) {
        GameMode mode = lockedModes.remove(p.getUniqueId());
        if (mode != null) p.setGameMode(restoreMode(mode));
    }

    private void unlockPlayers() {
        for (UUID id : new ArrayList<>(lockedModes.keySet())) {
            Player p = Bukkit.getPlayer(id);
            if (p != null) p.setGameMode(restoreMode(lockedModes.get(id)));
        }
        lockedModes.clear();
    }

    /**
     * The lobby: until a game's first task is rolled, everyone is held in adventure mode.
     * Players in creative are left alone so the host can still build.
     */
    private void lockLobby() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.getGameMode() != GameMode.CREATIVE) {
                lock(p);
                enterLobbyZone(p);
            }
        }
    }

    // ---- The spawn zone: in the lobby, everyone stays within a radius of the world spawn
    private int lobbyZoneRadius;
    private org.bukkit.WorldBorder lobbyBorder;

    private Location lobbyCenter() {
        return Bukkit.getWorlds().get(0).getSpawnLocation();
    }

    /** Is this spot fine for a lobby player? (Always true outside the lobby, or for creative players.) */
    public boolean allowedInLobby(Player p, Location to) {
        if (!lobby || lobbyZoneRadius <= 0 || !locked(p) || openingPending) return true;
        Location c = lobbyCenter();
        if (to == null || !to.getWorld().equals(c.getWorld())) return false;
        double dx = to.getX() - c.getX(), dz = to.getZ() - c.getZ();
        return Math.abs(dx) <= lobbyZoneRadius && Math.abs(dz) <= lobbyZoneRadius;
    }

    /** Bring a lobby player into the spawn zone and show them its edge. */
    private void enterLobbyZone(Player p) {
        if (lobbyZoneRadius <= 0) return;
        if (!allowedInLobby(p, p.getLocation())) {
            p.setFallDistance(0);
            p.teleport(lobbyCenter());
        }
        try {
            if (lobbyBorder == null) {
                lobbyBorder = Bukkit.createWorldBorder();
                Location c = lobbyCenter();
                lobbyBorder.setCenter(c.getX(), c.getZ());
                lobbyBorder.setSize(lobbyZoneRadius * 2.0 + 1);
                lobbyBorder.setWarningDistance(0);
            }
            p.setWorldBorder(lobbyBorder);
        } catch (Throwable ignored) {
            // no visible edge on this server - the plugin still keeps them in
        }
    }

    private void leaveLobbyZones() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            try {
                if (p.getWorldBorder() != null && p.getWorldBorder().equals(lobbyBorder)) p.setWorldBorder(null);
            } catch (Throwable ignored) { }
        }
    }

    /** Called once when the plugin loads. */
    public void setupLobby() {
        if (!lobbyEnabled) return;
        lobby = true;
        lockLobby();
    }

    /** /drink lobby - put everyone back in the lobby (adventure mode) until the next game starts. */
    public String enterLobby() {
        if (state != State.IDLE || fxRunning) return "Finish or stop the current round first.";
        lobby = true;
        lockLobby();
        broadcast(Component.text("Back to the lobby - everyone is in adventure mode until the next /drink start.", NamedTextColor.YELLOW));
        return null;
    }

    /** The first task of a game: the lobby is over and everyone is released. */
    private void releaseEveryone() {
        lobby = false;
        frozen = false;
        unlockPlayers();
        leaveLobbyZones(); // the world is open now
    }

    // ------------------------------------------------------------- pausing

    public boolean paused() {
        return paused;
    }

    /**
     * /drink pause and /drink resume: each is a vote. It passes once enough of the players
     * have voted (pause.vote-percent, half by default). force = an operator skipping the vote.
     */
    public String votePause(CommandSender sender, boolean resume, boolean force) {
        if (resume != paused && !(resume && pausePending)) {
            return resume ? "The game isn't paused." : "The game is already paused. Use /drink resume.";
        }
        if (!resume && (!sessionStarted || openingPending)) return "There's no game running to pause.";
        if (resume && pausePending && !paused) {
            pausePending = false;
            broadcast(Component.text("Pause cancelled.", NamedTextColor.GRAY));
            return null;
        }
        if (force || !(sender instanceof Player voter)) {
            applyPause(resume);
            return null;
        }
        if (!isParticipant(voter) && !locked(voter)) return "Spectators can't vote.";

        long now = System.currentTimeMillis();
        if (voteIsResume != resume || now > voteExpiresAt) pauseVotes.clear(); // new vote
        voteIsResume = resume;
        voteExpiresAt = now + 60_000;
        if (!pauseVotes.add(voter.getUniqueId())) return "You've already voted.";

        int players = participants().size();
        int needed = Math.max(1, (int) Math.ceil(players * pauseVotePercent / 100.0));
        int have = 0;
        for (Player p : participants()) if (pauseVotes.contains(p.getUniqueId())) have++;
        String word = resume ? "resume" : "pause";
        if (have >= needed) {
            applyPause(resume);
            return null;
        }
        Bukkit.broadcast(Component.text("[DrinkCraft] ", NamedTextColor.DARK_AQUA)
                .append(Component.text(voter.getName() + " wants to " + word + " (" + have + "/" + needed + "). ", NamedTextColor.YELLOW))
                .append(Component.text("[ Click to vote ]", NamedTextColor.GREEN, TextDecoration.BOLD)
                        .clickEvent(net.kyori.adventure.text.event.ClickEvent.runCommand("/drink " + word))
                        .hoverEvent(net.kyori.adventure.text.event.HoverEvent.showText(
                                Component.text("Vote to " + word + " the game")))));
        return null;
    }

    private void applyPause(boolean resume) {
        pauseVotes.clear();
        if (resume) {
            doResume(true);
        } else if (state == State.SPINNING || fxRunning) {
            pausePending = true;
            broadcast(Component.text("Vote passed - pausing as soon as this animation finishes.", NamedTextColor.YELLOW));
        } else {
            doPause();
        }
    }

    /** Everything stops: timers, auto-spin and progress. Players are held in place and can't be hurt. */
    private void doPause() {
        pausePending = false;
        paused = true;
        pausedAt = System.currentTimeMillis();
        for (Player p : participants()) lock(p);
        frozen = true;
        freezeWorld(true);
        Effects.title(Component.text("PAUSED", NamedTextColor.YELLOW, TextDecoration.BOLD),
                Component.text("Timers are stopped. /drink resume to carry on", NamedTextColor.WHITE), 5, 80, 10);
        Effects.sound(Sound.BLOCK_BEACON_DEACTIVATE, 1f);
        Bukkit.broadcast(Component.text("[DrinkCraft] ", NamedTextColor.DARK_AQUA)
                .append(Component.text("Game paused. Mobs and the world are frozen, nothing counts and nobody can be hurt. ", NamedTextColor.YELLOW))
                .append(Component.text("[ Click to resume ]", NamedTextColor.GREEN, TextDecoration.BOLD)
                        .clickEvent(net.kyori.adventure.text.event.ClickEvent.runCommand("/drink resume"))));
    }

    private final Set<UUID> aiDisabled = new java.util.HashSet<>(); // fallback freeze only

    /**
     * Freeze or unfreeze the world itself: mobs, animals, projectiles, falling blocks, crops
     * and the day/night clock all stop (the same thing as /tick freeze). If the server
     * doesn't support that, mobs just have their AI switched off until the game resumes.
     */
    private void freezeWorld(boolean freeze) {
        try {
            Bukkit.getServerTickManager().setFrozen(freeze);
            return;
        } catch (Throwable t) {
            // no tick manager on this server - fall through to the AI switch
        }
        if (freeze) {
            for (org.bukkit.World w : Bukkit.getWorlds()) {
                for (org.bukkit.entity.LivingEntity e : w.getLivingEntities()) {
                    if (e instanceof org.bukkit.entity.Mob mob && mob.hasAI()) {
                        mob.setAI(false);
                        aiDisabled.add(mob.getUniqueId());
                    }
                }
            }
        } else {
            for (UUID id : aiDisabled) {
                if (Bukkit.getEntity(id) instanceof org.bukkit.entity.Mob mob) mob.setAI(true);
            }
            aiDisabled.clear();
        }
    }

    private void doResume(boolean announce) {
        if (!paused) return;
        long d = System.currentTimeMillis() - pausedAt;
        paused = false;
        // Push every clock back by the length of the pause so no time is lost
        roundEndsAt += d;
        roundStartedAt += d;
        arenaFightAt += d;
        if (gameStartedAt != 0) gameStartedAt += d;
        if (gameEndsAt != 0) gameEndsAt += d;
        if (swapReturnAt != 0) swapReturnAt += d;
        if (nextLegendaryAt != 0) nextLegendaryAt += d;
        if (buddiesUntil != 0) buddiesUntil += d;
        if (giftsUntil != 0) giftsUntil += d;
        if (shrinkUntil != 0) shrinkUntil += d;
        if (cheersUntil != 0) cheersUntil += d;
        for (ActiveLegendary l : legendaries) l.startedAt += d;
        lastDrinkAt.replaceAll((k, v) -> v + d);
        lowSince.replaceAll((k, v) -> v + d);
        if (doubleTimeUntil != 0) {
            doubleTimeUntil += d;
            doubleTimeStartedAt += d; // the clock didn't move while paused
        }
        rules.shift(d);
        hitman.shift(d);
        story.shift(d);
        freezeWorld(false);
        frozen = false;
        unlockPlayers();
        if (announce) {
            Effects.title(Component.text("GAME ON", NamedTextColor.GREEN, TextDecoration.BOLD),
                    Component.text("Back to it!", NamedTextColor.WHITE), 5, 40, 10);
            Effects.sound(Sound.BLOCK_BEACON_ACTIVATE, 1.2f);
            broadcast(Component.text("Game resumed.", NamedTextColor.GREEN));
        }
    }

    /** Abandon an opening that hasn't reached GO yet. */
    private void cancelOpening() {
        openingPending = false;
        frozen = false;
        unlockPlayers();
        if (lobby) lockLobby(); // still waiting for a game
    }

    /**
     * Hunger-Games style: everyone in a circle facing the middle. The circle grows with the
     * player count (about 3 blocks between neighbours).
     */
    private void gatherInCircle(List<Player> ps, Location around) {
        org.bukkit.World w = around.getWorld();
        Location center = around.clone();
        boolean surface = w.getEnvironment() == org.bukkit.World.Environment.NORMAL;
        if (surface) {
            Location ground = HitmanMode.safeSurface(w, around.getBlockX(), around.getBlockZ());
            for (int i = 0; i < 40 && ground == null; i++) {
                ground = HitmanMode.safeSurface(w, around.getBlockX() + random.nextInt(21) - 10,
                        around.getBlockZ() + random.nextInt(21) - 10);
            }
            if (ground != null) center = ground;
        }
        double radius = Math.max(3.0, ps.size() * 3.0 / (2 * Math.PI));
        List<Player> order = new ArrayList<>(ps);
        Collections.shuffle(order, random);
        for (int i = 0; i < order.size(); i++) {
            Player p = order.get(i);
            double angle = Math.PI * 2 * i / order.size();
            Location spot = null;
            if (surface && order.size() > 1) {
                spot = HitmanMode.safeSurface(w, (int) Math.floor(center.getX() + Math.cos(angle) * radius),
                        (int) Math.floor(center.getZ() + Math.sin(angle) * radius));
                if (spot != null && Math.abs(spot.getY() - center.getY()) > 6) spot = null; // cliff or pit: use the middle
            }
            if (spot == null) spot = center.clone();
            double dx = center.getX() - spot.getX(), dz = center.getZ() - spot.getZ();
            if (dx != 0 || dz != 0) spot.setYaw((float) Math.toDegrees(Math.atan2(-dx, dz)));
            spot.setPitch(0);
            p.setFallDistance(0);
            p.teleport(spot);
            Effects.sound(p, Sound.ENTITY_ENDERMAN_TELEPORT, 1f);
        }
    }

    private boolean rollable(Tier t) {
        if (t == Tier.LEGENDARY && legendaryBackground) return false;
        return !activePool().get(t).isEmpty();
    }

    private boolean legendaryDue() {
        return legendaryBackground && legendaryAutoStart && sideCount() < sideCap()
                && System.currentTimeMillis() >= nextLegendaryAt && !availableLegendaries().isEmpty();
    }

    /** Side (normal) legendaries running. Story legendaries and milestones never count towards the cap. */
    private int sideCount() {
        int n = 0;
        for (ActiveLegendary l : legendaries) if (l.side()) n++;
        return n;
    }

    /** How many side legendaries may run at once. */
    private int sideCap() {
        return storyActive ? story.sideMax() : legendaryMaxActive;
    }

    /**
     * Start a spin.
     * forced      - pick the tier (testing), or null for a weighted roll.
     *               With background legendaries, forcing LEGENDARY starts a new background challenge.
     * forceHitman - jump straight to a Hitman round.
     * Returns an error message, or null on success.
     */
    public String spin(Tier forced, boolean forceHitman) {
        return spin(forced, forceHitman, null);
    }

    /** URL-style name for a task, used to pick one by name: "Get 8 logs" -> "get_8_logs". */
    public static String slug(String name) {
        return name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_").replaceAll("^_+|_+$", "");
    }

    /** What you type to spin this task. Tasks named only with symbols (like "???") use their type: "gift". */
    public static String taskSlug(Task t) {
        String s = slug(t.name());
        return s.isEmpty() ? t.type().name().toLowerCase(Locale.ROOT) : s;
    }

    /** A task in this tier by name (exact first, then the first that starts with it). */
    public Task findByName(Tier tier, String name) {
        String want = slug(name);
        if (want.isEmpty()) return null;
        for (Task t : activePool().get(tier)) if (taskSlug(t).equals(want)) return t;
        for (Task t : activePool().get(tier)) if (taskSlug(t).startsWith(want)) return t;
        return null;
    }

    /**
     * forcedName: spin this exact task (needs a tier). For testing a specific task, or
     * just because you want it.
     */
    public String spin(Tier forced, boolean forceHitman, String forcedName) {
        if (paused || pausePending) return "The game is paused. /drink resume first.";
        if (forcedName != null && forced == null) return "Give a tier too: /drink spin <tier> <task>";
        Task named = forcedName == null ? null : findByName(forced, forcedName);
        if (forcedName != null && named == null) {
            return "No " + forced.display() + " task called \"" + forcedName + "\". Press Tab to see them, or /drink tasks.";
        }
        if (state != State.IDLE) return "A round is already running. Use /drink skip or /drink stop.";
        if (fxRunning) return "Hold on - a legendary is being revealed.";
        int players = participants().size();
        if (players == 0) return "Nobody to play (spectators don't count).";

        boolean legendaryOnly = forced == Tier.LEGENDARY && legendaryBackground && !forceHitman;
        if (legendaryOnly && sideCount() >= sideCap()) {
            return "Already at the max of " + sideCap() + " legendaries. /drink legendary skip replaces the oldest.";
        }

        List<Effects.Step> steps = new ArrayList<>();
        sessionStarted = true;
        final boolean opening = openingPending && forced == null && !forceHitman;
        if (storyActive && !opening && !firstLegendShown) {
            // The opening was cancelled (or skipped): no classic first-legendary reveal or vote, the
            // story starts with this round instead and the fortress is revealed at the next idle moment
            firstLegendShown = true;
            nextLegendaryAt = System.currentTimeMillis() + legendaryIntervalMs;
        }

        // ---- 1. Background legendary intro (first spin of the night)
        if (storyActive && opening && !firstLegendShown) {
            // Story mode: the opening reveals the first story legendary instead of a voted one
            final Task fortress = StoryMode.FORTRESS;
            Effects.addFirstLegendReveal(steps, List.of(fortress), tierSettings.get(Tier.LEGENDARY));
            steps.add(new Effects.Step(4, () -> {
                firstLegendShown = true;
                startLegendary(fortress, false, StoryMode.Kind.STORY);
                nextLegendaryAt = System.currentTimeMillis() + legendaryIntervalMs; // side legendaries come later
            }));
            steps.add(new Effects.Step(Effects.paced(113), () -> {}));
        } else if (legendaryOnly || (legendaryDue() && !forceHitman)) {
            List<Task> legs = availableLegendaries();
            if (legs.isEmpty()) {
                if (legendaryOnly) return "There are no legendary challenges in the config.";
            } else {
                final Task legTask = legendaryOnly && named != null ? named : pickTask(Tier.LEGENDARY, legs);
                // The first reveal of the night shows the whole set at once (up to the max that can run)
                final List<Task> legSet = new ArrayList<>();
                legSet.add(legTask);
                if (!firstLegendShown && !legendaryOnly) {
                    List<Task> rest = new ArrayList<>(legs);
                    rest.remove(legTask);
                    while (legSet.size() < Math.min(legendaryStartCount, sideCap() - sideCount()) && !rest.isEmpty()) {
                        Task more = pickTask(Tier.LEGENDARY, rest);
                        rest.remove(more);
                        legSet.add(more);
                    }
                }
                if (legendaryOnly && named != null) {
                    for (ActiveLegendary l : legendaries) {
                        if (l.task().equals(named)) return "That legendary is already running.";
                    }
                }
                final boolean first = !firstLegendShown && !legendaryOnly;
                if (named == null && legendVoteSeconds > 0 && legs.size() > 1) {
                    // Everyone votes between 3: the most voted becomes the legendary
                    if (!first) {
                        Effects.addRarityRoll(steps, Tier.LEGENDARY, random);
                        Effects.addTierReveal(steps, Tier.LEGENDARY, tierSettings.get(Tier.LEGENDARY));
                    }
                    addLegendVote(steps, legs, first);
                } else {
                    if (first) {
                        // The first legendary of the night gets its own reveal
                        Effects.addFirstLegendReveal(steps, legSet, tierSettings.get(Tier.LEGENDARY));
                    } else {
                        Effects.addRarityRoll(steps, Tier.LEGENDARY, random);
                        Effects.addTierReveal(steps, Tier.LEGENDARY, tierSettings.get(Tier.LEGENDARY));
                        Effects.addTaskRoll(steps, legs, Tier.LEGENDARY, taskRollFrames, random);
                    }
                    steps.add(new Effects.Step(4, () -> {
                        firstLegendShown = true;
                        for (Task t : legSet) startLegendary(t, legSet.size() == 1);
                    }));
                }
                // let it sink in before the normal roll (longer during the opening)
                steps.add(new Effects.Step(legendaryOnly ? 1 : opening ? Effects.paced(113) : 90, () -> {}));
            }
        }

        if (legendaryOnly) {
            steps.add(new Effects.Step(1, () -> state = State.IDLE));
            state = State.SPINNING;
            runStep(steps, 0);
            return null;
        }

        // ---- 2. Normal round
        if (totalTasks() == 0 && !forceHitman) return "No valid tasks configured - check config.yml and the server log.";
        Tier tier;
        List<Task> tierTasks;
        Task chosen;
        if (forceHitman) {
            if (players < 2) return "Hitman needs at least 2 players.";
            chosen = findTask(TaskType.HITMAN);
            if (chosen == null) chosen = new Task(Tier.MYSTERY, TaskType.HITMAN, null, 1, "Hitman", 0, null);
            tier = chosen.tier();
            tierTasks = activePool().get(tier).isEmpty() ? List.of(chosen) : activePool().get(tier);
        } else if (named != null) {
            tier = forced;
            tierTasks = activePool().get(tier);
            chosen = named;
        } else {
            // The first few rolls of a game stick to surface-level tasks anyone can do with nothing
            final boolean easy = forced == null && gameStartedAt != 0 && rollsThisGame < easyRounds && hasEarly();
            tier = forced != null ? forced : easy ? Tier.COMMON : rollTier();
            // Guarantee a ??? at least every N random rolls
            if (forced == null && !easy && mysteryEvery > 0 && rollsSinceMystery >= mysteryEvery - 1
                    && rollable(Tier.MYSTERY)) tier = Tier.MYSTERY;
            if (tier == null) return "Every tier with tasks has weight 0 - check config.yml.";
            tierTasks = activePool().get(tier);
            List<Task> playable = new ArrayList<>();
            for (Task t : tierTasks) {
                if (!playableNow(t, players)) continue;
                if (easy && !isEarly(t)) continue;
                // The opening roll is always a real race, so it can end on GO
                if (opening && (t.type() == TaskType.RULE || t.type() == TaskType.MODIFIER
                        || t.type() == TaskType.ARENA || t.type() == TaskType.TURBO
                        || t.type() == TaskType.REGULAR || t.type() == TaskType.COINFLIP
                        || t.type() == TaskType.JUMPSCARE || t.type() == TaskType.GIFT)) continue;
                playable.add(t);
            }
            if (playable.isEmpty()) {
                // e.g. forced a tier where nothing fits right now: fall back to anything playable
                if (forced != null) return "There are no playable " + tier.display() + " tasks right now.";
                tier = Tier.COMMON;
                tierTasks = activePool().get(tier);
                for (Task t : tierTasks) if (playableNow(t, players)) playable.add(t);
                if (playable.isEmpty() && storyActive) {
                    // A chapter's commons can all be locked (needs, team): use any playable tier instead
                    for (Tier other : new Tier[]{Tier.UNCOMMON, Tier.RARE, Tier.EPIC, Tier.MYSTERY, Tier.LEGENDARY}) {
                        if (!rollable(other)) continue;
                        for (Task t : activePool().get(other)) if (playableNow(t, players)) playable.add(t);
                        if (!playable.isEmpty()) {
                            tier = other;
                            tierTasks = activePool().get(other);
                            break;
                        }
                    }
                }
                if (playable.isEmpty()) return "There are no playable tasks right now.";
            }
            if (easy) {
                // Lean towards the tasks made for the biome everyone started in
                List<Task> local = new ArrayList<>();
                for (Task t : playable) if (biomesOf(t) != null) local.add(t);
                if (!local.isEmpty() && random.nextBoolean()) playable = local;
            }
            chosen = pickTask(tier, playable);
        }
        // Jumpscare: dressed up as an ordinary common/uncommon task, rarity roll and all
        if (chosen.type() == TaskType.JUMPSCARE) {
            List<Task> covers = new ArrayList<>();
            for (Tier fake : new Tier[]{Tier.COMMON, Tier.UNCOMMON}) {
                for (Task t : activePool().get(fake)) {
                    if (backgroundSafe(t.type()) && biomesOf(t) == null && playableNow(t, players)) covers.add(t);
                }
            }
            if (!covers.isEmpty()) {
                Task cover = covers.get(random.nextInt(covers.size()));
                tier = cover.tier();
                tierTasks = activePool().get(tier);
                chosen = new Task(tier, TaskType.JUMPSCARE, null, 1, cover.name(), 0, null);
            }
        }
        final Task task = chosen;
        final boolean lastOne = !forceHitman && !teams.enabled() && players >= lastOneMinPlayers
                && task.lastOne() > 0 && random.nextDouble() < task.lastOne();

        // What the rarity reveal says under the tier name
        Tier.Settings base = tierSettings.get(tier);
        String revealLine = null;
        if (lastOne) revealLine = "@Everyone does it - didn't finish: " + base.punishment();
        else if (task.type() == TaskType.RULE || task.type() == TaskType.MODIFIER) revealLine = "@Something is about to change...";
        else if (task.type() == TaskType.REGULAR) revealLine = "@Nothing strange about this one. Promise.";
        else if (task.type() == TaskType.TURBO) revealLine = "@Hope you can multitask...";
        else if (task.type() == TaskType.COINFLIP) revealLine = "@Feeling lucky? Wrong call: " + base.punishment();
        else if (task.type() == TaskType.GIFT) revealLine = "@...";
        Tier.Settings shown = revealLine == null ? base : new Tier.Settings(base.weight(), base.roundSeconds(),
                revealLine, base.sips(), base.points(), base.lastPunishment(), base.lastSips());

        Effects.addRarityRoll(steps, tier, random);
        Effects.addTierReveal(steps, tier, shown);
        Effects.addTaskRoll(steps, tierTasks, tier, taskRollFrames, random);
        if (opening) {
            // Finish the DrinkCraft intro: show the first task, 3-2-1, then GO releases everyone
            Effects.addFirstTaskCountdown(steps, task);
            steps.add(new Effects.Step(20, () -> {
                openingPending = false;
                releaseEveryone();
                Effects.goFinale();
                revealAndStart(task, lastOne);
                if (storyActive) story.onGo(); // chapter 1 and the first milestone
            }));
        } else {
            steps.add(new Effects.Step(4, () -> revealAndStart(task, lastOne)));
        }

        if (gameStartedAt != 0 && forced == null && !forceHitman) {
            rollsThisGame++;
            if (task.tier() == Tier.MYSTERY) rollsSinceMystery = 0; else rollsSinceMystery++;
        }
        state = State.SPINNING;
        runStep(steps, 0);
        return null;
    }

    /** Biome-specific tasks only roll when the game started in a matching biome. */
    private boolean biomeFits(Task t) {
        List<String> words = biomesOf(t);
        if (words == null) return true;
        if (startBiome == null) return false;
        for (String w : words) if (startBiome.contains(w)) return true;
        return false;
    }

    /** The biome words on a task (story tasks keep theirs apart), or null for anywhere. */
    private List<String> biomesOf(Task t) {
        List<String> words = taskBiomes.get(t);
        if (words == null && storyActive) words = storyBiomes.get(t);
        return words;
    }

    private boolean isEarly(Task t) {
        return earlyTasks.contains(t) || (storyActive && storyEarly.contains(t));
    }

    private boolean hasEarly() {
        return !earlyTasks.isEmpty() || (storyActive && !storyEarly.isEmpty());
    }

    /** Can this task be rolled right now (player count, time of day, a rule already running)? */
    private boolean playableNow(Task t, int players) {
        if (players < 2 && (t.type() == TaskType.HITMAN || t.type() == TaskType.ARENA
                || "player".equals(t.target()))) return false;
        // Story beats never roll; Teams-only types need 2+ online players on every team
        if (t.type() == TaskType.OPEN_PORTAL || t.type() == TaskType.SLAY_DRAGON) return false;
        if (t.type().isTeamOnly() && !teamTasksPlayable()) return false;
        // Teams: uneven teams can leave someone hunting a teammate - then no Hitman (/drink hitman still forces it)
        if (t.type() == TaskType.HITMAN && teams.enabled() && teams.ringHasTeammates(teams.interleave(participants()))) return false;
        if (storyActive && !story.playable(t, participants())) return false;
        if (!biomeFits(t)) return false;
        if (t.type() == TaskType.RULE && rules.active()) return false;
        if (t.type() == TaskType.MODIFIER && ("buddies".equals(t.target()) || "swap".equals(t.target()))
                && teams.enabled()) return false; // FFA only
        if (t.type() == TaskType.MODIFIER && players < 2
                && (t.target().equals("swap") || t.target().equals("gather") || t.target().equals("buddies")
                    || t.target().equals("swap_held"))) return false;
        return t.availableNow();
    }

    /**
     * Random task from {@code options}, skipping ones played recently in this tier.
     * A task can't come back until noRepeatPercent of the tier has been played since.
     */
    private Task pickTask(Tier tier, List<Task> options) {
        java.util.ArrayDeque<Task> history = recent.computeIfAbsent(tier, t -> new java.util.ArrayDeque<>());
        List<Task> fresh = new ArrayList<>();
        for (Task t : options) if (!history.contains(t)) fresh.add(t);
        List<Task> from = fresh.isEmpty() ? options : fresh;
        Task chosen = from.get(random.nextInt(from.size()));

        int tierSize = activePool().get(tier).size();
        int memory = Math.min(tierSize - 1, (int) Math.floor(tierSize * noRepeatPercent / 100.0));
        history.remove(chosen);
        history.addLast(chosen);
        while (history.size() > Math.max(0, memory)) history.removeFirst();
        return chosen;
    }

    private Task findTask(TaskType type) {
        for (List<Task> l : activePool().values()) {
            for (Task t : l) if (t.type() == type) return t;
        }
        return null;
    }

    private void runStep(List<Effects.Step> steps, int i) {
        if (state != State.SPINNING || i >= steps.size()) return;
        boolean failed = !runSafely(steps.get(i), "roll");
        if (i + 1 < steps.size() && state == State.SPINNING) {
            long delay = Math.max(1, steps.get(i + 1).delay());
            spinTask = Bukkit.getScheduler().runTaskLater(plugin, () -> runStep(steps, i + 1), delay);
        } else if (failed && i + 1 >= steps.size() && state == State.SPINNING) {
            // The last step is the one that starts the round. It broke, so nothing else would ever move the
            // game on: it'd sit "spinning" until /drink end. Drop this roll instead and let the next one come.
            endRound();
            if (openingPending) {
                openingPending = false;
                releaseEveryone();
            }
            broadcast(Component.text("That roll hit an error - skipping it. (Details are in the server log.)", NamedTextColor.GRAY));
            rollAgainSoon(100);
        }
    }

    /**
     * Run one animation step. A step that throws is logged and skipped rather than ending the chain: an
     * exception escaping here used to leave the game stuck mid-animation for good, and the only way out
     * was /drink end, which throws the game away. false = the step failed.
     */
    private boolean runSafely(Effects.Step step, String what) {
        try {
            step.action().run();
            return true;
        } catch (Exception | LinkageError ex) {
            log.log(java.util.logging.Level.SEVERE, "A step of the " + what + " animation failed - skipping it", ex);
            return false;
        }
    }

    // ============================================================ normal round

    private void revealAndStart(Task rolled, boolean rolledLastOne) {
        if (lobby || !lockedModes.isEmpty()) releaseEveryone(); // a task is rolled: the lobby is over
        if (storyActive && !story.started()) story.onGo(); // a round without the opening's GO still starts the story
        switch (rolled.type()) {
            case TURBO -> startTurbo(rolled);
            case JUMPSCARE -> startJumpscare(rolled);
            case GIFT -> {
                state = State.IDLE;
                giveGifts();
                rollAgainSoon(100);
            }
            case COINFLIP -> startCoin(rolled);
            case REGULAR -> {
                // Ironically named: a boring common task, but the last one to do it gets a debuff
                List<Task> simple = new ArrayList<>();
                int players = participants().size();
                for (Task t : activePool().get(Tier.COMMON)) {
                    if (lastOneFits(t.tier(), t.type(), t.target()) && playableNow(t, players)) simple.add(t);
                }
                if (simple.isEmpty()) {
                    state = State.IDLE;
                    return;
                }
                Task pick = simple.get(random.nextInt(simple.size()));
                debuffRound = true;
                startRound(new Task(Tier.MYSTERY, pick.type(), pick.target(), pick.amount(),
                        "A Regular Task: " + pick.name(), 0, null), true);
            }
            default -> startRound(rolled, rolledLastOne);
        }
    }

    /** The shared start of the special rounds that don't use the normal race flow. */
    private void beginRound(Task task, int seconds) {
        current = task;
        round = new Challenge(task, participants());
        lastOneRound = false;
        finished.clear();
        roundStartedAt = System.currentTimeMillis();
        roundSeconds = seconds;
        roundEndsAt = roundStartedAt + seconds * 1000L;
        state = State.ACTIVE;
        for (Player p : Bukkit.getOnlinePlayers()) p.showBossBar(bossBar);
        updateBossBar();
        pollTask = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 10L, 10L);
    }

    private void startRound(Task task, boolean lastOne) {

        // Rule cards and modifiers aren't races: apply them and hand straight back
        // Rule cards and modifiers don't use up the roll: a real task is rolled straight after
        if (task.type() == TaskType.RULE) {
            state = State.IDLE;
            rules.start(task);
            rollAgainSoon(100);
            return;
        }
        if (task.type() == TaskType.MODIFIER) {
            state = State.IDLE;
            applyModifier(task);
            rollAgainSoon("cheers".equals(task.target()) ? 280 : 100); // cheers needs its 10 seconds first
            return;
        }

        current = task;
        Tier tier = task.tier();
        Tier.Settings s = tierSettings.get(tier);
        roundSeconds = task.type().isChat() ? chatRoundSeconds
                : task.type() == TaskType.ARENA ? arenaFightSeconds + arenaWarningSeconds : s.roundSeconds();
        round = new Challenge(task, participants());
        lastOneRound = lastOne;
        if (debuffRound) roundSeconds = tierSettings.get(Tier.COMMON).roundSeconds();
        String lastLine = debuffRound ? "an annoying surprise" : s.punishment();
        finished.clear();
        roundStartedAt = System.currentTimeMillis();
        if (task.type().isChat()) makeChatQuestion(task.type());

        boolean dbl = doubleRounds > 0, rev = reverseRounds > 0;
        Component sub;
        if (lastOne) {
            sub = Component.text("EVERYONE do it!  ", NamedTextColor.WHITE, TextDecoration.BOLD)
                    .append(Component.text("Didn't finish: " + lastLine, NamedTextColor.RED));
        } else if (rev) {
            sub = Component.text("OPPOSITE DAY: ", NamedTextColor.LIGHT_PURPLE, TextDecoration.BOLD)
                    .append(Component.text("winner drinks, but gets double points", NamedTextColor.WHITE));
        } else {
            sub = Component.text("GO!  ", NamedTextColor.WHITE, TextDecoration.BOLD)
                    .append(Component.text("Losers: " + s.punishment() + (dbl ? " ×2" : ""), tier.color()));
        }
        Title title = Effects.small(
                Component.text(task.name(), tier.color(), TextDecoration.BOLD), sub,
                Title.Times.times(Duration.ofMillis(100), Duration.ofSeconds(4), Duration.ofMillis(500)));
        if (task.type().isChat()) {
            title = Effects.small(
                    Component.text(chatQuestion, tier.color(), TextDecoration.BOLD),
                    Component.text(chatHint, NamedTextColor.WHITE),
                    Title.Times.times(Duration.ofMillis(100), Duration.ofSeconds(6), Duration.ofMillis(500)));
        }
        boolean isHitman = task.type() == TaskType.HITMAN;
        boolean isArena = task.type() == TaskType.ARENA;
        if (isArena) {
            arenaFightAt = System.currentTimeMillis() + arenaWarningSeconds * 1000L;
            arenaLastCount = -1;
            broadcast(Component.text("ARENA! ", NamedTextColor.DARK_RED, TextDecoration.BOLD)
                    .append(Component.text("Everyone is about to be teleported together for a brawl to the death. "
                            + "You keep your items, and you go back to where you were when you die or it ends. "
                            + "First to die drinks the most.", NamedTextColor.GRAY)));
        }
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (!isHitman && !isArena) p.showTitle(title); // hitman and arena show their own titles
            p.playSound(p.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1f, 1f);
            p.showBossBar(bossBar);
        }
        if (lastOne) {
            broadcast(Component.text("[" + tier.upper() + "] ", tier.color(), TextDecoration.BOLD)
                    .append(Component.text("EVERYONE: ", NamedTextColor.RED, TextDecoration.BOLD))
                    .append(Component.text(task.name(), NamedTextColor.WHITE, TextDecoration.BOLD))
                    .append(Component.text("  -  everyone has to do it. Anyone who hasn't when time's up: " + lastLine
                            + "  (" + formatTime(roundSeconds) + ")", NamedTextColor.GRAY)));
        } else {
            broadcast(Component.text("[" + tier.upper() + "] ", tier.color(), TextDecoration.BOLD)
                    .append(Component.text(task.name(), NamedTextColor.WHITE, TextDecoration.BOLD))
                    .append(Component.text("  -  " + (rev ? "OPPOSITE DAY: the winner drinks " + s.punishment() + " (double points)"
                            : "losers: " + s.punishment() + (dbl ? " ×2" : ""))
                            + "  (" + formatTime(roundSeconds) + ")", NamedTextColor.GRAY)));
        }
        if (task.type().isChat()) {
            broadcast(Component.text(chatQuestion, tier.color(), TextDecoration.BOLD)
                    .append(Component.text("  - " + chatHint, NamedTextColor.GRAY)));
        }
        if (isHitman) {
            broadcast(Component.text("Everyone has a secret target and a compass. Kill YOUR target first. Someone is hunting you too...", NamedTextColor.RED));
        }

        roundEndsAt = System.currentTimeMillis() + roundSeconds * 1000L;
        state = State.ACTIVE;
        updateBossBar();
        // Every 10 ticks (0.5s): check polled tasks + update the timer bar
        pollTask = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 10L, 10L);

        if (isHitman) {
            List<Player> ring = participants();
            if (teams.enabled()) ring = teams.interleave(ring); // targets are on the other team
            else Collections.shuffle(ring, random);
            if (!hitman.start(ring)) {
                endRound();
                broadcast(Component.text("Hitman needs at least 2 players - round cancelled.", NamedTextColor.GRAY));
            }
        }
        if (task.type() == TaskType.BOSS && !boss.spawn(task, participants(), scoreboard)) {
            endRound();
            broadcast(Component.text("Couldn't spawn the boss - round cancelled.", NamedTextColor.GRAY));
        }
    }

    /** Sets up the question, the hint line and the accepted answers for a chat round. */
    private void makeChatQuestion(TaskType type) {
        Set<String> answers = new LinkedHashSet<>();
        switch (type) {
            case TRIVIA -> {
                Trivia t = triviaBank.get(triviaIndex++ % triviaBank.size());
                chatQuestion = t.question();
                chatHint = "First to type the answer in chat wins!";
                chatAnswerShown = t.answers().get(0);
                for (String a : t.answers()) answers.add(normalise(a));
            }
            case UNSCRAMBLE -> {
                String word = wordBank.get(wordIndex++ % wordBank.size()).toLowerCase(Locale.ROOT);
                List<Character> letters = new ArrayList<>();
                for (char c : word.toCharArray()) letters.add(c);
                String scrambled = word;
                for (int i = 0; i < 10 && scrambled.equals(word); i++) {
                    Collections.shuffle(letters, random);
                    StringBuilder sb = new StringBuilder();
                    for (char c : letters) sb.append(c);
                    scrambled = sb.toString();
                }
                chatQuestion = String.join(" ", scrambled.toUpperCase(Locale.ROOT).split(""));
                chatHint = "Unscramble it! First to type the word in chat wins";
                chatAnswerShown = word;
                answers.add(normalise(word));
            }
            case TYPING -> {
                String phrase = phraseBank.get(phraseIndex++ % phraseBank.size());
                chatQuestion = "\"" + phrase + "\"";
                chatHint = "First to type that in chat wins!";
                chatAnswerShown = phrase;
                answers.add(normalise(phrase));
            }
            default -> {
                int a = 6 + random.nextInt(14);   // 6-19
                int b = 3 + random.nextInt(9);    // 3-11
                int c = 10 + random.nextInt(90);  // 10-99
                boolean plus = random.nextBoolean();
                chatQuestion = a + " × " + b + (plus ? " + " : " - ") + c + " = ?";
                chatHint = "First to type the answer in chat wins!";
                chatAnswerShown = String.valueOf(plus ? a * b + c : a * b - c);
                answers.add(chatAnswerShown);
            }
        }
        chatAnswers = answers;
    }

    private void tick() {
        if (state != State.ACTIVE || current == null || paused) return;

        if (System.currentTimeMillis() >= roundEndsAt) {
            timeout();
            return;
        }
        updateBossBar();

        if (current.type() == TaskType.HITMAN) {
            hitman.update();
            return;
        }
        if (current.type() == TaskType.ARENA) {
            arenaTick();
            return;
        }
        if (current.type() == TaskType.TURBO) {
            turboTick();
            return;
        }
        if (current.type() == TaskType.JUMPSCARE) {
            if (System.currentTimeMillis() >= scareAt) jumpscare();
            return;
        }
        if (current.type() == TaskType.BOSS) {
            boss.update(participants());
            return;
        }
        if (!current.type().isPolled()) return;
        for (Player p : participants()) {
            if (finished.contains(p.getUniqueId())) continue;
            if (round.checkPolled(p)) {
                onFinish(p);
                if (state != State.ACTIVE) return;
            }
        }
    }

    private void updateBossBar() {
        long left = Math.max(0, roundEndsAt - System.currentTimeMillis());
        float frac = Math.min(1f, Math.max(0f, left / (roundSeconds * 1000f)));
        bossBar.progress(frac);
        bossBar.color(frac > 0.5f ? BossBar.Color.GREEN : frac > 0.2f ? BossBar.Color.YELLOW : BossBar.Color.RED);
        Tier tier = current.tier();
        Component name = Component.text("[" + tier.upper() + "] ", tier.color(), TextDecoration.BOLD);
        if (lastOneRound) name = name.append(Component.text("EVERYONE: ",
                NamedTextColor.RED, TextDecoration.BOLD));
        name = name.append(Component.text(barLabel(),
                NamedTextColor.WHITE, TextDecoration.BOLD));
        if (lastOneRound) name = name.append(Component.text("  (" + finished.size() + " safe)", NamedTextColor.GREEN));
        if (doubleRounds > 0) name = name.append(Component.text("  ×2", NamedTextColor.RED, TextDecoration.BOLD));
        if (reverseRounds > 0) name = name.append(Component.text("  OPPOSITE DAY", NamedTextColor.LIGHT_PURPLE, TextDecoration.BOLD));
        bossBar.name(name.append(Component.text("  " + formatTime((int) (left / 1000)), NamedTextColor.GRAY)));
    }

    // ============================================================ event tasks

    public void handle(Player p, TaskType type, String id, int count) {
        handle(p, type, id, null, count);
    }

    /** Called by the listener when a player does something countable. Feeds both the round and the legendary. */
    public void handle(Player p, TaskType type, String id, String alt, int count) {
        if (!isParticipant(p) || paused) return;
        boolean roundSameType = state == State.ACTIVE && round != null && current.type() == type;
        if (roundSameType && !finished.contains(p.getUniqueId()) && round.handle(p, type, id, alt, count, true)) {
            onFinish(p);
        }
        if (state == State.ACTIVE && current != null && current.type() == TaskType.TURBO) {
            for (TurboSub sub : new ArrayList<>(turbo)) {
                if (state != State.ACTIVE || sub.done) continue;
                if (sub.challenge.handle(p, type, id, alt, count, true)) turboWin(sub, p);
            }
        }
        for (ActiveLegendary l : new ArrayList<>(legendaries)) {
            if (l.challenge.handle(p, type, id, alt, count, !roundSameType)) completeLegendary(l, p);
        }
    }

    /** Boss: called for every mob death (killer may be null). */
    public void onEntityDeath(org.bukkit.entity.Entity dead, Player killer) {
        if (state != State.ACTIVE || current == null || current.type() != TaskType.BOSS || !boss.isBoss(dead)) return;
        UUID owner = boss.ownerOf(dead);
        if (killer != null && isParticipant(killer) && killer.getUniqueId().equals(owner)) {
            broadcast(Component.text("☠ " + killer.getName(), NamedTextColor.DARK_RED, TextDecoration.BOLD)
                    .append(Component.text(" killed their boss first!", NamedTextColor.RED)));
            complete(killer);
            return;
        }
        // Teams: a teammate taking down your boss is a win for the team all the same
        TeamManager.Side ownerSide = owner == null ? null : teams.sideOf(owner); // (the owner may have logged off)
        if (killer != null && ownerSide != null && teams.enabled() && isParticipant(killer)
                && teams.sideOf(killer) == ownerSide) {
            String ownerName = Bukkit.getOfflinePlayer(owner).getName();
            broadcast(Component.text("☠ " + killer.getName(), NamedTextColor.DARK_RED, TextDecoration.BOLD)
                    .append(Component.text(" took down " + (ownerName == null ? "a teammate" : ownerName) + "'s boss - a win for the team!", NamedTextColor.RED)));
            complete(killer);
            return;
        }
        // Someone else's kill, or it died some other way: it doesn't count and the owner gets a new one
        boss.forget(dead);
        Player ownerPlayer = owner == null ? null : Bukkit.getPlayer(owner);
        if (killer != null) {
            killer.sendMessage(Component.text("[DrinkCraft] That wasn't your boss - it doesn't count.", NamedTextColor.RED));
        }
        if (ownerPlayer != null) {
            ownerPlayer.sendMessage(Component.text("[DrinkCraft] Your boss died without you killing it - a new one is coming.", NamedTextColor.GRAY));
        }
    }

    /** Hitman: called whenever a player kills another player. */
    public void onPlayerKill(Player killer, Player victim) {
        if (state != State.ACTIVE || current == null || current.type() != TaskType.HITMAN) return;
        if (killer.equals(victim)) return;
        if (hitman.isTarget(killer, victim)) {
            broadcast(Component.text("☠ " + killer.getName(), NamedTextColor.DARK_RED, TextDecoration.BOLD)
                    .append(Component.text(" assassinated their target ", NamedTextColor.RED))
                    .append(Component.text(victim.getName(), NamedTextColor.DARK_RED, TextDecoration.BOLD))
                    .append(Component.text("!", NamedTextColor.RED)));
            complete(killer);
        } else if (hitman.isHunter(killer)) {
            Player t = hitman.target(killer);
            killer.sendMessage(Component.text("[Hitman] Wrong target! You're hunting ", NamedTextColor.RED)
                    .append(Component.text(t != null ? t.getName() : "?", NamedTextColor.DARK_RED, TextDecoration.BOLD)));
        }
    }

    // ======================================================= ending a round

    /** A player finished the round's task. */
    private void onFinish(Player p) {
        if (state != State.ACTIVE) return;
        if (!lastOneRound) {
            complete(p);
            return;
        }
        if (!finished.add(p.getUniqueId())) return;
        Tier tier = current.tier();
        if (finished.size() == 1) {
            // First one done still takes the win and the points
            awardWin(p, current, (debuffRound ? tierSettings.get(Tier.COMMON) : tierSettings.get(tier)).points(),
                    System.currentTimeMillis() - roundStartedAt, false);
            broadcast(Component.text(p.getName(), NamedTextColor.GREEN, TextDecoration.BOLD)
                    .append(Component.text(" finished first and is safe!", NamedTextColor.GOLD)));
        } else {
            broadcast(Component.text(p.getName(), NamedTextColor.GREEN)
                    .append(Component.text(" is safe.", NamedTextColor.GRAY)));
            taskCompleted(p); // later finishers in a last-one round completed it too
        }
        p.showTitle(Effects.small(Component.text("SAFE!", NamedTextColor.GREEN, TextDecoration.BOLD),
                Component.text("Now watch the others panic", NamedTextColor.WHITE)));
        Effects.sound(p, Sound.ENTITY_PLAYER_LEVELUP, 1.4f);
        checkLastOne();
        cutLastOneTime();
    }

    /** Last-one rounds: every player who finishes cuts the time the rest have left. */
    private void cutLastOneTime() {
        if (state != State.ACTIVE || !lastOneRound || lastOneCutPercent <= 0) return;
        long now = System.currentTimeMillis();
        long left = roundEndsAt - now;
        long floor = lastOneMinSeconds * 1000L;
        if (left <= floor) return;
        long cut = Math.max(floor, left * (100 - lastOneCutPercent) / 100);
        roundEndsAt = now + cut;
        updateBossBar();
        Effects.sound(Sound.BLOCK_NOTE_BLOCK_BASEDRUM, 1.2f);
        broadcast(Component.text("⏱ Time cut! ", NamedTextColor.RED, TextDecoration.BOLD)
                .append(Component.text(formatTime((int) (cut / 1000)) + " left for everyone still going.", NamedTextColor.GRAY)));
    }

    private int lastOneCutPercent;
    private int lastOneMinSeconds;

    /** Last-one-drinks: once only one player is left unfinished, they lose. */
    private void checkLastOne() {
        if (state != State.ACTIVE || !lastOneRound || finished.isEmpty()) return;
        List<Player> left = new ArrayList<>();
        for (Player p : participants()) if (!finished.contains(p.getUniqueId())) left.add(p);
        if (!left.isEmpty()) return; // keeps going until everyone is done or time runs out

        Task task = current;
        Tier tier = task.tier();
        Tier.Settings s = tierSettings.get(tier);
        boolean dbl = doubleRounds > 0;
        boolean wasDebuff = debuffRound;
        endRound();
        consumeModifiers();
        if (left.isEmpty()) {
            broadcast(Component.text("Everyone finished \"" + task.name() + "\" - nobody drinks!", NamedTextColor.GREEN));
            return;
        }
        Player loser = left.get(0);
        stat(loser).lastPlaces++;
        if (wasDebuff) {
            Effects.sound(Sound.ENTITY_VILLAGER_NO, 0.7f);
            applyDebuff(loser, "was LAST to finish " + task.name());
            return;
        }
        String punishment = s.lastPunishment() + (dbl ? " ×2" : "");
        broadcast(Component.text(loser.getName(), NamedTextColor.RED, TextDecoration.BOLD)
                .append(Component.text(" was LAST to finish ", NamedTextColor.GOLD))
                .append(Component.text(task.name(), tier.color()))
                .append(Component.text(": ", NamedTextColor.GOLD))
                .append(Component.text(punishment, NamedTextColor.RED, TextDecoration.BOLD)));
        Effects.sound(Sound.ENTITY_VILLAGER_NO, 0.7f);
        giveDrink(loser, tier, punishment, s.lastSips() * (dbl ? 2 : 1),
                Component.text("you were last", NamedTextColor.GRAY));
    }

    /** Normal race: first to finish wins, everyone else (or the other team) drinks. */
    private void complete(Player winner) {
        if (state != State.ACTIVE) return;
        Task task = current;
        Tier tier = task.tier();
        Tier.Settings s = tierSettings.get(tier);
        long elapsed = System.currentTimeMillis() - roundStartedAt;
        boolean dbl = doubleRounds > 0, rev = reverseRounds > 0;
        boolean wasOnFire = isOnFire(winner);
        endRound();
        consumeModifiers();

        awardWin(winner, task, s.points() * (rev ? 2 : 1), elapsed, false);

        String punishment = s.punishment();
        int amount = s.sips();
        if (dbl) {
            punishment += " ×2";
            amount *= 2;
        }
        Effects.celebrate(winner, tier);

        if (rev) {
            broadcast(Component.text("OPPOSITE DAY! ", NamedTextColor.LIGHT_PURPLE, TextDecoration.BOLD)
                    .append(Component.text(winner.getName(), NamedTextColor.GREEN, TextDecoration.BOLD))
                    .append(Component.text(" finished ", NamedTextColor.GOLD))
                    .append(Component.text(task.name(), tier.color()))
                    .append(Component.text(" first, takes double points... and drinks: ", NamedTextColor.GOLD))
                    .append(Component.text(punishment, tier.color(), TextDecoration.BOLD)));
            giveDrink(winner, tier, punishment, amount, Component.text("opposite day", NamedTextColor.GRAY));
            return;
        }
        if (wasOnFire && fireExtraSips > 0) {
            punishment += " + " + fireExtraSips + " (they're on fire)";
            amount += fireExtraSips;
        }
        List<Player> losers = losersFor(winner);
        Component who = teams.enabled()
                ? teams.losersLabel(teams.sideOf(winner))
                : Component.text("Everyone else", NamedTextColor.GOLD);
        broadcast(Component.text(winner.getName(), NamedTextColor.GREEN, TextDecoration.BOLD)
                .append(Component.text(" finished ", NamedTextColor.GOLD))
                .append(Component.text(task.name(), tier.color()))
                .append(Component.text(" first! ", NamedTextColor.GOLD))
                .append(who)
                .append(Component.text(": ", NamedTextColor.GOLD))
                .append(Component.text(punishment, tier.color(), TextDecoration.BOLD)));
        for (Player p : losers) {
            giveDrink(p, tier, punishment, amount, Component.text(winner.getName() + " won", NamedTextColor.GRAY));
        }
    }

    /** Who drinks when this player wins: everyone else, or just the other team. */
    List<Player> losersFor(Player winner) {
        List<Player> out = new ArrayList<>();
        for (Player p : participants()) {
            if (p.equals(winner)) continue;
            if (teams.enabled() && teams.sameTeam(p, winner)) continue;
            out.add(p);
        }
        return out;
    }

    /** Points, stats and (for normal rounds) the win streak. */
    private void awardWin(Player p, Task task, int points, long elapsedMs, boolean legendary) {
        taskCompleted(p);
        PlayerStats st = stat(p);
        st.points += points;
        st.wins++;
        if (legendary) st.legendaryWins++;
        else if (elapsedMs > 0) st.fastestWinMs = Math.min(st.fastestWinMs, elapsedMs);
        switch (task.type()) {
            case HITMAN -> st.hitmanWins++;
            case BOSS -> st.bossWins++;
            case CRAFT -> st.craftWins++;
            default -> { }
        }
        if (teams.enabled()) {
            teams.addPoints(teams.sideOf(p), points);
            refreshTeamScores();
        }
        refreshScore(p);
        p.sendMessage(Component.text("+" + points + " point" + (points == 1 ? "" : "s"), NamedTextColor.GREEN));
        if (!legendary) {
            updateStreak(p);
            handle(p, TaskType.WIN_ROUNDS, "win", 1); // "win 5 rounds"
        }
    }

    // ------------------------------------------------------------- on fire

    /** In Teams the whole team shares a streak; in FFA it's per player. */
    private String streakKeyOf(Player p) {
        if (teams.enabled() && teams.sideOf(p) != null) return "team:" + teams.sideOf(p).name();
        return p.getUniqueId().toString();
    }

    private String streakNameOf(Player p) {
        if (teams.enabled() && teams.sideOf(p) != null) return teams.sideOf(p).label;
        return p.getName();
    }

    private boolean isOnFire(Player p) {
        return streakKeyOf(p).equals(streakKey) && streakCount >= fireStreak;
    }

    private void updateStreak(Player winner) {
        String id = streakKeyOf(winner);
        if (id.equals(streakKey)) {
            streakCount++;
        } else {
            if (streakKey != null && streakCount >= fireStreak) {
                broadcast(Component.text("EXTINGUISHED! ", NamedTextColor.AQUA, TextDecoration.BOLD)
                        .append(Component.text(streakNameOf(winner) + " ended " + streakName + "'s "
                                + streakCount + "-win streak" + (fireBreakerPoints > 0 ? " (+" + fireBreakerPoints + " bonus points)" : "")
                                + ".", NamedTextColor.GRAY)));
                Effects.sound(Sound.BLOCK_FIRE_EXTINGUISH, 1f);
                if (fireBreakerPoints > 0) {
                    stat(winner).points += fireBreakerPoints;
                    if (teams.enabled()) {
                        teams.addPoints(teams.sideOf(winner), fireBreakerPoints);
                        refreshTeamScores();
                    }
                    refreshScore(winner);
                }
            }
            streakKey = id;
            streakName = streakNameOf(winner);
            streakCount = 1;
        }
        PlayerStats st = stat(winner);
        st.bestStreak = Math.max(st.bestStreak, streakCount);
        if (streakCount == fireStreak) {
            st.timesOnFire++;
            Effects.title(Component.text(streakName.toUpperCase(Locale.ROOT) + " IS ON FIRE!", NamedTextColor.GOLD, TextDecoration.BOLD),
                    Component.text(fireStreak + " wins in a row - losers drink +" + fireExtraSips
                            + " while it lasts", NamedTextColor.RED), 5, 60, 10);
            Effects.sound(Sound.ITEM_FIRECHARGE_USE, 1f);
            Effects.sound(Sound.ENTITY_BLAZE_SHOOT, 0.8f);
            broadcast(Component.text(streakName + " IS ON FIRE! ", NamedTextColor.GOLD, TextDecoration.BOLD)
                    .append(Component.text("Every time they win, losers drink " + fireExtraSips
                            + " extra. Beat them to a task to put them out.", NamedTextColor.GRAY)));
        }
    }

    // ------------------------------------------------------------ modifiers

    private void consumeModifiers() {
        if (doubleRounds > 0) doubleRounds--;
        if (reverseRounds > 0) reverseRounds--;
    }

    private void applyModifier(Task task) {
        String id = task.target();
        int n = task.amount();
        String[] info = MODIFIERS.get(id);
        String desc = String.format(info[1], n);
        List<Player> ps = participants();
        Effects.title(Component.text(info[0].toUpperCase(Locale.ROOT), NamedTextColor.LIGHT_PURPLE, TextDecoration.BOLD),
                Component.text(desc, NamedTextColor.WHITE), 5, 80, 15);
        Effects.sound(Sound.ENTITY_ILLUSIONER_CAST_SPELL, 1f);
        broadcast(Component.text("MODIFIER: " + info[0] + ". ", NamedTextColor.LIGHT_PURPLE, TextDecoration.BOLD)
                .append(Component.text(desc + ".", NamedTextColor.GRAY)));
        switch (id) {
            case "double" -> doubleRounds = n;
            case "reverse" -> reverseRounds = 1;
            case "zoomies" -> {
                for (Player p : ps) {
                    p.addPotionEffect(new PotionEffect(PotionEffectType.SPEED, n * 1200, 1));
                    p.addPotionEffect(new PotionEffect(PotionEffectType.JUMP_BOOST, n * 1200, 1));
                }
            }
            case "moon" -> {
                for (Player p : ps) {
                    p.addPotionEffect(new PotionEffect(PotionEffectType.SLOW_FALLING, n * 1200, 0));
                    p.addPotionEffect(new PotionEffect(PotionEffectType.JUMP_BOOST, n * 1200, 2));
                }
            }
            case "swap" -> {
                if (ps.size() < 2) return;
                Collections.shuffle(ps, random);
                List<Location> locs = new ArrayList<>();
                for (Player p : ps) locs.add(p.getLocation());
                // Remember where everyone really was; they go back there in a minute
                swapOrigins.clear();
                for (int i = 0; i < ps.size(); i++) swapOrigins.put(ps.get(i).getUniqueId(), locs.get(i));
                swapReturnAt = System.currentTimeMillis() + 60_000L;
                for (int i = 0; i < ps.size(); i++) {
                    Player p = ps.get(i);
                    p.setFallDistance(0);
                    p.teleport(locs.get((i + 1) % ps.size()));
                    Effects.sound(p, Sound.ENTITY_ENDERMAN_TELEPORT, 1f);
                }
            }
            case "gather" -> {
                if (ps.size() < 2) return;
                Player host = ps.get(random.nextInt(ps.size()));
                Location to = host.getLocation();
                for (Player p : ps) {
                    if (p.equals(host)) continue;
                    p.setFallDistance(0);
                    p.teleport(to);
                    Effects.sound(p, Sound.ENTITY_ENDERMAN_TELEPORT, 1f);
                }
                broadcast(Component.text("Everyone's at " + host.getName() + "'s place now.", NamedTextColor.GRAY));
            }
            case "buddies" -> {
                if (ps.size() < 2) return;
                Collections.shuffle(ps, random);
                buddyA = ps.get(0).getUniqueId();
                buddyB = ps.get(1).getUniqueId();
                buddiesUntil = System.currentTimeMillis() + n * 60_000L;
                broadcast(Component.text(ps.get(0).getName() + " and " + ps.get(1).getName(), NamedTextColor.LIGHT_PURPLE, TextDecoration.BOLD)
                        .append(Component.text(" are drinking buddies for " + n + " minutes.", NamedTextColor.GRAY)));
            }
            case "double_time" -> setDoubleTime(n);
            case "lucky_block" -> {
                for (Player p : ps) luckyBlocks().give(p);
            }
            case "swap_held" -> {
                // No warning: everyone's held item moves one place round a shuffled ring
                if (ps.size() < 2) return;
                Collections.shuffle(ps, random);
                List<org.bukkit.inventory.ItemStack> held = new ArrayList<>();
                for (Player p : ps) held.add(p.getInventory().getItemInMainHand().clone());
                for (int i = 0; i < ps.size(); i++) {
                    Player from = ps.get(i), to = ps.get((i + 1) % ps.size());
                    org.bukkit.inventory.ItemStack item = held.get(i);
                    to.getInventory().setItemInMainHand(item);
                    String what = item.getType().isAir() ? "nothing (empty hand)"
                            : item.getAmount() + "x " + item.getType().getKey().getKey().replace('_', ' ');
                    to.sendMessage(Component.text("[Hot swap] ", NamedTextColor.LIGHT_PURPLE, TextDecoration.BOLD)
                            .append(Component.text("You got " + what + " from " + from.getName() + ".", NamedTextColor.WHITE)));
                    Effects.sound(to, Sound.ENTITY_ITEM_PICKUP, 0.7f);
                }
            }
            case "gift" -> giftsUntil = System.currentTimeMillis() + n * 60_000L;
            case "shrink" -> {
                for (Player p : ps) setShrunk(p, true);
                shrinkUntil = System.currentTimeMillis() + Math.max(1, n) * 60_000L;
            }
            case "cheers" -> {
                cheersBlocks = 0;
                cheersUntil = System.currentTimeMillis() + 10_000L;
            }
            default -> { }
        }
    }

    // ------------------------------------------------------- rules / deaths

    /** Called by the rule engine when someone breaks the active rule. */
    private void ruleBroken(Player p, String ruleName) {
        if (!isParticipant(p) || paused) return;
        stat(p).ruleBreaks++;
        broadcast(Component.text(p.getName(), NamedTextColor.LIGHT_PURPLE, TextDecoration.BOLD)
                .append(Component.text(" broke the rule (" + ruleName + ") and drinks.", NamedTextColor.GRAY)));
        giveDrink(p, Tier.MYSTERY, rulePenaltySips == 1 ? "Take a sip" : "Take " + rulePenaltySips + " sips",
                rulePenaltySips, Component.text("rule: " + ruleName, NamedTextColor.GRAY));
    }

    /** Listener hooks for stats. */
    public void noteMobKill(Player p) {
        if (sessionStarted && isParticipant(p)) stat(p).mobKills++;
    }

    public void noteBlockBreak(Player p) {
        if (sessionStarted && isParticipant(p)) stat(p).blocksBroken++;
    }

    /** Is dying part of what the current round asks for? Then it isn't taxed. */
    private boolean deathIsPartOfRound() {
        if (state != State.ACTIVE || current == null) return false;
        return switch (current.type()) {
            case DIE, HITMAN, ARENA, BOSS, HEALTH_BELOW, ON_FIRE -> true;
            case KILL -> "player".equals(current.target());
            case STAND_ON -> "cactus".equals(current.target());
            default -> false;
        };
    }

    public void onPlayerDeath(Player p) {
        if (state == State.ACTIVE && current != null && current.type() == TaskType.ARENA && arena.isAlive(p)) {
            arena.onDeath(p);
            int place = arena.deathOrder().size();
            broadcast(Component.text("☠ " + p.getName(), NamedTextColor.DARK_RED, TextDecoration.BOLD)
                    .append(Component.text(place == 1 ? " is the FIRST to die." : " is out.", NamedTextColor.RED)));
            Effects.sound(Sound.ENTITY_LIGHTNING_BOLT_THUNDER, 1.3f);
            stat(p).deaths++;
            checkArenaEnd();
            return;
        }
        if (!sessionStarted || !isParticipant(p)) return;
        stat(p).deaths++;
        if (storyActive && story.inEndFight(p)) {
            // Dying in the End: you keep your stuff, but it costs story.end-death-sips instead
            int sips = story.endDeathSips();
            if (!deathTax || sips <= 0 || deathIsPartOfRound()) return; // (it replaces the death tax, so it's off with it)
            broadcast(Component.text(p.getName() + " died in the End - death tax!", NamedTextColor.GRAY));
            giveDrink(p, Tier.COMMON, sips == 1 ? "Take a sip" : "Take " + sips + " sips",
                    sips, Component.text("End death tax", NamedTextColor.GRAY));
            return;
        }
        if (!deathTax || deathTaxSips <= 0 || deathIsPartOfRound()) return;
        broadcast(Component.text(p.getName() + " died - death tax!", NamedTextColor.GRAY));
        giveDrink(p, Tier.COMMON, deathTaxSips == 1 ? "Take a sip" : "Take " + deathTaxSips + " sips",
                deathTaxSips, Component.text("death tax", NamedTextColor.GRAY));
    }

    // ------------------------------------------------- roll again / jumpscare / gift

    /** Roll a new task shortly after a round that didn't count as one (rule card, modifier, jumpscare, gift). */
    private void rollAgainSoon(long delayTicks) {
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!sessionStarted || state != State.IDLE || fxRunning || paused || pausePending) return;
            if (participants().isEmpty()) return;
            String err = spin(null, false);
            if (err != null) log.info("Re-roll skipped: " + err);
        }, delayTicks);
    }

    private long scareAt;

    // ======================================================== special legendaries

    private final Map<UUID, Long> lastDrinkAt = new HashMap<>();   // dry spell
    private final Map<UUID, Long> lowSince = new HashMap<>();      // on 3 hearts or less since...
    private final Map<String, UUID> anvilPlacers = new HashMap<>(); // anvil block -> who placed it
    private final Map<UUID, UUID> fallingAnvils = new HashMap<>();  // falling anvil entity -> who dropped it

    private static String blockKey(org.bukkit.block.Block b) {
        return b.getWorld().getName() + ":" + b.getX() + ":" + b.getY() + ":" + b.getZ();
    }

    /** Someone placed an anvil: if it falls in the next 10 seconds, it's theirs. */
    public void noteAnvil(org.bukkit.block.Block b, Player p) {
        String key = blockKey(b);
        anvilPlacers.put(key, p.getUniqueId());
        Bukkit.getScheduler().runTaskLater(plugin, () -> anvilPlacers.remove(key), 200L);
    }

    /** An anvil turned into a falling block. */
    public void anvilFalling(org.bukkit.block.Block b, org.bukkit.entity.Entity falling) {
        UUID owner = anvilPlacers.remove(blockKey(b));
        if (owner == null) {
            // Not freshly placed (e.g. someone broke the block under it): credit the nearest player
            Player near = null;
            double best = 10 * 10;
            for (Player p : participants()) {
                if (!p.getWorld().equals(b.getWorld())) continue;
                double d = p.getLocation().distanceSquared(b.getLocation().add(0.5, 0.5, 0.5));
                if (d <= best) { best = d; near = p; }
            }
            if (near == null) return;
            owner = near.getUniqueId();
        }
        UUID id = falling.getUniqueId();
        fallingAnvils.put(id, owner);
        Bukkit.getScheduler().runTaskLater(plugin, () -> fallingAnvils.remove(id), 600L);
    }

    private final Map<UUID, UUID> anvilHits = new HashMap<>(); // mob -> who dropped the anvil that last hit it

    /** A falling block hurt a mob: if it's a tracked anvil, remember who dropped it for a few seconds. */
    public void anvilHit(org.bukkit.entity.Entity victim, org.bukkit.entity.Entity falling) {
        UUID owner = fallingAnvils.get(falling.getUniqueId());
        if (owner == null) return;
        UUID v = victim.getUniqueId();
        anvilHits.put(v, owner);
        Bukkit.getScheduler().runTaskLater(plugin, () -> anvilHits.remove(v, owner), 100L);
    }

    /** Who anvil-killed this mob (or null). */
    public UUID anvilKiller(org.bukkit.entity.Entity victim) {
        UUID owner = anvilHits.remove(victim.getUniqueId());
        if (owner != null) return owner;
        if (victim.getLastDamageCause() instanceof org.bukkit.event.entity.EntityDamageByEntityEvent by
                && by.getDamager() instanceof org.bukkit.entity.FallingBlock fb) return anvilOwner(fb);
        return null;
    }

    /** Who dropped this falling anvil (or null). */
    public UUID anvilOwner(org.bukkit.entity.Entity falling) {
        return fallingAnvils.get(falling.getUniqueId());
    }

    /**
     * Tasks with a "how far" number (arrow distance, fall height): done if the value reaches
     * the task's amount. Feeds the round and the legendaries.
     */
    public void thresholdEvent(Player p, TaskType type, double value) {
        if (!isParticipant(p) || paused) return;
        if (state == State.ACTIVE && round != null && current != null && current.type() == type
                && !finished.contains(p.getUniqueId()) && value >= current.amount()) {
            onFinish(p);
        }
        for (ActiveLegendary l : new ArrayList<>(legendaries)) {
            if (l.task().type() == type && value >= l.task().amount()) completeLegendary(l, p);
        }
    }

    /** Dry spell and low-health legendaries are about time, so they're checked here. */
    private void specialLegendaryTick() {
        long now = System.currentTimeMillis();
        List<Player> ps = participants();
        for (Player p : ps) {
            if (!p.isDead() && p.getHealth() <= 6.0) lowSince.putIfAbsent(p.getUniqueId(), now);
            else lowSince.remove(p.getUniqueId());
        }
        for (ActiveLegendary l : new ArrayList<>(legendaries)) {
            TaskType type = l.task().type();
            long need = l.task().amount() * 60_000L;
            if (type == TaskType.DRY_SPELL) {
                for (Player p : ps) {
                    long since = Math.max(l.startedAt, lastDrinkAt.getOrDefault(p.getUniqueId(), 0L));
                    if (now - since >= need) {
                        completeLegendary(l, p);
                        break;
                    }
                }
            } else if (type == TaskType.LOW_HEALTH) {
                for (Player p : ps) {
                    Long since = lowSince.get(p.getUniqueId());
                    if (since == null) continue;
                    since = Math.max(since, l.startedAt);
                    if (now - since >= need) {
                        completeLegendary(l, p);
                        break;
                    }
                    long left = (need - (now - since)) / 1000;
                    p.sendActionBar(Component.text("♥ On the edge: hold on " + formatTime((int) left) + " more", NamedTextColor.RED));
                }
            }
        }
    }

    // ---- Cheers: blocks broken by everyone in 10 seconds, 1 sip each per 10 blocks
    private long cheersUntil;
    private int cheersBlocks;

    /** A block was broken: during Cheers it counts towards everyone's sips. */
    public void cheersBreak(Player p) {
        if (cheersUntil == 0 || paused || !isParticipant(p) || System.currentTimeMillis() >= cheersUntil) return;
        cheersBlocks++;
    }

    private void cheersTick() {
        if (cheersUntil == 0 || paused) return;
        long left = cheersUntil - System.currentTimeMillis();
        int sips = cheersBlocks / 10;
        if (left > 0) {
            Component bar = Component.text("CHEERS  ", NamedTextColor.GOLD, TextDecoration.BOLD)
                    .append(Component.text(cheersBlocks + " blocks broken = " + sips + " sip" + (sips == 1 ? "" : "s")
                            + " each  (" + (int) Math.ceil(left / 1000.0) + "s)", NamedTextColor.WHITE));
            for (Player p : Bukkit.getOnlinePlayers()) p.sendActionBar(bar);
            return;
        }
        cheersUntil = 0;
        if (sips == 0) {
            broadcast(Component.text("Cheers over: " + cheersBlocks + " blocks broken - nobody drinks!", NamedTextColor.GREEN));
            return;
        }
        broadcast(Component.text("Cheers over: " + cheersBlocks + " blocks broken. EVERYONE takes " + sips
                + " sip" + (sips == 1 ? "" : "s") + "!", NamedTextColor.GOLD, TextDecoration.BOLD));
        String punishment = sips == 1 ? "Take a sip" : "Take " + sips + " sips";
        for (Player p : participants()) {
            giveDrink(p, Tier.MYSTERY, punishment, sips, Component.text("cheers! " + cheersBlocks + " blocks", NamedTextColor.GRAY));
        }
    }

    // ---- Shrink: everyone half size for a few minutes
    private long shrinkUntil;

    /**
     * Half size (or back to normal). A transient, keyed modifier on SCALE: it's never saved with the
     * player, and taking it off can't touch anything else that changed their size.
     */
    private void setShrunk(Player p, boolean on) {
        org.bukkit.attribute.AttributeInstance a = p.getAttribute(org.bukkit.attribute.Attribute.SCALE);
        if (a == null) return;
        org.bukkit.NamespacedKey key = new org.bukkit.NamespacedKey(plugin, "shrink");
        a.removeModifier(key);
        if (on) a.addTransientModifier(new org.bukkit.attribute.AttributeModifier(key, -0.5,
                org.bukkit.attribute.AttributeModifier.Operation.ADD_SCALAR));
    }

    /** Shrink is over (or the game is): everyone back to full size. */
    private void endShrink() {
        shrinkUntil = 0;
        for (Player p : Bukkit.getOnlinePlayers()) setShrunk(p, false);
    }

    // ---- Double time (2x tick rate)
    private long doubleTimeUntil;
    private long doubleTimeStartedAt;

    /** Run the server at 2x speed for this many minutes (0 = back to normal). */
    private void setDoubleTime(int minutes) {
        try {
            if (minutes <= 0) {
                if (doubleTimeUntil != 0) {
                    Bukkit.getServerTickManager().setTickRate(20f);
                    doubleTimeUntil = 0;
                }
                return;
            }
            doubleTimeStartedAt = System.currentTimeMillis();
            Bukkit.getServerTickManager().setTickRate(40f);
            doubleTimeUntil = doubleTimeStartedAt + minutes * 60_000L;
            // Double time starts at night: same as /time set night
            for (org.bukkit.World w : Bukkit.getWorlds()) {
                if (w.getEnvironment() == org.bukkit.World.Environment.NORMAL) w.setTime(13000);
            }
            Effects.sound(Sound.BLOCK_BEACON_POWER_SELECT, 2f);
        } catch (Throwable t) {
            doubleTimeUntil = 0;
            log.warning("This server can't change the tick rate - Double time skipped.");
        }
    }

    /** Looks exactly like a normal round starting... */
    private void startJumpscare(Task disguise) {
        Tier tier = disguise.tier();
        Tier.Settings s = tierSettings.get(tier);
        beginRound(disguise, s.roundSeconds());
        scareAt = System.currentTimeMillis() + 4000 + random.nextInt(5000); // 4-9 seconds in
        Title title = Effects.small(
                Component.text(disguise.name(), tier.color(), TextDecoration.BOLD),
                Component.text("GO!  ", NamedTextColor.WHITE, TextDecoration.BOLD)
                        .append(Component.text("Losers: " + s.punishment(), tier.color())),
                Title.Times.times(Duration.ofMillis(100), Duration.ofSeconds(4), Duration.ofMillis(500)));
        for (Player p : Bukkit.getOnlinePlayers()) {
            p.showTitle(title);
            p.playSound(p.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1f, 1f);
        }
        broadcast(Component.text("[" + tier.upper() + "] ", tier.color(), TextDecoration.BOLD)
                .append(Component.text(disguise.name(), NamedTextColor.WHITE, TextDecoration.BOLD))
                .append(Component.text("  -  losers: " + s.punishment()
                        + "  (" + formatTime(s.roundSeconds()) + ")", NamedTextColor.GRAY)));
    }

    /**
     * The scare, in order: a pumpkin goes on your head, a heartbeat gets louder and
     * faster, a creeper hisses right behind you... then the scream. Nobody drinks.
     */
    private void jumpscare() {
        endRound();
        org.bukkit.SoundCategory master = org.bukkit.SoundCategory.MASTER; // the mob-volume slider can't turn it down
        List<Effects.Step> steps = new ArrayList<>();

        // 1. Pumpkin on
        steps.add(new Effects.Step(0, () -> {
            for (Player p : Bukkit.getOnlinePlayers()) {
                pumpkinOn(p);
                p.playSound(p.getLocation(), Sound.BLOCK_PUMPKIN_CARVE, master, 1f, 0.8f);
            }
        }));

        // 2. Heartbeat, louder and faster
        long[] gaps = {30, 16, 14, 12, 10, 9, 8, 7, 6, 5};
        for (int i = 0; i < gaps.length; i++) {
            final float volume = 0.15f + 0.85f * i / (gaps.length - 1);
            steps.add(new Effects.Step(gaps[i], () -> {
                for (Player p : Bukkit.getOnlinePlayers()) {
                    p.playSound(p.getLocation(), Sound.ENTITY_WARDEN_HEARTBEAT, master, volume, 1f);
                }
            }));
        }

        // 3. Silence... then a creeper hiss right behind you
        steps.add(new Effects.Step(16, () -> {
            for (Player p : Bukkit.getOnlinePlayers()) {
                Location behind = p.getLocation().subtract(p.getLocation().getDirection().setY(0).normalize().multiply(1.5));
                p.playSound(behind, Sound.ENTITY_CREEPER_PRIMED, master, 1f, 1f);
            }
        }));

        // 4. The scream: full volume, stacked, with the elder guardian face and darkness
        steps.add(new Effects.Step(30, () -> {
            for (Player p : Bukkit.getOnlinePlayers()) {
                try {
                    p.spawnParticle(Particle.ELDER_GUARDIAN, p.getLocation(), 1);
                } catch (Throwable ignored) { }
                p.playSound(p.getLocation(), Sound.ENTITY_ELDER_GUARDIAN_CURSE, master, 1f, 1f);
                for (int k = 0; k < 4; k++) {
                    p.playSound(p.getLocation(), Sound.ENTITY_GHAST_SCREAM, master, 1f, 0.65f + k * 0.05f);
                }
                p.playSound(p.getLocation(), Sound.ENTITY_GHAST_HURT, master, 1f, 0.6f);
                p.addPotionEffect(new PotionEffect(PotionEffectType.DARKNESS, 50, 0, false, false, false));
            }
        }));

        // 5. Pumpkins off, then the reveal
        steps.add(new Effects.Step(50, this::restoreAllHelmets));
        steps.add(new Effects.Step(10, () -> rollAgainSoon(80))); // no explanation - just carry on
        fxRunning = true;
        runFx(steps, 0);
    }

    // ---- The jumpscare pumpkin: worn for a few seconds, then the old helmet goes back on
    private final Map<UUID, org.bukkit.inventory.ItemStack> savedHelmets = new HashMap<>();
    private NamespacedKey scareKey;

    private NamespacedKey scareKey() {
        if (scareKey == null) scareKey = new NamespacedKey(plugin, "jumpscare_pumpkin");
        return scareKey;
    }

    public boolean isScarePumpkin(org.bukkit.inventory.ItemStack item) {
        if (item == null || item.getType() != Material.CARVED_PUMPKIN || !item.hasItemMeta()) return false;
        return item.getItemMeta().getPersistentDataContainer().has(scareKey(), org.bukkit.persistence.PersistentDataType.BYTE);
    }

    private void pumpkinOn(Player p) {
        if (savedHelmets.containsKey(p.getUniqueId())) return; // already wearing one
        org.bukkit.inventory.ItemStack old = p.getInventory().getHelmet();
        savedHelmets.put(p.getUniqueId(), old == null || old.getType().isAir() ? null : old.clone());
        org.bukkit.inventory.ItemStack pumpkin = new org.bukkit.inventory.ItemStack(Material.CARVED_PUMPKIN);
        org.bukkit.inventory.meta.ItemMeta meta = pumpkin.getItemMeta();
        meta.getPersistentDataContainer().set(scareKey(), org.bukkit.persistence.PersistentDataType.BYTE, (byte) 1);
        pumpkin.setItemMeta(meta);
        p.getInventory().setHelmet(pumpkin);
    }

    /** Take the pumpkin away and give back whatever helmet they had (into the inventory if the slot's taken). */
    public void restoreHelmet(Player p) {
        if (!savedHelmets.containsKey(p.getUniqueId())) return;
        if (p.isDead()) {
            // Wait until they've respawned
            Bukkit.getScheduler().runTaskLater(plugin, () -> { if (p.isOnline()) restoreHelmet(p); }, 20L);
            return;
        }
        org.bukkit.inventory.ItemStack old = savedHelmets.remove(p.getUniqueId());
        org.bukkit.inventory.PlayerInventory inv = p.getInventory();
        org.bukkit.inventory.ItemStack[] contents = inv.getContents();
        for (int i = 0; i < contents.length; i++) {
            if (isScarePumpkin(contents[i])) inv.setItem(i, null);
        }
        if (isScarePumpkin(p.getItemOnCursor())) p.setItemOnCursor(null);
        if (old == null) return;
        org.bukkit.inventory.ItemStack now = inv.getHelmet();
        if (now == null || now.getType().isAir()) {
            inv.setHelmet(old);
        } else {
            for (org.bukkit.inventory.ItemStack left : inv.addItem(old).values()) {
                p.getWorld().dropItemNaturally(p.getLocation(), left);
            }
        }
    }

    private void restoreAllHelmets() {
        for (UUID id : new ArrayList<>(savedHelmets.keySet())) {
            Player p = Bukkit.getPlayer(id);
            if (p != null) restoreHelmet(p); // offline players get theirs back when they quit (see onQuit)
        }
    }

    private List<Material> giftPool;

    /** Anything you could hold, minus admin blocks and spawn eggs. */
    private List<Material> giftPool() {
        if (giftPool != null) return giftPool;
        giftPool = new ArrayList<>();
        for (Material m : Material.values()) {
            try {
                if (m.name().startsWith("LEGACY_") || !m.isItem() || m.isAir()) continue;
                String k = m.getKey().getKey();
                if (k.contains("command_block") || k.startsWith("structure_") || k.startsWith("test_")
                        || k.endsWith("_spawn_egg") || k.equals("jigsaw") || k.equals("barrier") || k.equals("light")
                        || k.equals("debug_stick") || k.equals("knowledge_book") || k.equals("bedrock")
                        || k.equals("end_portal_frame") || k.equals("reinforced_deepslate") || k.equals("spawner")
                        || k.equals("trial_spawner") || k.equals("vault") || k.equals("petrified_oak_slab")) continue;
                giftPool.add(m);
            } catch (Throwable ignored) {
                // anything odd about this material: skip it
            }
        }
        return giftPool;
    }

    private static String prettyName(Material m) {
        String k = m.getKey().getKey().replace('_', ' ');
        return Character.toUpperCase(k.charAt(0)) + k.substring(1);
    }

    /** Hand one player a random item. Returns its name. */
    private String giveGift(Player p) {
        List<Material> pool = giftPool();
        if (pool.isEmpty()) return null;
        Material m = pool.get(random.nextInt(pool.size()));
        org.bukkit.inventory.ItemStack item = new org.bukkit.inventory.ItemStack(m, 1);
        for (org.bukkit.inventory.ItemStack left : p.getInventory().addItem(item).values()) {
            p.getWorld().dropItemNaturally(p.getLocation(), left); // full inventory: drop it at their feet
        }
        String name = prettyName(m);
        Effects.sound(p, Sound.BLOCK_CHEST_OPEN, 1f);
        Effects.sound(p, Sound.ENTITY_PLAYER_LEVELUP, 1.6f);
        Effects.particles(p, Particle.HAPPY_VILLAGER, 30, 0.8, 0);
        return name;
    }

    private long giftsUntil;

    private boolean giftTime() {
        return giftsUntil != 0 && System.currentTimeMillis() < giftsUntil;
    }

    /** Gift time (??? modifier): finishing a task earns you a free random item. */
    private void taskCompleted(Player p) {
        if (!giftTime() || paused) return;
        String name = giveGift(p);
        if (name == null) return;
        p.sendMessage(Component.text("[Gift time] ", NamedTextColor.GOLD, TextDecoration.BOLD)
                .append(Component.text("You got: ", NamedTextColor.WHITE))
                .append(Component.text(name, NamedTextColor.YELLOW, TextDecoration.BOLD)));
        broadcast(Component.text(p.getName() + " unwrapped " + name + ".", NamedTextColor.GOLD));
    }

    /** The undescribed ??? task: everyone opens a present with a random item in it. */
    private void giveGifts() {
        List<Material> pool = giftPool();
        if (pool.isEmpty()) return;
        List<String> lines = new ArrayList<>();
        for (Player p : participants()) {
            Material m = pool.get(random.nextInt(pool.size()));
            org.bukkit.inventory.ItemStack item = new org.bukkit.inventory.ItemStack(m, 1);
            for (org.bukkit.inventory.ItemStack left : p.getInventory().addItem(item).values()) {
                p.getWorld().dropItemNaturally(p.getLocation(), left); // full inventory: drop it at their feet
            }
            String name = prettyName(m);
            lines.add(p.getName() + ": " + name);
            p.showTitle(Effects.small(Component.text("A GIFT", NamedTextColor.GOLD, TextDecoration.BOLD),
                    Component.text("You got: ", NamedTextColor.WHITE).append(Component.text(name, NamedTextColor.YELLOW, TextDecoration.BOLD))));
            Effects.sound(p, Sound.BLOCK_CHEST_OPEN, 1f);
            Effects.sound(p, Sound.ENTITY_PLAYER_LEVELUP, 1.6f);
            Effects.particles(p, Particle.HAPPY_VILLAGER, 30, 0.8, 0);
        }
        broadcast(Component.text("??? Everyone got a gift! ", NamedTextColor.GOLD, TextDecoration.BOLD)
                .append(Component.text(String.join("  |  ", lines), NamedTextColor.WHITE)));
    }

    // ------------------------------------------------- turbo / regular / coin

    /** What the round's boss bar says. */
    private String barLabel() {
        if (current.type().isChat()) return chatQuestion;
        if (current.type() == TaskType.COINFLIP) return "HEADS or TAILS? Type it in chat";
        if (current.type() == TaskType.TURBO) {
            List<String> open = new ArrayList<>();
            for (TurboSub sub : turbo) if (!sub.done) open.add(sub.task().name());
            return "TURBO: " + String.join("  |  ", open);
        }
        return current.name();
    }

    /** Turbo round: several common/uncommon tasks at once, each one its own race. */
    private void startTurbo(Task task) {
        List<Player> ps = participants();
        List<Task> options = new ArrayList<>();
        for (Tier t : new Tier[]{Tier.COMMON, Tier.UNCOMMON}) {
            for (Task x : activePool().get(t)) {
                if (backgroundSafe(x.type()) && playableNow(x, ps.size())) options.add(x);
            }
        }
        Collections.shuffle(options, random);
        int n = Math.min(Math.max(2, task.amount()), options.size());
        if (n < 2) {
            state = State.IDLE;
            return;
        }
        beginRound(task, turboSeconds);
        for (int i = 0; i < n; i++) turbo.add(new TurboSub(new Challenge(options.get(i), ps)));
        updateBossBar();

        Effects.title(Component.text("TURBO ROUND", NamedTextColor.RED, TextDecoration.BOLD),
                Component.text(n + " tasks at once - each one is its own race!", NamedTextColor.WHITE), 5, 70, 10);
        Effects.sound(Sound.ENTITY_FIREWORK_ROCKET_LAUNCH, 1.2f);
        Effects.sound(Sound.ENTITY_PLAYER_LEVELUP, 1.5f);
        broadcast(Component.text("TURBO ROUND! ", NamedTextColor.RED, TextDecoration.BOLD)
                .append(Component.text(n + " tasks at once. First to finish each one wins it, and the losers drink for each ("
                        + formatTime(turboSeconds) + "):", NamedTextColor.GRAY)));
        for (TurboSub sub : turbo) {
            Tier t = sub.task().tier();
            Bukkit.broadcast(Component.text("   ▸ " + sub.task().name(), t.color(), TextDecoration.BOLD)
                    .append(Component.text("  - losers: " + tierSettings.get(t).punishment(), NamedTextColor.GRAY)
                            .decoration(TextDecoration.BOLD, false)));
        }
    }

    private void turboTick() {
        for (TurboSub sub : new ArrayList<>(turbo)) {
            if (sub.done || !sub.task().type().isPolled()) continue;
            for (Player p : participants()) {
                if (sub.challenge.checkPolled(p)) {
                    turboWin(sub, p);
                    if (state != State.ACTIVE) return;
                    break;
                }
            }
        }
    }

    private void turboWin(TurboSub sub, Player winner) {
        if (sub.done || state != State.ACTIVE) return;
        sub.done = true;
        Task t = sub.task();
        Tier tier = t.tier();
        Tier.Settings s = tierSettings.get(tier);
        boolean dbl = doubleRounds > 0;
        boolean allDone = turbo.stream().allMatch(x -> x.done);
        List<Player> losers = losersFor(winner);
        if (allDone) {
            endRound();
            consumeModifiers();
        } else {
            updateBossBar();
        }
        awardWin(winner, t, s.points(), 0, false);
        String punishment = s.punishment() + (dbl ? " ×2" : "");
        broadcast(Component.text("TURBO: ", NamedTextColor.RED, TextDecoration.BOLD)
                .append(Component.text(winner.getName(), NamedTextColor.GREEN, TextDecoration.BOLD))
                .append(Component.text(" won ", NamedTextColor.GOLD))
                .append(Component.text(t.name(), tier.color()))
                .append(Component.text("! Losers: ", NamedTextColor.GOLD))
                .append(Component.text(punishment, tier.color(), TextDecoration.BOLD)));
        Effects.sound(winner, Sound.ENTITY_PLAYER_LEVELUP, 1.2f);
        for (Player p : losers) {
            giveDrink(p, tier, punishment, s.sips() * (dbl ? 2 : 1),
                    Component.text(winner.getName() + " won " + t.name(), NamedTextColor.GRAY));
        }
        if (allDone) broadcast(Component.text("Turbo round complete!", NamedTextColor.GREEN));
    }

    /** "A Regular Task": the loser gets one mildly annoying effect for a few minutes. No drink. */
    private void applyDebuff(Player p, String why) {
        Object[][] options = {
                {PotionEffectType.SLOWNESS, 0, "Slowness", "you walk like you're in honey"},
                {PotionEffectType.MINING_FATIGUE, 0, "Mining Fatigue", "everything takes longer to break"},
                {PotionEffectType.WEAKNESS, 0, "Weakness", "you hit like a wet noodle"},
                {PotionEffectType.HUNGER, 0, "Hunger", "better find some snacks"},
                {PotionEffectType.GLOWING, 0, "Glowing", "everyone can see you through walls"},
                {PotionEffectType.DARKNESS, 0, "Darkness", "who turned the lights off?"},
        };
        Object[] pick = options[random.nextInt(options.length)];
        p.addPotionEffect(new PotionEffect((PotionEffectType) pick[0], debuffSeconds * 20, (Integer) pick[1]));
        String name = (String) pick[2];
        broadcast(Component.text(p.getName(), NamedTextColor.RED, TextDecoration.BOLD)
                .append(Component.text(" " + why + " and gets: ", NamedTextColor.GOLD))
                .append(Component.text(name + " for " + formatTime(debuffSeconds), NamedTextColor.LIGHT_PURPLE, TextDecoration.BOLD)));
        p.showTitle(Effects.small(Component.text(name.toUpperCase(Locale.ROOT), NamedTextColor.LIGHT_PURPLE, TextDecoration.BOLD),
                Component.text("So much for a regular task - " + pick[3], NamedTextColor.WHITE)));
        Effects.sound(p, Sound.ENTITY_WITCH_CELEBRATE, 1f);
    }

    public boolean coinOpen() {
        return coinOpen;
    }

    /** Heads or tails: everyone has a few seconds to call it in chat. */
    private void startCoin(Task task) {
        beginRound(task, coinSeconds);
        coinCalls.clear();
        coinOpen = true;
        Tier.Settings s = tierSettings.get(task.tier());
        Effects.title(Component.text("HEADS or TAILS?", NamedTextColor.GOLD, TextDecoration.BOLD),
                Component.text("Type it in chat - " + coinSeconds + " seconds! Wrong call: " + s.punishment(),
                        NamedTextColor.WHITE), 0, coinSeconds * 20, 5);
        Effects.sound(Sound.BLOCK_NOTE_BLOCK_BELL, 1.2f);
        broadcast(Component.text("HEADS or TAILS? ", NamedTextColor.GOLD, TextDecoration.BOLD)
                .append(Component.text("Type heads or tails in chat in the next " + coinSeconds
                        + " seconds. Wrong call, or no call: " + s.punishment(), NamedTextColor.GRAY)));
    }

    /** A player called it (main thread). The first call is final. */
    public void coinCall(Player p, boolean heads) {
        if (paused || !coinOpen || state != State.ACTIVE || !isParticipant(p)) return;
        if (coinCalls.putIfAbsent(p.getUniqueId(), heads) != null) {
            p.sendMessage(Component.text("You've already called it - no changing.", NamedTextColor.RED));
            return;
        }
        p.sendMessage(Component.text("Locked in: " + (heads ? "HEADS" : "TAILS"), NamedTextColor.GREEN));
        Effects.sound(p, Sound.UI_BUTTON_CLICK, 1f);
    }

    /** Time's up: flip the coin, and everyone who called wrong (or didn't call) drinks. */
    private void resolveCoin() {
        Task task = current;
        Tier tier = task.tier();
        Tier.Settings s = tierSettings.get(tier);
        boolean dbl = doubleRounds > 0;
        Map<UUID, Boolean> calls = new HashMap<>(coinCalls);
        endRound();
        consumeModifiers();
        boolean heads = random.nextBoolean();
        String result = heads ? "HEADS" : "TAILS";

        List<Effects.Step> steps = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            final boolean show = i % 2 == 0;
            final float pitch = 0.8f + i * 0.08f;
            steps.add(new Effects.Step(i == 0 ? 0 : 3 + i / 3, () -> {
                Effects.title(Component.text(show ? "HEADS" : "TAILS", NamedTextColor.GRAY, TextDecoration.BOLD),
                        Component.text("flipping...", NamedTextColor.DARK_GRAY), 0, 15, 0);
                Effects.sound(Sound.BLOCK_NOTE_BLOCK_HAT, pitch);
            }));
        }
        steps.add(new Effects.Step(12, () -> {
            Effects.title(Component.text(result + "!", NamedTextColor.GOLD, TextDecoration.BOLD), Component.empty(), 0, 40, 10);
            Effects.sound(Sound.BLOCK_ANVIL_LAND, 1.4f);
            broadcast(Component.text("The coin landed on ", NamedTextColor.GRAY)
                    .append(Component.text(result, NamedTextColor.GOLD, TextDecoration.BOLD)));
        }));
        steps.add(new Effects.Step(30, () -> {
            String punishment = s.punishment() + (dbl ? " ×2" : "");
            List<String> safe = new ArrayList<>();
            for (Player p : participants()) {
                Boolean call = calls.get(p.getUniqueId());
                if (call != null && call == heads) {
                    safe.add(p.getName());
                    stat(p).points += s.points();
                    if (teams.enabled()) teams.addPoints(teams.sideOf(p), s.points());
                    refreshScore(p);
                    p.showTitle(Effects.small(Component.text("SAFE!", NamedTextColor.GREEN, TextDecoration.BOLD),
                            Component.text("You called " + result, NamedTextColor.WHITE)));
                    Effects.sound(p, Sound.ENTITY_PLAYER_LEVELUP, 1.4f);
                } else {
                    giveDrink(p, tier, punishment, s.sips() * (dbl ? 2 : 1),
                            Component.text(call == null ? "you didn't call it" : "you called " + (heads ? "tails" : "heads"),
                                    NamedTextColor.GRAY));
                }
            }
            refreshTeamScores();
            broadcast(Component.text(safe.isEmpty() ? "Nobody called it right. Everyone: " + punishment
                    : "Safe: " + String.join(", ", safe) + ". Everyone else: " + punishment, NamedTextColor.GOLD));
        }));
        fxRunning = true;
        runFx(steps, 0);
    }

    // ---------------------------------------------------------------- arena

    /** Every half-second during an Arena round: the warning countdown, then who's left. */
    private void arenaTick() {
        if (!arena.started()) {
            long left = arenaFightAt - System.currentTimeMillis();
            if (left > 0) {
                int secs = (int) Math.ceil(left / 1000.0);
                Effects.title(Component.text("ARENA", NamedTextColor.DARK_RED, TextDecoration.BOLD),
                        Component.text("Teleporting everyone together in " + secs + "...", NamedTextColor.WHITE), 0, 15, 0);
                if (secs != arenaLastCount) {
                    arenaLastCount = secs;
                    Effects.sound(Sound.BLOCK_NOTE_BLOCK_BASEDRUM, 0.7f);
                }
                return;
            }
            if (!arena.start(participants(), arenaRadius)) {
                endRound();
                broadcast(Component.text("Arena needs at least 2 players - round cancelled.", NamedTextColor.GRAY));
                return;
            }
            Effects.title(Component.text("FIGHT!", NamedTextColor.RED, TextDecoration.BOLD),
                    Component.text("Brawl to the death - first to die drinks the most", NamedTextColor.WHITE), 0, 50, 10);
            Effects.sound(Sound.ENTITY_ENDER_DRAGON_GROWL, 1.2f);
            Effects.sound(Sound.ITEM_GOAT_HORN_SOUND_0, 1f);
            return;
        }
        int left = arena.alive().size();
        Component bar = Component.text("⚔ ARENA  ", NamedTextColor.DARK_RED, TextDecoration.BOLD)
                .append(Component.text(left + " still standing", NamedTextColor.WHITE));
        for (Player p : Bukkit.getOnlinePlayers()) p.sendActionBar(bar);
    }

    /** The fight is over when one player (or one team) is left. */
    private void checkArenaEnd() {
        if (state != State.ACTIVE || current == null || current.type() != TaskType.ARENA || !arena.started()) return;
        List<Player> left = new ArrayList<>();
        for (UUID id : arena.alive()) {
            Player p = Bukkit.getPlayer(id);
            if (p != null) left.add(p);
        }
        boolean over = left.size() <= 1;
        if (!over && teams.enabled()) {
            over = true;
            for (Player p : left) if (!teams.sameTeam(p, left.get(0))) over = false;
        }
        if (over) finishArena(left.isEmpty() ? null : left.get(0), false);
    }

    private static String ordinal(int n) {
        return n == 1 ? "1st" : n == 2 ? "2nd" : n == 3 ? "3rd" : n + "th";
    }

    /** Hand out the win and the drinks: first to die drinks the tier's full punishment, later deaths less. */
    private void finishArena(Player winner, boolean timedOut) {
        Task task = current;
        Tier tier = task.tier();
        Tier.Settings s = tierSettings.get(tier);
        long elapsed = System.currentTimeMillis() - roundStartedAt;
        boolean dbl = doubleRounds > 0;
        List<UUID> order = arena.deathOrder();
        List<UUID> survivors = arena.alive();
        endRound(); // sends the survivors back and restores keep-inventory
        consumeModifiers();

        if (timedOut) {
            broadcast(Component.text("Time's up in the arena - nobody finished the job. Survivors: Take 3 sips.", NamedTextColor.RED));
        } else if (winner != null) {
            awardWin(winner, task, s.points(), elapsed, false);
            Effects.celebrate(winner, tier);
            broadcast(Component.text("⚔ ", NamedTextColor.DARK_RED)
                    .append(teams.enabled()
                            ? Component.text(teams.sideOf(winner).label, teams.sideOf(winner).color, TextDecoration.BOLD)
                            : Component.text(winner.getName(), NamedTextColor.GREEN, TextDecoration.BOLD))
                    .append(Component.text(teams.enabled() ? " wins the arena!" : " is the last one standing!", NamedTextColor.GOLD)));
        } else {
            broadcast(Component.text("The arena ended with nobody left standing.", NamedTextColor.GRAY));
        }

        int deaths = order.size();
        for (int i = 0; i < deaths; i++) {
            Player p = Bukkit.getPlayer(order.get(i));
            if (p == null) continue;
            int amount = Math.max(1, (int) Math.round(s.sips() * (deaths - i) / (double) deaths));
            String punishment = i == 0 ? s.punishment() : "Take " + amount + " sip" + (amount == 1 ? "" : "s");
            if (dbl) {
                punishment += " ×2";
                amount *= 2;
            }
            giveDrink(p, tier, punishment, amount,
                    Component.text(ordinal(i + 1) + " to die", NamedTextColor.GRAY));
        }
        if (timedOut) {
            for (UUID id : survivors) {
                Player p = Bukkit.getPlayer(id);
                if (p != null) giveDrink(p, tier, "Take 3 sips", 3, Component.text("nobody won the arena", NamedTextColor.GRAY));
            }
        }
    }

    private void timeout() {
        if (state != State.ACTIVE) return;
        if (current.type() == TaskType.ARENA) {
            finishArena(null, true);
            return;
        }
        if (current.type() == TaskType.COINFLIP) {
            resolveCoin();
            return;
        }
        if (current.type() == TaskType.TURBO) {
            long leftOver = turbo.stream().filter(t -> !t.done).count();
            endRound();
            consumeModifiers();
            broadcast(Component.text("Turbo round over - " + leftOver + " task" + (leftOver == 1 ? "" : "s")
                    + " left unfinished. Everyone: " + timeoutPunishment, NamedTextColor.RED));
            for (Player p : participants()) {
                giveDrink(p, Tier.COMMON, timeoutPunishment, timeoutSips, Component.text("time's up", NamedTextColor.GRAY));
            }
            return;
        }
        Task task = current;
        Tier tier = task.tier();
        Tier.Settings s = tierSettings.get(tier);
        boolean wasLastOne = lastOneRound;
        boolean wasDebuff = debuffRound;
        Set<UUID> done = new LinkedHashSet<>(finished);
        if (task.type().isChat()) {
            broadcast(Component.text("Nobody got it. The answer was: ", NamedTextColor.GRAY)
                    .append(Component.text(chatAnswerShown, NamedTextColor.WHITE, TextDecoration.BOLD)));
        }
        endRound();
        consumeModifiers();
        if (wasLastOne && wasDebuff) {
            broadcast(Component.text("Time's up on \"" + task.name() + "\"! Everyone who didn't finish gets the surprise.", NamedTextColor.RED));
            for (Player p : participants()) {
                if (!done.contains(p.getUniqueId())) applyDebuff(p, "didn't finish " + task.name());
            }
        } else if (wasLastOne) {
            broadcast(Component.text("Time's up on \"" + task.name() + "\"! Everyone who didn't finish: "
                    + s.punishment(), NamedTextColor.RED));
            for (Player p : participants()) {
                if (done.contains(p.getUniqueId())) continue;
                stat(p).lastPlaces++;
                giveDrink(p, tier, s.punishment(), s.sips(), Component.text("didn't finish", NamedTextColor.GRAY));
            }
        } else if (timeoutEnabled) {
            broadcast(Component.text("Time's up! Nobody finished \"" + task.name() + "\" - everyone: "
                    + timeoutPunishment, NamedTextColor.RED));
            for (Player p : participants()) {
                giveDrink(p, Tier.COMMON, timeoutPunishment, timeoutSips,
                        Component.text("time's up", NamedTextColor.GRAY));
            }
        } else {
            broadcast(Component.text("Time's up! Nobody finished \"" + task.name() + "\".", NamedTextColor.YELLOW));
        }
    }

    void giveDrink(Player p, Tier tier, String punishment, int amount, Component reason) {
        giveDrink(p, tier, punishment, amount, reason, true);
    }

    private void giveDrink(Player p, Tier tier, String punishment, int amount, Component reason, boolean propagate) {
        stat(p).sips += amount;
        refreshScore(p);
        refreshTeamScores();
        Effects.drink(p, tier, punishment, reason);
        lastDrinkAt.put(p.getUniqueId(), System.currentTimeMillis()); // breaks a dry spell
        if (amount > 0) handle(p, TaskType.SIPS, "sips", amount);    // "first to 60 sips"
        // Drinking buddies: the other one drinks too
        if (propagate && buddyA != null && System.currentTimeMillis() < buddiesUntil) {
            UUID other = p.getUniqueId().equals(buddyA) ? buddyB : p.getUniqueId().equals(buddyB) ? buddyA : null;
            Player buddy = other == null ? null : Bukkit.getPlayer(other);
            if (buddy != null && isParticipant(buddy)) {
                giveDrink(buddy, tier, punishment, amount,
                        Component.text("drinking buddy: " + p.getName(), NamedTextColor.GRAY), false);
            }
        }
    }

    private void endRound() {
        boolean wasHitman = current != null && current.type() == TaskType.HITMAN;
        boolean wasBoss = current != null && current.type() == TaskType.BOSS;
        boolean wasArena = current != null && current.type() == TaskType.ARENA;
        state = State.IDLE;
        current = null;
        round = null;
        lastOneRound = false;
        finished.clear();
        chatAnswers = null;
        coinOpen = false;
        debuffRound = false;
        turbo.clear();
        if (wasHitman) hitman.cleanup();
        if (wasBoss) boss.cleanup();
        if (wasArena) arena.finish();
        if (pollTask != null) pollTask.cancel();
        pollTask = null;
        for (Player p : Bukkit.getOnlinePlayers()) p.hideBossBar(bossBar);
        saveSoon(); // (next tick: after this round's drinks are handed out)
    }

    /** Cancel the current spin or round with no drinks. */
    public boolean stop() {
        pausePending = false;
        doResume(false); // stopping a paused round un-pauses it
        if (state == State.IDLE && fxRunning && openingPending) {
            // Stopping during the intro
            stopFx();
            cancelOpening();
            setAutoSpin(0, false);
            broadcast(Component.text("Start cancelled.", NamedTextColor.GRAY));
            return true;
        }
        if (state == State.IDLE) return false;
        if (spinTask != null) spinTask.cancel();
        if (openingPending) cancelOpening();
        endRound();
        broadcast(Component.text("Round cancelled - no drinks this time.", NamedTextColor.GRAY));
        return true;
    }

    // ===================================================== background legendary

    private void startBackgroundTicker() {
        if (backgroundTask != null) backgroundTask.cancel();
        backgroundTask = Bukkit.getScheduler().runTaskTimer(plugin, this::backgroundTick, 10L, 10L);
    }

    /** Legendary tasks not already running (in a story game: the chapter's side legendaries that can roll now). */
    private List<Task> availableLegendaries() {
        List<Task> out = new ArrayList<>();
        int players = storyActive ? participants().size() : 0;
        for (Task t : activePool().get(Tier.LEGENDARY)) {
            boolean active = false;
            for (ActiveLegendary l : legendaries) if (l.task().equals(t)) active = true;
            if (!active && (!storyActive || playableNow(t, players))) out.add(t);
        }
        return out;
    }

    private void startLegendary(Task task) {
        startLegendary(task, true);
    }

    private void startLegendary(Task task, boolean announce) {
        startLegendary(task, announce, StoryMode.Kind.SIDE);
    }

    private void startLegendary(Task task, boolean announce, StoryMode.Kind kind) {
        List<Player> ps = participants();
        ActiveLegendary l = new ActiveLegendary(new Challenge(task, ps), kind);
        // A story "find it" legendary: whoever is already standing in it wins on the next poll
        if (kind == StoryMode.Kind.STORY && task.type() == TaskType.STRUCTURE) l.challenge.armAll(ps);
        legendaries.add(l);
        if (kind == StoryMode.Kind.SIDE) nextLegendaryAt = System.currentTimeMillis() + legendaryIntervalMs;
        if (kind != StoryMode.Kind.SIDE) story.onRevealed(task);
        updateLegendaryBars();
        Tier.Settings s = tierSettings.get(Tier.LEGENDARY);
        updateLegendaryBars();
        if (!announce) return; // the opening reveal already showed it
        if (kind == StoryMode.Kind.MILESTONE) {
            // No animation for a milestone: a chat line, and a short title if nothing else is on screen
            Tier.Settings e = tierSettings.get(Tier.EPIC);
            if (state == State.IDLE && !fxRunning) {
                Effects.title(Component.text("▶ " + task.name(), Tier.EPIC.color(), TextDecoration.BOLD),
                        Component.text("Milestone - first to do it: everyone else " + e.punishment().toLowerCase(Locale.ROOT),
                                NamedTextColor.WHITE), 5, 50, 10);
            }
            Effects.sound(Sound.BLOCK_NOTE_BLOCK_CHIME, 1.2f);
            broadcast(Component.text("▶ MILESTONE: ", Tier.EPIC.color(), TextDecoration.BOLD)
                    .append(Component.text(task.name(), NamedTextColor.WHITE, TextDecoration.BOLD))
                    .append(Component.text("  - first to do it: everyone else " + e.punishment().toLowerCase(Locale.ROOT) + ".",
                            NamedTextColor.GRAY)));
            return;
        }
        if (kind == StoryMode.Kind.STORY) {
            Effects.title(
                    Component.text("★ " + task.name() + " ★", NamedTextColor.GOLD, TextDecoration.BOLD),
                    Component.text("Story legendary - first to finish wins. Losers: ", NamedTextColor.WHITE)
                            .append(Component.text(s.punishment(), NamedTextColor.GOLD, TextDecoration.BOLD)),
                    5, 80, 15);
            broadcast(Component.text("★ STORY LEGENDARY: ", NamedTextColor.GOLD, TextDecoration.BOLD)
                    .append(Component.text(task.name(), NamedTextColor.YELLOW, TextDecoration.BOLD))
                    .append(Component.text("  - first to finish: everyone else "
                            + s.punishment().toLowerCase(Locale.ROOT) + ". This one can't be skipped.", NamedTextColor.GRAY)));
            return;
        }
        Effects.title(
                Component.text("★ " + task.name() + " ★", NamedTextColor.GOLD, TextDecoration.BOLD),
                Component.text("Background challenge - first to finish wins. Losers: ", NamedTextColor.WHITE)
                        .append(Component.text(s.punishment(), NamedTextColor.GOLD, TextDecoration.BOLD)),
                5, 80, 15);
        broadcast(Component.text("★ NEW LEGENDARY: ", NamedTextColor.GOLD, TextDecoration.BOLD)
                .append(Component.text(task.name(), NamedTextColor.YELLOW, TextDecoration.BOLD))
                .append(Component.text("  (" + legendaries.size() + " running) - first to finish: everyone else "
                        + s.punishment().toLowerCase(Locale.ROOT) + ".", NamedTextColor.GRAY)));
    }

    /** The hard cap: warnings, the clock on the sidebar, and the end of the game. */
    private void gameClockTick() {
        if (gameEndsAt == 0 || objective == null) return;
        long left = gameEndsAt - System.currentTimeMillis();
        if (left <= 0) {
            broadcast(Component.text("TIME! The game is over.", NamedTextColor.GOLD, TextDecoration.BOLD));
            endGame();
            return;
        }
        int secs = (int) (left / 1000);
        objective.displayName(Component.text("Total sips  ", NamedTextColor.GOLD, TextDecoration.BOLD)
                .append(Component.text(String.format("%d:%02d:%02d", secs / 3600, (secs / 60) % 60, secs % 60),
                        secs < 300 ? NamedTextColor.RED : NamedTextColor.WHITE)));
        int mins = (int) Math.ceil(left / 60_000.0);
        if (mins != lastWarnedMinute && (mins == 30 || mins == 15 || mins == 5 || mins == 1)) {
            lastWarnedMinute = mins;
            Effects.title(Component.empty(), Component.text(mins + " minute" + (mins == 1 ? "" : "s") + " left in the game!",
                    NamedTextColor.GOLD), 5, 50, 10);
            Effects.sound(Sound.BLOCK_NOTE_BLOCK_BELL, 1f);
            broadcast(Component.text(mins + " minute" + (mins == 1 ? "" : "s") + " left in the game!", NamedTextColor.GOLD, TextDecoration.BOLD));
        }
    }

    /** Body swap is over: everyone back to where they really were. */
    private void returnSwapped() {
        swapReturnAt = 0;
        for (Map.Entry<UUID, Location> e : swapOrigins.entrySet()) {
            Player p = Bukkit.getPlayer(e.getKey());
            if (p == null || p.isDead()) continue;
            p.setFallDistance(0);
            p.teleport(e.getValue());
            Effects.sound(p, Sound.ENTITY_ENDERMAN_TELEPORT, 1.2f);
        }
        if (!swapOrigins.isEmpty()) broadcast(Component.text("Body swap over - everyone's back where they were.", NamedTextColor.GRAY));
        swapOrigins.clear();
    }

    private void backgroundTick() {
        cheersTick();
        if (!paused) specialLegendaryTick();
        if (!paused) gameClockTick();
        if (swapReturnAt != 0 && !paused && System.currentTimeMillis() >= swapReturnAt
                && !(current != null && current.type() == TaskType.ARENA && arena.started())) {
            returnSwapped(); // (waits until an arena fight is over, so nobody is pulled out mid-fight)
        }
        if (giftsUntil != 0 && !paused && System.currentTimeMillis() >= giftsUntil) {
            giftsUntil = 0;
            broadcast(Component.text("Gift time is over.", NamedTextColor.GRAY));
        }
        if (doubleTimeUntil != 0 && !paused && System.currentTimeMillis() >= doubleTimeUntil) {
            setDoubleTime(0);
            broadcast(Component.text("Double time is over - back to normal speed.", NamedTextColor.GRAY));
        }
        if (shrinkUntil != 0 && !paused && System.currentTimeMillis() >= shrinkUntil) {
            endShrink();
            broadcast(Component.text("Shrink is over - everyone's back to full size.", NamedTextColor.GRAY));
        }
        if (pausePending && state != State.SPINNING && !fxRunning) doPause();
        autoRollTick();
        if (paused) {
            Component bar = Component.text("⏸ PAUSED", NamedTextColor.YELLOW, TextDecoration.BOLD)
                    .append(Component.text("  -  /drink resume to carry on", NamedTextColor.WHITE));
            for (Player p : Bukkit.getOnlinePlayers()) p.sendActionBar(bar);
            return;
        }
        List<Player> ps = participants();
        if (storyActive) {
            story.tick(ps);
            // Story legendaries wait until nothing else is going on, then get the full reveal
            if (story.hasPendingReveal() && state == State.IDLE && !fxRunning && !ps.isEmpty()) {
                Task next = story.nextReveal();
                if (next != null) revealStoryLegendary(next);
            }
        }
        // Add a new one every interval (never on top of a spin animation)
        if (legendaryDue() && sessionStarted && state != State.SPINNING && !fxRunning && !participants().isEmpty()) {
            revealLegendaryInBackground();
        }
        rules.tick(ps);
        compassTick(ps);
        if (buddyA != null && System.currentTimeMillis() >= buddiesUntil) {
            buddyA = buddyB = null;
            broadcast(Component.text("The drinking buddies are free.", NamedTextColor.GRAY));
        }
        if (streakKey != null && streakCount >= fireStreak) {
            for (Player hot : ps) if (isOnFire(hot)) Effects.particles(hot, Particle.FLAME, 6, 0.3, 0.02);
        }
        if (legendaries.isEmpty()) {
            if (storyActive) updateLegendaryBars(); // the story header stays on the sidebar
            return;
        }
        updateLegendaryBars();
        for (ActiveLegendary l : new ArrayList<>(legendaries)) {
            if (!l.task().type().isPolled()) continue;
            for (Player p : participants()) {
                if (l.challenge.checkPolled(p)) {
                    completeLegendary(l, p);
                    break;
                }
            }
        }
    }

    // The running legendaries are listed on the sidebar, under everyone's sips
    private final BossBar legendBar = BossBar.bossBar(Component.empty(), 1f, BossBar.Color.YELLOW, BossBar.Overlay.PROGRESS);
    private final Map<String, Integer> legendLines = new HashMap<>(); // sidebar entry -> score (its position)
    private int marqueeStep;               // long legendary names scroll along by one letter each update

    /** Text that fits, or a scrolling window over it if it's too long ("ticker tape"). */
    private static String marquee(String s, int width, int step) {
        if (s.length() <= width) return s;
        String loop = s + "   •   ";
        int offset = step % loop.length();
        return (loop + loop).substring(offset, offset + width);
    }

    private void updateLegendaryBars() {
        for (Player p : Bukkit.getOnlinePlayers()) p.hideBossBar(legendBar); // (older versions showed a bar)
        if (objective == null || scoreboard == null) return;

        // Build the lines. Negative scores keep them below every player (sips are never negative).
        Map<String, Integer> lines = new java.util.LinkedHashMap<>();
        Map<String, Component> text = new HashMap<>();
        if (storyActive) {
            // Story: the chapter, the story legendary, the milestone, then the side legendaries
            marqueeStep++;
            String header = story.sidebarHeader();
            lines.put(header, -1);
            text.put(header, Component.text(header, NamedTextColor.GOLD, TextDecoration.BOLD));
            int score = -2;
            for (StoryMode.Kind kind : new StoryMode.Kind[]{StoryMode.Kind.STORY, StoryMode.Kind.MILESTONE, StoryMode.Kind.SIDE}) {
                for (ActiveLegendary l : legendaries) {
                    if (l.kind != kind) continue;
                    String prefix = kind == StoryMode.Kind.MILESTONE ? " ▶ " : " ";
                    String entry = prefix + marquee(l.task().name(), 24, marqueeStep);
                    while (lines.containsKey(entry)) entry = entry + " ";
                    lines.put(entry, score--);
                    text.put(entry, Component.text(entry, kind == StoryMode.Kind.STORY ? NamedTextColor.GOLD
                            : kind == StoryMode.Kind.MILESTONE ? Tier.EPIC.color() : NamedTextColor.YELLOW));
                }
            }
            if (legendaryBackground && legendaryAutoStart && sideCount() < sideCap() && story.started()
                    && !story.pool().get(Tier.LEGENDARY).isEmpty()) { // (none in a chapter without side legendaries, e.g. the End)
                long left = Math.max(0, nextLegendaryAt - System.currentTimeMillis());
                String next = " next ★ in " + formatTime((int) (left / 1000));
                lines.put(next, score);
                text.put(next, Component.text(next, NamedTextColor.GRAY));
            }
        } else if (!legendaries.isEmpty()) {
            // All of them, one per line. Names too long for the sidebar scroll along.
            marqueeStep++;
            String header = endsOnLegendaries()
                    ? "★ Legendaries " + legendariesDone + "/" + endAfterLegendaries + " done"
                    : "★ Legendaries";
            lines.put(header, -1);
            text.put(header, Component.text(header, NamedTextColor.GOLD, TextDecoration.BOLD));
            int score = -2;
            for (ActiveLegendary l : legendaries) {
                String entry = " " + marquee(l.task().name(), 24, marqueeStep);
                while (lines.containsKey(entry)) entry = entry + " ";
                lines.put(entry, score--);
                text.put(entry, Component.text(entry, NamedTextColor.YELLOW));
            }
            if (legendaryAutoStart && sideCount() < sideCap()) {
                long left = Math.max(0, nextLegendaryAt - System.currentTimeMillis());
                String next = " next ★ in " + formatTime((int) (left / 1000));
                lines.put(next, score);
                text.put(next, Component.text(next, NamedTextColor.GRAY));
            }
        }

        // Remove lines that changed or went away, then add the new ones
        for (String old : new ArrayList<>(legendLines.keySet())) {
            if (!lines.containsKey(old) || !lines.get(old).equals(legendLines.get(old))) {
                scoreboard.resetScores(old);
                legendLines.remove(old);
            }
        }
        for (Map.Entry<String, Integer> e : lines.entrySet()) {
            if (legendLines.containsKey(e.getKey())) continue;
            org.bukkit.scoreboard.Score sc = objective.getScore(e.getKey());
            sc.setScore(e.getValue());
            try {
                sc.customName(text.get(e.getKey()));                                   // coloured text
                sc.numberFormat(io.papermc.paper.scoreboard.numbers.NumberFormat.blank()); // no number on the right
            } catch (Throwable ignored) {
                // older API: the line still shows, just plain and with its number
            }
            legendLines.put(e.getKey(), e.getValue());
        }
    }

    private void completeLegendary(ActiveLegendary l, Player winner) {
        if (!legendaries.contains(l)) return;
        Task task = l.task();
        boolean milestone = l.kind == StoryMode.Kind.MILESTONE;
        Tier tier = milestone ? Tier.EPIC : Tier.LEGENDARY; // milestones play for Epic stakes
        Tier.Settings s = tierSettings.get(tier);
        endLegendary(l);

        awardWin(winner, task, s.points(), 0, true);
        if (milestone) stat(winner).legendaryWins--; // (a milestone isn't a legendary: no Legendary Hunter credit)
        Component who = teams.enabled()
                ? teams.losersLabel(teams.sideOf(winner))
                : Component.text("Everyone else", NamedTextColor.GOLD, TextDecoration.BOLD);
        if (milestone) {
            broadcast(Component.text("▶ ", tier.color())
                    .append(Component.text(winner.getName(), NamedTextColor.GREEN, TextDecoration.BOLD))
                    .append(Component.text(" reached the milestone ", tier.color(), TextDecoration.BOLD))
                    .append(Component.text(task.name(), NamedTextColor.WHITE, TextDecoration.BOLD))
                    .append(Component.text("! ", tier.color(), TextDecoration.BOLD))
                    .append(who)
                    .append(Component.text(": " + s.punishment(), tier.color(), TextDecoration.BOLD)));
        } else {
            broadcast(Component.text("★★★ ", NamedTextColor.GOLD)
                    .append(Component.text(winner.getName(), NamedTextColor.GREEN, TextDecoration.BOLD))
                    .append(Component.text(" completed the LEGENDARY ", NamedTextColor.GOLD, TextDecoration.BOLD))
                    .append(Component.text(task.name(), NamedTextColor.YELLOW, TextDecoration.BOLD))
                    .append(Component.text("! ", NamedTextColor.GOLD, TextDecoration.BOLD))
                    .append(who)
                    .append(Component.text(": " + s.punishment() + " ★★★", NamedTextColor.GOLD, TextDecoration.BOLD)));
        }
        Effects.sound(Sound.UI_TOAST_CHALLENGE_COMPLETE, 0.8f);
        Effects.celebrate(winner, tier);
        for (Player p : losersFor(winner)) {
            giveDrink(p, tier, s.punishment(), s.sips(),
                    Component.text(winner.getName() + (milestone ? " reached the milestone" : " got the legendary"), NamedTextColor.GRAY));
        }

        if (!l.side()) {
            // A story beat: the story moves on (and never counts towards end-after-legendaries)
            if (storyActive) story.onBeatComplete(task, l.kind, winner);
            updateLegendaryBars();
            return;
        }

        // The game ends once enough legendaries are done
        legendariesDone++;
        if (endsOnLegendaries() && legendariesDone >= endAfterLegendaries && !endingOnLegendaries) {
            endingOnLegendaries = true;
            broadcast(Component.text("That's " + legendariesDone + " legendaries done - that's the game! Finishing up...",
                    NamedTextColor.GOLD, TextDecoration.BOLD));
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                endingOnLegendaries = false;
                if (gameStartedAt != 0) endGame();
            }, 120L); // let the celebration and the drinks play out first
        } else {
            updateLegendaryBars();
            // Done early: the next legendary comes straight away (once the celebration has played)
            if (legendaryAutoStart && !availableLegendaries().isEmpty()) {
                nextLegendaryAt = Math.min(nextLegendaryAt, System.currentTimeMillis() + 6_000L);
                broadcast(Component.text("The next legendary is coming up...", NamedTextColor.GOLD));
            }
        }
    }

    private int endAfterLegendaries;       // 0 = off
    private int legendariesDone;
    private boolean endingOnLegendaries;

    /** A /drink start game that ends when its legendaries are done (no new ones are added). */
    private boolean endsOnLegendaries() {
        return endAfterLegendaries > 0 && gameStartedAt != 0 && !storyActive; // story: the dragon ends the game
    }

    private void endLegendary(ActiveLegendary l) {
        legendaries.remove(l);
        updateLegendaryBars(); // removes it from the sidebar
    }

    private void endAllLegendaries() {
        for (ActiveLegendary l : new ArrayList<>(legendaries)) endLegendary(l);
    }

    /** /drink legendary - status. */
    public void sendLegendaryStatus(CommandSender to) {
        if (!legendaryBackground) {
            to.sendMessage(Component.text("Legendaries are set to normal rounds (legendary.background: false).", NamedTextColor.GRAY));
            return;
        }
        if (legendaries.isEmpty()) {
            to.sendMessage(Component.text(sessionStarted
                    ? "No legendaries running. Use /drink legendary new to add one."
                    : "No legendaries yet - the first one is revealed on the first /drink spin.", NamedTextColor.GRAY));
        } else {
            to.sendMessage(Component.text("★ Legendaries running (" + sideCount() + "/" + sideCap() + "):", NamedTextColor.GOLD));
            for (ActiveLegendary l : legendaries) {
                String tag = l.kind == StoryMode.Kind.STORY ? "  (story)" : l.kind == StoryMode.Kind.MILESTONE ? "  (milestone)" : "";
                to.sendMessage(Component.text("  - " + l.task().name() + tag, NamedTextColor.YELLOW));
            }
        }
        if (legendaryAutoStart && sessionStarted && sideCount() < sideCap()) {
            long wait = Math.max(0, nextLegendaryAt - System.currentTimeMillis());
            to.sendMessage(Component.text("Next one is added in " + formatTime((int) (wait / 1000)) + ".", NamedTextColor.GRAY));
        }
    }

    /** Legendary reveal + start, played on its own (can overlap a running round). */
    private void revealLegendaryInBackground() {
        List<Task> legs = availableLegendaries();
        if (legs.isEmpty()) return;
        List<Effects.Step> steps = new ArrayList<>();
        Effects.addTierReveal(steps, Tier.LEGENDARY, tierSettings.get(Tier.LEGENDARY));
        if (legendVoteSeconds > 0 && legs.size() > 1) {
            addLegendVote(steps, legs, false);
        } else {
            Task leg = pickTask(Tier.LEGENDARY, legs);
            Effects.addTaskRoll(steps, legs, Tier.LEGENDARY, taskRollFrames, random);
            steps.add(new Effects.Step(4, () -> startLegendary(leg)));
        }
        fxRunning = true;
        runFx(steps, 0);
    }

    /** A story legendary's reveal (no vote), played once the game is idle. */
    private void revealStoryLegendary(Task task) {
        List<Effects.Step> steps = new ArrayList<>();
        Effects.addTierReveal(steps, Tier.LEGENDARY, tierSettings.get(Tier.LEGENDARY));
        steps.add(new Effects.Step(4, () -> {
            story.revealEnded();
            // (the story may have moved past it while the animation played, e.g. someone reached the End)
            if (storyActive && !storyBeatActive(task) && story.revealWanted(task)) startLegendary(task, true, StoryMode.Kind.STORY);
        }));
        story.revealStarted(task); // (cleared by the last step, or by stopFx if the animation is cut short)
        fxRunning = true;
        runFx(steps, 0);
    }

    // ------------------------------------------------- hooks used by StoryMode

    boolean storyBeatActive(Task task) {
        for (ActiveLegendary l : legendaries) if (!l.side() && l.task().equals(task)) return true;
        return false;
    }

    /** Start a story legendary or milestone straight away (milestones need no reveal). */
    void startStoryBeat(Task task, StoryMode.Kind kind) {
        if (!storyBeatActive(task)) startLegendary(task, true, kind);
    }

    /** End a story legendary or milestone quietly: no drinks. */
    void endStoryBeat(Task task) {
        for (ActiveLegendary l : new ArrayList<>(legendaries)) {
            if (!l.side() && l.task().equals(task)) endLegendary(l);
        }
    }

    /** This player wins that story beat now (it's started silently first if it wasn't running). */
    boolean storyWin(Task task, StoryMode.Kind kind, Player winner) {
        ActiveLegendary found = null;
        for (ActiveLegendary l : legendaries) if (l.kind == kind && l.task().equals(task)) found = l;
        if (found == null) {
            startLegendary(task, false, kind);
            found = legendaries.get(legendaries.size() - 1);
        }
        completeLegendary(found, winner);
        return true;
    }

    /** Is a round (or one of a Turbo round's tasks) running that this milestone would overlap? */
    boolean roundOverlaps(Task milestone) {
        if (!StoryMode.canOverlap(milestone)) return false;
        if (state == State.SPINNING) return true; // the rolled task isn't known yet: wait for it to start
        if (state != State.ACTIVE || current == null) return false;
        if (StoryMode.overlaps(current, milestone)) return true;
        for (TurboSub sub : turbo) if (!sub.done && StoryMode.overlaps(sub.task(), milestone)) return true;
        return false;
    }

    /** A chapter change: side legendaries that aren't in the new chapter's list end (no drinks). */
    void endSideLegendariesNotIn(List<Task> allowed) {
        for (ActiveLegendary l : new ArrayList<>(legendaries)) {
            if (!l.side() || allowed.contains(l.task())) continue;
            endLegendary(l);
            broadcast(Component.text("Legendary \"" + l.task().name() + "\" is over - it doesn't fit this chapter. No drinks.", NamedTextColor.GRAY));
        }
    }

    List<String> storyBeatNames(StoryMode.Kind kind) {
        List<String> out = new ArrayList<>();
        for (ActiveLegendary l : legendaries) if (l.kind == kind) out.add(l.task().name());
        return out;
    }

    /** "team: true" tasks: Teams, with at least 2 online participants on every team. */
    boolean teamTasksPlayable() {
        if (!teams.enabled() || teams.active().isEmpty()) return false;
        Map<TeamManager.Side, Integer> count = new EnumMap<>(TeamManager.Side.class);
        for (Player p : participants()) {
            TeamManager.Side side = teams.sideOf(p);
            if (side != null) count.merge(side, 1, Integer::sum);
        }
        for (TeamManager.Side side : teams.active()) if (count.getOrDefault(side, 0) < 2) return false;
        return true;
    }

    void noteDragonKill(Player p) {
        stat(p).dragonKills++;
    }

    /** The dragon is dead: the game ends once the celebration has played. */
    void scheduleStoryEnd() {
        // (an op may end this game and start the next one in the meantime; gameStartedAt moves on a pause, so count games)
        final int game = gamesStarted;
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (gameStartedAt != 0 && gamesStarted == game && storyActive) endGame();
        }, 120L);
    }

    /** Something on the story's sidebar block changed. */
    void storyChanged() {
        updateLegendaryBars();
        saveSoon(); // (next tick: the change that called this may not be finished yet, e.g. entering the gathering)
    }

    // ------------------------------------------------------------ legendary vote

    private int legendVoteSeconds;
    private List<Task> voteOptions = List.of();
    private final Map<UUID, Integer> votes = new HashMap<>();
    private boolean voteOpen;

    /**
     * Adds "three legendaries pop up, everyone votes" to an animation. The steps after the
     * vote (the reveal and the start) are only added once the vote is in.
     */
    private void addLegendVote(List<Effects.Step> steps, List<Task> legs, boolean first) {
        List<Task> pool = new ArrayList<>(legs);
        List<Task> options = new ArrayList<>();
        while (options.size() < 3 && !pool.isEmpty()) {
            Task t = pickTask(Tier.LEGENDARY, pool);
            pool.remove(t);
            options.add(t);
        }
        steps.add(new Effects.Step(4, () -> openLegendVote(options)));
        final Effects.Step[] close = new Effects.Step[1];
        close[0] = new Effects.Step(legendVoteSeconds * 20L, () -> {
            Task win = closeLegendVote();
            List<Effects.Step> after = new ArrayList<>();
            if (first) Effects.addFirstLegendReveal(after, List.of(win), tierSettings.get(Tier.LEGENDARY));
            after.add(new Effects.Step(4, () -> {
                firstLegendShown = true;
                if (storyActive && !availableLegendaries().contains(win)) {
                    // The chapter changed while everyone was voting: that one doesn't fit any more
                    broadcast(Component.text("\"" + win.name() + "\" doesn't fit the story any more (the chapter changed) - it isn't started. No drinks.",
                            NamedTextColor.GRAY));
                    return;
                }
                startLegendary(win, !first);
            }));
            steps.addAll(steps.indexOf(close[0]) + 1, after); // run straight after this step
        });
        steps.add(close[0]);
    }

    private void openLegendVote(List<Task> options) {
        voteOptions = options;
        votes.clear();
        voteOpen = true;
        Effects.title(Component.text("VOTE FOR THE LEGENDARY", NamedTextColor.GOLD, TextDecoration.BOLD),
                Component.text("Click one in chat - " + legendVoteSeconds + " seconds", NamedTextColor.WHITE), 5, legendVoteSeconds * 20, 5);
        Effects.sound(Sound.BLOCK_NOTE_BLOCK_BELL, 1f);
        Bukkit.broadcast(Component.text("━━━━ VOTE FOR THE NEXT LEGENDARY ━━━━", NamedTextColor.GOLD, TextDecoration.BOLD));
        for (int i = 0; i < options.size(); i++) {
            int n = i + 1;
            Bukkit.broadcast(Component.text("  [" + n + "] ", NamedTextColor.YELLOW, TextDecoration.BOLD)
                    .append(Component.text(options.get(i).name(), NamedTextColor.WHITE).decoration(TextDecoration.BOLD, false))
                    .append(Component.text("   [ Vote ]", NamedTextColor.GREEN, TextDecoration.BOLD)
                            .clickEvent(net.kyori.adventure.text.event.ClickEvent.runCommand("/drink vote " + n))
                            .hoverEvent(net.kyori.adventure.text.event.HoverEvent.showText(
                                    Component.text("Vote for: " + options.get(i).name())))));
        }
        Bukkit.broadcast(Component.text("  Click [ Vote ] or type /drink vote 1, 2 or 3. Most votes wins.", NamedTextColor.GRAY));
    }

    /** /drink vote <n> */
    public String castVote(Player p, String arg) {
        if (!voteOpen) return "There's no vote right now.";
        int n;
        try {
            n = Integer.parseInt(arg.trim());
        } catch (NumberFormatException e) {
            return "Vote with a number: /drink vote 1, 2 or 3.";
        }
        if (n < 1 || n > voteOptions.size()) return "Pick 1 to " + voteOptions.size() + ".";
        votes.put(p.getUniqueId(), n - 1);
        p.sendMessage(Component.text("You voted for: " + voteOptions.get(n - 1).name(), NamedTextColor.GREEN));
        Effects.sound(p, Sound.UI_BUTTON_CLICK, 1f);
        return null;
    }

    /** Count up: most votes wins, ties (or no votes) are settled at random. */
    private Task closeLegendVote() {
        voteOpen = false;
        int[] count = new int[voteOptions.size()];
        for (int v : votes.values()) count[v]++;
        int best = 0;
        for (int c : count) best = Math.max(best, c);
        List<Integer> top = new ArrayList<>();
        for (int i = 0; i < count.length; i++) if (count[i] == best) top.add(i);
        int pick = top.get(random.nextInt(top.size()));
        Task win = voteOptions.get(pick);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < voteOptions.size(); i++) {
            if (i > 0) sb.append("   ");
            sb.append(voteOptions.get(i).name()).append(": ").append(count[i]);
        }
        broadcast(Component.text("Votes - " + sb, NamedTextColor.GRAY));
        broadcast(Component.text("The legendary is: ", NamedTextColor.GOLD)
                .append(Component.text(win.name(), NamedTextColor.YELLOW, TextDecoration.BOLD))
                .append(Component.text(best == 0 ? " (nobody voted - picked at random)"
                        : top.size() > 1 ? " (tie - picked at random)" : "", NamedTextColor.GRAY)));
        votes.clear();
        return win;
    }

    // --------------------------------------------------------------- skips

    private final Set<UUID> skipsUsed = new java.util.HashSet<>();

    /** /skip - each player can reroll one task per game. */
    public String useSkip(Player p) {
        if (!isParticipant(p)) return "Spectators can't skip.";
        if (skipsUsed.contains(p.getUniqueId())) return "You've already used your skip this game.";
        if (state != State.ACTIVE || current == null) return "There's no task to skip right now.";
        skipsUsed.add(p.getUniqueId());
        broadcast(Component.text(p.getName() + " used their skip! ", NamedTextColor.AQUA, TextDecoration.BOLD)
                .append(Component.text("\"" + current.name() + "\" is cancelled - no drinks. Rolling a new task...", NamedTextColor.GRAY)));
        Effects.sound(Sound.ITEM_TRIDENT_RETURN, 1f);
        if (spinTask != null) spinTask.cancel();
        endRound();
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (state == State.IDLE && !fxRunning && !paused) spin(null, false);
        }, 40L);
        return null;
    }

    public boolean hasSkip(Player p) {
        return !skipsUsed.contains(p.getUniqueId());
    }

    /**
     * /drink start <ffa|teams> - set the mode, auto-roll a few seconds after each task, play the opening
     * sequence, then roll the first task (which also reveals the first legendary).
     */
    public String startGame(String mode, Player starter) {
        boolean teamMode = mode.equals("teams") || mode.equals("team");
        if (!teamMode && !mode.equals("ffa")) return "Pick a mode: /drink start ffa  or  /drink start teams";
        if (!teamMode) teamPicking = false;
        if (state != State.IDLE || fxRunning) return "Something's already running - /drink stop first.";
        // A game is under way (it got past its intro): starting again would throw it away. Between rounds
        // this used to go through, e.g. from an old [ FREE FOR ALL ] button still in someone's chat.
        if (gameStartedAt != 0 && (sessionStarted || openingPending)) {
            return "A game is already running - /drink end it first.";
        }
        List<Player> ps = participants();
        if (ps.isEmpty()) return "Nobody to play (spectators don't count).";
        if (teamMode && ps.size() < 2) return "Teams need at least 2 players.";
        if (teamMode && !teamPicking && ps.size() < teamCount) return teamCount + " teams need at least " + teamCount + " players.";
        if (teamMode && teamPicking) {
            // Everyone who picked keeps their team, the rest are placed at random
            java.util.Set<TeamManager.Side> used = new java.util.HashSet<>();
            int unpicked = 0;
            for (Player p : ps) {
                TeamManager.Side pick = teamPicks.get(p.getUniqueId());
                if (pick == null) unpicked++; else used.add(pick);
            }
            if (used.size() + unpicked < 2) return "Everyone is on the same team - at least 2 teams need players.";
        }
        if (storyNext) {
            String why = storyStartProblem();
            if (why != null) return why;
        }
        // The mode chosen with /drink mode is latched for this game
        storyActive = storyNext;
        if (storyActive) story.begin(); else story.reset();
        if (totalTasks() == 0) {
            storyActive = false;
            story.reset();
            return "No valid tasks configured - check config.yml and the server log.";
        }

        if (teamMode) teams.enable(ps, teamCount, teamPicking ? teamPicks : Map.of());
        else teams.disable();
        teamPicking = false;
        teamPicks.clear();
        setupGame(configAutoSeconds);
        gameStartedAt = System.currentTimeMillis(); // odds scale from here
        gamesStarted++;
        // Story: game.length-minutes is ignored (the dragon ends it), story.max-minutes is the only cap
        int capMinutes = storyActive ? story.maxMinutes() : gameLengthMinutes;
        gameEndsAt = capMinutes > 0 ? gameStartedAt + capMinutes * 60_000L : 0;
        lastWarnedMinute = -1;
        legendariesDone = 0;
        skipsUsed.clear(); // everyone gets a fresh skip
        rollsThisGame = 0;
        rollsSinceMystery = 0;
        firstLegendShown = false;
        openingPending = true;
        if (lockUntilGo) {
            for (Player p : ps) lock(p);
            broadcast(Component.text("Hands off! Nobody can break, place, craft or fight until the first task says GO.",
                    NamedTextColor.YELLOW));
        }
        // Where the game starts decides which biome-specific early tasks can come up
        Location around = circleAtSpawn || starter == null
                ? Bukkit.getWorlds().get(0).getSpawnLocation() : starter.getLocation();
        try {
            startBiome = around.getWorld().getBiome(around).getKey().getKey().toLowerCase(Locale.ROOT);
        } catch (Throwable t) {
            startBiome = null;
        }
        if (gatherOnStart) {
            // Everyone into the starting circle: around the world spawn, or around the host
            gatherInCircle(ps, around);
            frozen = lockUntilGo; // held on your spot until GO
        }
        for (Player p : ps) { // everyone starts on a full hunger bar
            p.setFoodLevel(20);
            p.setSaturation(5f);
            p.setExhaustion(0f);
        }

        List<Effects.Step> steps = new ArrayList<>();
        if (teamMode) {
            steps.add(new Effects.Step(0, this::announceTeams));
            steps.add(new Effects.Step(Effects.paced(100), () -> { })); // time to see who's on which team
        }
        Effects.addGameIntro(steps, tierSettings, legendaryBackground);
        steps.add(new Effects.Step(2, () -> {
            Effects.rulesBanner(tierSettings, legendaryBackground, compassOffDistance);
            Bukkit.broadcast(Component.text(teams.enabled()
                    ? " TEAMS: when someone wins, the OTHER team drinks. Points count for your team."
                    : " FREE FOR ALL: when someone wins, everyone else drinks.", NamedTextColor.YELLOW));
        }));
        steps.add(new Effects.Step(Effects.paced(63), () -> {
            fxRunning = false; // hand over to the first spin, which ends with the countdown and GO
            String err = spin(null, false);
            if (err != null) {
                cancelOpening();
                broadcast(Component.text(err, NamedTextColor.RED));
            }
        }));
        fxRunning = true;
        runFx(steps, 0);
        // From here a crash no longer loses the game: save now, then every minute
        startSaveTimer();
        saveGame();
        return null;
    }

    /** The scoreboard, auto-roll and team hooks a game runs on (shared by /drink start and /drink restore). */
    private void setupGame(int autoRoll) {
        setupScoreboard();
        setAutoSpin(autoRoll, false);
        // Teams: counting tasks add up across the whole team
        Challenge.teamOf = p -> teams.enabled() && teams.sideOf(p) != null ? teams.sideOf(p).name() : null;
        Challenge.membersOf = side -> {
            List<Player> m = new ArrayList<>();
            for (Player p : participants()) if (teams.sideOf(p) != null && teams.sideOf(p).name().equals(side)) m.add(p);
            return m;
        };
        // Story "team: all" tasks need the whole team (latched when each Challenge is made)
        Challenge.teamAllOf = t -> storyActive && teams.enabled() && story.teamAll(t);
    }

    // ============================================================ story mode

    public StoryMode story() {
        return story;
    }

    /** Is the running game a story game? */
    public boolean storyActive() {
        return storyActive;
    }

    /** How many games have been started since the plugin loaded (to tell one game's state from the next). */
    int gamesStarted() {
        return gamesStarted;
    }

    /** Is the opening (intro, first spin, GO) still to come? */
    boolean openingPending() {
        return openingPending;
    }

    /** Is the NEXT game a story game (/drink mode)? */
    public boolean storyNext() {
        return storyNext;
    }

    /** /drink mode story|classic - for the next game. Returns an error, or null. */
    public String setStoryNext(boolean on) {
        if (gameStartedAt != 0 || openingPending) return "A game is running - change the mode once it has ended (/drink end).";
        storyNext = on;
        return null;
    }

    /** config teams.friendly-fire: can teammates hurt each other? */
    public boolean teamsFriendlyFire() {
        return teamsFriendlyFire;
    }

    /** Why a story game can't start right now (null = it can). */
    private String storyStartProblem() {
        if (!story.requireLiveDragon()) return null;
        org.bukkit.World end = null;
        for (org.bukkit.World w : Bukkit.getWorlds()) {
            if (w.getEnvironment() == org.bukkit.World.Environment.THE_END) {
                end = w;
                break;
            }
        }
        if (end == null) return "Story mode needs an End world, and this server has none (allow-end in server.properties).";
        try {
            org.bukkit.boss.DragonBattle battle = end.getEnderDragonBattle();
            if (battle != null && battle.hasBeenPreviouslyKilled()) {
                return "The dragon in this world has already been killed - story mode needs a fresh world "
                        + "(or set story.require-live-dragon: false).";
            }
        } catch (Throwable ignored) {
            // can't tell on this server - let it start
        }
        return null;
    }

    // ============================================================ team picking

    private int teamCount = 2;             // how many teams the next Teams game has
    private boolean teamPicking;           // players are choosing their teams before the start
    private final Map<UUID, TeamManager.Side> teamPicks = new HashMap<>();

    public boolean teamPicking() {
        return teamPicking;
    }

    public void cancelTeamPick() {
        teamPicking = false;
        teamPicks.clear();
    }

    public int teamCount() {
        return teamCount;
    }

    private String teamNames() {
        List<String> n = new ArrayList<>();
        for (TeamManager.Side s : TeamManager.firstN(teamCount)) n.add(s.id());
        return String.join(", ", n);
    }

    public String setTeamCount(int n) {
        if (n < 2 || n > TeamManager.MAX_TEAMS) return "Pick 2 to " + TeamManager.MAX_TEAMS + " teams.";
        teamCount = n;
        return null;
    }

    /** /drink start teams <n> pick - everyone clicks a team in chat, then the host starts. */
    public String openTeamPick(int n, CommandSender host) {
        String err = setTeamCount(n);
        if (err != null) return err;
        if (state != State.IDLE || fxRunning || sessionStarted) return "Something's already running - /drink stop first.";
        teamPicking = true;
        teamPicks.clear();
        broadcast(Component.text("PICK YOUR TEAM! ", NamedTextColor.GOLD, TextDecoration.BOLD)
                .append(Component.text(n + " teams. Click one below. Anyone who doesn't pick is placed at random.", NamedTextColor.WHITE)));
        for (Player p : Bukkit.getOnlinePlayers()) sendTeamButtons(p);
        host.sendMessage(Component.text("  [ START THE GAME ]", NamedTextColor.GREEN, TextDecoration.BOLD)
                .clickEvent(ClickEvent.runCommand("/drink start teams " + n + " go"))
                .hoverEvent(HoverEvent.showText(Component.text("Start once everyone has picked")))
                .append(Component.text("  click when everyone has picked", NamedTextColor.GRAY)
                        .decoration(TextDecoration.BOLD, false)));
        return null;
    }

    private void sendTeamButtons(Player p) {
        Component row = Component.text("  ");
        for (TeamManager.Side s : TeamManager.firstN(teamCount)) {
            row = row.append(Component.text("[" + s.label.replace(" Team", "").toUpperCase(Locale.ROOT) + "]", s.color, TextDecoration.BOLD)
                            .clickEvent(ClickEvent.runCommand("/drink join " + s.id()))
                            .hoverEvent(HoverEvent.showText(Component.text("Join the " + s.label, s.color))))
                    .append(Component.text(" "));
        }
        p.sendMessage(row);
    }

    /** /drink join <team> - pick your team while teams are being chosen. */
    public String joinTeam(Player p, String name) {
        if (!teamPicking) return teams.enabled()
                ? "Teams are already set for this game."
                : "Nobody is picking teams right now.";
        TeamManager.Side side = TeamManager.Side.parse(name);
        if (side == null || !TeamManager.firstN(teamCount).contains(side)) return "Team must be one of: " + teamNames() + ".";
        teamPicks.put(p.getUniqueId(), side);
        Effects.sound(p, Sound.BLOCK_NOTE_BLOCK_PLING, 1.4f);
        // Show the line-up so far
        broadcast(Component.text(p.getName(), NamedTextColor.WHITE)
                .append(Component.text(" joined the ", NamedTextColor.GRAY))
                .append(Component.text(side.label, side.color, TextDecoration.BOLD)));
        Component lineup = Component.text("  ");
        for (TeamManager.Side s : TeamManager.firstN(teamCount)) {
            List<String> names = new ArrayList<>();
            for (Map.Entry<UUID, TeamManager.Side> e : teamPicks.entrySet()) {
                if (e.getValue() != s) continue;
                Player m = Bukkit.getPlayer(e.getKey());
                if (m != null) names.add(m.getName());
            }
            lineup = lineup.append(Component.text(s.label.replace(" Team", "") + ": ", s.color, TextDecoration.BOLD))
                    .append(Component.text(names.isEmpty() ? "-" : String.join(", ", names), NamedTextColor.WHITE))
                    .append(Component.text("   "));
        }
        broadcast(lineup);
        return null;
    }

    private void announceTeams() {
        for (TeamManager.Side side : teams.active()) {
            List<String> names = new ArrayList<>();
            for (Player p : participants()) if (teams.sideOf(p) == side) names.add(p.getName());
            broadcast(Component.text(side.label + ": ", side.color, TextDecoration.BOLD)
                    .append(Component.text(String.join(", ", names), NamedTextColor.WHITE)));
        }
        for (Player p : participants()) {
            TeamManager.Side side = teams.sideOf(p);
            p.showTitle(Effects.small(Component.text(side.label.toUpperCase(Locale.ROOT), side.color, TextDecoration.BOLD),
                    Component.text("You're on " + side.label, NamedTextColor.WHITE),
                    Title.Times.times(Duration.ofMillis(250), Duration.ofSeconds(3), Duration.ofMillis(500))));
            Effects.sound(p, Sound.BLOCK_NOTE_BLOCK_PLING, 1.2f);
        }
    }

    /** /drink team <player> <team> - move someone. */
    public String setTeam(Player p, String sideName) {
        if (teamPicking) return joinTeam(p, sideName);
        if (!teams.enabled()) return "Teams aren't on. Start with /drink start teams.";
        TeamManager.Side side = TeamManager.Side.parse(sideName);
        if (side == null || !TeamManager.firstN(teamCount).contains(side)) return "Team must be one of: " + teamNames() + ".";
        teams.set(p, side);
        refreshTeamScores();
        teams.applyTo(scoreboard, List.of(p));
        broadcast(Component.text(p.getName() + " is now on ", NamedTextColor.GRAY)
                .append(Component.text(side.label, side.color, TextDecoration.BOLD)));
        return null;
    }

    /** /drink end - stop everything, then the awards ceremony and final scores. */
    public void endGame() {
        // The game is over: nothing left to restore. (Only a real game: a stray /drink end in the
        // lobby after a crash mustn't throw away the save that's waiting for /drink restore.)
        stopSaveTimer();
        if (gameStartedAt != 0) deleteSave();
        setDoubleTime(0);
        endShrink();
        giftsUntil = 0;
        cheersUntil = 0;
        pausePending = false;
        doResume(false);
        setAutoSpin(0, false);
        cancelOpening();
        gameStartedAt = 0;
        gameEndsAt = 0;
        if (objective != null) objective.displayName(Component.text("Total sips", NamedTextColor.GOLD, TextDecoration.BOLD));
        returnSwapped(); // nobody stays body-swapped after the game
        firstLegendShown = false;
        stopFx();
        if (state != State.IDLE) {
            if (spinTask != null) spinTask.cancel();
            endRound();
        }
        endAllLegendaries();
        rules.stop();
        doubleRounds = reverseRounds = 0;
        buddyA = buddyB = null;
        streakKey = null;
        streakCount = 0;
        sessionStarted = false;
        nextLegendaryAt = 0;
        story.reset();
        storyActive = false;
        updateLegendaryBars(); // takes the story header off the sidebar

        Component teamResult = null;
        if (teams.enabled()) {
            TeamManager.Side w = teams.leader();
            if (w != null) teamResult = Component.text(w.label.toUpperCase(Locale.ROOT), w.color, TextDecoration.BOLD);
        }
        List<Effects.Step> steps = new ArrayList<>();
        Awards.addCeremony(steps, Awards.compute(stats.values()), teamResult);
        steps.add(new Effects.Step(20, () -> {
            broadcast(Component.text("Final scores:", NamedTextColor.GOLD, TextDecoration.BOLD));
            for (Player p : Bukkit.getOnlinePlayers()) sendScores(p);
            sendScores(Bukkit.getConsoleSender());
        }));
        fxRunning = true;
        runFx(steps, 0);
    }

    /** Cut the running animation short (a story legendary reveal in it is abandoned). */
    private void stopFx() {
        if (fxTask != null) fxTask.cancel();
        fxRunning = false;
        story.revealEnded();
    }

    private void runFx(List<Effects.Step> steps, int i) {
        if (i >= steps.size()) {
            fxRunning = false;
            return;
        }
        runSafely(steps.get(i), "reveal");
        if (i + 1 < steps.size()) {
            long delay = Math.max(1, steps.get(i + 1).delay());
            fxTask = Bukkit.getScheduler().runTaskLater(plugin, () -> runFx(steps, i + 1), delay);
        } else {
            fxRunning = false;
        }
    }

    private String checkCanReveal() {
        if (!legendaryBackground) return "Background legendaries are off in config.yml.";
        if (state == State.SPINNING || fxRunning) return "Wait for the current animation to finish.";
        if (participants().isEmpty()) return "Nobody to play.";
        return null;
    }

    /** /drink legendary new - add one now. */
    public String newLegendary() {
        String err = checkCanReveal();
        if (err != null) return err;
        if (sideCount() >= sideCap()) {
            return "Already at the max of " + sideCap() + ". Use /drink legendary skip to replace the oldest.";
        }
        if (availableLegendaries().isEmpty()) {
            return storyActive ? "No side legendary can come up in this chapter right now." : "Every legendary is already running.";
        }
        sessionStarted = true;
        revealLegendaryInBackground();
        return null;
    }

    /** /drink legendary skip - replace the oldest one with a new one. Story legendaries and milestones can't be skipped. */
    public String skipLegendary() {
        String err = checkCanReveal();
        if (err != null) return err;
        ActiveLegendary oldest = null;
        for (ActiveLegendary l : legendaries) {
            if (l.side()) {
                oldest = l;
                break;
            }
        }
        if (oldest == null) return newLegendary();
        endLegendary(oldest);
        broadcast(Component.text("Legendary \"" + oldest.task().name() + "\" skipped.", NamedTextColor.GRAY));
        sessionStarted = true;
        revealLegendaryInBackground();
        return null;
    }

    /** /drink legendary stop - clear them all (the timer keeps going). */
    public boolean stopLegendary() {
        if (sideCount() == 0) return false;
        for (ActiveLegendary l : new ArrayList<>(legendaries)) if (l.side()) endLegendary(l); // the story's stay
        nextLegendaryAt = System.currentTimeMillis() + legendaryIntervalMs;
        broadcast(Component.text("All legendaries cancelled - no drinks. Next one in "
                + formatTime((int) (legendaryIntervalMs / 1000)) + ".", NamedTextColor.GRAY));
        return true;
    }

    // ============================================================ save / restore

    /*
     * plugins/DrinkCraft/game-save.yml: enough to carry on a game after a crash or a restart.
     * A restore picks up BETWEEN rounds. The round that was running is lost, and so is the progress
     * on running legendaries: side legendaries start again from zero, story beats are revealed again.
     * Saved: story or classic, ffa/teams and the team count, everyone's team and the team points,
     * PlayerStats by UUID, skips used, auto-roll seconds, paused, the clock as time played and time
     * left (never wall-clock times: the server may have been down for hours), rolls this game, rolls
     * since the last ???, legendaries done, whether the first legendary was shown, when the next side
     * legendary is due, the side legendaries running (by name), the streak, double/reverse rounds,
     * the start biome and the no-repeat history. The story's part: StoryMode.save.
     * Not saved: timed effects (buddies, gifts, double time, shrink, body swap, rule cards) - they end.
     */
    private static final String SAVE_FILE = "game-save.yml";
    private BukkitTask saveTask;           // saves every minute while a game runs
    private boolean saveQueued;            // a saveSoon is waiting for the next tick
    private boolean noSave;                // shutting down: the last save is written, nothing may overwrite it
    private final Set<UUID> toldAboutSave = new java.util.HashSet<>(); // admins shown [ RESTORE ] since the server started

    private File saveFile() {
        return new File(plugin.getDataFolder(), SAVE_FILE);
    }

    /** A /drink start game is under way (the same test startGame uses to refuse a second one). */
    private boolean gameRunning() {
        return gameStartedAt != 0 && (sessionStarted || openingPending);
    }

    private void startSaveTimer() {
        stopSaveTimer();
        saveTask = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            if (gameStartedAt == 0) stopSaveTimer();
            else saveGame();
        }, 1200L, 1200L);
    }

    private void stopSaveTimer() {
        if (saveTask != null) saveTask.cancel();
        saveTask = null;
    }

    /** Save on the next tick, once whatever is changing the game right now has finished. */
    private void saveSoon() {
        // (never while the plugin is disabling: the scheduler refuses new tasks then)
        if (saveQueued || noSave || !gameRunning() || !plugin.isEnabled()) return;
        saveQueued = true;
        Bukkit.getScheduler().runTask(plugin, () -> {
            saveQueued = false;
            saveGame();
        });
    }

    /** Write the save file. Does nothing when no game is running. A failed save is logged, never thrown. */
    public void saveGame() {
        if (noSave || !gameRunning()) return;
        try {
            long now = System.currentTimeMillis();
            long ref = paused ? pausedAt : now; // the clocks stood still while paused
            YamlConfiguration y = new YamlConfiguration();
            y.set("saved-at", now);
            y.set("plugin-version", plugin.getPluginMeta().getVersion());
            y.set("story", storyActive);
            y.set("mode", teams.enabled() ? "teams" : "ffa");
            y.set("team-count", teamCount);
            teams.save(y.createSection("teams"));
            ConfigurationSection st = y.createSection("stats");
            for (Map.Entry<UUID, PlayerStats> e : stats.entrySet()) {
                saveStats(st.createSection(e.getKey().toString()), e.getValue());
            }
            List<String> skips = new ArrayList<>();
            for (UUID id : skipsUsed) skips.add(id.toString());
            y.set("skips-used", skips);
            y.set("auto-seconds", autoSeconds);
            y.set("paused", paused);
            y.set("played-ms", Math.max(0, ref - gameStartedAt));
            y.set("left-ms", gameEndsAt == 0 ? -1 : Math.max(0, gameEndsAt - ref));
            y.set("next-legendary-ms", nextLegendaryAt == 0 ? -1 : Math.max(0, nextLegendaryAt - ref));
            y.set("rolls-this-game", rollsThisGame);
            y.set("rolls-since-mystery", rollsSinceMystery);
            y.set("legendaries-done", legendariesDone);
            y.set("first-legend-shown", firstLegendShown);
            y.set("streak.key", streakKey);
            y.set("streak.name", streakName);
            y.set("streak.count", streakCount);
            y.set("double-rounds", doubleRounds);
            y.set("reverse-rounds", reverseRounds);
            y.set("start-biome", startBiome);
            List<String> sides = new ArrayList<>();
            for (ActiveLegendary l : legendaries) if (l.side()) sides.add(l.task().name());
            y.set("side-legendaries", sides);
            for (Map.Entry<Tier, java.util.ArrayDeque<Task>> e : recent.entrySet()) {
                List<String> names = new ArrayList<>();
                for (Task t : e.getValue()) names.add(t.name());
                y.set("recent." + e.getKey().name(), names);
            }
            if (storyActive) story.save(y.createSection("story-state"), ref);

            // Write a temp file, forced to disk, then swap it in: a crash mid-write (the host's PC has
            // been bluescreening) leaves the last good save behind, never a half-written one
            Path file = saveFile().toPath();
            Path tmp = file.resolveSibling(SAVE_FILE + ".tmp");
            Files.createDirectories(file.getParent());
            Files.write(tmp, y.saveToString().getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE, StandardOpenOption.SYNC);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception | LinkageError e) {
            log.warning("Couldn't save the game to " + SAVE_FILE + ": " + e);
        }
    }

    private void deleteSave() {
        try {
            Path file = saveFile().toPath();
            Files.deleteIfExists(file);
            Files.deleteIfExists(file.resolveSibling(SAVE_FILE + ".tmp"));
        } catch (Exception e) {
            log.warning("Couldn't delete " + SAVE_FILE + ": " + e);
        }
    }

    /** The save file, or null if there's none (or it's empty or unreadable). */
    private YamlConfiguration readSave() {
        File f = saveFile();
        if (!f.isFile()) return null;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(f);
        return y.getLong("saved-at", 0) > 0 ? y : null;
    }

    /** When a save was written, in the server's time zone: "Fri 4 Dec, 21:40". */
    private static String savedWhen(YamlConfiguration y) {
        return java.time.format.DateTimeFormatter.ofPattern("EEE d MMM, HH:mm", Locale.ENGLISH)
                .withZone(java.time.ZoneId.systemDefault())
                .format(java.time.Instant.ofEpochMilli(y.getLong("saved-at")));
    }

    private static void saveStats(ConfigurationSection c, PlayerStats s) {
        c.set("name", s.name);
        c.set("points", s.points);
        c.set("sips", s.sips);
        c.set("wins", s.wins);
        c.set("legendary-wins", s.legendaryWins);
        c.set("hitman-wins", s.hitmanWins);
        c.set("boss-wins", s.bossWins);
        c.set("craft-wins", s.craftWins);
        c.set("dragon-kills", s.dragonKills);
        c.set("fastest-win-ms", s.fastestWinMs);
        c.set("best-streak", s.bestStreak);
        c.set("deaths", s.deaths);
        c.set("mob-kills", s.mobKills);
        c.set("blocks-broken", s.blocksBroken);
        c.set("rule-breaks", s.ruleBreaks);
        c.set("last-places", s.lastPlaces);
        c.set("times-on-fire", s.timesOnFire);
    }

    private static PlayerStats loadStats(ConfigurationSection c) {
        PlayerStats s = new PlayerStats(c.getString("name", "?"));
        s.points = c.getInt("points");
        s.sips = c.getInt("sips");
        s.wins = c.getInt("wins");
        s.legendaryWins = c.getInt("legendary-wins");
        s.hitmanWins = c.getInt("hitman-wins");
        s.bossWins = c.getInt("boss-wins");
        s.craftWins = c.getInt("craft-wins");
        s.dragonKills = c.getInt("dragon-kills");
        s.fastestWinMs = c.getLong("fastest-win-ms", Long.MAX_VALUE);
        s.bestStreak = c.getInt("best-streak");
        s.deaths = c.getInt("deaths");
        s.mobKills = c.getInt("mob-kills");
        s.blocksBroken = c.getInt("blocks-broken");
        s.ruleBreaks = c.getInt("rule-breaks");
        s.lastPlaces = c.getInt("last-places");
        s.timesOnFire = c.getInt("times-on-fire");
        return s;
    }

    /** A task in the pool the next roll uses, by its name (null = not in it any more). */
    private Task taskNamed(Tier tier, String name) {
        for (Task t : activePool().get(tier)) if (t.name().equals(name)) return t;
        return null;
    }

    /** On plugin enable: mention a save that's waiting for /drink restore. */
    public void logSave() {
        YamlConfiguration y = readSave();
        if (y == null) return;
        log.info("Found a saved " + (y.getBoolean("story") ? "story" : "classic") + " game from " + savedWhen(y)
                + " (" + SAVE_FILE + ") - an admin can continue it with /drink restore.");
    }

    /** An admin joined while a saved game is waiting: offer the restore (once each per server start). */
    private void offerRestore(Player p) {
        if (gameRunning() || toldAboutSave.contains(p.getUniqueId()) || !p.hasPermission(DrinkCraft.ADMIN_PERMISSION)) return;
        YamlConfiguration y = readSave();
        if (y == null) return;
        toldAboutSave.add(p.getUniqueId());
        String when = savedWhen(y);
        // (a moment after joining, so it isn't lost among the join messages)
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!p.isOnline() || gameRunning()) return;
            p.sendMessage(Component.text("[DrinkCraft] ", NamedTextColor.DARK_AQUA)
                    .append(Component.text("A saved DrinkCraft game from " + when + " can be continued with /drink restore  ",
                            NamedTextColor.YELLOW))
                    .append(Component.text("[ RESTORE ]", NamedTextColor.GREEN, TextDecoration.BOLD)
                            .clickEvent(ClickEvent.runCommand("/drink restore"))
                            .hoverEvent(HoverEvent.showText(Component.text("Carry on the saved game where it left off")))));
        }, 40L);
    }

    /**
     * /drink restore - carry on the saved game, between rounds. Nobody is teleported, inventories
     * are left alone and there's no intro: the board comes back and auto-roll carries on.
     * Returns an error, or null.
     */
    public String restoreGame() {
        if (gameRunning()) return "A game is running - /drink end it first.";
        if (state != State.IDLE || fxRunning) return "Something's already running - /drink stop first.";
        YamlConfiguration y = readSave();
        if (y == null) return "There's no saved game to restore.";
        long now = System.currentTimeMillis();
        cancelTeamPick();

        // Story or classic (the story first: the pool the rest is looked up in depends on its chapter)
        storyActive = y.getBoolean("story");
        storyNext = storyActive; // (so /drink mode shows what's being played)
        ConfigurationSection ss = y.getConfigurationSection("story-state");
        if (storyActive && ss != null) story.load(ss, now);
        else if (storyActive) story.begin();
        else story.reset();

        // Teams and scores. Offline players get theirs back when they rejoin (both are keyed by UUID).
        teamCount = Math.max(2, Math.min(TeamManager.MAX_TEAMS, y.getInt("team-count", 2)));
        teams.load(y.getConfigurationSection("teams"));
        stats.clear();
        ConfigurationSection st = y.getConfigurationSection("stats");
        if (st != null) {
            for (String k : st.getKeys(false)) {
                ConfigurationSection c = st.getConfigurationSection(k);
                if (c == null) continue;
                try {
                    stats.put(UUID.fromString(k), loadStats(c));
                } catch (IllegalArgumentException ignored) {
                    // not a UUID: skip it
                }
            }
        }
        skipsUsed.clear();
        for (String id : y.getStringList("skips-used")) {
            try {
                skipsUsed.add(UUID.fromString(id));
            } catch (IllegalArgumentException ignored) {
                // not a UUID: skip it
            }
        }

        // The clock, rebuilt from now
        gameStartedAt = now - Math.max(0, y.getLong("played-ms"));
        long left = y.getLong("left-ms", -1);
        gameEndsAt = left < 0 ? 0 : now + left;
        lastWarnedMinute = -1;
        gamesStarted++; // (a delayed end left over from before can't hit this game)
        rollsThisGame = y.getInt("rolls-this-game");
        rollsSinceMystery = y.getInt("rolls-since-mystery");
        legendariesDone = y.getInt("legendaries-done");
        endingOnLegendaries = false;
        firstLegendShown = y.getBoolean("first-legend-shown");
        streakKey = y.getString("streak.key");
        streakName = y.getString("streak.name");
        streakCount = y.getInt("streak.count");
        doubleRounds = y.getInt("double-rounds");
        reverseRounds = y.getInt("reverse-rounds");
        startBiome = y.getString("start-biome");
        recent.clear();
        for (Tier t : Tier.values()) {
            java.util.ArrayDeque<Task> q = new java.util.ArrayDeque<>();
            for (String n : y.getStringList("recent." + t.name())) {
                Task task = taskNamed(t, n);
                if (task != null && !q.contains(task)) q.addLast(task);
            }
            if (!q.isEmpty()) recent.put(t, q);
        }

        // Straight back into the game: out of the lobby, no intro, then the board as /drink start sets it up
        openingPending = false;
        sessionStarted = true;
        paused = false;
        pausePending = false;
        releaseEveryone();
        setupGame(Math.max(0, y.getInt("auto-seconds", configAutoSeconds)));

        // Side legendaries start again from zero (the story reveals its own beats again)
        List<Task> avail = availableLegendaries();
        List<String> restarted = new ArrayList<>();
        for (String n : y.getStringList("side-legendaries")) {
            for (Task t : avail) {
                if (!t.name().equals(n) || restarted.contains(n) || sideCount() >= sideCap()) continue;
                startLegendary(t, false);
                restarted.add(n);
                break;
            }
        }
        long next = y.getLong("next-legendary-ms", -1);
        nextLegendaryAt = next < 0 ? 0 : now + next; // (after the restarts above, which move it)
        updateLegendaryBars();

        long mins = Math.max(0, (now - y.getLong("saved-at")) / 60_000);
        broadcast(Component.text("Game restored: " + (storyActive ? story.chapterLabel() : "classic game") + ", saved "
                + mins + " minute" + (mins == 1 ? "" : "s") + " ago.", NamedTextColor.GREEN, TextDecoration.BOLD));
        broadcast(Component.text("Scores, teams and skips are back. The round that was running is gone"
                + (restarted.isEmpty() ? "" : ", and these legendaries start again from zero: " + String.join(", ", restarted))
                + ".", NamedTextColor.GRAY));
        if (y.getBoolean("paused")) doPause();

        // Saved in the few seconds between the game's last win and the awards: finish it off
        if (storyActive && story.dragonDead()) {
            scheduleStoryEnd();
        } else if (endsOnLegendaries() && legendariesDone >= endAfterLegendaries) {
            endingOnLegendaries = true;
            final int game = gamesStarted;
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                endingOnLegendaries = false;
                if (gameStartedAt != 0 && gamesStarted == game) endGame();
            }, 120L);
        }
        startSaveTimer();
        saveGame();
        return null;
    }

    // ================================================================ shutdown

    public void shutdown() {
        // Save before anything below resets the game, then never again: the rest of the shutdown
        // (endRound, the story reset) must not overwrite it, and the save is kept for /drink restore
        saveGame();
        noSave = true;
        stopSaveTimer();
        restoreAllHelmets();
        if (spinTask != null) spinTask.cancel();
        autoSeconds = 0;
        if (backgroundTask != null) backgroundTask.cancel();
        stopFx();
        lobby = false; // server stopping: give everyone their game mode back
        pausePending = false;
        if (paused) freezeWorld(false); // never leave the server frozen
        setDoubleTime(0);               // ...or running at double speed
        endShrink();                    // ...or anyone half size
        paused = false;
        cancelOpening();
        endRound();
        endAllLegendaries();
        rules.stop();
        hitman.cleanup();
        boss.cleanup();
        story.reset();
        storyActive = false;
    }

    // =============================================================== auto spin

    public void setAutoSpin(int seconds, boolean announce) {
        autoSeconds = Math.max(0, seconds);
        idleSince = 0;
        if (!announce) return;
        if (autoSeconds == 0) broadcast(Component.text("Auto-roll turned off.", NamedTextColor.GRAY));
        else broadcast(Component.text("Auto-roll: a new task " + autoSeconds + "s after the last one ends.", NamedTextColor.GOLD));
    }

    /**
     * Any normal compass points at the nearest other player (Hitman hunters keep pointing at their target).
     * Compasses only work in the Overworld, like vanilla.
     */
    private void compassTick(List<Player> ps) {
        if (!sessionStarted) return;
        // Story, from the gathering on: compasses point at the End portal instead (StoryMode)
        if (storyActive && story.chapter().atLeast(StoryMode.Chapter.GATHERING)) return;
        for (Player p : ps) {
            if (hitman.isHunter(p) || !p.getInventory().contains(org.bukkit.Material.COMPASS)) continue;
            Player nearest = null;
            double best = Double.MAX_VALUE;
            for (Player o : ps) {
                if (o == p || o.isDead() || !o.getWorld().equals(p.getWorld())) continue;
                // Teams: only enemies count, never your teammate
                if (teams.enabled() && teams.sideOf(o) != null && teams.sideOf(o) == teams.sideOf(p)) continue;
                double d = o.getLocation().distanceSquared(p.getLocation());
                if (d < best) { best = d; nearest = o; }
            }
            if (nearest != null && compassOffDistance > 0 && best <= (double) compassOffDistance * compassOffDistance) {
                // Close enough: the compass goes haywire, so the last stretch is up to your eyes
                double a = random.nextDouble() * Math.PI * 2;
                p.setCompassTarget(p.getLocation().add(Math.cos(a) * 1000, 0, Math.sin(a) * 1000));
                continue;
            }
            p.setCompassTarget(nearest != null ? nearest.getLocation() : p.getWorld().getSpawnLocation());
        }
    }

    /** Called from backgroundTick: rolls the next task once the game has been idle long enough. */
    private void autoRollTick() {
        boolean idle = autoSeconds > 0 && sessionStarted && state == State.IDLE && !fxRunning
                && !paused && !pausePending && cheersUntil == 0 && !participants().isEmpty();
        if (!idle) { idleSince = 0; return; }
        long now = System.currentTimeMillis();
        if (idleSince == 0) { idleSince = now; return; }
        if (now - idleSince >= autoSeconds * 1000L) {
            idleSince = 0;
            spin(null, false);
        }
    }

    // ================================================================== scores

    public void sendScores(CommandSender to) {
        if (stats.values().stream().noneMatch(st -> st.points > 0 || st.sips > 0)) {
            to.sendMessage(Component.text("No scores yet - /drink start to begin!", NamedTextColor.GRAY));
            return;
        }
        to.sendMessage(Component.text("--- DrinkCraft scores ---", NamedTextColor.GOLD, TextDecoration.BOLD));
        if (teams.enabled()) {
            for (TeamManager.Side side : teams.active()) {
                to.sendMessage(Component.text(side.label + ": " + teams.points(side) + " points", side.color, TextDecoration.BOLD));
            }
        }
        stats.values().stream()
                .sorted(Comparator.comparingInt((PlayerStats st) -> st.points).reversed())
                .forEach(st -> to.sendMessage(Component.text(st.name, NamedTextColor.YELLOW)
                        .append(Component.text("  points: " + st.points + "   wins: " + st.wins
                                + "   sips: " + st.sips, NamedTextColor.WHITE))));
    }

    public void resetScores() {
        stats.clear();
        teams.resetPoints();
        streakKey = null;
        streakCount = 0;
        setupScoreboard(); // fresh scoreboard with zeroed sidebar
        broadcast(Component.text("Scores reset.", NamedTextColor.GRAY));
    }

    // ================================================================= helpers

    List<Player> participants() {
        List<Player> list = new ArrayList<>();
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (isParticipant(p)) list.add(p);
        }
        return list;
    }

    private boolean isParticipant(Player p) {
        return p.getGameMode() != GameMode.SPECTATOR;
    }

    static void broadcast(Component msg) {
        Bukkit.broadcast(Component.text("[DrinkCraft] ", NamedTextColor.DARK_AQUA).append(msg));
    }

    private static String formatTime(int seconds) {
        return String.format("%d:%02d", seconds / 60, seconds % 60);
    }
}
