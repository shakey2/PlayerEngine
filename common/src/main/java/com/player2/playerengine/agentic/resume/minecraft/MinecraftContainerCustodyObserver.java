package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.resume.CustodyContract;
import com.player2.playerengine.agentic.resume.CustodyIdentity;
import com.player2.playerengine.agentic.resume.LiveClaimObservation;
import com.player2.playerengine.agentic.resume.LiveCustodyObserver;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.protocol.InventoryCustodyRecoveryProtocol;
import com.player2.playerengine.containeraccess.ContainerKind;
import com.player2.playerengine.containeraccess.ContainerResolver;
import com.player2.playerengine.containeraccess.ResolvedContainer;
import com.player2.playerengine.containeraccess.StorageAccessCode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;

/**
 * Live observer for exact loaded vanilla-container custody.
 *
 * <p>The durable identity token is a bounded reversible encoding of the dimension, canonical
 * position, container kind, and secondary double-chest direction when the identity fits the token
 * cap; long identities use a digest and are reconstructed from typed step arguments. The full
 * identity is also retained in this runtime. A token without a known/decodeable full identity
 * fails closed as unavailable; it is never guessed from a nearby block.</p>
 */
public final class MinecraftContainerCustodyObserver implements LiveCustodyObserver {

    /** Containers use the existing custody protocol with the VANILLA_CONTAINER scope. */
    public static final String PROTOCOL_ID = InventoryCustodyRecoveryProtocol.ID;

    private final PlayerEngineController controller;
    private final MinecraftResourceKeyAdapter resourceKeys;
    private final Map<String, ContainerIdentity> identities = new ConcurrentHashMap<>();

    public MinecraftContainerCustodyObserver(
            PlayerEngineController controller,
            MinecraftResourceKeyAdapter resourceKeys) {
        this.controller = Objects.requireNonNull(controller, "controller");
        this.resourceKeys = Objects.requireNonNull(resourceKeys, "resourceKeys");
    }

    public MinecraftContainerCustodyObserver(PlayerEngineController controller) {
        this(controller, new MinecraftResourceKeyAdapter());
    }

    /** Registers an exact container identity and returns its bounded durable custody identity. */
    public CustodyIdentity identity(
            String dimensionId,
            BlockPos canonicalPos,
            ContainerKind kind,
            BlockPos secondaryPos) {
        return identity(PROTOCOL_ID, dimensionId, canonicalPos, kind, secondaryPos);
    }

    public CustodyIdentity identity(
            String protocolId,
            String dimensionId,
            BlockPos canonicalPos,
            ContainerKind kind,
            BlockPos secondaryPos) {
        ContainerIdentity full = new ContainerIdentity(
                dimensionId, canonicalPos, kind, secondaryPos);
        String token = token(full);
        identities.put(token, full);
        return new CustodyIdentity(protocolId, CustodyContract.Scope.VANILLA_CONTAINER, token);
    }

    /** Returns the full identity for a runtime token, or {@code null} after an unknown restart. */
    public ContainerIdentity fullIdentity(CustodyIdentity identity) {
        if (identity == null || identity.scope() != CustodyContract.Scope.VANILLA_CONTAINER) {
            return null;
        }
        return identities.get(identity.identityToken());
    }

    /**
     * Resolves a container identity from frozen typed step arguments.  This is used when a durable
     * claim is reopened: it recreates the same digest without reading a stale waypoint or searching
     * the world.  Required fields are deliberately explicit and missing fields fail closed.
     */
    public CustodyIdentity identityFromStep(
            com.player2.playerengine.agentic.resume.StepRecoveryContract step) {
        return identityFromStep(step, PROTOCOL_ID);
    }

