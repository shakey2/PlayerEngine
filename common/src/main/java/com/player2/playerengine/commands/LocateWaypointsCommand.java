package com.player2.playerengine.commands;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.elliegps.EllieGPSAccess;
import com.player2.playerengine.agentic.elliegps.EllieGPSRouter;
import com.player2.playerengine.agentic.elliegps.InventoryWaypointData;
import com.player2.playerengine.agentic.elliegps.StructureWaypointData;
import com.player2.playerengine.agentic.elliegps.WaypointRecord;
import com.player2.playerengine.agentic.elliegps.WaypointRankedSearchResult;
import com.player2.playerengine.agentic.elliegps.WaypointReportFormatter;
import com.player2.playerengine.agentic.elliegps.WaypointSearchService;
import com.player2.playerengine.agentic.elliegps.WaypointSearchStatus;
import com.player2.playerengine.agentic.elliegps.WaypointTypes;
import com.player2.playerengine.commands.base.Arg;
import com.player2.playerengine.commands.base.ArgParser;
import com.player2.playerengine.commands.base.Command;
import com.player2.playerengine.commands.base.CommandException;
import com.player2.playerengine.commands.base.CommandFailureCode;
import com.player2.playerengine.containeraccess.ContainerResolver;
import com.player2.playerengine.containeraccess.StorageAccessCode;
import com.player2.playerengine.util.Debug;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Structured, type-aware EllieGPS relevance query for the current dimension. */
public class LocateWaypointsCommand extends Command {

    private static final int MAX_HITS = 3;
    private static final Set<String> SUPPORTED_TYPES = Set.of(
            WaypointTypes.INVENTORY,
            WaypointTypes.FARM,
            WaypointTypes.IN_PROGRESS_BUILD,
            WaypointTypes.MY_STRUCTURE);

    public LocateWaypointsCommand() throws CommandException {
        super(
                "locate_waypoints",
                "locate_waypoints <query terms...>. Queries EllieGPS for remembered storage, farms,"
                        + " unfinished builds, or completed bot structures"
                        + " matching the terms. Returns up to 3 current-dimension results with type,"
                        + " position, and bounded description. Use only for places already saved in EllieGPS;"
                        + " for a live chest the user is looking at or one nearby, use locate_storage."
                        + " It is read-only; use repair_structure to inspect or repair a saved build."
                        + " Takes no coordinates; a search term is required.",
                new Arg<>(String.class, "query", "", 0, false));
    }

