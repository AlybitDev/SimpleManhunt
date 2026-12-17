# SimpleManhunt

A lightweight Manhunt plugin for **Paper and Spigot 26.4** (Minecraft 26.4, Java 25+).

Everyone joins as a **Hunter**, frozen in place. An operator opens a GUI, clicks player heads to switch people between **Hunter (blue)** and **Runner (red)**, and starts the round. A 10-second countdown plays, the selected runners and hunters are released, and the manhunt begins.

## Features

- **Frozen lobby:** every player is frozen (movement, teleports, damage, block breaking/placing, block and entity interactions and item drops are blocked) from the moment they join until the manhunt starts.
- **Team GUI:** `/manhunt gui` opens a 54-slot menu with a player head for each online player. Click a head to toggle that player between Hunter and Runner. Teams are locked once the countdown starts. Heads keep their assigned slots while the GUI is open and clicks are validated against the slot that was actually rendered, so a stale click cannot toggle someone else after a refresh.
- **Live GUI refresh:** open GUIs redraw automatically when players join or leave, when a role changes, and as the countdown/cooldown advances.
- **Colored usernames:** Hunters are blue (`§9`) and Runners are red (`§c`) in the tab list, display names, join/quit messages and player chat messages. Mid-round spectators are gray (`§7`).
- **Tracking compass:** every Hunter (and only Hunters) receives a **Runner Tracker** compass when a round starts. It points to the nearest living Runner in the same dimension. If all living Runners have left the Hunter's dimension through a Nether or End portal, the compass points to the portal in the Hunter's dimension that they went in through. The tracking compass cannot be dropped, is removed from non-Hunters and at the end of a round, and is reissued if a Hunter dies and respawns.
- **10-second countdown:** starting the manhunt resets the online participants to a clean inventory/health/effects state, then shows a title countdown (`10` → `1`, then `GO!`). Players stay frozen during the countdown. Joining the lobby or joining mid-round as a spectator does **not** clear saved inventories or XP; only starting a round or completing a world reset does.
- **During the manhunt:**
  - Hunters respawn normally (at the current round world's spawn) when they die.
  - A Runner who dies becomes a Spectator immediately and stays one for the rest of the round.
  - Players who join during the countdown, active manhunt or cooldown join as Spectators with gray names.
  - A Runner who disconnects during the countdown/active round is eliminated.
  - When every Runner has been eliminated, the Hunters win.
  - If the Ender Dragon is defeated in the round's End world, the Runners win.
- **30-second cooldown and automatic fresh world:**
  - After a round ends, a 30-second countdown runs.
  - At zero, a brand-new world set is generated with a **new random seed**: a new overworld, Nether and End.
  - Everyone is teleported into the new world, put in Survival, reset to **Hunter** by default, frozen again, and the next lobby begins.
  - The plugin waits until every online player has actually arrived in the new world before retiring the old world set. Failed teleports are retried, and the old world is never unloaded while a player is still in it.
  - The previous round's worlds are unloaded and deleted asynchronously, with failed unloads/deletions queued and retried during the server session.
  - Nether and End portals are linked inside the current round's world set, and an arrival platform is built at the End spawn so players never fall into the void.
  - If world generation fails, the plugin clearly reports the failure and blocks starting a manhunt in the reused world until `/manhunt reset` generates a fresh one.
- **No external plugins or libraries required.**

## Installation

1. Download `SimpleManhunt-1.1.0.jar` from the [latest release](https://github.com/AlybitDev/SimpleManhunt/releases/latest).
2. Copy the jar into your server's `plugins/` folder.
3. Start/restart the server. On the first start the plugin immediately prepares the first fresh round world set.
4. Give operators the `simplemanhunt.admin` permission (it is granted to OPs by default).

To build from source instead:

```bash
./gradlew build
```

The jar is written to `build/libs/SimpleManhunt-1.1.0.jar`.

The jar is compiled against the Spigot 26.4 API and only uses APIs shared by Spigot and Paper, so the same jar runs on both.

## Commands and permissions

| Command | Description |
| --- | --- |
| `/manhunt` or `/manhunt gui` | Opens the team GUI (players only). From the console, shows status. |
| `/manhunt start` | Starts the 10-second countdown. Requires at least one online Runner. |
| `/manhunt stop` | Cancels a running countdown, or ends an active manhunt and begins the reset cooldown. |
| `/manhunt status` | Shows the current state, round number, seed and team counts. |
| `/manhunt reset` | While waiting, generates a fresh round world and resets teams. Also retries after a failed world reset. |

- Alias: `/mh`
- Permission: `simplemanhunt.admin` (`default: op`)

Inside the GUI:

- **Click a player head** to switch that player between Hunter and Runner (waiting phase only).
- **Clock item (bottom row, center)** starts the countdown.
- **Book item** shows the current state, round number, seed and team counts.

## Configuration

`plugins/SimpleManhunt/config.yml`:

```yaml
# How many seconds the countdown lasts before a manhunt starts.
countdown-seconds: 10

# How many seconds to wait after a round ends before the fresh world is generated.
reset-cooldown-seconds: 30
```

- `countdown-seconds` is clamped to 1–60.
- `reset-cooldown-seconds` is clamped to 1–300.
- Restart the server after changing the configuration.

## How the world reset works

The server's default world (`level-name`) is never deleted. Instead, every round uses its own set of custom worlds created through the Bukkit/Paper API:

- `smh_round_<n>` — overworld
- `smh_round_<n>_nether` — Nether
- `smh_round_<n>_end` — End

At the start of a round the new world set is generated first, players are moved into the new overworld spawn, and only once every player is confirmed in the new world is the old world set unloaded and deleted. The round counter is stored in `plugins/SimpleManhunt/state.yml`; round IDs from any matching folders are reserved so new worlds never collide with existing folders.

Every round world gets a `.simplemanhunt-round-world` ownership marker file. Startup cleanup and folder deletion only ever remove folders that carry the matching marker (and are not currently loaded); unrelated or archived folders that happen to match `smh_round_<n>` are left untouched. Loaded-world checks and failed unload/deletion retries happen on the main thread and on a cleanup timer. Because Paper 26.x and Spigot store custom worlds differently, the plugin uses each world's `getWorldFolder()` and scans both classic Spigot and Paper 26.x directory layouts.

## Player state and dedicated-server note

SimpleManhunt is intended for a dedicated manhunt server:

- Joining the lobby or joining mid-round as a spectator does **not** clear a player's saved inventory, XP or effects.
- When an operator starts a manhunt, all online players are reset (inventory, armor, off-hand, XP, effects, fire, food, health, flight and game mode) so the round starts fresh.
- Every world reset does the same for all online players as they move into the new round world.

Back up player data before installing the plugin on a server that already has player inventories you care about.

## Notes

- The GUI has 45 head slots. Heads keep stable slots while the GUI is open; if more than 45 players are online, extra players appear when a slot frees up.
- The countdown and cooldown use server ticks (20 ticks = 1 second).
- World creation is done synchronously on the main thread and may pause the server briefly (a few seconds on a small test server).
- Use a server restart rather than `/reload` after changing the plugin jar.
- Tested during development on Paper 26.4 (build 71) and Spigot 26.4 (build 4678) with real client connections: lobby freeze, live GUI refresh on join/leave, head toggling, chat/tab colors, 10-second countdown, mid-round spectator joining, hunter respawn, runner elimination, cooldown, fresh-seed world regeneration and old-world deletion, Nether/End portal linking, player-state preservation on lobby/spectator joins, teleport-cancellation retry during reset, ownership markers, `/manhunt reset`, and the Hunter tracking compass (nearest-Runner switching and pointing to the overworld entry portal while Runners are in the Nether or End).

## Project layout

```text
src/main/java/dev/simplemanhunt/
  SimpleManhuntPlugin.java   Plugin lifecycle and configuration
  ManhuntGame.java           Round state machine, teams, countdown, cooldown, reset
  ManhuntGui.java            Team GUI and live refresh
  ManhuntGuiHolder.java      Inventory marker holder
  TrackingCompass.java       Hunter tracking compass, nearest Runner and portal tracking
  ManhuntListener.java       Freeze, join/quit, chat, GUI and round event handling
  ManhuntCommand.java        /manhunt command and tab completion
  RoundWorldManager.java     Fresh world creation, retired world cleanup
  RoundWorlds.java           One round's overworld/nether/end worlds
  Role.java                  Hunter / Runner with colors
  GameState.java             WAITING, COUNTDOWN, ACTIVE, COOLDOWN, RESETTING
  Winner.java                HUNTERS / RUNNERS
```
