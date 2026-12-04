# DrinkCraft

A Paper plugin for **Minecraft Java 26.3 (Wilderness Bound)**. When a task is spun, the first player to finish it wins and everyone else drinks.

Your friends join with normal vanilla Minecraft 26.3. Only the server needs the plugin.

## 1. Install Java 25
Minecraft 26.x needs Java 25. Install the **Temurin JDK 25** from <https://adoptium.net>, and tick "Set JAVA_HOME" in the installer.

To check it worked, open PowerShell and run `java -version`. It should print `25`.

## 2. Build the plugin
Open PowerShell in this folder and run:

```powershell
.\gradlew.bat build
```

The first build takes a few minutes because it downloads Gradle and the Paper API. When it's done, the plugin is at:

```
build\libs\DrinkCraft-1.0.0.jar
```

## 3. Set up a server
1. Make a folder, e.g. `C:\mc-server`.
2. Download the latest **26.3** Paper jar from <https://papermc.io/downloads/paper> and put it in that folder, renamed to `paper.jar`.
3. In that folder, create `start.bat` containing:
   ```bat
   java -Xms2G -Xmx4G -jar paper.jar --nogui
   pause
   ```
4. Run `start.bat` once. It stops and asks you to accept the EULA. Open `eula.txt`, change it to `eula=true`, and run `start.bat` again.
5. Stop the server (type `stop`), copy `DrinkCraft-1.0.0.jar` into the `plugins` folder, and start the server again.

To let friends join:
- **Same Wi-Fi:** they connect to your PC's local IP (`ipconfig` → IPv4 address).
- **Different networks:** forward port **25565** on your router, or use a free tunnel like playit.gg.

## 4. Play
| Command | What it does |
|---|---|
| `/drink start` | **Starts the night.** Shows two buttons to click: **Free for all** or **Teams**. Then the opening sequence and the first roll, with a new task auto-rolling 3 seconds after each one ends |
| `/drink start ffa` / `teams` | Same, without the menu |
| `/drink start teams <2-8> <random\|pick>` | Teams game with that many teams, split at random or picked by the players |
| `/drink mode` | Shows whether the next game is **Classic** or **Story**, with two buttons to switch |
| `/drink mode story` / `classic` | Sets the mode for the next game. You can't change it while a game is running |
| `/drink story` | In a story game: the chapter, the story legendary, the milestone, the next timer and how many players are in each dimension |
| `/drink story next` | **Ops only.** Pushes a stuck story on to the next step: skips the current beat (no drinks) or moves to the next chapter |
| `/drink story phase <chapter>` | **Ops only.** A testing and recovery tool: jumps to a chapter (`overworld`, `nether`, `hunt`, `gathering` or `fight`), forwards or back. Going back only changes the tasks: the story legendaries and milestones aren't rewound (`/drink story next` moves them on) |
| `/drink join <team>` | Join a team while teams are being picked |
| `/drink team <player> <team>` | Moves a player to another team |
| `/skip` | **Everyone gets one per game.** Rerolls the current task for everyone, no drinks |
| `/drink pause` / `resume` | Votes to pause or resume. It passes when half the players have voted. While paused, every timer stops, mobs and the world freeze, nothing counts, and everyone is held in place and can't be hurt. Ops can add `now` to skip the vote |
| `/drink lobby` | **Admins only.** Puts everyone back in adventure mode until the next start |
| (automatic) | A game started with `/drink start` ends when 3 legendaries have been completed, or after 1 hour 30 minutes, whichever comes first. The time left shows on the sidebar, with warnings at 30, 15, 5 and 1 minutes. Pauses don't count. (In story mode the dragon ends the game instead) |
| `/drink end` | **Admins only.** Ends the night: the awards ceremony, then final scores |
| `/drink restore` | **Admins only.** Carries on the game that was running when the server crashed or stopped: scores, teams, skips, the clock and the story come back, and auto-roll picks up again. The round that was running is lost. Only works while no game is running |
| `/drink spin` | Rolls a rarity, then a task, and starts a round |
| `/drink spin legendary` | Forces a tier (good for testing each animation) |
| `/drink spin <tier> <task>` | Spins that exact task, e.g. `/drink spin rare craft_a_cake`. Press Tab after the tier to list them |
| `/drink odds` | Shows each tier's chance and its punishment |
| `/drink legendary` | Lists the running legendaries and when the next one arrives |
| `/drink legendary new` | Adds a legendary now |
| `/drink legendary skip` | Replaces the oldest legendary with a new one |
| `/drink legendary stop` | Clears all legendaries (no drinks) |
| `/drink hitman` | Starts a Hitman round right away (needs 2+ players) |
| `/drink skip` | Cancels this task (no drinks) and spins a new one |
| `/drink stop` | Cancels the round (no drinks) |
| `/drink auto 10` | Rolls a new task 10 seconds after each one ends (default 3; `/drink auto off` turns it off) |
| `/drink scores` | Shows wins and drinks per player |
| `/drink reset` | **Admins only.** Resets scores |
| `/drink tasks` | Lists every task, grouped by tier |
| `/drink reload` | **Admins only.** Reloads `config.yml` after you edit it |

