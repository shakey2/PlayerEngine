package com.player2.playerengine.retrieval;

import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import com.player2.playerengine.commands.LocateStorageCommand;
import com.player2.playerengine.commands.WithdrawFromStorageCommand;

/**
 * Phase B2 — complete hand-authored {@link ToolDocument} records for every command
 * registered in {@code PlayerEngineCommands.init()}.
 *
 * <p>B1 authored 15 representative entries as a spike. B2 fills out all 30 registered
 * commands and patches keyword gaps identified in the B1 spike report:
 * <ul>
 *   <li>Singular/plural forms added (e.g. "logs", "trees", "mobs").
 *   <li>Individual mob-type keywords added to {@code attack}.
 *   <li>{@code explore} {@code whenToUse} tightened to reduce false-positive recall.
 * </ul>
 *
 * <p>Commands intentionally excluded (not registered in {@code PlayerEngineCommands}):
 * {@code inventory}, {@code list}, {@code pause}, {@code unpause}, {@code status},
 * and dev-only stubs ({@code CycleTestCommand}, {@code DummyTaskCommand}).
 *
 * <p>The {@code keywords} field on each entry is the primary mechanism for
 * paraphrase/synonym coverage at retrieval time.
 *
 * <p>Command IDs match the strings passed to {@code super(name, ...)} in each Command
 * subclass.
 */
public final class SeedToolMetadata {

    private SeedToolMetadata() {}

