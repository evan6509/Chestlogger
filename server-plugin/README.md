# Chest Logger CSV for Bukkit servers

One Java 25 plugin JAR targets Spigot, Paper, Purpur and Folia for Minecraft 26.2 and 26.3. This is a partial, event-based port. The standalone Gradle project compiles the existing Java CSV writer, cell encoder and inventory diff from this checkout alongside the plugin. It has no Fabric or Minecraft server implementation dependency at runtime.

## Build and install

From the repository root with JDK 25 selected, run

```sh
./gradlew -p server-plugin --no-daemon --max-workers=1 build
```

Copy `server-plugin/build/libs/chestlogger-csv-server-1.0.0.jar` to the stopped server's `plugins/` directory and start the server normally. No client install or configuration is required. Players and the console can run `/chestlogger info` to see the version. CI builds all eight API suites and embeds `CHESTLOGGER_VERSION+GITHUB_SHA` in the descriptor. The stable release download name is `chestlogger-csv-server.jar`. Local builds default to 1.0.0 and omit the revision when GITHUB_SHA is unset.

All worlds append to **`plugins/ChestLoggerCSV/ChestLog/chestlog.csv`** by default. This keeps the plugin log separate from Fabric world saves. Use the Bukkit world key in `dimension` together with the block coordinates. Entity storage has an `entity_uuid`. Private ender storage uses `storage_owner_uuid` and the active chest location when available, falling back to the owner's location. Menu coordinates are captured at open, so moving storage may have moved by close.

The file uses the [Fabric CSV columns](../README.md#csv-columns), including signed numeric deltas, positive quantities, related endpoints, grouped event UUIDs, local timestamps, UTF-8 BOM, CRLF, quoting and spreadsheet formula escaping. The plugin writes and flushes each batch synchronously under a shared lock. Busy hopper farms can grow the file quickly and disk latency can stall region threads. Protect the file as player data. Rotate or back it up while stopped. Startup validates existing records and upgrades a valid 21-column legacy file with a backup. A bad header or truncated record prevents startup of the logger. A write failure stops logging until restart.

`item_data` is JSON with `id`, normalized `count` of 1 and a `bukkit_components` string from Bukkit item metadata. Its component representation differs from Fabric's native codec. `item_name` uses the custom display or item name when available and otherwise the item key's path. Component strings can differ between server implementations.

## Coverage and interpretation

- `OPEN` and `CLOSE` follow supported menus with identifiable block or entity inventories. These include ordinary chests, barrels, shulkers, hoppers, processing blocks, storage vehicles and player-owned ender inventories exposed by the API. A double chest records both halves under one open or close ID.
- `ADD` and `REMOVE` compare totals for each item variant per physical inventory across supported clicks, shift-clicks, swaps, slot drops, drags, collection to cursor and lectern book removal. Slot rearrangements within a half cancel out. Player attribution requires an observed action and matching variant, direction and quantity budget. Direct top-slot clicks are limited to the selected half. Drag budgets use the increases proposed for each physical half, excluding player inventory slots. Collection and shift-clicks from the player inventory can span halves. Simply viewing a menu never assigns its automation to the viewer.
- `PLACE`, `BREAK`, `EXPLOSION` and `DESTROY` cover accepted block placement, mining, destructive explosion lists, block burning, storage vehicle placement and vehicle destruction where events are supplied. Available initial or removed contents share the action's ID and use the `_CONTENTS` suffix. Hopper placement checks for storage directly above it. Removal counts describe contents at the location, even if they survive as drops. Explosion actors stay blank. Only direct player attackers are recorded for vehicle destruction. Unresolved loot tables are skipped to avoid generating loot. A physical ender chest has no private contents to remove.
- `HOPPER_REMOVE` and `HOPPER_ADD` link a single identifiable source to a measured matching destination increase, capped at the offered amount across both halves. This also covers hopper pickup from item entities. Server implementations can temporarily resize or remove the source stack during the event, so the source loss is inferred from the accepted quantity. Server settings that suppress hopper events reduce coverage.
- `STORAGE_ADD` and `STORAGE_REMOVE` include otherwise unmatched changes during observations and changes around cooking, furnace fuel, brewing, brewing fuel, crafter and dropper-to-inventory events. The plugin does no continuous inventory polling.

Handlers run at monitor priority and skip cancelled events. Placement and destruction reflect the accepted event and block list at that priority. A later plugin, rollback or server mechanic can change the outcome. There is no portable post-transaction hook. Each inventory is read at the next observed mutation or the next scheduled tick.

When a hopper draws from an inventory with a pending action, the plugin waits for the destination counts before attributing the source change. Only confirmed transfers are deducted. For example, a 32-item withdrawal produces a `REMOVE` of 32 whether a later one-item offer succeeds or is rejected. The plugin measures each offer separately. A confirmed onward transfer can reveal a matching arrival at an intermediate hopper. Downstream rows may therefore appear before earlier actions in the file.

A double source chest exposes no reliable hopper slot. Its destination gains use `STORAGE_ADD`, and observed losses left after player attribution use `STORAGE_REMOVE`. The accepted amount is excluded from the player's withdrawal budget once across both halves. If a destination is unreadable, the possible unconfirmed loss stays unattributed. Same-tick changes can net out, and unrelated changes of the same variant can be indistinguishable. Treat these rows as evidence of observed activity. They cannot prove theft or provide a complete ledger.

Repeated events reuse one scheduled check per live owner while preserving each event boundary. Spigot schedules synchronous checks. The isolated Paper adapter uses the region scheduler for blocks and the entity scheduler for moving and private storage. It rechecks ownership and availability before reading. Only actor identity is needed later for a block action. Retired or rejected entity work discards the observation and dependent pending actions without world access. Lost ownership, unloaded chunks, changed block types, disconnects or shutdown may lose pending changes. A same-type replacement without a lifecycle event may be indistinguishable.

There is no general command attribution, player ground-pickup tracking, polling of arbitrary plugin edits, dispenser-to-world audit, complete direct block interaction or animal-death coverage, or support for every custom menu and modded inventory. Events with missing holders and unsupported click types may be skipped.

## Verification

`build` runs the Spigot and Paper 26.2 checks. Run all eight isolated API suites with

```sh
./gradlew -p server-plugin --no-daemon --max-workers=1 clean build testPlatforms
```

The verification run used Temurin 25.0.3+9 and Gradle 9.6.1 with cached dependencies and `--offline`. The two Spigot coordinates are snapshots and can change when resolved online.

| API | Minecraft 26.2 | Minecraft 26.3 |
| --- | --- | --- |
| Spigot | 26.2-R0.1-SNAPSHOT (20260915.151451-13) | 26.3-R0.1-SNAPSHOT (20261208.093510-12) |
| Paper | 26.2.build.135-stable | 26.3.build.278-stable |
| Purpur | 26.2.build.2633-stable | 26.3.build.2662-stable |
| Folia | 26.2.build.7-beta | 26.3.build.31-stable |

Each JVM uses the packaged JAR and one server API. Tests check plugin metadata, API linkage, Bukkit cancellation dispatch, mocked inventories and events, partial transfers, double chests, output escaping, concurrent writes, restart validation and unloaded storage. Paper-family tests dispatch concurrent chunk callbacks through mocked region schedulers. Folia tests also compile the matching development bundle's entity scheduler and tick lists against small test fixtures to exercise player migration, retirement and rejected scheduling on separate threads.

No server was started or existing world used. Live gameplay, server startup, server-specific event timing and interactions with other plugins remain unverified.