`/dc` is a shortcut for `/drink`.

"Admins" means ops, or anyone given the `drinkcraft.admin` permission. These commands end, replace or reset a running game, so a stray command or an old button in chat can't wipe it. `/drink start` is also refused while a game is running.

### Rarity tiers
Each spin rolls a rarity first, then picks a task from that tier.

| Tier | Chance | Losers | Spin animation |
|---|---|---|---|
| Common | scales | Take a sip | Quick grey reveal |
| Uncommon | scales | Take 3 sips | Green, chimes, sparkles |
| Rare | scales | Take 5 sips | ✦ Blue, rising amethyst chimes, light particles |
| Epic | scales | Take 8 sips | ✦✦ Purple flicker, beacon sound, magic particles, chat announcement |
| ??? | scales | Take 10 sips | The climb breaks down into scrambled text, glitch noises and portal particles, goes silent, then resolves into **? ? ?** with a sculk shriek. Task names stay scrambled until the reveal. |
| Legendary | background | Finish a whole drink or take a shot | Screen goes dark, a heartbeat speeds up, then lightning, a dragon roar, gold flashing ★ LEGENDARY ★ and totem particles |

The odds, time limit and punishment for each tier are all set in `config.yml`. Losing an Epic or Legendary round also plays a thunder crack. The sidebar counts **sips**, where 12 sips is about one drink.

### Legendary background challenges
Legendaries are big goals that run **alongside** the normal rounds. They show on the sidebar under the sips, all three at once (long names scroll along), with the countdown to the next one.
- One is revealed at the start of the night, then a new one is added every 30 minutes (up to 3 at once).
- If one is completed early, the next one starts straight away (and the 30-minute timer restarts from there).
- **Each new legendary is a vote:** three options pop up in chat, everyone has 10 seconds to click one, and the most voted becomes the legendary. Ties or no votes are picked at random.
- The winner gets the win, and everyone else takes a shot.

Examples: full diamond armour, enchant something, a music disc, a trident, a heart of the sea, a stack of iron, 30 hostile kills, Nether quartz, a blaze rod, a buried treasure chest, ancient debris, reach bedrock.

