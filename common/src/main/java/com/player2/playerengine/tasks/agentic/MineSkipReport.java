package com.player2.playerengine.tasks.agentic;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;

/**
 * Every text about blocks the mine task skipped, for the player and the model, on both paths: the agentic step (through
 * its progress string) and the {@code mine} command. Pure. Each count is kept to 0 to
 * {@link MineTargetSkipList#MAX_ENTRIES}, so both paths print the same numbers.
 *
 * @param stalled entries this request added for a stalled break
 * @param noRoute entries this request added because there is no route
 * @param unknown entries this request added because it couldn't find out whether there is one: a limit, a missing chunk
 * @param earlier blocks in range that the last selection left out because another request had given up on them
 */
public record MineSkipReport(int stalled, int noRoute, int unknown, int earlier) {
    public static final MineSkipReport NONE = new MineSkipReport(0, 0, 0, 0);
    /** The result token of a run that ends because the blocks left in range are skipped. */
    public static final String REASON = "mine_blocks_skipped";
    /** Used without numbers when all counts are 0, which the end rules don't allow. */
    public static final String FALLBACK =
            "matching blocks in range are being skipped for a while, try another block or place";

    private static final int MAX_BLOCK_CHARS = 64;
    private static final String STALLED_FIELD = " skipStalled=";
    private static final String NO_ROUTE_FIELD = " skipNoRoute=";
    private static final String UNKNOWN_FIELD = " skipUnknown=";
    private static final String EARLIER_FIELD = " skipEarlier=";
    private static final String NEXT_FIELD = " nextKnown=";
    private static final String KEY = "message.playerengine.mine.";

    /** Why blocks were skipped. */
    public enum Kind {
        STALLED("stalled"),
        NO_ROUTE("no_route"),
        UNKNOWN("unknown"),
        MIXED("mixed"),
        EARLIER("earlier");

        private final String key;

        Kind(String key) {
            this.key = key;
        }
    }

    public MineSkipReport {
        stalled = clamp(stalled);
        noRoute = clamp(noRoute);
        unknown = clamp(unknown);
        earlier = clamp(earlier);
    }

    public MineSkipReport(int stalled, int noRoute, int earlier) {
        this(stalled, noRoute, 0, earlier);
    }

    private static int clamp(int count) {
        return Math.max(0, Math.min(MineTargetSkipList.MAX_ENTRIES, count));
    }

    /** The cause the final text names, or null when nothing was skipped. An unknown route beside it gets its own words. */
    public Kind kind() {
        if (stalled > 0) return noRoute > 0 ? Kind.MIXED : Kind.STALLED;
        if (noRoute > 0) return Kind.NO_ROUTE;
        if (unknown > 0) return Kind.UNKNOWN;
        return earlier > 0 ? Kind.EARLIER : null;
    }

    /** Blocks with an unknown route that {@link #kind} doesn't name. */
    int unknownBeside() {
        return kind() == Kind.UNKNOWN ? 0 : unknown;
    }

    // --------------------------------------------------------------------------- progress string

    /** The counts above 0, each with a leading space; empty without skips. */
    public String progressFields() {
        return field(STALLED_FIELD, stalled) + field(NO_ROUTE_FIELD, noRoute) + field(UNKNOWN_FIELD, unknown)
                + field(EARLIER_FIELD, earlier);
    }

    /** Where to go on once nothing is left within the radius: distance and position without a space. */
    static String nextField(MineBlockTask.Reach reach) {
        return NEXT_FIELD + reach.distance() + "@" + reach.farther().getX() + "/" + reach.farther().getY() + "/"
                + reach.farther().getZ();
    }

    /** The model's words for {@link #nextField}, with a leading separator; empty without one. */
    public static String nextNote(String progress) {
        int at = progress == null ? -1 : progress.lastIndexOf(NEXT_FIELD);
        if (at < 0) return "";
        String[] parts = progress.substring(at + NEXT_FIELD.length()).split(" ", 2)[0].split("@", 2);
        return parts.length < 2 ? "" : "; the nearest known one is " + parts[0] + " blocks away at "
                + parts[1].replace('/', ' ');
    }

