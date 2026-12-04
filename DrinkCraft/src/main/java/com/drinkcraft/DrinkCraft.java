package com.drinkcraft;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.List;
import java.util.Locale;

public final class DrinkCraft extends JavaPlugin implements TabCompleter {

    private static final List<String> SUBCOMMANDS =
            List.of("start", "mode", "story", "join", "end", "pause", "resume", "lobby", "spin", "skip", "hitman", "legendary", "team", "stop", "auto", "scores", "odds", "tasks", "reset", "reload", "restore");

    private GameManager game;

    @Override
    public void onEnable() {
        updateConfigIfOld();
        saveDefaultConfig();
        game = new GameManager(this);
        game.loadConfig();
        game.setupScoreboard();
        game.setupLobby();
        game.logSave(); // a game saved before a crash or restart is waiting for /drink restore
        getServer().getPluginManager().registerEvents(new TaskListener(this, game), this);
        getServer().getPluginManager().registerEvents(game.luckyBlocks(), this);
        var cmd = getCommand("drink");
        if (cmd != null) cmd.setTabCompleter(this);
        getLogger().info("DrinkCraft ready - /drink spin to start. Drink responsibly!");
    }

    /** Lets a player end, reset or reload a running game. Ops have it by default (plugin.yml). */
    static final String ADMIN_PERMISSION = "drinkcraft.admin";
    private static final java.util.Set<String> ADMIN_ONLY = java.util.Set.of("end", "reset", "reload", "lobby", "restore");

