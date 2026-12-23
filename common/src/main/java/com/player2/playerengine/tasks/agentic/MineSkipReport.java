package com.player2.playerengine.tasks.agentic;

import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

/**
 * Every text about blocks the mine task skipped, for the player and the model, on both paths: the agentic step (through
 * its progress string) and the {@code mine} command. Pure. Each count is kept to 0 to
 * {@link MineTargetSkipList#MAX_ENTRIES}, so both paths print the same numbers.
 *
 * @param stalled entries this request added for a stalled break
 * @param noRoute entries this request added for a failed route
 * @param earlier blocks in range that the last selection left out because another request had given up on them
 */
public record MineSkipReport(int stalled, int noRoute, int earlier) {
    public static final MineSkipReport NONE = new MineSkipReport(0, 0, 0);
    /** The result token of a run that ends because the blocks left in range are skipped. */
    public static final String REASON = "mine_blocks_skipped";
    /** Used without numbers when all counts are 0, which the end rules don't allow. */
    public static final String FALLBACK =
            "matching blocks in range are being skipped for a while, try another block or place";

    private static final int MAX_BLOCK_CHARS = 64;
    private static final String STALLED_FIELD = " skipStalled=";
    private static final String NO_ROUTE_FIELD = " skipNoRoute=";
    private static final String EARLIER_FIELD = " skipEarlier=";
    private static final String KEY = "message.playerengine.mine.";

    /** Why blocks were skipped. */
    public enum Kind {
        STALLED("stalled"),
        NO_ROUTE("no_route"),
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
        earlier = clamp(earlier);
    }

    private static int clamp(int count) {
        return Math.max(0, Math.min(MineTargetSkipList.MAX_ENTRIES, count));
    }

    /** The cause the final text names, or null when nothing was skipped. */
    public Kind kind() {
        if (stalled > 0) return noRoute > 0 ? Kind.MIXED : Kind.STALLED;
        if (noRoute > 0) return Kind.NO_ROUTE;
        return earlier > 0 ? Kind.EARLIER : null;
    }

    // --------------------------------------------------------------------------- progress string

    /** The counts above 0, each with a leading space; empty without skips. */
    public String progressFields() {
        return field(STALLED_FIELD, stalled) + field(NO_ROUTE_FIELD, noRoute) + field(EARLIER_FIELD, earlier);
    }

    private static String field(String name, int count) {
        return count > 0 ? name + count : "";
    }

    public static MineSkipReport fromProgress(String progress) {
        if (progress == null || progress.isEmpty()) return NONE;
        return new MineSkipReport(read(progress, STALLED_FIELD), read(progress, NO_ROUTE_FIELD),
                read(progress, EARLIER_FIELD));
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
            case MIXED -> (mined > 0
                    ? some + "; " + stalled + " more"
                    : "mine failed: " + stalled + blocks)
                    + " made no progress when broken, " + noRoute + " had no route";
            case EARLIER -> mined > 0
                    ? some + "; " + earlier + " more in range were given up on by an earlier request"
                    : "mine failed: " + earlier + blocks + " in range were given up on by an earlier request";
        };
        if (kind == Kind.EARLIER) return text + "; skipped up to 5 min, try another block or place";
        return text + (earlier > 0 ? "; " + earlier + " more skipped by an earlier request" : "")
                + "; skipped about 5 min, try another block or place";
    }

    /** What this request skipped, for every result other than {@link #REASON}; null when it skipped nothing. */
    public String skipNote() {
        if (stalled == 0 && noRoute == 0) return null;
        String stalledPart = stalled > 0 ? stalled + " block(s) whose breaking made no progress" : "";
        String routePart = noRoute > 0 ? noRoute + " block(s) with no route" : "";
        return "skipped " + stalledPart + (stalled > 0 && noRoute > 0 ? " and " : "") + routePart
                + ", for about 5 min of game time";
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
        if (kind != Kind.EARLIER && earlier > 0) {
            line.append(Component.translatable("message.playerengine.mine.skipped_earlier_suffix", earlier));
        }
        return line;
    }

    /** The player's line for one skipped block. {@code cause} is {@code STALLED} or {@code NO_ROUTE}. */
    public static Component skipLine(Kind cause, Component block, BlockPos pos) {
        if (cause != Kind.STALLED && cause != Kind.NO_ROUTE) {
            throw new IllegalArgumentException("one skipped block has one cause");
        }
        return Component.translatable(KEY + "skipped_block." + cause.key, block, pos.getX(), pos.getY(), pos.getZ());
    }

    /** Strips the namespace and replaces underscores with spaces for a human-readable block name. */
    public static Component blockName(String id) {
        if (id == null || id.isBlank()) {
            return Component.translatable("message.playerengine.mine.block_fallback");
        }
        String s = id.trim();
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