The fun ones:
- **Return to sender:** kill a ghast by hitting its own fireball back at it.
- **Collect 12 different colours of wool.**
- **Mine every Overworld ore:** mine at least one coal, copper, iron, gold, diamond, lapis, redstone and emerald ore. Normal or deepslate versions count (Nether gold doesn't), and each one ticks off the moment you mine it.
- **Kill a mob with a falling anvil:** drop an anvil on a mob, either by placing it in mid-air or by breaking the block under it.
- **Be the first to drink 60 sips:** counted from when the legendary starts. Losing is how you win, and then everyone else drinks.
- **Trade with villagers 5 times.**
- **Break a mob spawner:** regular or trial spawners.

### No repeats
A task won't come up again until 75% of its rarity has been played since. You can change this with `no-repeat-percent` in the config.

### The opening and scaling odds
- **Lobby:** from the moment the server starts, everyone is in adventure mode and can't break, place, craft, fight or take damage. Everyone is kept within 10 blocks of the world spawn, with a visible border at the edge, so nobody can explore before the game. Players in creative are left alone so the host can build. `/drink lobby` puts everyone back in the lobby after a game.
- **Starting circle:** `/drink start` teleports everyone into a circle around the world spawn point, facing the middle, about 3 blocks apart. The circle grows with the player count. You can look around but not walk off.
- **GO:** the first legendary is revealed, then the first task is shown with a 3-2-1 countdown. **GO** releases everyone and starts the round.
- **Easy first rolls:** the first three rolls only use surface-level tasks you can do with nothing. About half of them come from tasks made for the biome the game started in, like sand and cactus in a desert or snowballs in the snow.
- **Scaling:** early on, most rolls are Common and Uncommon. Over 90 minutes the odds slide towards Rare, Epic and ???. `/drink odds` shows the odds right now, and each tier's `weight` and `late-weight` are in the config.

### MLG water bucket (Epic)
Fall from 20+ blocks and land in water you place on the way down. It counts if you're in the water and alive when you stop falling.

### Points and modes
- Winning a round scores points by rarity: Common 1, Uncommon 2, Rare 3, ??? 4, Epic 5, Legendary 10. The sidebar shows each player's total sips for the night, with no cap, and the tab list shows points.
- **Free for all:** the winner is safe and everyone else drinks.
- **Teams:** 2 to 8 teams (Red, Blue, Green, Yellow, Aqua, Pink, Orange, White). The host picks how many, then **Random** (split evenly) or **Pick your team** (everyone clicks a team in chat, or types `/drink join <colour>`, then the host clicks START; anyone who didn't pick is placed on the smallest team). When someone wins, **every other team** drinks and the points go to the winner's team. Teammates can't hurt each other (set `teams.friendly-fire: true` in the config to allow it). In Hitman, your target is always on another team, so Hitman doesn't come up when uneven teams would give someone a teammate to hunt. In a boss fight, a teammate killing your boss counts as a win for your team. The sidebar shows only each team's combined sips. Counting tasks add up across the team: if the task is "Get 3 diamonds", one teammate's 2 plus another's 1 wins it. The same goes for kills, blocks mined, items gathered, wool colours and every-ore sets. Things you do with your own body (wear, ride, reach a height, enter the Nether) still need one player to do them.

### Everyone does it
About 1 in 5 of the time, a quick task is flipped: **everyone** has to do it. The first to finish still gets the win and the points. Every player who finishes halves the time left for everyone else, down to a minimum of 20 seconds. When time runs out, **everyone who hasn't finished** drinks the normal amount for that rarity. It needs at least 3 players and never happens in Teams.

### On fire
Win 3 rounds in a row and you're **on fire**: every time you win after that, losers drink 2 extra sips. Whoever beats you to a task puts you out and gets 2 bonus points. In Teams the streak belongs to the whole team: 3 team wins in a row sets the team on fire, and any win by the other team puts it out.

### Death tax
Dying costs a sip, unless dying is part of the round (Hitman, arena, boss fights).

### Rule cards and modifiers (in ???)
These aren't races. They change the game and the next task rolls as usual.
- **Rule cards** last 5-10 minutes, and breaking one costs a sip: no jumping, no running, no crafting, no snacks, no crouching, pacifist and the grass is lava.
- **Modifiers:** double trouble (drinks doubled for 3 rounds), zoomies, moon gravity, body swap (everyone swaps places for 1 minute, then goes back; FFA only), drinking buddies (two players linked for 10 minutes; FFA only) and double time (it turns night, and mobs, crops, movement and the day cycle run at 2x speed for 2 minutes).
- Rule cards and modifiers don't use up the roll: a real task rolls 5 seconds later.
- **Hot swap (modifier):** with no warning, everyone's held item moves to another random player, empty hands included.
- **Gift time (modifier):** for 10 minutes, every task you complete gives you a free random item from the game. That includes winning a round, being safe in an "everyone does it" round, winning part of a turbo round and completing a legendary.

### Awards
`/drink end` runs a ceremony: Monster Slayer, Human Excavator, Master Crafter, Assassin, Boss Slayer, Dragon Slayer, Legendary Hunter, Speed Demon, Hot Streak, Rule Breaker, Slowpoke, Crash Test Dummy, Biggest Loser, and MVP last. Only awards someone earned are shown.

### Locator bar
The plugin turns off Minecraft's own locator bar (the strip on the XP bar that points at other players). Set `disable-locator-bar: false` in the config to leave it alone.

### Time of day
"Sleep in a bed" and the Common and Uncommon hostile-mob tasks (killing zombies, skeletons, spiders and creepers, and getting string, bones, gunpowder or a spider eye) only roll from just before sunset until dawn. Rare and higher mob tasks can roll any time, since caves have mobs. Add `time: night` to any task to do the same.

A ??? is guaranteed at least once every 10 rolls (`mystery-every` in the config).

### ??? tasks
- **Hitman:** everyone is secretly given one other player to hunt, from wherever they are. Nobody is teleported. They form a ring, so you're also being hunted. You get a Hitman Compass plus an on-screen arrow and distance. The first to kill **their own** target wins.
  - **The chase:** sprinting **towards** your target gives a speed boost that scales with distance: Speed I from 15-50 blocks, Speed II from 50-100, Speed III beyond that. Within 15 blocks it drops off so the fight is fair. Running away gives nothing.
- **Arena:** after a 5-second warning, everyone is teleported into a tight ring at the world spawn for a brawl to the death. Keep-inventory is on for the fight. When you die, you respawn where you were standing before it started, and survivors are sent back at the end. Drinks go by death order: the first to die gets the full ??? punishment, later deaths get fewer sips, and the last one standing drinks nothing.
- **Turbo round:** 3 common or uncommon tasks roll at once for 4 minutes. Each is its own race: the first to finish one wins it, and everyone else drinks that task's punishment.
- **A Regular Task:** a plain common task, announced as if nothing is odd. Everyone has to do it, and everyone who hasn't finished when time runs out gets a random debuff for 3 minutes (slowness, mining fatigue, weakness, hunger, glowing or darkness) rather than a drink.
- **Heads or tails** (in Common and Uncommon): everyone has 10 seconds to type `heads` or `tails` in chat. The first call is final. A wrong call, or no call, drinks that tier's punishment.
- **Boss fight:** every player gets **their own** armoured zombie in enchanted gear (50 HP, about 3 hearts a hit), spawned 10-18 blocks away. It glows in your colour, has your name on it, and you get an arrow, the distance and its health. The first to kill **their own** boss wins. Killing someone else's doesn't count, and they get a new one.
- **Chat questions:** trivia (35 questions), unscramble a word, a typing race and quick maths. These rounds last 25 seconds, and the answer is revealed if nobody gets it. They also come up in Common, Uncommon and Rare. Add your own under `chat:` in the config.
- **Quick maths:** a random sum appears on everyone's screen, and the first to type the answer in chat wins. The correct answer is hidden from chat.

How a round works:
- A boss bar shows the task and the time left.
- Progress on counted tasks (e.g. "kill 3 zombies") shows above your hotbar.
- The winner gets a **YOU WIN!** screen and everyone else gets **DRINK!**
- The sidebar keeps a running drink count for each player.
- If nobody finishes before the timer runs out, everyone takes a sip. You can change this in the config.
- Spectators are left out, so `/gamemode spectator` lets someone sit out.

### Story mode
Story mode takes you through the whole of Minecraft in one night: Overworld, Nether, stronghold, End, dragon. The normal rounds keep rolling the whole time, but the tasks change to fit where you are in the story. It works with Free for all and Teams.

**Turning it on:** run `/drink mode story` (or click **STORY** in `/drink mode` or the `/drink start` menu), then `/drink start` as usual. The mode sticks until you change it back with `/drink mode classic` or the server restarts.

**You need a fresh world.** Story mode won't start if the server has no End, or if this world's dragon has already been killed. Set `story.require-live-dragon: false` to start anyway.

#### The five chapters
Chapters only move forward. A new chapter never cuts a round short: it changes the tasks from the next roll.

| Chapter | Begins | Tasks |
|---|---|---|
| 1. The Overworld | At GO | The normal task list, minus a few Nether tasks the story covers itself |
| 2. The Nether | Once half the players are in the Nether, or 25 minutes after GO | Nether tasks: magma blocks, gold, piglins, fungus, fortress loot |
| 3. The Hunt | Once the stronghold legendary is out and half the players are back in the Overworld, or 10 minutes after it came out | Eyes of ender, pearls, arrows, stronghold tasks |
| 4. The Gathering | As soon as anyone reaches the End | Things you can do anywhere (chat questions, jumping, eating), since everyone is spread out |
| 5. The Fight | Once everyone is in the End, or 10 minutes after the gathering began | End stone, endermen, crystals, pillars and the dragon |

A chapter change shows a title on everyone's screen and a line in chat.

#### Story legendaries and milestones
The story sets two kinds of goal. Both show on the sidebar under a "★ Story" header, with the milestone marked ▶.
- **Story legendaries** have Legendary stakes. `/drink legendary skip` and `stop` can't touch them.
- **Milestones** have **Epic stakes**: the winner scores Epic points and everyone else takes the Epic punishment. There's one at a time and no time limit. They don't count as legendary wins for the Legendary Hunter award.

They come in this order:
1. **GO:** the opening reveals **Find a Nether fortress** (instead of the usual first legendary vote), and the milestone **Enter the Nether** starts. It's skipped if someone is already in the Nether.
2. **Fortress found:** everyone is told where it is, fortress tasks unlock, and the milestone **Get a blaze rod** starts.
3. **Blaze rod:** the milestone **Craft an eye of ender** starts.
4. **Eye crafted:** the story legendary **Find the stronghold** is revealed and the milestone **Open the End portal** starts. If nobody has crafted an eye 20 minutes after the fortress was found, the stronghold legendary comes out anyway.
5. **Stronghold found:** everyone is told where it is, stronghold tasks unlock, and **Slay the dragon** is revealed.

A milestone is skipped and the story moves on if it's already done: **Get a blaze rod** if someone has a blaze rod, blaze powder or an eye of ender, **Craft an eye of ender** if someone has an eye or the portal is already open, and **Open the End portal** if it's already open. If the round that's running wants the same item (say "Get 3 more eyes of ender"), the milestone waits until that round is over, so one craft never wins both. Story legendaries are revealed between rounds, with the full Legendary animation. If the opening is cancelled, the story starts with the next round instead.

**Every eye of ender** placed in the portal makes everyone else (every other team, in Teams) take a sip. The eye that completes the portal wins **Open the End portal**.

Normal voted legendaries still come up, picked from the current chapter's list, up to 2 at once. When the chapter changes, any that don't fit the new chapter end with no drinks.

#### The End
From the gathering on:
- **Finding the portal:** for everyone not in the End, compasses point at the End portal and an arrow on screen shows the way and the distance. In the Nether, the arrow points to where the portal is in Overworld terms and tells you to go back through. Anyone without a compass is given one.
- **Catch-up speed:** sprinting **towards** the portal gives a speed boost that scales with distance, like the Hitman chase: Speed I from 50-300 blocks, Speed II from 300-1000, Speed III beyond that. Running away gives nothing.
- **No PvP in the End.** Players can't hurt each other there.
- **The dragon can't be hurt** (and nor can the crystals) until everyone has arrived or the gathering timer runs out. Then the fight opens.
- **Dying in the End** keeps your items and levels and puts you back next to the End portal the first player went through (if nobody has come through a portal yet, say an op teleported them, you respawn as normal). It costs 3 sips, which replaces the normal death tax; with the death tax turned off (`death-tax.enabled: false`) it costs nothing.

#### How the game ends
The dragon ends the game. Whoever killed it wins **Slay the dragon** (if nobody got the final hit, it goes to the last player who hit it in the 10 seconds before, or else whoever did the most damage). The awards ceremony follows a few seconds later, and Dragon Slayer is one of the awards. The 90-minute limit and the 3-legendary rule don't apply in story mode. If you want a hard limit anyway, set `story.max-minutes`.

#### Crashes and restarts
A running game (story or classic) is saved to `plugins/DrinkCraft/game-save.yml` when it starts, at every chapter change and story beat, after every round, every minute, and when the server stops. After a crash or restart, admins who join get a **[ RESTORE ]** button in chat; clicking it, or typing `/drink restore`, carries the game on where it was: the chapter, the story beats done so far, the End portal, scores, teams, skips and the time played. Nobody is teleported and inventories are left alone. The round that was running is lost, and a legendary or milestone that was running starts again from zero (story legendaries get their reveal again). Ending the game with `/drink end`, or finishing it, deletes the save.

#### What can come up when
- **Arena** only comes up in chapter 1, while everyone is in the Overworld.
- **Hitman** and **body swap** only come up while everyone is in the same world, and never once someone has reached the End. Boss fights don't come up in the End either.
- No jumping, no running and pacifist rule cards don't come up in the End, and the grass is lava only comes up in the Overworld and the Hunt. If one of them is running when the gathering starts, it's lifted.
- **Don't make eye contact** (a rule card: making an enderman angry costs a sip) only comes up in the Fight. In the default config, **Shrunk** (a modifier: everyone is half size) is only in the Fight's task list too.
- Dragon and crystal tasks only come up in the Fight, while there's a dragon or crystal left to hit.

#### Team tasks
In Teams, some story tasks only come up when every team has at least 2 players online:
- **Three-Legged Race:** your team travels 150 (or 300) blocks without anyone straying more than 5 blocks from the others.
- **Sharing is Caring:** throw a gold ingot and have a teammate pick it up.
- **Avenger:** kill the mob that killed your teammate, within 60 seconds.
- **Whole-team tasks** need everyone: the whole team inside the fortress or stronghold at once, everyone on top of a pillar, every teammate destroying a crystal, or 50 dragon damage with everyone landing a hit.

#### Settings
Everything is under `story:` in `config.yml`: the chapter timers, the eye and End death sips, the catch-up speed, the compass, the side-legendary cap and `max-minutes`. Each chapter's tasks are under `story.tasks`, in the same format as the normal list. A task can add `needs: fortress` or `needs: stronghold` (it waits until that's been found) and `team: true` or `team: all`. `story.overworld-exclude` lists the normal tasks left out of chapter 1. Scaling runs over 150 minutes in story mode (`story.scaling-minutes`), since the game is longer. Updating to this version moves your server's old `config.yml` to `config-old.yml` (the new config has the story settings), so copy any custom changes back from there.

## 5. Customize tasks
Edit `plugins/DrinkCraft/config.yml`, then run `/drink reload`. Each task looks like this:

```yaml
tasks:
  rare:
    - { type: KILL, target: zombie, amount: 5, name: "Kill 5 zombies" }
```

Put each task under `common`, `uncommon`, `rare`, `epic` or `legendary`.

The available types are listed at the top of the config.

If a target is misspelled, that task is skipped and a warning appears in the server console.

Fairness rules:
- For "get X" tasks, only items you pick up **after** the spin count.
- For Nether, End and Y-level tasks, a player who is already there when the task is spun has to leave and come back.

## Troubleshooting
- **"Unsupported API version" on startup:** your server isn't on 26.3. Update the Paper jar, or change `api-version` in `src/main/resources/plugin.yml` to match your server and rebuild.
- **Build error about the Java version:** run `java -version` and make sure it shows 25.

Other tasks worth knowing:
- **Reach the build limit (Epic):** stand on top of the highest block you can place (Y=320).
- **Compasses:** during a game, any normal compass you craft or find points at the nearest other player (the nearest enemy in Teams), but spins once you're within 25 blocks (`compass-off-distance`). Like vanilla, compasses only work in the Overworld. During Hitman, a hunter's compass points at their target instead.
- **Screen text:** the text in the middle of the screen uses the smaller subtitle size. Set `small-titles: false` in the config for the big Minecraft titles.
- **Updating:** when a new DrinkCraft jar has a newer config, your old `config.yml` is moved to `config-old.yml` and the new one is written on startup, so removed tasks can't linger. If you had custom changes, copy them back from `config-old.yml`.