    @Override
    public void onDisable() {
        if (game != null) game.shutdown();
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command,
                             String label, String [] args) {
        // /skip - each player's one reroll per game
        if (command.getName().equalsIgnoreCase("skip")) {
            if (!(sender instanceof Player p)) {
                sender.sendMessage(Component.text("Only players have a skip.", NamedTextColor.RED));
                return true;
            }
            String err = game.useSkip(p);
            if (err != null) sender.sendMessage(Component.text(err, NamedTextColor.RED));
            return true;
        }
        String sub = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);
        // Commands that throw away a game in progress are for admins only (ops by default), so a
        // stray /drink end, or an old button clicked in chat, can't wipe everyone's progress.
        if (ADMIN_ONLY.contains(sub) && !sender.hasPermission(ADMIN_PERMISSION)) {
            sender.sendMessage(Component.text("Only admins can use /drink " + sub + " - it changes the game for everyone.", NamedTextColor.RED));
            return true;
        }
        switch (sub) {
            case "start" -> {
                if (args.length < 2) {
                    // No mode given: show a clickable choice
                    sender.sendMessage(Component.text("Start DrinkCraft - pick a mode:", NamedTextColor.GOLD, TextDecoration.BOLD));
                    sender.sendMessage(Component.text("  [ FREE FOR ALL ]", NamedTextColor.GREEN, TextDecoration.BOLD)
                            .clickEvent(ClickEvent.runCommand("/drink start ffa"))
                            .hoverEvent(HoverEvent.showText(Component.text("Every player for themselves. Winner is safe, everyone else drinks.")))
                            .append(Component.text("   ", NamedTextColor.WHITE))
                            .append(Component.text("[ TEAMS ]", NamedTextColor.AQUA, TextDecoration.BOLD)
                                    .clickEvent(ClickEvent.runCommand("/drink start teams"))
                                    .hoverEvent(HoverEvent.showText(Component.text("Pick how many teams, then random or choose your own. When someone wins, every other team drinks.")))));
                    sender.sendMessage(Component.text("  Click one, or type /drink start ffa  or  /drink start teams", NamedTextColor.GRAY));
                    sender.sendMessage(modeRow());
                    return true;
                }
                String mode = args[1].toLowerCase(Locale.ROOT);
                if (mode.equals("teams") || mode.equals("team")) {
                    if (args.length < 3) {
                        // How many teams?
                        Component row = Component.text("  ");
                        for (int n = 2; n <= TeamManager.MAX_TEAMS; n++) {
                            row = row.append(Component.text("[ " + n + " ]", NamedTextColor.AQUA, TextDecoration.BOLD)
                                            .clickEvent(ClickEvent.runCommand("/drink start teams " + n))
                                            .hoverEvent(HoverEvent.showText(Component.text(n + " teams"))))
                                    .append(Component.text(" "));
                        }
                        sender.sendMessage(Component.text("How many teams?", NamedTextColor.GOLD, TextDecoration.BOLD));
                        sender.sendMessage(row);
                        return true;
                    }
                    int n;
                    try {
                        n = Integer.parseInt(args[2]);
                    } catch (NumberFormatException e) {
                        sender.sendMessage(Component.text("Usage: /drink start teams <2-" + TeamManager.MAX_TEAMS + "> [random|pick]", NamedTextColor.RED));
                        return true;
                    }
                    String err = game.setTeamCount(n);
                    if (err != null) {
                        sender.sendMessage(Component.text(err, NamedTextColor.RED));
                        return true;
                    }
                    if (args.length < 4) {
                        // Random or pick?
                        sender.sendMessage(Component.text(n + " teams - how are they made?", NamedTextColor.GOLD, TextDecoration.BOLD));
                        sender.sendMessage(Component.text("  [ RANDOM ]", NamedTextColor.GREEN, TextDecoration.BOLD)
                                .clickEvent(ClickEvent.runCommand("/drink start teams " + n + " random"))
                                .hoverEvent(HoverEvent.showText(Component.text("Split everyone evenly at random and start")))
                                .append(Component.text("   "))
                                .append(Component.text("[ PICK YOUR TEAM ]", NamedTextColor.AQUA, TextDecoration.BOLD)
                                        .clickEvent(ClickEvent.runCommand("/drink start teams " + n + " pick"))
                                        .hoverEvent(HoverEvent.showText(Component.text("Everyone clicks a team in chat, then you start the game")))));
                        return true;
                    }
                    String how = args[3].toLowerCase(Locale.ROOT);
                    if (how.equals("pick")) {
                        String e2 = game.openTeamPick(n, sender);
                        if (e2 != null) sender.sendMessage(Component.text(e2, NamedTextColor.RED));
                        return true;
                    }
                    if (how.equals("random")) {
                        // a fresh random split, even if a pick was open
                        game.cancelTeamPick();
                    } else if (!how.equals("go")) {
                        sender.sendMessage(Component.text("Usage: /drink start teams " + n + " <random|pick>", NamedTextColor.RED));
                        return true;
                    }
                }
                String err = game.startGame(mode, sender instanceof Player pl ? pl : null);
                if (err != null) sender.sendMessage(Component.text(err, NamedTextColor.RED));
            }
            case "join" -> {
                if (!(sender instanceof Player pl)) {
                    sender.sendMessage(Component.text("Only players can join a team.", NamedTextColor.RED));
                    return true;
                }
                if (args.length < 2) {
                    sender.sendMessage(Component.text("Usage: /drink join <team>", NamedTextColor.RED));
                    return true;
                }
                String err = game.joinTeam(pl, args[1]);
                if (err != null) sender.sendMessage(Component.text(err, NamedTextColor.RED));
            }
            case "team" -> {
                if (args.length < 3) {
                    sender.sendMessage(Component.text("Usage: /drink team <player> <team colour>", NamedTextColor.RED));
                    return true;
                }
                Player target = Bukkit.getPlayerExact(args[1]);
                if (target == null) {
                    sender.sendMessage(Component.text("That player isn't online.", NamedTextColor.RED));
                    return true;
                }
                String err = game.setTeam(target, args[2]);
                if (err != null) sender.sendMessage(Component.text(err, NamedTextColor.RED));
            }
            case "mode" -> {
                if (args.length >= 2) {
                    String m = args[1].toLowerCase(Locale.ROOT);
                    if (!m.equals("story") && !m.equals("classic")) {
                        sender.sendMessage(Component.text("Usage: /drink mode <classic|story>", NamedTextColor.RED));
                        return true;
                    }
                    String err = game.setStoryNext(m.equals("story"));
                    if (err != null) {
                        sender.sendMessage(Component.text(err, NamedTextColor.RED));
                        return true;
                    }
                    Bukkit.broadcast(Component.text("[DrinkCraft] ", NamedTextColor.DARK_AQUA)
                            .append(Component.text("The next game is " + (game.storyNext()
                                    ? "STORY mode: Overworld, Nether, stronghold, End - the dragon ends the game."
                                    : "CLASSIC mode."), NamedTextColor.GOLD)));
                }
                sender.sendMessage(modeRow());
            }
            case "story" -> {
                String arg = args.length >= 2 ? args[1].toLowerCase(Locale.ROOT) : "";
                if (arg.equals("next") || arg.equals("phase")) {
                    if (!sender.isOp()) {
                        sender.sendMessage(Component.text("Only operators can move the story along.", NamedTextColor.RED));
                        return true;
                    }
                    String result;
                    if (arg.equals("next")) {
                        result = game.story().next();
                    } else if (args.length < 3) {
                        result = "!Usage: /drink story phase <overworld|nether|hunt|gathering|fight>";
                    } else {
                        result = game.story().setPhase(args[2]);
                    }
                    boolean bad = result.startsWith("!");
                    sender.sendMessage(Component.text(bad ? result.substring(1) : result, bad ? NamedTextColor.RED : NamedTextColor.GREEN));
                } else {
                    game.story().sendStatus(sender);
                }
            }
            case "end" -> game.endGame();
            case "restore" -> {
                String err = game.restoreGame();
                if (err != null) sender.sendMessage(Component.text(err, NamedTextColor.RED));
            }
            case "pause", "resume" -> {
                boolean force = args.length >= 2 && args[1].equalsIgnoreCase("now") && sender.isOp();
                String err = game.votePause(sender, sub.equals("resume"), force);
                if (err != null) sender.sendMessage(Component.text(err, NamedTextColor.RED));
            }
            case "vote" -> {
                if (!(sender instanceof Player p)) return true;
                String err = game.castVote(p, args.length >= 2 ? args[1] : "");
                if (err != null) sender.sendMessage(Component.text(err, NamedTextColor.RED));
            }
            case "lobby" -> {
                String err = game.enterLobby();
                if (err != null) sender.sendMessage(Component.text(err, NamedTextColor.RED));
            }
            case "spin" -> {
                // /drink spin            -> weighted random rarity
                // /drink spin legendary  -> force a tier (handy for testing animations)
                Tier forced = null;
                if (args.length >= 2) {
                    try {
                        forced = Tier.parse(args[1]);
                    } catch (IllegalArgumentException e) {
                        sender.sendMessage(Component.text("Unknown tier. Use common/uncommon/rare/epic/legendary/mystery.", NamedTextColor.RED));
                        return true;
                    }
                }
                // /drink spin <tier> <task>  -> spin that exact task
                String name = args.length >= 3 ? String.join(" ", java.util.Arrays.copyOfRange(args, 2, args.length)) : null;
                String err = game.spin(forced, false, name);
                if (err != null) sender.sendMessage(Component.text(err, NamedTextColor.RED));
            }
            case "skip" -> {
                // Cancel current round (no drinks) and spin a new one
                game.stop();
                String err = game.spin(null, false);
                if (err != null) sender.sendMessage(Component.text(err, NamedTextColor.RED));
            }
            case "hitman" -> {
                // Force a Hitman round (for testing / when you just want chaos)
                String err = game.spin(null, true);
                if (err != null) sender.sendMessage(Component.text(err, NamedTextColor.RED));
            }
            case "legendary" -> {
                String arg = args.length >= 2 ? args[1].toLowerCase(Locale.ROOT) : "";
                switch (arg) {
                    case "new" -> {
                        String err = game.newLegendary();
                        if (err != null) sender.sendMessage(Component.text(err, NamedTextColor.RED));
                    }
                    case "skip" -> {
                        String err = game.skipLegendary();
                        if (err != null) sender.sendMessage(Component.text(err, NamedTextColor.RED));
                    }
                    case "stop" -> {
                        if (!game.stopLegendary()) sender.sendMessage(Component.text("No legendary challenge is running.", NamedTextColor.GRAY));
                    }
                    default -> game.sendLegendaryStatus(sender);
                }
            }
            case "stop" -> {
                if (!game.stop()) sender.sendMessage(Component.text("No round is running.", NamedTextColor.GRAY));
            }
            case "auto" -> {
                if (args.length < 2) {
                    sender.sendMessage(Component.text("Usage: /drink auto <seconds|off>", NamedTextColor.RED));
                    return true;
                }
                if (args[1].equalsIgnoreCase("off")) {
                    game.setAutoSpin(0, true);
                } else {
                    try {
                        int secs = Integer.parseInt(args[1]);
                        if (secs < 1) throw new NumberFormatException();
                        game.setAutoSpin(secs, true);
                    } catch (NumberFormatException e) {
                        sender.sendMessage(Component.text("Seconds must be a whole number 1 or higher.", NamedTextColor.RED));
                    }
                }
            }
            case "scores" -> game.sendScores(sender);
            case "reset" -> game.resetScores();
            case "tasks" -> {
                for (Tier t : Tier.values()) {
                    List<Task> list = game.getPool().get(t);
                    sender.sendMessage(Component.text(t.upper() + " (" + list.size() + ") - losers: "
                            + game.settings(t).punishment(), t.color()));
                    for (Task task : list) {
                        sender.sendMessage(Component.text("  - " + task.name(), NamedTextColor.WHITE));
                    }
                }
            }
            case "odds" -> {
                boolean bg = game.legendaryIsBackground();
                int total = 0;
                for (Tier t : Tier.values()) {
                    if (bg && t == Tier.LEGENDARY) continue;
                    if (!game.getPool().get(t).isEmpty()) total += game.weightNow(t);
                }
                int pctDone = game.scalingPercent();
                sender.sendMessage(Component.text("Rarity odds right now" + (pctDone >= 0
                        ? " (" + pctDone + "% of the way from early-game to late-game odds):" : ":"), NamedTextColor.GOLD));
                for (Tier t : Tier.values()) {
                    Tier.Settings s = game.settings(t);
                    if (bg && t == Tier.LEGENDARY) {
                        sender.sendMessage(Component.text(String.format("  %-10s  background challenge  -  %s (%d sips)",
                                t.display(), s.punishment(), s.sips()), t.color()));
                        continue;
                    }
                    boolean has = !game.getPool().get(t).isEmpty();
                    double pct = (has && total > 0) ? 100.0 * game.weightNow(t) / total : 0;
                    sender.sendMessage(Component.text(String.format("  %-10s %5.1f%%  -  %s (%d sips, %d pts)",
                            t.display(), pct, s.punishment(), s.sips(), s.points()), t.color()));
                }
            }
            case "reload" -> {
                game.stop();
                game.loadConfig();
                int n = 0;
                for (List<Task> l : game.getPool().values()) n += l.size();
                sender.sendMessage(Component.text("Config reloaded: " + n + " tasks.", NamedTextColor.GREEN));
            }
            default -> {
                sender.sendMessage(Component.text("DrinkCraft commands:", NamedTextColor.GOLD));
                sender.sendMessage(Component.text(" /drink start [ffa|teams] - start the night (intro + auto-roll after each task)", NamedTextColor.YELLOW));
                sender.sendMessage(Component.text(" /drink start teams <2-8> <random|pick> - teams game; pick lets everyone choose", NamedTextColor.YELLOW));
                sender.sendMessage(Component.text(" /drink mode [classic|story] - the next game's mode (story: all the way to the dragon)", NamedTextColor.YELLOW));
                sender.sendMessage(Component.text(" /drink story - where the story is (ops: next | phase <chapter> to move it along)", NamedTextColor.YELLOW));
                sender.sendMessage(Component.text(" /drink join <team> - pick your team while teams are being chosen", NamedTextColor.YELLOW));
                sender.sendMessage(Component.text(" /drink end - end the night: awards and final scores (admins)", NamedTextColor.YELLOW));
                sender.sendMessage(Component.text(" /drink restore - carry on the saved game after a crash or restart (admins)", NamedTextColor.YELLOW));
                sender.sendMessage(Component.text(" /drink team <player> <team> - move someone to another team", NamedTextColor.YELLOW));
                sender.sendMessage(Component.text(" /drink lobby - everyone back to adventure mode until the next start (admins)", NamedTextColor.YELLOW));
                sender.sendMessage(Component.text(" /drink pause | resume - vote to pause or resume the game (ops: add 'now' to skip the vote)", NamedTextColor.YELLOW));
                sender.sendMessage(Component.text(" /drink spin [tier] [task] - spin a new task (tier forces a rarity, task picks one - Tab lists them)", NamedTextColor.YELLOW));
                sender.sendMessage(Component.text(" /drink skip - cancel this task and spin again", NamedTextColor.YELLOW));
                sender.sendMessage(Component.text(" /drink hitman - start a Hitman round right now", NamedTextColor.YELLOW));
                sender.sendMessage(Component.text(" /drink legendary [new|skip|stop] - background legendary challenges", NamedTextColor.YELLOW));
                sender.sendMessage(Component.text(" /drink stop - cancel the round (no drinks)", NamedTextColor.YELLOW));
                sender.sendMessage(Component.text(" /drink auto <minutes|off> - auto-spin", NamedTextColor.YELLOW));
                sender.sendMessage(Component.text(" /drink scores | odds | tasks  (admins: reset | reload)", NamedTextColor.YELLOW));
            }
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command,
                                      String alias, String [] args) {
        if (args.length == 1) {
            String p = args[0].toLowerCase(Locale.ROOT);
            return SUBCOMMANDS.stream().filter(s -> s.startsWith(p)).toList();
        }
        if (args.length == 3 && args[0].equalsIgnoreCase("spin")) {
            try {
                Tier t = Tier.parse(args[1]);
                String p = GameManager.slug(args[2]);
                return game.getPool().get(t).stream().map(GameManager::taskSlug)
                        .filter(s -> s.startsWith(p)).distinct().toList();
            } catch (IllegalArgumentException e) {
                return List.of();
            }
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("spin")) {
            String p = args[1].toLowerCase(Locale.ROOT);
            return java.util.Arrays.stream(Tier.values())
                    .map(t -> t.name().toLowerCase(Locale.ROOT))
                    .filter(s -> s.startsWith(p)).toList();
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("start")) {
            return List.of("ffa", "teams");
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("team")) {
            return null; // player names
        }
        if (args.length == 3 && args[0].equalsIgnoreCase("team")
                || args.length == 2 && args[0].equalsIgnoreCase("join")) {
            List<String> out = new java.util.ArrayList<>();
            for (TeamManager.Side s : TeamManager.firstN(game.teamCount())) out.add(s.id());
            return out;
        }
        if (args.length == 3 && args[0].equalsIgnoreCase("start") && args[1].equalsIgnoreCase("teams")) {
            return List.of("2", "3", "4", "5", "6", "7", "8");
        }
        if (args.length == 4 && args[0].equalsIgnoreCase("start") && args[1].equalsIgnoreCase("teams")) {
            return List.of("random", "pick");
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("legendary")) {
            return List.of("new", "skip", "stop");
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("auto")) {
            return List.of("off", "5", "10", "15");
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("mode")) {
            return List.of("classic", "story");
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("story")) {
            return sender.isOp() ? List.of("next", "phase") : List.of();
        }
        if (args.length == 3 && args[0].equalsIgnoreCase("story") && args[1].equalsIgnoreCase("phase")) {
            List<String> out = new java.util.ArrayList<>();
            for (StoryMode.Chapter c : StoryMode.Chapter.values()) out.add(c.key());
            return out;
        }
        return List.of();
    }