    @Override
    protected void call(PlayerEngineController mod, ArgParser parser) throws CommandException {
        if (!mod.getModSettings().getEllieGpsEnabled()) {
            mod.reportAgenticProgress(WaypointReportFormatter.ellieGpsDisabledPlayerComponent(), true);
            this.finishWithError(WaypointReportFormatter.ellieGpsDisabledModel());
            return;
        }
        ServerLevel level = mod.getWorld();
        EllieGPSAccess access = resolveAccess(mod, level);
        if (access == null) return;

        String[] units = parser.getArgUnits();
        String query = units.length > 0 ? String.join(" ", units).trim() : "";
        if (query.isEmpty()) {
            failEarly(mod, StorageAccessCode.INVALID_ARGUMENT,
                    "usage: locate_waypoints <query terms...>");
            return;
        }
        if (level == null) {
            failEarly(mod, StorageAccessCode.CONTAINER_UNREACHABLE, "no world available");
            return;
        }
        String dimensionId = level.dimension().location().toString();

        WaypointRankedSearchResult search = WaypointSearchService.findRankedNearest(
                access,
                query,
                dimensionId,
                SUPPORTED_TYPES,
                true,
                mod.getEntity().blockPosition(),
                MAX_HITS);
        if (search.status() == WaypointSearchStatus.FAILED_SCAN_LIMIT) {
            mod.reportAgenticProgress(WaypointReportFormatter.searchScanLimitComponent(), true);
            this.finishWithError(WaypointReportFormatter.searchScanLimitModel());
            return;
        }
        if (search.status() == WaypointSearchStatus.FAILED_STORE_UNAVAILABLE) {
            mod.reportAgenticProgress(
                    WaypointReportFormatter.searchStoreUnavailableComponent(), true);
            this.finishWithError(WaypointReportFormatter.searchStoreUnavailableModel());
            return;
        }
        if (search.status() == WaypointSearchStatus.FAILED_SEARCH_ERROR) {
            mod.reportAgenticProgress(WaypointReportFormatter.searchFailedComponent(), true);
            this.finishWithError(WaypointReportFormatter.searchFailedModel());
            return;
        }

        boolean fallback = search.status() == WaypointSearchStatus.FULL_STORE_FALLBACK;
        if (fallback) {
            mod.reportAgenticProgress(WaypointReportFormatter.searchFallbackComponent(), true);
        }
        List<WaypointRecord> results = search.records();
        if (results.isEmpty()) {
            mod.reportAgenticProgress(WaypointReportFormatter.noWaypointsMatchComponent(), true);
            this.finishWithNote(WaypointReportFormatter.boundModel(
                    WaypointReportFormatter.noWaypointsMatch()
                            + (fallback ? " " + WaypointReportFormatter.searchFallbackModel() : "")));
            return;
        }

        List<String> lines = new ArrayList<>();
        for (WaypointRecord record : results) {
            BlockPos canonical = record.canonicalBlockPos();
            String pos = canonical != null ? ContainerResolver.formatPos(canonical) : "(??,??,??)";
            String kind = record.type != null ? record.type : "unknown";
            StructureWaypointData structure = record.structureData();
            if ((WaypointTypes.IN_PROGRESS_BUILD.equals(record.type)
                    || WaypointTypes.MY_STRUCTURE.equals(record.type))
                    && structure != null && structure.isSupportedVersion()) {
                lines.add(WaypointReportFormatter.structureLocateHitModel(
                        pos, record.type, structure, record.stale));
                mod.reportAgenticProgress(
                        WaypointReportFormatter.structureLocateHitComponent(
                                pos, record.type, structure), true);
                continue;
            }
            InventoryWaypointData inventory = record.inventoryData();
            if (inventory != null && inventory.containerKind != null
                    && !inventory.containerKind.isEmpty()) {
                kind = inventory.containerKind;
            }
            lines.add(WaypointReportFormatter.locateHitLine(
                    pos, kind, record.description, record.stale));
        }

        mod.reportAgenticProgress(
                WaypointReportFormatter.locateFoundComponent(results.size(), query), true);
        Debug.logMessage("waypoint-locate ok hits=" + results.size()
                + " dimension=" + dimensionId
                + " bot=" + mod.getEntity().getName().getString());
        this.finishSearchResults(lines, fallback);
    }

    /** One terminal producer for live lookup results, including any bounded fallback notice. */
    protected final void finishSearchResults(List<String> lines, boolean fallback) {
        this.finishWithInfo(resultPayload(lines, fallback));
    }

    static String resultPayload(List<String> lines, boolean fallback) {
        // Put degradation first so bounded result descriptions cannot truncate it away.
        return WaypointReportFormatter.boundModel(
                (fallback ? WaypointReportFormatter.searchFallbackModel() + " " : "")
                        + WaypointReportFormatter.nearestResultsModel() + " " + String.join("\n", lines));
    }

    @Override
    public String feedbackLabel(String executedLine) {
        return "@locate_waypoints";
    }

    static Set<String> supportedTypes() {
        return Set.copyOf(SUPPORTED_TYPES);
    }

    private void failEarly(PlayerEngineController mod, StorageAccessCode code, String detail) {
        String bounded = WaypointReportFormatter.boundReason(detail);
        Debug.logWarning("waypoint-locate fail code=" + code.token()
                + " detail=" + bounded
                + " bot=" + mod.getEntity().getName().getString());
        mod.reportAgenticProgress(
                Component.translatable("message.playerengine.elliegps.locate_fail", bounded), true);
        this.finishWithError(code.token() + ": " + bounded,
                CommandFailureCode.fromStorageAccessCode(code));
    }

    private EllieGPSAccess resolveAccess(PlayerEngineController mod, ServerLevel level) {
        EllieGPSRouter.RouteResult route = level == null
                ? new EllieGPSRouter.RouteResult(null, EllieGPSRouter.RouteReason.RUNTIME_CLOSED)
                : EllieGPSRouter.forServer(level.getServer()).resolve(mod);
        if (route.available()) return route.access();
        mod.reportAgenticProgress(Component.translatable(route.playerTranslationKey()), true);
        this.finishWithError(route.modelPhrase());
        return null;
    }
}