    /** Returns all seed documents as an immutable list. */
    public static Collection<ToolDocument> all() {
        return List.of(

            // ------------------------------------------------------------------
            // B1 entries — revised with B2 gap-fills
            // ------------------------------------------------------------------

            doc("get",
                "get",
                "Gather resources or craft any item. Handles mining, chopping, mob drops, and crafting automatically. Any item with a vanilla or modded crafting recipe is supported — not just the catalogued vanilla items.",
                "Use when the NPC needs a specific item or resource in its inventory. Works for raw materials (logs, stone, ores) and crafted items (tools, armor, food). Any item with a crafting recipe is supported, not just catalogued vanilla items. Provide item ID and optional quantity. For MODDED items use the full registry id namespace:path (e.g. iceandfire:podium_oak) — never a bare modded name and never the translation/lang key shown in inventory (block.iceandfire.podium_oak). Bare names work only for vanilla items. If you only know the display/lang key, look up the real registry id with `inspect ITEM <id>` or an advanced tooltip (F3+H). For wooden items use the GENERIC name (sign, planks, log), not a wood species like oak_sign — the best available wood nearby is chosen automatically. Items that require a furnace or smithing table (stone, glass, netherite gear) still work via their catalogue entries. get only fills the NPC's OWN inventory and hands nothing over: when a player asks for the items for themselves (e.g. 'get me 3 logs', 'bring me a sword'), follow get with `give <that player's username> <item> <count>` once it finishes. When the NPC gathers for its own use, do not give.",
                list("get log 20", "get sign 1", "get diamond_chestplate 1", "get iron_ingot 64", "get wooden_pickaxe 1", "get minecraft:iron_pickaxe 1", "get iceandfire:podium_oak 1"),
                list("gather", "collect", "acquire", "obtain", "fetch", "mine", "chop", "harvest",
                     "craft", "make", "create", "build item", "resource", "material", "wood", "stone",
                     "ore", "log", "logs", "trees", "tree", "lumber", "cut trees", "chop trees",
                     "cut wood", "item", "pickaxe", "sword", "tool", "ingredient",
                     "coal", "iron ore", "gravel", "sand", "dirt", "cobblestone", "planks", "sticks",
                     "sign", "signs", "modded item", "registry id", "any item"),
                list("inventory", "crafting")),

            doc("smelt",
                "smelt",
                "Smelt, blast, or smoke an item using a nearby furnace, blast furnace, or smoker as a deferred background job. The NPC walks to the furnace, loads the input plus enough fuel, waits while it cooks (reading the real furnace progress, not a timer), then collects the result.",
                "Use when the NPC needs to cook or smelt raw materials into a processed output — e.g. raw iron/gold/copper ore into ingots, raw food into cooked food, sand into glass, cobblestone into stone. Provide the INPUT item name and an optional count (defaults to 1). The output and cook time are resolved from the recipe registry, so any item with a furnace/blast/smoker recipe works — no need to specify the furnace type. Fuel is chosen and sized automatically (charcoal/coal/planks preferred; lava is not used). The NPC must have the input items in its inventory and a furnace, blast furnace, or smoker must be reachable nearby. Returning to the furnace to collect is a normal success, not a failure. Use 'get' first if the NPC does not yet have the raw material.",
                list("smelt iron 16", "smelt raw_iron 32", "smelt raw_gold 8", "smelt potato 8", "smelt cobblestone 64", "smelt sand 16"),
                list("smelt", "smelting", "cook", "cooking", "blast", "blasting", "smoke", "smoking",
                     "furnace", "blast furnace", "smoker", "iron", "ingot", "ingots", "ore", "raw iron",
                     "raw gold", "raw copper", "food", "cooked food", "glass", "stone", "charcoal",
                     "process", "refine", "melt", "bake", "roast"),
                list("crafting", "resources")),

            doc("smith",
                "smith",
                "Upgrade an item at a smithing table. The NPC resolves the required template, base, and addition from the recipe registry, gathers all three ingredients, walks to a smithing table, and performs the upgrade. Works for any registered SmithingTransformRecipe — vanilla netherite upgrades and modded upgrades alike. Provide the desired OUTPUT item name (e.g. netherite_pickaxe) and an optional count.",
                "Use when the owner wants to upgrade gear to netherite or perform any other smithing-table upgrade — e.g. diamond to netherite, apply a modded upgrade. Provide the OUTPUT item (what you want to end up with). The NPC figures out the template, base, and addition automatically from the recipe registry. Examples: `smith netherite_pickaxe`, `smith netherite_chestplate 1`. Also use for `smith_items` in agentic plans where the goal is a smithing-table upgrade. This command does NOT smelt (use 'smelt' for furnace work) and does NOT craft (use 'get' for crafting-table recipes).",
                list("smith netherite_pickaxe", "smith netherite_chestplate 1", "smith netherite_sword",
                     "smith netherite_helmet", "smith netherite_leggings", "smith netherite_boots",
                     "smith netherite_axe", "smith netherite_shovel", "smith netherite_hoe"),
                list("smith", "smithing", "smithing table", "upgrade", "upgrade armor", "upgrade tool",
                     "upgrade gear", "upgrade equipment", "netherite", "netherite upgrade",
                     "apply netherite", "netherite my", "make netherite", "diamond to netherite",
                     "upgrade diamond gear", "upgrade diamond armor", "upgrade diamond tools",
                     "upgrade diamond pickaxe", "upgrade diamond sword", "upgrade diamond helmet",
                     "upgrade diamond chestplate", "upgrade diamond leggings", "upgrade diamond boots",
                     "upgrade diamond axe", "upgrade diamond shovel",
                     "netherite pickaxe", "netherite sword", "netherite helmet", "netherite chestplate",
                     "netherite leggings", "netherite boots", "netherite axe", "netherite shovel",
                     "netherite ingot", "netherite upgrade smithing template", "smithing template",
                     "armor upgrade", "tool upgrade", "gear upgrade", "weapon upgrade",
                     "make my pickaxe netherite", "make my sword netherite", "make my armor netherite",
                     "turn diamond into netherite", "convert diamond to netherite",
                     "modded upgrade", "smithing transform", "transform recipe",
                     "armor trim redirect", "smithing station"),
                list("crafting", "resources", "inventory")),

            doc("goto",
                "goto",
                "Travel to a specific location by coordinates or dimension name.",
                "Use when the NPC needs to move to a specific position in the world. Accepts full XYZ coordinates, XZ only, Y only, or just a dimension name.",
                list("goto 100 64 200", "goto 0 nether", "goto 100 200 overworld", "goto 50 200"),
                list("go", "move", "travel", "walk", "navigate", "head to", "coordinates", "position",
                     "location", "teleport", "nether", "end", "overworld", "dimension", "x y z", "xz",
                     "go here", "come here", "head over", "walk over", "teleport to"),
                list("movement", "navigation")),

            doc("deposit",
                "deposit",
                "Put items from the NPC inventory INTO the nearest container. Deposit stores items into storage; to loot/take items OUT, use withdraw_from_storage with the chest coordinates and item IDs.",
                "Use for a one-shot direct put-away of items from the NPC's inventory into the nearest chest, barrel, or shulker box. Pass no arguments to deposit all non-tool/armor/weapon items, or specify items and quantities. Unlike 'stash', deposit auto-finds the nearest container without a coordinate range. If it cannot finish (no reachable or creatable container, container full, unreachable, or it times out), it reports the failure and recommends retrying via 'agentic', which can gather materials, craft or place a chest, and search farther. For a precise amount into a specific chest position, use 'deposit_to_storage' instead.",
                list("deposit", "deposit diamond 5", "deposit iron_ingot 32", "deposit log 20"),
                list("store", "put", "chest", "container", "save items", "drop off",
                     "storage", "barrel", "shulker", "put away", "store items", "inventory transfer",
                     "put in chest", "put everything away", "drop off items", "offload", "unload",
                     "direct store", "quick store", "one shot store"),
                list("inventory", "storage")),

            doc("attack",
                "attack",
                "Attack a nearby player or mob by name or type.",
                "Use when the NPC should engage in combat with a specific named target. Provide the player username or mob type. Optionally specify a kill count. Use 'hero' instead only when the owner intentionally wants the reactive HERO guard state.",
                list("attack zombie", "attack Creeper", "attack Steve", "attack skeleton 5"),
                list("fight", "kill", "hit", "engage", "combat", "slay", "defeat", "damage",
                     "mob", "mobs", "hostile", "hostiles", "enemy", "enemies", "monster", "monsters",
                     "player", "aggressive", "PvP",
                     "zombie", "zombies", "creeper", "creepers", "skeleton", "skeletons",
                     "spider", "spiders", "enderman", "endermen", "blaze", "blazes",
                     "witch", "pillager", "pillagers", "drowned", "phantom", "phantoms"),
                list("combat", "attack")),

            doc("follow",
                "follow",
                "Follow the owner, or transiently follow another player or another companion.",
                "When a player asks, bare `follow` and `follow <exact owner name>` select FOLLOW_OWNER without stopping a job a player asked for. With autonomous mode off this is saved as the default state and returns after every job. With autonomous mode on it is an order: it lasts until the player gives another job or ends it, and the saved default state stays as it was. When the companion chooses to follow its owner by itself in autonomous mode, with no player asking, it is one foreground job instead: nothing is saved, and it ends after at most 2 minutes or when a player gives a job, an order or stop. `follow <player name>` for another player and `follow npc:<id>` for another companion (its id stands in worldStatus, `nearby other npcs`; names can repeat, ids do not) are standalone transient foreground commands and must not be combined with semicolons.",
                list("follow", "follow Steve", "follow PlayerName"),
                list("accompany", "shadow", "escort", "trail", "stick with", "walk with", "come with",
                     "stay close", "partner", "tag along", "pursue", "owner", "player", "nearby",
                     "come with me", "walk behind me", "don't leave", "bodyguard", "protect me"),
                list("movement", "social")),

            doc("scan",
                "scan",
                "Scan the nearby area and locate the nearest instance of a specified block type.",
                "Use to give the NPC situational awareness or to find a specific block. Returns the position of the nearest matching block. Container-content questions (\"what's in the chest\", \"check the chest\") belong to 'scan_storage', not 'scan'. Finding chests/containers belongs to 'locate_storage'.",
                list("scan CHEST", "scan DIRT", "scan OAK_LOG"),
                list("look", "find", "search", "locate", "detect", "observe", "check nearby",
                     "nearest", "closest", "block", "blocks", "area", "surroundings", "environment",
                     "survey", "where is", "find block", "look for block", "search for block"),
                list("observation", "scanning")),

            doc("eat_food",
                "eat_food",
                "Eat a food item from the NPC's inventory to restore hunger.",
                "Use when the NPC is hungry (hunger bar below 20) and needs to restore saturation. The NPC picks the best available food from its inventory. Use 'food' to first collect food and 'eat_food' to consume it.",
                list("eat_food"),
                list("eat", "consume", "hungry", "hunger", "food", "health", "saturation",
                     "restore hunger", "feed", "meal", "snack", "nourish"),
                list("inventory", "utility")),

            doc("equip",
                "equip",
                "Equip an item from the NPC's inventory into its armor slots or active hand.",
                "Use to put on armor, hold a weapon, or wield a tool. Provide the item ID.",
                list("equip iron_sword", "equip diamond_helmet", "equip bow", "equip iron_chestplate"),
                list("wear", "hold", "arm", "armor", "weapon", "tool", "gear", "wield",
                     "put on", "slot", "hand", "sword", "helmet", "chestplate", "boots", "shield",
                     "leggings", "pickaxe"),
                list("inventory", "combat")),

            doc("give",
                "give",
                "Give or drop items to a player: the NPC walks to the player and drops the items on the ground for them to pick up. The player's username comes FIRST: give <username> <item> <count>.",
                "Use when a player wants the NPC to hand over, drop, bring, or deliver items to them, including the final step of a 'get me X' / 'bring me X' request: get only fills the NPC's own inventory, so after get finishes, give the items with give <username> <item> <count>. Always write the username of the player who asked (not automatically the owner); a missing username goes to the player who asked (the owner only when no player asked), and if that player is not nearby nothing is handed over. Do not give items the NPC gathered for its own use. Items are dropped on the ground next to the player (not forced into their inventory).",
                list("give Steve iron_ingot 10", "give PlayerName log 5", "give Alex diamond 1"),
                list("drop", "drop off", "drop on ground", "drop the items", "drop for me", "drop here",
                     "throw down", "put on ground", "hand over", "give to me", "transfer", "share",
                     "offer", "provide", "deliver", "trade", "toss", "player", "owner", "pass", "inventory",
                     "bring me", "hand me"),
                list("inventory", "social")),

            doc("fish",
                "fish",
                "Go fishing at a nearby body of water.",
                "Use when the NPC should find water, cast a fishing rod, and collect fish or treasure. Requires a fishing rod in inventory.",
                list("fish"),
                list("fishing", "catch", "rod", "water", "lake", "river", "pond", "angling",
                     "lure", "cast", "seafood", "ocean"),
                list("utility")),

            doc("setup_farm",
                "setup_farm",
                "Create or resume one fixed 9x9 irrigated crop plot, or use setup_farm sugar_cane for one eight-water trench with 18 possible cane bases; record the typed farm waypoint.",
                "Use when the owner asks to build, prepare, create, or resume a crop farm. Among compatible unfinished EllieGPS farms in range, coordinate-less setup_farm resumes the nearest whose complete repair envelope is loaded. If such farms are known but none has a fully loaded repair envelope, setup stops instead of creating a duplicate. Automatic safe-surface selection, prioritizing grass, is used only when no compatible unfinished farm exists in range. For ordinary conversational requests such as 'make a farm here' without a precise block, use coordinate-less setup_farm; use an exact anchor only when the owner explicitly requests exact feet or coordinates. Exact x y z coordinates select exactly that fixed 9x9 center. Direct bot-command aliases (not JSON step args): setup_farm bot/setup_farm here selects the exact block beneath the NPC; setup_farm owner/setup_farm player selects the exact block beneath the owner. These aliases never use player or NPC gaze, and every exact anchor retains the hard safety gates. If an exact center is rejected, do not retry it unchanged or claim clearing or tilling happened; choose another dry, clear 9x9 center or use coordinate-less setup_farm. Ordinary setup obtains materials, places center water, and tills 80 surrounding cells without planting. setup_farm sugar_cane selects a source block, picks a safe cardinal orientation, verifies all eight water cells, then plants only unreserved sugar cane already on hand (0 to 18); it never acquires cane and zero starters is successful infrastructure. Agentic JSON uses kind=sugar_cane with no coordinates or all x y z; never partial coordinates.",
                list("setup_farm", "setup_farm bot", "setup_farm owner", "setup_farm 120 64 -32",
                     "setup_farm sugar_cane", "setup_farm sugar_cane bot", "setup_farm sugar_cane 120 64 -32"),
                list("create farm", "build farm", "prepare farmland", "irrigated plot", "till soil",
                     "farm setup", "agriculture", "water source", "hoe", "crops", "sugar cane", "cane trench"),
                list("utility", "construction", "farming")),

            doc("harvest_farm",
                "harvest_farm",
                "Harvest mature ordinary crops or only upper growth from recorded sugar cane bases in a finite pass.",
                "Use when the owner asks to harvest, reap, or gather ready crops. With no coordinates the NPC selects the nearest current-dimension farm; exact x y z coordinates select a recorded farm center. Immature and unsupported ordinary crops are left untouched. On a recorded cane trench, only upper growth above a living base is broken; base, support, and water stay. This operation does not replant.",
                list("harvest_farm", "harvest_farm 120 64 -32"),
                list("harvest farm", "harvest crops", "gather mature crops", "reap", "ready crops",
                     "fully grown", "farm harvest", "crop pickup", "agriculture"),
                list("utility", "farming", "gathering")),

            doc("plant_farm",
                "plant_farm",
                "Plant ordered crop groups on an ordinary recorded plot, or explicitly repair missing bases of a recorded cane trench.",
                "Use when the owner asks to plant or sow a recorded farm. Requests name planting items and counts; the minecraft namespace is optional for vanilla items, so wheat_seeds=20 and minecraft:wheat_seeds=20 are equivalent. Roots such as carrots and potatoes work alongside seed items. The NPC completes ordered crop groups one at a time, selects an exact farm when coordinates are given or the nearest compatible farm with enough open slots otherwise, and can preserve, clear, or set an exact farm's future bot-planting restriction. If a request is rejected, do not retry the unchanged command. Melon, pumpkin, and other horizontal stem crops are excluded. For a recorded cane trench, omit farm_policy because the crop is fixed. Only an explicit minecraft:sugar_cane=N request may repair up to N missing bases after live water validation, with truthful partial shortage. Cane cannot be planted on an ordinary plot and non-cane items cannot be planted on cane. Ordinary planting items are sought in inventory, EllieGPS chests, then bounded world sources; village-planted crops are used before village chests.",
                list("plant_farm minecraft:carrot=23,minecraft:wheat_seeds=10",
                     "plant_farm minecraft:carrot=23 120 64 -32",
                     "plant_farm minecraft:sugar_cane=5 120 64 -32",
                     "plant_farm minecraft:carrot=23 120 64 -32 single:minecraft:carrot"),
                list("plant farm", "plant crops", "sow seeds", "carrots", "potatoes", "wheat seeds",
                     "farm capacity", "open slots", "mixed crops", "single crop farm", "agriculture"),
                list("utility", "farming", "gathering")),

            doc("explore",
                "explore",
                "Explore the surrounding area without a specific destination.",
                "Use when the NPC should wander to discover new terrain, structures, or resources nearby. This is undirected wandering — use 'goto' for a specific position, 'scan' to find a specific block, or 'locate_structure' for world-generated structures.",
                list("explore"),
                list("wander", "roam", "adventure", "scout", "discover",
                     "look around", "find new area", "patrol", "investigate"),
                list("movement", "navigation", "observation")),

            doc("pickup_drops",
                "pickup_drops",
                "Collect only loose item drops already on the ground within a bounded nearby radius. It does not loot containers.",
                "Use only for loose drops already on the ground. To loot/take items from a chest, barrel, or shulker, use withdraw_from_storage with its coordinates and item IDs; deposit puts items into storage.",
                list("pickup_drops"),
                list("collect drops", "dropped loot", "grab items", "ground items", "item drops",
                     "pick up", "loot on the ground", "nearby drops", "floor items", "dropped items"),
                list("inventory")),

            doc("agentic",
                "agentic",
                "Plan and run multi-step storage goals: gather loose drops, find OR craft/place a chest even when none is nearby, deposit, and optionally label the chest with a sign.",
                "Use for multi-step gather-and-store goals, or when a direct 'deposit' could not finish. It can collect nearby drops first, find or craft/place one chest (even when none exists nearby), deposit the selected (or all non-tool) items, and best-effort craft (if needed) and place a labeled sign. This is the recommended escalation when a one-shot 'deposit' reports it could not complete. Prefer pickup_drops for simple floor pickup only. NOTE: agentic does NOT mine or fetch raw resources — 'gather' here means picking up loose drops already on the ground, not mining blocks or sourcing items. To deposit an item the NPC does not yet hold, use 'get <item> <count>' to obtain it FIRST, then deposit.",
                list("agentic store my cobblestone", "agentic pick up nearby drops",
                     "agentic find a chest nearby",
                     "agentic collect the drops and prepare a chest",
                     "agentic deposit my items and label the chest"),
                list("task", "plan", "multi step", "gather and store", "prepare storage", "find chest",
                     "place chest", "craft chest", "collect nearby drops", "gather drops", "organize",
                     "label chest", "sign the chest", "store farther", "make a chest"),
                list("inventory", "planning")),

            doc("place_sign",
                "place_sign",
                "Place a sign with specified text at a given location.",
                "Use to label a chest, room, or area with a sign. Provide the sign text and the target block coordinates.",
                list("place_sign \"Chest 1\" 100 64 200", "place_sign \"Storage Room\" 50 65 50"),
                list("sign", "label", "tag", "write", "mark", "note", "text on block",
                     "annotate", "name location", "identify", "signpost"),
                list("building", "placement", "utility")),

            doc("read_signs",
                "read_signs",
                "Read the text on all nearby signs and report their contents.",
                "Use to gather information from signs in the world — useful for finding labeled storage locations, reading instructions, or understanding area context.",
                list("read_signs"),
                list("read sign", "sign text", "information", "label", "note", "nearby signs",
                     "what does sign say", "sign content", "observe signs", "check signs"),
                list("observation", "scanning", "utility")),

            // ------------------------------------------------------------------
            // B2 new entries — all remaining registered commands
            // ------------------------------------------------------------------

            doc("set_default_state",
                "set_default_state",
                "Set what the companion does while it has no job: IDLE, HERO, or FOLLOW_OWNER. Does not cancel a job a player asked for.",
                "Use `set_default_state IDLE` for wait, stay, or stand-still intent; HERO for an intentionally selected reactive local guard; FOLLOW_OWNER to follow the stable owner. Send this command by itself. It is acknowledged immediately as active or deferred, and a running job is finished first, except a job the companion chose by itself in autonomous mode, which stops. With autonomous mode off the state is saved and returns after every job. With autonomous mode on it is an order: it lasts until the player gives another job or ends it, and the saved default state stays as it was.",
                list("set_default_state IDLE", "set_default_state HERO", "set_default_state FOLLOW_OWNER"),
                list("default state", "wait", "stay", "wait here", "stay here", "stand still",
                     "hold position", "guard area", "hero state", "follow owner", "shadow owner",
                     "do nothing", "rest"),
                list("utility", "movement", "combat")),

            doc("idle",
                "idle",
                "Deprecated compatibility no-op. It does not select the persistent IDLE state or cancel foreground work.",
                "Prefer an empty command when no action is needed. Use `set_default_state IDLE` for wait, stay, or stand-still intent. This legacy command returns immediately and changes nothing.",
                list("idle"),
                list("legacy idle", "compatibility no-op"),
                list("utility")),

            doc("stop",
                "stop",
                "Stop all running automation and disable the task runner. The saved default state stays saved but is not executing while stopped.",
                "Use when the owner wants to fully halt the NPC and clear its current task. Unlike an empty command or compatibility `idle`, stop disables actual execution until the runtime is started again. With autonomous mode on it also ends an order, and the companion does nothing by itself until a player gives a new job or lets it carry on.",
                list("stop"),
                list("cancel", "abort", "halt", "end task", "stop everything", "quit",
                     "cease", "terminate", "kill task", "shut down", "do not continue",
                     "stop now", "drop what you are doing"),
                list("utility")),

            doc("hero",
                "hero",
                "Guard the local area in the reactive HERO state around a fixed anchor.",
                "Use only for intentional entry into HERO. A running job is finished first, except a job the companion chose by itself in autonomous mode, which stops; then HERO reacts to qualifying nearby hostiles when the default-state chain actually runs. With autonomous mode off HERO is saved as the default state and returns after every job. With autonomous mode on it is an order: it lasts until the player gives another job or ends it, and the saved default state stays as it was. World conditions never select HERO automatically. Use `attack` for a one-off named target and `set_default_state IDLE` to wait.",
                list("hero"),
                list("clear mobs", "kill all mobs", "clear hostiles",
                     "kill everything nearby", "mob clear", "sweep area", "hostile clear",
                     "exterminate", "purge mobs", "kill all", "clean up mobs",
                     "mob sweep", "area clear"),
                list("combat", "attack")),

            doc("locate_structure",
                "locate_structure",
                "Locate and travel to a world-generated structure. Supports stronghold and desert temple.",
                "Use when the owner asks the NPC to find or travel to a specific vanilla world structure such as a stronghold (End portal room) or a desert temple. The NPC will navigate to the nearest matching structure.",
                list("locate_structure stronghold", "locate_structure desert_temple"),
                list("find structure", "stronghold", "end portal", "portal", "eye of ender",
                     "desert temple", "temple", "go to stronghold",
                     "navigate to stronghold", "find desert temple", "structure",
                     "biome structure", "vanilla structure"),
                list("movement", "navigation", "observation")),

            // DISABLED for release: "build_structure" schematic builder is broken (registration cut in
            // PlayerEngineCommands). Tool doc removed so the model is never told the command exists and no
            // "metadata but no registered Command" warning fires. Re-enable alongside the registration.
            // doc("build_structure",
            //     "build_structure",
            //     "Build a structure at specified coordinates using a schematic search query and description. The NPC does not need to collect materials beforehand.",
            //     "Use when the owner asks the NPC to build or construct something at a specific location. Provide XYZ coordinates for the build center-bottom, a short schematic search query, and a longer description. If no coordinates are specified, use the owner's or NPC's current position.",
            //     list(
            //         "build_structure -305 406 72 \"gray modern house\" \"a gray modern house with a rose garden\"",
            //         "build_structure 100 64 200 \"small barn\" \"a wooden barn for storing hay\""
            //     ),
            //     list("build", "construct", "create structure", "make building", "place building",
            //          "erect", "architect", "schematic", "house", "base", "shelter", "cabin",
            //          "tower", "wall", "build house", "build base", "build something",
            //          "put up", "place structure"),
            //     list("building", "placement")),

            // Bodylang doc. Two grounding points exist for gestures now: this doc AND the inline-marker
            // syntax in the message field (see Prompts.java). Gestures are TTS-timed via inline markers
            // [bl:<action>] placed inside the spoken message at the point the gesture should fire; the
            // marker is silent (never spoken/shown). The whole-message `bodylang <action>` command path
            // remains as a backward-compatible fallback. Keywords cover ONLY synonyms of the four REAL
            // actions (greeting/nod_head/shake_head/victory) so retrieval never primes a marker that
            // deterministically resolves to invalid (every invalid marker fires the noisy truthful-failure
            // path). The stale "wave" keyword was removed for that reason (wave is not one of the four).
            //
            // FUTURE per-action seam (documented, NOT implemented here): per-action emotion docs (e.g.
            // id "bodylang_nod_head") are blocked today because RagPromptBuilder.appendToolBlock skips any
            // doc whose executor.get(toolId) is null, and only one Command named "bodylang" is registered.
            // The recommended future path is an OVERRIDE-DOC render: let appendToolBlock render a
            // whitelisted set of metadata-only sub-doc ids using the parent command's usage line, instead
            // of gating on Command presence — zero command-name proliferation. Do NOT add new docs or
            // change appendToolBlock in this phase; this comment + the plan establish the seam only.
            doc("bodylang",
                "bodylang",
                "Perform a body-language / emote animation. Valid actions: greeting, nod_head, shake_head, victory. Gestures can be TTS-timed by embedding a silent inline marker [bl:<action>] inside the spoken message at the exact point the gesture should fire (e.g. \"Hi! [bl:greeting] Nice to meet you.\"); markers are never spoken or shown. The whole-message command form `bodylang <action>` also works.",
                "Use when the social context calls for a non-verbal physical reaction — greeting an arrival, nodding agreement, shaking head in disagreement, or celebrating a victory. Prefer the inline [bl:<action>] marker inside the message so the gesture syncs with speech; use the command form for a single whole-message gesture. Do NOT use for movement or task commands. Only the four listed actions are valid.",
                list("bodylang greeting", "bodylang nod_head", "bodylang shake_head", "bodylang victory"),
                list("emote", "animation", "gesture", "non-verbal", "body motion", "react",
                     "bow", "greet", "hello", "welcome",
                     "nod", "agree", "affirmative", "acknowledge", "yes",
                     "shake", "disagree", "negative", "no",
                     "celebrate", "cheer", "triumph", "victory dance"),
                list("social", "utility")),

            doc("food",
                "food",
                "Collect a target number of food units from any available source — farming, hunting, or crafting.",
                "Use when the owner wants the NPC to stock up on food of any type. Provide the desired food unit count. The NPC accounts for food already in its inventory. Use 'meat' if the owner specifically wants meat-based food, or 'eat_food' to consume food already in inventory.",
                list("food 10", "food 20"),
                list("get food", "collect food", "gather food", "stock food", "food supply",
                     "provisioning", "hunger", "feed", "prepare food", "rations",
                     "supplies", "cook", "bread", "wheat", "berries", "vegetables", "sustenance"),
                list("inventory", "utility")),

            doc("meat",
                "meat",
                "Collect a target number of food units specifically from meat sources by hunting animals.",
                "Use when the owner explicitly wants meat-based food such as beef, pork, chicken, or mutton. Unlike 'food', this command hunts animals specifically rather than accepting any food source.",
                list("meat 10", "meat 20"),
                list("hunt", "kill animals", "get meat", "collect meat", "beef", "pork",
                     "chicken", "mutton", "animal food", "hunting", "butcher",
                     "raw beef", "cooked meat", "steak", "porkchop", "protein"),
                list("inventory", "combat", "utility")),

            // DISABLED for release: "beat the game" (gamer) is broken. Seed entry cut so RAG cannot
            // retrieve it (version token changes -> index rebuilds automatically); the command
            // registration in PlayerEngineCommands is cut alongside. Re-enable both once fixed.
            // doc("gamer",
            //     "gamer",
            //     "Execute the full sequence to beat Minecraft — gather resources, find and activate the End portal, and defeat the Ender Dragon.",
            //     "Use only when the owner explicitly wants the NPC to attempt to beat the game autonomously from start to finish. This is a very long-running, multi-stage task that controls the NPC for an extended period.",
            //     list("gamer"),
            //     list("beat the game", "speedrun", "finish game", "complete minecraft",
            //          "ender dragon", "kill dragon", "end game", "beat minecraft",
            //          "win", "credits", "beat it", "complete the game", "finish",
            //          "stronghold run", "end portal run"),
            //     list("utility", "movement", "combat")),

            doc("leaveboat",
                "leaveboat",
                "Dismount from a boat or any other vehicle the NPC is currently riding.",
                "Use when the NPC is a passenger in a boat, minecart, or other vehicle and needs to get out. Safe to call even if not currently riding — it completes immediately with no effect.",
                list("leaveboat"),
                list("get off boat", "exit boat", "dismount", "get out of boat", "disembark",
                     "stop riding", "leave vehicle", "exit vehicle", "exit minecart",
                     "get off", "unboard", "off boat"),
                list("movement", "utility")),

            doc("reload_settings",
                "reload_settings",
                "Reload the bot's configuration files and the butler allow/block lists without restarting.",
                "Use when configuration files have been updated on disk and need to take effect immediately. This is a management command — only use when the owner explicitly requests a settings reload. The agent should NOT call this autonomously.",
                list("reload_settings"),
                list("reload config", "refresh settings", "update settings", "reload whitelist",
                     "reload blacklist", "apply config", "load config", "config reload",
                     "butler list reload", "settings update"),
                list("utility")),

            doc("resetmemory",
                "resetmemory",
                "Clear the NPC's conversation history and memory without stopping the current task.",
                "Use when the owner wants to wipe the NPC's chat context for a fresh conversation without halting active automation. The agent must NOT call this on itself — this is a user-initiated command only.",
                list("resetmemory"),
                list("clear memory", "forget", "wipe memory", "reset context", "fresh start",
                     "clear chat", "clear history", "reset conversation", "amnesia",
                     "start over", "clear conversation", "forget everything"),
                list("utility")),

            doc("chatclef",
                "chatclef",
                "Enable or disable the AI chat bridge (chatclef). When disabled, the NPC does not intercept or respond to player messages, its current job is cancelled and its task runner is off.",
                "Use only when the owner explicitly toggles the AI bridge on or off. The agent must NOT call this autonomously; it is a user-managed control toggle. With autonomous mode on, ON also starts the task runner again, unless the companion was stopped. This is not the switch for autonomous mode; that switch is on the companion's card.",
                list("chatclef ON", "chatclef OFF"),
                list("ai bridge", "enable ai", "disable ai", "toggle chat", "turn off ai",
                     "turn on ai", "mute npc", "unmute npc", "silence", "chat toggle",
                     "ai on", "ai off", "chat intercept", "disable chat"),
                list("utility")),

            doc("set_attack_hostiles",
                "set_attack_hostiles",
                "Enable or disable the NPC's own attacks on hostile mobs. OFF: it no longer starts fights with mobs by itself; a direct attack order still works, and nothing else changes. Saved with the companion; ON by default.",
                "Use when the owner explicitly wants to change whether the NPC automatically engages nearby hostile mobs. Turning this OFF is appropriate in contexts where combat is unwanted. The agent should only call this when the owner explicitly asks.",
                list("set_attack_hostiles ON", "set_attack_hostiles OFF"),
                list("auto attack", "attack toggle", "stop attacking", "disable attack",
                     "enable attack", "hostile attack", "peaceful mode", "passive mode",
                     "combat off", "combat on", "don't attack", "no attacking",
                     "aggressive mode", "attack mobs automatically"),
                list("combat", "utility")),

            doc("set_follow_mode",
                "set_follow_mode",
                "Set how this companion behaves while following: NORMAL (default combat), COWARD (avoids monsters, won't fight hostile mobs, flees danger while staying close), or DEFENDER (fights off hostile mobs to protect you and itself while staying near you).",
                "Use when the owner wants to change the companion's follow-time stance toward danger. COWARD when they want it to stay safe and not pick fights with monsters; DEFENDER when they want it to actively protect them; NORMAL to return to default behavior. The agent should only call this when the owner explicitly asks.",
                list("set_follow_mode COWARD", "set_follow_mode DEFENDER", "set_follow_mode NORMAL"),
                list("be careful", "protect me", "defend me", "don't fight", "coward",
                     "run away", "stay safe", "guard me", "act normal"),
                list("combat", "utility")),

            doc("stash",
                "stash",
                "Store items in a chest or container within a specified coordinate bounding box. Deposits all non-equipped items if no item list is given.",
                "Use when the owner wants items deposited into a specific coordinate-bounded storage region rather than the nearest container. Unlike 'deposit' which automatically finds the nearest chest, 'stash' targets a precise XYZ range. Provide start XYZ and end XYZ coordinates, then optionally a list of specific items and quantities.",
                list(
                    "stash 100 64 200 110 66 210",
                    "stash 100 64 200 110 66 210 iron_ingot 32 diamond 5"
                ),
                list("store in range", "deposit range", "put in storage", "coordinate chest",
                     "specific chest", "targeted storage", "region storage", "stash items",
                     "store here", "drop off at", "storage region", "bounded chest"),
                list("inventory", "storage")),

            // ------------------------------------------------------------------
            // C4.5 entries — storage content scan + precise access
            // ------------------------------------------------------------------

            doc("scan_storage",
                "scan_storage",
                "Fresh-read the live contents of a storage container (chest, double chest, barrel, shulker box) at given block coordinates. Read-only — moves nothing. Modes: light, deep, targeted.",
                "Use light mode to learn what a chest holds cheaply; targeted when you need specific items/counts; deep only when you need exact slot positions (for slot-precise withdraw/deposit). Output of deep is large — prefer light first. Targeted items are registry ids separated by \",\", each with an optional wanted count. This reads the CONTENTS of a container at a known position; use 'scan' to find/locate a block type in the area. If you don't know the container's coordinates, run locate_storage first.",
                list("scan_storage 120 64 -33 light",
                     "scan_storage 120 64 -33 deep",
                     "scan_storage 120 64 -33 targeted iron_ingot 60, oak_planks"),
                 list("check chest", "look inside", "what's in the chest", "whats in the chest",
                     "chest contents", "container contents", "inspect chest", "see inside",
                     "what is stored", "check storage", "check the barrel", "look in the barrel",
                     "shulker contents", "count items in chest", "how many in chest",
                     "slot positions", "read chest", "examine chest"),
                list("inventory", "storage", "scanning")),

            doc("withdraw_from_storage",
                "withdraw_from_storage",
                "Loot/take specific items OUT of a container at given block coordinates into the NPC's inventory. This is the command for looting a chest; deposit moves items INTO storage, and pickup_drops only collects loose items on the ground.",
                "Use when the NPC should take items OUT of a known chest, barrel, or shulker at specific coordinates. Entries are separated by \",\", each \"<item>\" or \"<item> <count>\"; omit the count to take all available. Explicit counts are atomic: if any cannot be fully satisfied, nothing moves and the error names the live amount. If unsure what it holds, run scan_storage first. Reuse its exact coordinates and item IDs; never guess coordinates. Omit counts to take all of each listed ID. There is no implicit take-everything mode. Use withdraw_storage_slot only when an exact slot index from a deep scan matters.",
                list("withdraw_from_storage 120 64 -33 iron_ingot 40, coal",
                     "withdraw_from_storage 120 64 -33 cobblestone",
                     "withdraw_from_storage 98 59 -304 gold_ingot, gold_nugget, iron_ingot, iron_nugget, lapis_lazuli"),
                 list("take from chest", "grab", "retrieve", "withdraw", "take out",
                     "get from storage", "remove from chest", "take items", "fetch from chest",
                     "grab from barrel", "empty the chest", "collect from storage",
                     "take out of the chest", "get items from chest", "loot the chest", "loot chest"),
                list("inventory", "storage")),

            doc("deposit_to_storage",
                "deposit_to_storage",
                "Put a precise selection of the NPC's items (with optional exact counts) into the container at given block coordinates.",
                "Use deposit_to_storage for a precise amount into a specific chest position; use deposit for bulk store-everything behavior. Entries are separated by \",\", each \"<item>\" or \"<item> <count>\"; omit the count to deposit all the NPC carries of that item. Explicit counts are atomic: if any cannot fit, nothing moves and the error names the live room. Unlike deposit, no keep-gear rules apply — exactly what is asked moves.",
                list("deposit_to_storage 120 64 -33 dirt 64, oak_planks",
                     "deposit_to_storage 120 64 -33 iron_ingot 32"),
                list("put into", "put in chest at", "store at", "precise deposit",
                     "exact amount", "specific chest", "put items in", "place items into chest",
                     "store in barrel", "transfer to chest", "put this in the chest",
                     "deposit exactly", "store exactly"),
                list("inventory", "storage")),

            doc("withdraw_storage_slot",
                "withdraw_storage_slot",
                "Take an exact count from ONE specific container slot (deep scan_storage indexing; a double chest is one 0-53 space), optionally into a specific bot inventory slot (0-35).",
                "Use only for slot-precision: when a deep scan_storage showed the exact slot index and the NPC must take from that slot specifically. For ordinary \"take N of item X\" requests prefer withdraw_from_storage — it needs no slot index and no deep scan. count is required; use the slot's full count to take everything in it. Omit botSlot to auto-place.",
                list("withdraw_storage_slot 120 64 -33 2 40 7",
                     "withdraw_storage_slot 120 64 -33 26 1"),
                list("take from slot", "withdraw slot", "specific slot", "slot number",
                     "grab from slot", "take slot", "exact slot", "container slot",
                     "pull from slot", "slot index"),
                list("inventory", "storage")),

            doc("deposit_storage_slot",
                "deposit_storage_slot",
                "Put an exact count from ONE bot inventory slot (0-35) into the container at given block coordinates, optionally into a specific container slot (deep scan_storage indexing; 0-53 for double chests).",
                "Use only for slot-precision: placing items into a particular container slot (e.g. keeping a sorted chest layout) or moving from a specific bot inventory slot. For ordinary \"store N of item X\" requests prefer deposit_to_storage; for bulk store-everything use deposit. Omit containerSlot to auto-place into the first stackable-or-empty slot.",
                list("deposit_storage_slot 120 64 -33 4 32 9",
                     "deposit_storage_slot 120 64 -33 0 16"),
                list("store in slot", "put in slot", "deposit slot", "specific slot",
                     "slot number", "place in slot", "insert into slot", "sorted chest",
                     "exact slot", "slot index"),
                list("inventory", "storage")),

            doc("locate_storage",
                "locate_storage",
                "Instantly report the coordinates of LIVE nearby storage containers (chest, trapped chest, barrel, shulker box) in the current world: the container the prompting user is looking at, the one nearest the user, and the one nearest the NPC. This finds a currently visible or nearby chest such as \"the chest I'm looking at\" or \"the chest next to me\"; it does not search EllieGPS-saved places. Pure lookup — takes no arguments and never moves the NPC.",
                "Use first when the user or the NPC refers to a live chest/container WITHOUT coordinates (\"the chest I'm looking at\", \"the chest next to me\", \"this nearby chest\") — run locate_storage, then feed the returned coordinates to scan_storage, withdraw_from_storage, or deposit_to_storage. For a place already saved in EllieGPS, use locate_waypoints with a search term instead. Reported positions are canonical (a double chest reports one fixed half) and can be passed verbatim to those commands.",
                list("locate_storage"),
                 list("find chest", "locate chest", "which chest", "nearest chest", "closest chest",
                     "container location", "where is the chest", "chest coordinates",
                     "chest position", "find barrel", "find shulker", "find container",
                     "the chest near you", "chest near me", "chest nearby",
                     "the chest I'm looking at", "the chest next to me", "chest I'm looking at",
                     "chest next to me", "nearby live container", "looking at chest", "this chest", "that chest"),
                list("inventory", "storage", "scanning")),

            // ------------------------------------------------------------------
            // C5 entries — EllieGPS inventory waypoints
            // ------------------------------------------------------------------

            doc("create_waypoint",
                "create_waypoint",
                "Register (or refresh) a durable EllieGPS storage waypoint for the container at given block coordinates. Navigates there, scans the contents, and remembers position, category keywords, and a description across restarts.",
                "Use when the owner wants the NPC to REMEMBER a chest/barrel/shulker for later (\"remember this chest\", \"this is the iron chest\"). Re-running on the same position refreshes the stored snapshot. Worldgen loot chests are refused to keep storage memory clean. If you don't know the coordinates, run locate_storage first. Use locate_waypoints later to find remembered storage.",
                list("create_waypoint 120 64 -33"),
                list("remember this chest", "remember chest", "save chest location", "mark this chest",
                     "register waypoint", "create waypoint", "storage memory", "bookmark chest",
                     "remember storage", "save this spot", "remember where", "note this chest",
                     "track this chest", "remember the barrel", "memorize chest"),
                list("storage", "waypoints")),

            doc("delete_waypoint",
                "delete_waypoint",
                "Remove the EllieGPS waypoint recorded at given block coordinates in the current dimension. Pure record removal — no navigation, and it works even when the container block is gone.",
                "Use to forget a remembered storage location: the chest was moved/destroyed, the waypoint is stale, or the owner says to forget it. Either half of a remembered double chest matches. This deletes only the memory record, never the container or its items. Stale records reported by audit_waypoint or shown [stale] by locate_waypoints are removed this way.",
                list("delete_waypoint 120 64 -33"),
                list("forget chest", "forget this chest", "delete waypoint", "remove waypoint",
                     "forget storage", "unregister chest", "remove storage memory", "forget location",
                     "stale waypoint", "clean up waypoints", "stop tracking chest", "erase waypoint"),
                list("storage", "waypoints")),

            doc("audit_waypoint",
                "audit_waypoint",
                "Re-scan the container behind an existing EllieGPS waypoint at given block coordinates and overwrite its stored snapshot, keywords, and description with the live contents.",
                "Use to bring a remembered chest's record up to date — after compare_waypoint reported drift, after items were added/removed, or when a waypoint's description looks outdated. Requires an existing waypoint at the position (use create_waypoint for new ones). If the container is missing the record is marked stale instead of deleted; use delete_waypoint to remove it.",
                list("audit_waypoint 120 64 -33"),
                list("update waypoint", "refresh waypoint", "rescan chest", "re-scan the chest",
                     "audit storage", "update chest record", "refresh storage memory",
                     "resync waypoint", "update the record", "bring waypoint up to date",
                     "refresh remembered chest"),
                list("storage", "waypoints")),

            doc("compare_waypoint",
                "compare_waypoint",
                "Scan the container behind an existing EllieGPS waypoint at given block coordinates and report drift against the stored snapshot: added items, removed items, count changes, and empty-slot delta. Read-only — never changes the record.",
                "Use to answer \"what changed in the chest\" / \"did anyone take something\" for a remembered container. Requires an existing waypoint with a stored snapshot (keyword-only records say so and suggest audit_waypoint). When drift is found, follow up with audit_waypoint to refresh the record. If the container is missing the record is marked stale.",
                list("compare_waypoint 120 64 -33"),
                list("what changed in the chest", "chest drift", "compare contents", "did anything change",
                     "check for changes", "items missing from chest", "who took items",
                     "anything missing", "changed since last scan", "compare chest", "chest differences",
                     "verify chest contents"),
                list("storage", "waypoints")),

            doc("build",
                "build",
                "Select one uniquely matching reviewed schematic from the packaged local catalog at the model's exact integer world x/y/z blueprint origin and explicit north/east/south/west world compass heading for its front. The AI alone chooses the site; code checks argument syntax and attempts construction there without site suitability or predicted-physics checks. Never search nearby or substitute companion position/facing or surface height. Keep x/y/z/facing through catalog retries and durable resume, clear ordinary obstacles, acquire exact materials unless Free Building is enabled, and construct through a resumable receipt-bearing operation. Entity-blocked placement waits and retries; the whole operation may attempt one nonlethal bare-handed nudge of a blocking mob after waiting, without attacking players, using weapons, or repeating the nudge.",
                "Use when the owner asks the companion to build a complete structure or setup that exists in the reviewed packaged catalog. Supply mandatory integer world x y z, each between -30000000 and 30000000, for blueprint relative zero (not the navigation anchor), facing as the schematic front's world compass heading, and quoted what. In what, keep the player's exact structure noun/type unchanged and preserve stated constraints; only optional non-noun catalog terms may change on lookup retries. Room, alcove, design, layout, and dimensions cannot replace the structure noun. Never supply relative coordinates, a path, resource ID, download, catalog ID, or freeform block design. Ordinary obstacles and vanilla neighbor changes are handled during construction; actual execution limitations are reported. At retry exhaustion stop issuing @build and consult the player. Use repair_structure for a saved unfinished or completed bot structure, get for items, locate_structure for world-generated structures, and enchant_preview or enchant_choose for enchanting an item.",
                list("build 120 64 -30 north \"maximum level enchanting station\"",
                     "build -24 -16 80 east \"compact level 30 enchanting setup\""),
                list("build structure", "construct structure", "make a building", "build enchanting setup",
                     "maximum level enchanting station", "level 30 enchanting setup", "two tier enchanting setup",
                     "reviewed schematic", "packaged schematic", "new build"),
                list("building", "schematics", "construction")),

            doc("repair_structure",
                "repair_structure",
                "Uniquely select one saved unfinished or completed bot structure in the current dimension, validate its exact pinned reviewed blueprint, and resume, continue, inspect, or restore only repairable missing or operation-owned units at its frozen site through a fresh manual-repair operation. Entity-blocked placement waits and retries; the whole operation may attempt one nonlethal bare-handed nudge of a blocking mob after waiting, without attacking players, using weapons, or repeating the nudge.",
                "Use when the owner asks to resume or continue an interrupted unfinished schematic, or to inspect or repair a structure previously created by the reviewed schematic builder. Describe its catalog name, short description, or location. A terminal ticket is not revived: the command starts a fresh manual-repair operation at the saved frozen site and exact pinned revision. It never creates a new site, performs background upkeep, repairs arbitrary terrain or player structures, loads a file, or guesses a replacement blueprint. Use locate_waypoints first when the saved structure must only be found, and build for a new structure.",
                list("repair_structure \"maximum level enchanting station near base\"",
                     "repair_structure \"unfinished enchanting setup\"",
                     "repair_structure \"saved unfinished enchanting station\""),
                list("repair saved structure", "fix my build", "restore unfinished build",
                     "resume saved schematic", "continue unfinished build", "finish interrupted schematic",
                     "repair enchanting station", "finish saved schematic", "inspect bot structure",
                     "fix missing bookshelf", "repair completed structure"),
                list("building", "schematics", "repair", "waypoints")),

            doc("locate_waypoints",
                "locate_waypoints",
                "Search EllieGPS by bounded keywords for places already saved by the owner, and report up to 3 matching remembered storage, farm, unfinished-build, or completed bot-structure waypoints in the current dimension with type, position, and description. This is for saved places, not a live chest the user is looking at or standing next to.",
                "Use only when the owner wants to find a place already saved in EllieGPS, such as a remembered container or farm, or an in-progress or completed reviewed schematic build. Include a search term. The lookup is read-only: it never scans live storage, creates, resumes, or repairs anything. For a live chest the user is looking at or one nearby, use locate_storage. Feed saved storage coordinates to storage commands, farm coordinates to farm commands, or use repair_structure as the explicit mutating follow-up for a saved structure.",
                list("locate_waypoints iron ingot",
                     "locate_waypoints food",
                     "locate_waypoints tools mining",
                     "locate_waypoints enchanting station",
                     "locate_waypoints unfinished build"),
                list("find storage with ingots", "which saved chest has", "where did I store",
                      "where is my saved iron chest", "find my saved storage", "search saved waypoints",
                      "saved storage search", "remembered chests", "find saved chest with", "which saved chest holds",
                      "where do I keep", "my saved waypoints", "list saved waypoints", "find my saved farm",
                      "find my saved build", "where is the saved unfinished build", "locate my saved structure",
                      "completed bot structure saved in EllieGPS"),
                list("storage", "farms", "structures", "waypoints")),

            doc("enchant_preview",
                "enchant_preview",
                "Physically reach one reachable real enchanting table and publish exactly three vanilla enchanting offers for the exact main-hand item without applying an enchantment.",
                "Use when the owner asks to see the enchanting choices for the item currently held in the companion's main hand. The preview swings once, charges no XP or fuel, replaces an older unclaimed offer, and publishes a bounded continuation receipt; it never chooses a row, reveals hidden results, changes the room, or enchants remotely.",
                list("enchant_preview", "preview enchanting options", "show enchanting choices"),
                list("preview enchantment", "preview enchanting", "see enchantment choices", "show enchantment options",
                     "view enchanting table choices", "inspect held item enchantments"),
                list("enchanting", "interaction", "preview")),

            doc("enchant_choose",
                "enchant_choose",
                "Continue the exact currently offered enchanting generation by choosing one displayed row.",
                "Use only the literal server-issued continuation command and opaque offer token from a preceding preview receipt. The bounded row argument is exactly 1, 2, or 3; do not invent a token, choose by row alone, supply item/NBT/level/fuel data, or use this as a preview command.",
                list("enchant_choose <offer_token> <row_1_to_3>"),
                list(),
                list("enchanting", "continuation")),

            doc("mine_block",
                "mine_block",
                "Go to the nearest known matching block of a named type, up to 128 blocks away, dig to it when it is underground, and mine it. The NPC deterministically figures out which pickaxe tier the block needs (wood/stone/iron/diamond), acquires a sufficient tool if it lacks one (checking its inventory, then EllieGPS-marked chests, then nearby chests, then crafting one up the material chain), breaks the block(s), and collects the drops into its inventory. Breaking a block with too weak a tool yields no drops (vanilla behavior) and is reported honestly. Mined materials stay in the inventory — this step never stores or deposits them.",
                "Use as an agentic plan step when the goal is to break and collect a specific kind of block in the world (ore, stone, deepslate, obsidian, etc.) rather than gather loose drops already on the ground. Provide the block id (e.g. minecraft:iron_ore, cobblestone) and optional radius/maxBlocks (radius defaults to 128 blocks; the NPC walks there by itself). v1 always takes the nearest matching block within the radius next (no coordinates or areas). The NPC resolves and acquires the required pickaxe automatically — do not pre-craft a tool. When a complete feasible route needs more support blocks than usable carried stock, mining pauses on that same target and gathers exactly the missing supports plus ten reserve, preferring dirt and other safe soft hand-harvestable blocks; sufficient stock skips gathering. It then resumes the same target. Incidental excavation never counts toward maxBlocks. Route/source failure is bounded and reported. Mining does NOT auto-store the result; the materials remain in inventory for a later craft step (or an explicit store step) to use. Pair with gather_loose_items to also sweep up drops auto-pickup missed.",
                list("mine_block minecraft:iron_ore", "mine_block cobblestone 8", "mine_block minecraft:deepslate", "mine_block obsidian 1"),
                list("mine", "mining", "dig", "digging", "break", "break block", "break blocks",
                     "destroy block", "ore", "ores", "iron ore", "gold ore", "diamond ore", "coal ore",
                     "copper ore", "stone", "cobblestone", "deepslate", "obsidian", "rock", "boulder",
                     "pickaxe", "tool tier", "wooden pickaxe", "stone pickaxe", "iron pickaxe",
                     "diamond pickaxe", "mineable", "excavate", "extract", "quarry", "harvest block",
                     "mine the ore", "mine some stone", "dig out", "break the rock"),
                list("resources", "mining", "tools")),

            doc("mine",
                "mine",
                "Standalone mine command — break and collect up to N of the nearest matching block of a named type. The NPC deterministically resolves and acquires the right pickaxe tier if it lacks one, breaks the block(s), and collects the drops into its inventory; it reports no-drops (too-weak tool) honestly and NEVER auto-stores the result.",
                "Use when the user asks the companion to mine/dig/break a specific block or ore by name, optionally with a count. Prefer this over `get` for items obtained by MINING rather than crafting (ores, stone, cobblestone, deepslate, obsidian, gravel). The companion picks the pickaxe tier automatically — do not pre-craft a tool. Count is a number of requested BLOCKS to break (a block may drop multiple items, or none with too weak a tool) and defaults to 1. When a complete feasible route needs more support blocks than usable carried stock, mining pauses on the same target, gathers exactly the missing supports plus ten reserve (preferring dirt and safe soft blocks that need no tool), then resumes that target. Sufficient stock skips gathering. Incidental support excavation is excluded from count. Route/source failure is bounded and reported.",
                list("mine iron_ore 8", "mine cobblestone 32", "mine minecraft:deepslate", "mine diamond_ore 3"),
                list("mine", "mining", "dig", "digging", "dig up", "dig out", "break block",
                     "break blocks", "destroy block", "ore", "ores", "iron ore", "gold ore", "coal ore",
                     "diamond ore", "copper ore", "redstone ore", "lapis ore", "emerald ore",
                     "cobblestone", "stone", "deepslate", "obsidian", "gravel", "harvest block",
                     "extract ore", "mine ore", "mine some", "mine a block", "mine the", "pickaxe",
                     "quarry", "excavate"),
                list("resources", "mining", "tools"))

        );
    }