    private static String field(String name, int count) {
        return count > 0 ? name + count : "";
    }

    public static MineSkipReport fromProgress(String progress) {
        if (progress == null || progress.isEmpty()) return NONE;
        return new MineSkipReport(read(progress, STALLED_FIELD), read(progress, NO_ROUTE_FIELD),
                read(progress, UNKNOWN_FIELD), read(progress, EARLIER_FIELD));
    }

    private static int read(String progress, String name) {
        int at = progress.lastIndexOf(name);
        if (at < 0) return 0;
        int count = 0;
        for (int i = at + name.length(); i < progress.length(); i++) {
            char digit = progress.charAt(i);
            if (digit < '0' || digit > '9') break;
            count = clamp(count * 10 + digit - '0');
        }
        return count;
    }

    /** The mine step's factual progress. {@code pathFields} is what the path-material work adds. */
    public static String progressLine(int mined, int noDrops, int lostDrops, String block, String pathFields,
            MineSkipReport skips) {
        return "mined=" + mined + " noDrops=" + noDrops + " lostDrops=" + lostDrops + " block=" + block
                + pathFields + skips.progressFields();
    }

    /** What a failed mine step tells the model: the reason, the skipped blocks if any, then the facts. */
    public static String failureLine(String reason, int mined, int noDrops, int lostDrops, String block, String pathFields,
            MineSkipReport skips) {
        String note = REASON.equals(reason) ? skips.modelNote(mined, block) : skips.skipNote();
        return reason + (note == null ? "" : ": " + note) + " "
                + progressLine(mined, noDrops, lostDrops, block, pathFields, skips);
    }

    /** What an interrupted mine step leaves behind. */
    public static String interruptedLine(String pathFields, MineSkipReport skips) {
        String note = skips.skipNote();
        return "interrupted" + (note == null ? "" : ": " + note) + pathFields + skips.progressFields();
    }

    // -------------------------------------------------------------------------------- model text

    /** The model's text for {@link #REASON}. */
    public String modelNote(int mined, String block) {
        String name = modelBlock(block);
        String some = "mine partial: mined " + mined + (name.isEmpty() ? " block(s)" : " " + name);
        String blocks = name.isEmpty() ? " block(s)" : " " + name + " block(s)";
        Kind kind = kind();
        if (kind == null) return (mined > 0 ? some : "mine failed") + (mined > 0 ? "; " : ": ") + FALLBACK;
        String text = switch (kind) {
            case STALLED -> mined > 0
                    ? some + "; " + stalled + " more in range made no progress when broken"
                    : "mine failed: " + stalled + blocks + " in range made no progress when broken";
            case NO_ROUTE -> mined > 0
                    ? some + "; no route to " + noRoute + " more in range"
                    : "mine failed: no route to " + noRoute + blocks + " in range";
            case UNKNOWN -> mined > 0
                    ? some + "; couldn't work out a way to " + unknown + " more in range in time"
                    : "mine failed: couldn't work out a way to " + unknown + blocks + " in range in time";
            case MIXED -> (mined > 0
                    ? some + "; " + stalled + " more"
                    : "mine failed: " + stalled + blocks)
                    + " made no progress when broken, " + noRoute + " had no route";
            case EARLIER -> mined > 0
                    ? some + "; " + earlier + " more in range were given up on by an earlier request"
                    : "mine failed: " + earlier + blocks + " in range were given up on by an earlier request";
        };
        if (kind == Kind.EARLIER) return text + "; skipped up to 5 min, try another block or place";
        String more = earlier > 0 ? "; " + earlier + " more skipped by an earlier request" : "";
        // Without the advice, so that all four counts stay within one line of the prompt.
        if (unknownBeside() > 0) return text + "; the way to " + unknown + " more is unknown" + more + "; skipped about 5 min";
        return text + more + "; skipped about 5 min, try another block or place";
    }