    public CustodyIdentity identityFromStep(
            com.player2.playerengine.agentic.resume.StepRecoveryContract step,
            String protocolId) {
        Objects.requireNonNull(step, "step");
        com.player2.playerengine.agentic.resume.TypedValue.CoordinateValue canonical = null;
        com.player2.playerengine.agentic.resume.TypedValue.CoordinateValue secondary = null;
        String kindToken = null;
        for (Map.Entry<String, com.player2.playerengine.agentic.resume.TypedValue> entry
                : step.canonicalArgs().entrySet()) {
            String key = entry.getKey().toLowerCase(Locale.ROOT);
            com.player2.playerengine.agentic.resume.TypedValue value = entry.getValue();
            if (value instanceof com.player2.playerengine.agentic.resume.TypedValue.CoordinateValue coordinate) {
                if (key.contains("secondary") || key.contains("other")) {
                    secondary = coordinate;
                } else if (canonical == null
                        && (key.contains("container") || key.contains("storage")
                        || key.contains("chest") || key.contains("position") || key.endsWith("pos"))) {
                    canonical = coordinate;
                }
            } else if (value instanceof com.player2.playerengine.agentic.resume.TypedValue.TokenValue token
                    && (key.contains("container") || key.contains("kind") || key.contains("storage"))) {
                kindToken = token.value();
            }
        }
        if (canonical == null || kindToken == null || kindToken.isBlank()) {
            throw new IllegalArgumentException("container custody identity is incomplete");
        }
        ContainerKind kind;
        try {
            kind = ContainerKind.valueOf(kindToken.trim().toUpperCase(Locale.ROOT));
        } catch (RuntimeException invalidKind) {
            throw new IllegalArgumentException("container custody kind is unsupported");
        }
        if (kind.isDouble() && secondary == null) {
            throw new IllegalArgumentException("double-container custody identity lacks its secondary position");
        }
        if (secondary != null && !canonical.dimensionId().equals(secondary.dimensionId())) {
            throw new IllegalArgumentException("container custody positions use different dimensions");
        }
        return identity(
                protocolId,
                canonical.dimensionId(),
                new BlockPos(canonical.x(), canonical.y(), canonical.z()),
                kind,
                secondary == null ? null : new BlockPos(secondary.x(), secondary.y(), secondary.z()));
    }

    @Override
    public LiveClaimObservation observe(LiveCustodyObserver.ObservationRequest request) {
        Objects.requireNonNull(request, "request");
        boolean serverThread = isServerThread();
        List<LiveClaimObservation.CustodyContext> contexts = new ArrayList<>();
        List<LiveClaimObservation.ObservedStock> stock = new ArrayList<>();
        for (CustodyIdentity required : request.requiredCustodies()) {
            if (required.scope() != CustodyContract.Scope.VANILLA_CONTAINER) {
                contexts.add(new LiveClaimObservation.CustodyContext(
                        required, LiveClaimObservation.ContextState.UNAVAILABLE,
                        "container_scope_unsupported"));
                continue;
            }
            ContainerIdentity expected = identities.get(required.identityToken());
            if (expected == null) {
                expected = decodeCompactIdentity(required.identityToken());
                if (expected != null) identities.put(required.identityToken(), expected);
            }
            if (!serverThread) {
                contexts.add(new LiveClaimObservation.CustodyContext(
                        required, LiveClaimObservation.ContextState.UNAVAILABLE,
                        "server_thread_required"));
                continue;
            }
            if (expected == null) {
                contexts.add(new LiveClaimObservation.CustodyContext(
                        required, LiveClaimObservation.ContextState.UNAVAILABLE,
                        "container_identity_unknown"));
                continue;
            }
            Observation observation = observeOne(expected, required.protocolId());
            contexts.add(new LiveClaimObservation.CustodyContext(
                    required, observation.state(), observation.reasonToken()));
            if (observation.state() == LiveClaimObservation.ContextState.AVAILABLE) {
                stock.addAll(observation.stock());
            }
        }
        return new LiveClaimObservation(request.expectedEpoch(), contexts, stock);
    }

    private Observation observeOne(ContainerIdentity expected, String protocolId) {
        try {
            ServerLevel level = controller.getWorld();
            String actualDimension = level.dimension().location().toString();
            if (!expected.dimensionId().equals(actualDimension)) {
                return Observation.unavailable("container_waiting_context");
            }
            // ContainerResolver performs the non-loading canonical + connected-half chunk gate
            // before ChestBlock.getContainer; preserve an unloaded double chest as waiting
            // context and never probe its secondary block entity here.
            ContainerResolver.Resolution resolution = ContainerResolver.resolve(level, expected.canonicalPos());
            if (!resolution.ok()) {
                return switch (resolutionDisposition(resolution.code())) {
                    case WAITING_CONTEXT -> Observation.unavailable("container_waiting_context");
                    case MISMATCH -> Observation.mismatch();
                    case UNAVAILABLE -> Observation.unavailable("container_observation_unavailable");
                };
            }
            ResolvedContainer resolved = resolution.resolved();
            if (resolved.kind() != expected.kind()
                    || !resolved.canonicalPos().equals(expected.canonicalPos())
                    || !Objects.equals(resolved.secondaryPos(), expected.secondaryPos())) {
                return Observation.mismatch();
            }
            return Observation.available(observeStock(
                    new CustodyIdentity(protocolId, CustodyContract.Scope.VANILLA_CONTAINER, token(expected)),
                    resolved.container()));
        } catch (RuntimeException failure) {
            return Observation.unavailable("container_observation_unavailable");
        }
    }