    /** Returns only documents backed by a live registered command. */
    public static Collection<ToolDocument> retrievable() {
        return all().stream()
                .filter(doc -> CanonicalCommandContracts.isRetrievable(doc.id()))
                .toList();
    }

    /** Returns the closed metadata-only or deliberately non-retrievable document set. */
    public static Collection<ToolDocument> nonRetrievable() {
        return all().stream()
                .filter(doc -> CanonicalCommandContracts.isNonRetrievable(doc.id()))
                .toList();
    }

    /** Canonical live-command IDs used by runtime and locale-pack coverage gates. */
    public static Set<String> retrievableIds() {
        return idsOf(retrievable());
    }

    /** Exact IDs present in the complete seed inventory, including non-retrievable documents. */
    public static Set<String> allIds() {
        return idsOf(all());
    }

    /** Exact IDs present in the closed non-retrievable seed projection. */
    public static Set<String> nonRetrievableIds() {
        return idsOf(nonRetrievable());
    }

    /**
     * Returns the baseline {@link ToolDocument} for {@code id}, or {@code null} if the id
     * is not in the seed set.
     *
     * <p>Used by the {@code /playerengine rag inspect} command to diff overlay-added keywords
     * and examples from the hand-authored baseline without tagging documents at construction time.
     */
    public static ToolDocument byId(String id) {
        if (id == null) return null;
        for (ToolDocument doc : all()) {
            if (doc.id().equals(id)) return doc;
        }
        return null;
    }