    /** What this request skipped, for every result other than {@link #REASON}; null when it skipped nothing. */
    public String skipNote() {
        if (stalled == 0 && noRoute == 0 && unknown == 0) return null;
        List<String> parts = new ArrayList<>();
        if (stalled > 0) parts.add(stalled + " block(s) whose breaking made no progress");
        if (noRoute > 0) parts.add(noRoute + " block(s) with no route");
        if (unknown > 0) parts.add(unknown + " block(s) with an unknown route");
        return "skipped " + String.join(" and ", parts) + ", for about 5 min of game time";
    }

    private static String modelBlock(String block) {
        String name = block == null ? "" : block.strip().replace('=', '_');
        return name.length() > MAX_BLOCK_CHARS ? name.substring(0, MAX_BLOCK_CHARS) : name;
    }

    // ------------------------------------------------------------------------------- player text

    /** The player's result line for {@link #REASON}, one component. */
    public Component playerLine(int mined, String block) {
        Component name = blockName(block);
        Kind kind = kind();
        if (kind == null) {
            return mined > 0
                    ? Component.translatable("message.playerengine.mine.partial_path_material", mined, name, FALLBACK)
                    : Component.translatable("message.playerengine.mine.failed", name, FALLBACK);
        }
        String key = KEY + (mined > 0 ? "partial_blocks_skipped." : "failed_blocks_skipped.") + kind.key;
        int count = switch (kind) {
            case STALLED, MIXED -> stalled;
            case NO_ROUTE -> noRoute;
            case UNKNOWN -> unknown;
            case EARLIER -> earlier;
        };
        MutableComponent line;
        if (kind == Kind.MIXED) {
            line = mined > 0 ? Component.translatable(key, mined, name, stalled, noRoute)
                    : Component.translatable(key, name, stalled, noRoute);
        } else {
            line = mined > 0 ? Component.translatable(key, mined, name, count)
                    : Component.translatable(key, name, count);
        }
        if (unknownBeside() > 0) {
            line.append(Component.translatable("message.playerengine.mine.skipped_unknown_suffix", unknown));
        }
        if (kind != Kind.EARLIER && earlier > 0) {
            line.append(Component.translatable("message.playerengine.mine.skipped_earlier_suffix", earlier));
        }
        return line;
    }

    private static boolean isOneCause(Kind cause) {
        return cause == Kind.STALLED || cause == Kind.NO_ROUTE || cause == Kind.UNKNOWN;
    }

    /** The player's line for one skipped block. {@code cause} is {@code STALLED}, {@code NO_ROUTE} or {@code UNKNOWN}. */
    public static Component skipLine(Kind cause, Component block, BlockPos pos) {
        if (!isOneCause(cause)) {
            throw new IllegalArgumentException("one skipped block has one cause");
        }
        return Component.translatable(KEY + "skipped_block." + cause.key, block, pos.getX(), pos.getY(), pos.getZ());
    }

    /** The player's line for blocks that touch each other and were given up together; {@code pos} is one of them. */
    public static Component skipLine(Kind cause, Component block, BlockPos pos, int count) {
        if (count == 1) return skipLine(cause, block, pos);
        if (!isOneCause(cause) || count < 1) {
            throw new IllegalArgumentException("skipped blocks have one cause");
        }
        return Component.translatable(KEY + "skipped_group." + cause.key, clamp(count), block,
                pos.getX(), pos.getY(), pos.getZ());
    }

    /**
     * A block's name for the player: the game's own, in their language, also for a block of another mod. A tag or an
     * unknown id becomes readable words.
     */
    public static Component blockName(String id) {
        if (id == null || id.isBlank()) {
            return Component.translatable("message.playerengine.mine.block_fallback");
        }
        String s = id.trim();
        ResourceLocation blockId = ResourceLocation.tryParse(s); // null for "#a_tag"
        Optional<Block> block = blockId == null ? Optional.empty() : BuiltInRegistries.BLOCK.getOptional(blockId);
        if (block.isPresent()) return block.get().getName();
        int colon = s.indexOf(':');
        if (colon >= 0 && colon + 1 < s.length()) {
            s = s.substring(colon + 1);
        }
        if (s.startsWith("#")) {
            s = s.substring(1);
        }
        return Component.literal(s.replace('_', ' '));
    }
}