    enum ResolutionDisposition {
        WAITING_CONTEXT,
        MISMATCH,
        UNAVAILABLE
    }

    static ResolutionDisposition resolutionDisposition(StorageAccessCode code) {
        return switch (code) {
            case CONTAINER_UNREACHABLE -> ResolutionDisposition.WAITING_CONTEXT;
            case CONTAINER_MISSING, CONTAINER_UNSUPPORTED -> ResolutionDisposition.MISMATCH;
            default -> ResolutionDisposition.UNAVAILABLE;
        };
    }

    private List<LiveClaimObservation.ObservedStock> observeStock(
            CustodyIdentity identity, Container container) {
        Map<ResourceKey, StockAggregate> aggregate = new TreeMap<>();
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            ItemStack stack = container.getItem(slot);
            if (stack == null || stack.isEmpty() || stack.getCount() <= 0) continue;
            ResourceKey key = resourceKeys.key(controller.getWorld().registryAccess(), stack);
            StockAggregate current = aggregate.computeIfAbsent(key, ignored -> new StockAggregate());
            current.add(stack.getCount(), resourceKeys.carriesDurability(stack),
                    resourceKeys.remainingDurabilityPerUnit(stack));
        }
        List<LiveClaimObservation.ObservedStock> observed = new ArrayList<>(aggregate.size());
        aggregate.forEach((key, value) -> observed.add(new LiveClaimObservation.ObservedStock(
                identity,
                key,
                value.units,
                value.hasDurability ? Math.multiplyExact(value.units, value.minimumDurability) : 0L,
                LiveClaimObservation.Evidence.LIVE_OBSERVED)));
        return List.copyOf(observed);
    }

    private boolean isServerThread() {
        try {
            MinecraftServer server = controller.getWorld().getServer();
            return server != null && server.isSameThread();
        } catch (RuntimeException failure) {
            return false;
        }
    }

    private static String token(ContainerIdentity identity) {
        String compact = compactToken(identity);
        if (compact.length() <= 64) return compact;
        String canonical = identity.dimensionId() + "|"
                + identity.canonicalPos().getX() + "," + identity.canonicalPos().getY() + ","
                + identity.canonicalPos().getZ() + "|" + identity.kind().token() + "|"
                + (identity.secondaryPos() == null ? "-" : identity.secondaryPos().getX() + ","
                + identity.secondaryPos().getY() + "," + identity.secondaryPos().getZ());
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte value : digest) {
                hex.append(Character.forDigit((value >>> 4) & 0x0f, 16));
                hex.append(Character.forDigit(value & 0x0f, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    /** Reversible compact form keeps normal loaded-container claims restart-observable. */
    private static String compactToken(ContainerIdentity identity) {
        StringBuilder value = new StringBuilder("c");
        value.append(Base64.getUrlEncoder().withoutPadding().encodeToString(
                identity.dimensionId().getBytes(StandardCharsets.UTF_8)));
        value.append('.').append(encodeCoordinate(identity.canonicalPos().getX()));
        value.append('.').append(encodeCoordinate(identity.canonicalPos().getY()));
        value.append('.').append(encodeCoordinate(identity.canonicalPos().getZ()));
        value.append('.').append(kindCode(identity.kind()));
        if (identity.kind().isDouble()) {
            value.append('.').append(deltaCode(identity.canonicalPos(), identity.secondaryPos()));
        }
        return value.toString();
    }

    private static ContainerIdentity decodeCompactIdentity(String token) {
        if (token == null || !token.startsWith("c")) return null;
        try {
            String[] parts = token.substring(1).split("\\.", -1);
            if (parts.length != 5 && parts.length != 6) return null;
            String dimension = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
            ContainerKind kind = kindFromCode(parts[4]);
            if (kind == null || kind.isDouble() != (parts.length == 6)) return null;
            BlockPos canonical = new BlockPos(
                    decodeCoordinate(parts[1]), decodeCoordinate(parts[2]), decodeCoordinate(parts[3]));
            BlockPos secondary = parts.length == 6 ? canonical.relative(deltaDirection(parts[5])) : null;
            return new ContainerIdentity(dimension, canonical, kind, secondary);
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private static String encodeCoordinate(int coordinate) {
        long absolute = Math.abs((long) coordinate);
        return (coordinate < 0 ? "n" : "p") + Long.toString(absolute, 36);
    }

    private static int decodeCoordinate(String encoded) {
        if (encoded == null || encoded.length() < 2) throw new IllegalArgumentException("coordinate");
        char sign = encoded.charAt(0);
        long magnitude = Long.parseLong(encoded.substring(1), 36);
        if (magnitude > 2_147_483_648L || (sign == 'p' && magnitude > 2_147_483_647L)
                || (sign != 'p' && sign != 'n')) throw new IllegalArgumentException("coordinate");
        long result = sign == 'n' ? -magnitude : magnitude;
        return Math.toIntExact(result);
    }

    private static String kindCode(ContainerKind kind) {
        return switch (kind) {
            case CHEST -> "c";
            case DOUBLE_CHEST -> "dc";
            case TRAPPED_CHEST -> "tc";
            case DOUBLE_TRAPPED_CHEST -> "dt";
            case BARREL -> "b";
            case SHULKER_BOX -> "s";
            case GENERIC -> "g";
        };
    }

    private static ContainerKind kindFromCode(String code) {
        return switch (code) {
            case "c" -> ContainerKind.CHEST;
            case "dc" -> ContainerKind.DOUBLE_CHEST;
            case "tc" -> ContainerKind.TRAPPED_CHEST;
            case "dt" -> ContainerKind.DOUBLE_TRAPPED_CHEST;
            case "b" -> ContainerKind.BARREL;
            case "s" -> ContainerKind.SHULKER_BOX;
            case "g" -> ContainerKind.GENERIC;
            default -> null;
        };
    }

    private static String deltaCode(BlockPos canonical, BlockPos secondary) {
        int dx = secondary.getX() - canonical.getX();
        int dz = secondary.getZ() - canonical.getZ();
        if (dx == 1 && dz == 0) return "e";
        if (dx == -1 && dz == 0) return "w";
        if (dx == 0 && dz == 1) return "s";
        if (dx == 0 && dz == -1) return "n";
        throw new IllegalArgumentException("double-container positions are not adjacent");
    }

    private static net.minecraft.core.Direction deltaDirection(String code) {
        return switch (code) {
            case "e" -> net.minecraft.core.Direction.EAST;
            case "w" -> net.minecraft.core.Direction.WEST;
            case "s" -> net.minecraft.core.Direction.SOUTH;
            case "n" -> net.minecraft.core.Direction.NORTH;
            default -> throw new IllegalArgumentException("container delta");
        };
    }

    private record Observation(
            LiveClaimObservation.ContextState state,
            String reasonToken,
            List<LiveClaimObservation.ObservedStock> stock) {
        static Observation available(List<LiveClaimObservation.ObservedStock> stock) {
            return new Observation(LiveClaimObservation.ContextState.AVAILABLE,
                    "container_live", List.copyOf(stock));
        }

        static Observation unavailable(String reason) {
            return new Observation(LiveClaimObservation.ContextState.UNAVAILABLE, reason, List.of());
        }

        static Observation mismatch() {
            return new Observation(LiveClaimObservation.ContextState.IDENTITY_MISMATCH,
                    "container_identity_mismatch", List.of());
        }
    }

    public record ContainerIdentity(
            String dimensionId,
            BlockPos canonicalPos,
            ContainerKind kind,
            BlockPos secondaryPos) {
        public ContainerIdentity {
            if (dimensionId == null || dimensionId.isBlank() || dimensionId.length() > 64) {
                throw new IllegalArgumentException("container dimension is invalid");
            }
            canonicalPos = Objects.requireNonNull(canonicalPos, "canonicalPos").immutable();
            kind = Objects.requireNonNull(kind, "kind");
            secondaryPos = secondaryPos == null ? null : secondaryPos.immutable();
            if (kind.isDouble() != (secondaryPos != null)) {
                throw new IllegalArgumentException("double-container identity secondary position mismatch");
            }
            if (secondaryPos != null && canonicalPos.equals(secondaryPos)) {
                throw new IllegalArgumentException("container positions must be distinct");
            }
        }
    }

    private static final class StockAggregate {
        private long units;
        private long minimumDurability = Long.MAX_VALUE;
        private boolean hasDurability;

        private void add(long count, boolean carriesDurability, long durabilityPerUnit) {
            units = Math.addExact(units, count);
            if (carriesDurability) {
                hasDurability = true;
                minimumDurability = Math.min(minimumDurability, durabilityPerUnit);
            }
        }
    }
}