    private static ToolDocument doc(String id, String name, String description, String whenToUse,
                                    List<String> examples, List<String> keywords,
                                    List<String> categoryTags) {
        String enrichedWhenToUse = switch (id) {
            case "locate_storage", "scan_storage" -> whenToUse + LocateStorageCommand.MODEL_STORAGE_ITEM_GUIDANCE;
            case "withdraw_from_storage" -> whenToUse + WithdrawFromStorageCommand.MODEL_STORAGE_ITEM_GUIDANCE
                    + " On an insufficient_items failure, follow this bounded recovery: "
                    + WithdrawFromStorageCommand.INSUFFICIENT_ITEMS_RECOVERY_INSTRUCTION;
            default -> whenToUse;
        };
        CanonicalCommandContracts.Identity identity = CanonicalCommandContracts.identityFor(id);
        return new ToolDocument(id, name, description, enrichedWhenToUse, examples, keywords, categoryTags,
                identity.sourceIntentRevision(), identity.canonicalContractHash());
    }

    /** Positive canonical revision exposed for runtime/seed/pack coverage checks. */
    public static int sourceIntentRevision(String commandId) {
        return CanonicalCommandContracts.require(commandId).sourceIntentRevision();
    }

    /** Canonical semantic hash exposed for runtime/seed/pack coverage checks. */
    public static String canonicalContractHash(String commandId) {
        return CanonicalCommandContracts.require(commandId).canonicalContractHash();
    }

    private static List<String> list(String... items) {
        return Arrays.asList(items);
    }

    private static Set<String> idsOf(Collection<ToolDocument> documents) {
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        for (ToolDocument document : documents) {
            if (document == null || !ids.add(document.id())) {
                throw new IllegalStateException("duplicate or invalid seed tool id");
            }
        }
        return Set.copyOf(ids);
    }
}