    /** "Mode: [ CLASSIC ] [ STORY ]" - the current pick highlighted, both clickable. */
    private Component modeRow() {
        boolean story = game.storyNext();
        return Component.text("  Mode: ", NamedTextColor.GOLD)
                .append(Component.text("[ CLASSIC ]", story ? NamedTextColor.DARK_GRAY : NamedTextColor.GREEN, TextDecoration.BOLD)
                        .clickEvent(ClickEvent.runCommand("/drink mode classic"))
                        .hoverEvent(HoverEvent.showText(Component.text("Normal DrinkCraft: the game ends on time or legendaries"))))
                .append(Component.text("  "))
                .append(Component.text("[ STORY ]", story ? NamedTextColor.LIGHT_PURPLE : NamedTextColor.DARK_GRAY, TextDecoration.BOLD)
                        .clickEvent(ClickEvent.runCommand("/drink mode story"))
                        .hoverEvent(HoverEvent.showText(Component.text("Overworld, Nether, stronghold, End: the rounds keep rolling and killing the dragon ends the game"))));
    }

    /**
     * If the server's config.yml is from an older version of the plugin, it's moved to
     * config-old.yml and the new one is written, so removed tasks can't stay active.
     */
    private void updateConfigIfOld() {
        java.io.File file = new java.io.File(getDataFolder(), "config.yml");
        if (!file.exists()) return;
        int bundled;
        try (java.io.InputStream in = getResource("config.yml")) {
            if (in == null) return;
            org.bukkit.configuration.file.YamlConfiguration def = org.bukkit.configuration.file.YamlConfiguration
                    .loadConfiguration(new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8));
            bundled = def.getInt("config-version", 0);
        } catch (java.io.IOException e) {
            return;
        }
        int onDisk = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(file).getInt("config-version", 0);
        if (onDisk >= bundled) return;
        java.io.File old = new java.io.File(getDataFolder(), "config-old.yml");
        if (old.exists()) old.delete();
        if (file.renameTo(old)) {
            getLogger().info("config.yml was from an older DrinkCraft - saved it as config-old.yml and wrote the new one.");
        }
    }
}
