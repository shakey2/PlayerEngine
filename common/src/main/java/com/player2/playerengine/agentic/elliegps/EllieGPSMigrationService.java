package com.player2.playerengine.agentic.elliegps;

import com.google.gson.JsonObject;
import com.player2.playerengine.player2api.Player2NpcPersistencePaths;
import com.player2.playerengine.state.CompanionCharacterId;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * One-time, per-world EllieGPS global-to-owner/character migration.
 *
 * <p>The service owns no runtime handle and performs no store loading.  It only decodes raw source
 * and target documents, writes authoritative scoped files through the injected atomic primitive,
 * and commits a bounded receipt last.</p>
 */
public final class EllieGPSMigrationService {
    @FunctionalInterface
    public interface Clock {
        long nowEpochMillis();
    }

    /** Test/integration hooks; production uses the no-op implementation. */
    public interface Hooks {
        Hooks NONE = new Hooks() {
        };

        default void beforeTargetReplace(Path target) {
        }

        default void afterTargetReplaceBeforeJournal(Path target) {
        }

        default void beforeReceiptWrite(Path receipt) {
        }
    }

    private final EllieGPSMigrationDocumentCodec documentCodec;
    private final EllieGPSMigrationReceiptCodec receiptCodec;
    private final EllieGPSMigrationAtomicFiles.Writer writer;
    private final Clock clock;
    private final Hooks hooks;
    private volatile boolean lastAttemptSourceKnown;
    private volatile boolean lastAttemptSourcePresent;
    private volatile String lastAttemptSourceHash;

    public EllieGPSMigrationService() {
        this(EllieGPSMigrationAtomicFiles.productionWriter(), System::currentTimeMillis, Hooks.NONE);
    }

    public EllieGPSMigrationService(EllieGPSMigrationAtomicFiles.Writer writer) {
        this(writer, System::currentTimeMillis, Hooks.NONE);
    }

    public EllieGPSMigrationService(
            EllieGPSMigrationAtomicFiles.Writer writer,
            Clock clock,
            Hooks hooks) {
        this.documentCodec = new EllieGPSMigrationDocumentCodec();
        this.receiptCodec = new EllieGPSMigrationReceiptCodec();
        this.writer = Objects.requireNonNull(writer, "writer");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.hooks = hooks == null ? Hooks.NONE : hooks;
    }

    /** Executes migration for one world root; no process-wide once flag is used. */
    public EllieGPSMigrationResult migrate(Path worldRoot) {
        Path root = normalize(worldRoot);
        Path source = Player2NpcPersistencePaths.ellieGpsWaypointsFile(root);
        Path receiptPath = Player2NpcPersistencePaths.ellieGpsMigrationReceiptFile(root);
        Path workspace = Player2NpcPersistencePaths.ellieGpsMigrationWorkspaceDir(root);
        try {
            Optional<EllieGPSMigrationReceipt> receipt = receiptCodec.read(receiptPath);
            if (receipt.isPresent()) {
                lastAttemptSourceKnown = true;
                lastAttemptSourcePresent = receipt.get().sourceStatus()
                        == EllieGPSMigrationReceipt.SourceStatus.PRESENT;
                lastAttemptSourceHash = receipt.get().sourceHash();
                cleanupAfterReceipt(root, workspace);
                EllieGPSMigrationReceipt value = receipt.get();
                return EllieGPSMigrationResult.receiptPresent(
                        value.sourceWaypointCount(), value.targetCount(),
                        value.addedRecordCount(), value.existingRecordCount());
            }

            EllieGPSMigrationJournal journal;
            if (!EllieGPSMigrationPathPolicy.isSafePath(workspace, root)) {
                return EllieGPSMigrationResult.failed(
                        EllieGPSMigrationResult.FailureReason.PATH_UNSAFE, 0, 0, 0, 0);
            }
            try {
                journal = readJournal(workspace);
            } catch (JournalReadFailure failure) {
                return EllieGPSMigrationResult.failed(
                        EllieGPSMigrationResult.FailureReason.JOURNAL_UNAVAILABLE, 0, 0, 0, 0);
            }
            if (journal != null) {
                byte[] currentSourceBytes = readSourceBytes(source);
                boolean sourceSame = sameSource(journal, currentSourceBytes);
                if (!sourceSame) {
                    EllieGPSMigrationResult rollback = rollbackChangedSource(root, workspace, journal);
                    if (rollback != null) {
                        return rollback;
                    }
                    try {
                        cleanupWorkspace(root, workspace);
                    } catch (IOException cleanupFailure) {
                        return EllieGPSMigrationResult.failed(
                                EllieGPSMigrationResult.FailureReason.ROLLBACK_UNAVAILABLE,
                                journal.sourceWaypointCount(), journal.targetCount(),
                                added(journal), existing(journal));
                    }
                    journal = null;
                } else {
                    EllieGPSMigrationDocument sourceDocument;
                    try {
                        sourceDocument = currentSourceBytes == null
                                ? EllieGPSMigrationDocument.absent()
                                : documentCodec.decode(currentSourceBytes);
                    } catch (EllieGPSMigrationDocumentCodec.CodecException invalidSource) {
                        return sourceFailure(invalidSource, journal.sourceWaypointCount(), journal.targetCount());
                    }
                    rememberSource(sourceDocument);
                    List<EllieGPSMigrationPathPolicy.Identity> identities =
                            EllieGPSMigrationPathPolicy.enumerate(root);
                    if (identities.size() != journal.targetCount()
                            || !EllieGPSMigrationPathPolicy.scopeDigest(identities).equals(journal.scopeDigest())) {
                        return EllieGPSMigrationResult.failed(
                                EllieGPSMigrationResult.FailureReason.IDENTITIES_CHANGED,
                                sourceDocument.waypointCount(), journal.targetCount(), 0, 0);
                    }
                    return executeAttempt(root, source, receiptPath, workspace,
                            sourceDocument, identities, journal, false);
                }
            }
            return executeNewAttempt(root, source, receiptPath, workspace);
        } catch (SourceReadFailure failure) {
            return EllieGPSMigrationResult.failed(
                    EllieGPSMigrationResult.FailureReason.SOURCE_UNAVAILABLE, 0, 0, 0, 0);
        } catch (RuntimeException unexpected) {
            // Deliberately bounded: no exception text reaches a result or any model-facing caller.
            return EllieGPSMigrationResult.failed(
                    EllieGPSMigrationResult.FailureReason.INTERNAL_MIGRATION_FAILURE, 0, 0, 0, 0);
        }
    }

    public EllieGPSMigrationResult run(Path worldRoot) {
        return migrate(worldRoot);
    }

    public EllieGPSMigrationResult migrateWorld(Path worldRoot) {
        return migrate(worldRoot);
    }

    public Optional<EllieGPSMigrationReceipt> readReceipt(Path worldRoot) {
        return receiptCodec.read(Player2NpcPersistencePaths.ellieGpsMigrationReceiptFile(normalize(worldRoot)));
    }

    /** Runs migration and returns the strict retained global source for startup installation. */
    public EllieGPSMigrationPreparation prepare(Path worldRoot) {
        Path root = normalize(worldRoot);
        lastAttemptSourceKnown = false;
        EllieGPSMigrationResult result = migrate(root);
        RetainedCapture capture = captureSource(root);
        boolean unchanged = !lastAttemptSourceKnown
                || (lastAttemptSourcePresent == capture.present()
                && Objects.equals(lastAttemptSourceHash, capture.hash()));
        if (!capture.valid() || !unchanged) {
            return new EllieGPSMigrationPreparation(
                    root, result, EllieGPSMigrationDocument.absent(), null, false);
        }
        return new EllieGPSMigrationPreparation(
                root, result, capture.document(), capture.hash(), true);
    }

    private EllieGPSMigrationResult executeNewAttempt(
            Path root,
            Path source,
            Path receiptPath,
            Path workspace) {
        byte[] sourceBytes;
        try {
            sourceBytes = readSourceBytes(source);
        } catch (SourceReadFailure failure) {
            return EllieGPSMigrationResult.failed(
                    EllieGPSMigrationResult.FailureReason.SOURCE_UNAVAILABLE, 0, 0, 0, 0);
        }
        EllieGPSMigrationDocument sourceDocument;
        try {
            sourceDocument = sourceBytes == null
                    ? EllieGPSMigrationDocument.absent()
                    : documentCodec.decode(sourceBytes);
        } catch (EllieGPSMigrationDocumentCodec.CodecException invalidSource) {
            return sourceFailure(invalidSource, 0, 0);
        }
        rememberSource(sourceDocument);
        List<EllieGPSMigrationPathPolicy.Identity> identities =
                EllieGPSMigrationPathPolicy.enumerate(root);
        EllieGPSMigrationJournal initial;
        try {
            initial = new EllieGPSMigrationJournal(
                    UUID.randomUUID(),
                    sourceDocument.sourcePresent(),
                    sourceDocument.sourceHash(),
                    sourceDocument.waypointCount(),
                    EllieGPSMigrationPathPolicy.scopeDigest(identities),
                    identities.size(),
                    List.of());
            writeJournal(root, workspace, initial);
        } catch (IOException | RuntimeException failure) {
            return EllieGPSMigrationResult.failed(
                    EllieGPSMigrationResult.FailureReason.JOURNAL_UNAVAILABLE,
                    sourceDocument.waypointCount(), identities.size(), 0, 0);
        }
        return executeAttempt(root, source, receiptPath, workspace,
                sourceDocument, identities, initial, true);
    }

    private EllieGPSMigrationResult executeAttempt(
            Path root,
            Path source,
            Path receiptPath,
            Path workspace,
            EllieGPSMigrationDocument sourceDocument,
            List<EllieGPSMigrationPathPolicy.Identity> identities,
            EllieGPSMigrationJournal initial,
            boolean freshAttempt) {
        EllieGPSMigrationJournal journal = initial;
        Map<String, EllieGPSMigrationJournal.Entry> entries = new HashMap<>();
        for (EllieGPSMigrationJournal.Entry entry : journal.entries()) {
            entries.put(entry.canonicalScope(), entry);
        }
        try {
            // A missing source has no records to fan out.  The identity snapshot still commits a receipt.
            if (sourceDocument.sourcePresent()) {
                for (EllieGPSMigrationPathPolicy.Identity identity : identities) {
                    EllieGPSMigrationJournal.Entry previous = entries.get(identity.canonicalScope());
                    ProcessedTarget processed = processTarget(
                            root, source, workspace, sourceDocument, identity, previous, journal,
                            !freshAttempt);
                    journal = processed.journal();
                    entries.put(identity.canonicalScope(), processed.entry());
                }
            }

            if (!sourceUnchanged(source, sourceDocument)) {
                return EllieGPSMigrationResult.failed(
                        EllieGPSMigrationResult.FailureReason.SOURCE_CHANGED,
                        sourceDocument.waypointCount(), identities.size(),
                        added(journal), existing(journal));
            }

            EllieGPSMigrationReceipt receipt = new EllieGPSMigrationReceipt(
                    EllieGPSMigrationReceipt.MIGRATION_ID,
                    EllieGPSMigrationReceipt.FORMAT_VERSION,
                    true,
                    Math.max(0L, clock.nowEpochMillis()),
                    sourceDocument.sourcePresent()
                            ? EllieGPSMigrationReceipt.SourceStatus.PRESENT
                            : EllieGPSMigrationReceipt.SourceStatus.ABSENT,
                    sourceDocument.sourceHash(),
                    sourceDocument.waypointCount(),
                    identities.size(),
                    EllieGPSMigrationPathPolicy.scopeDigest(identities),
                    added(journal),
                    existing(journal),
                    EllieGPSMigrationReceipt.IMPLEMENTATION_SCHEMA_VERSION);
            if (!EllieGPSMigrationPathPolicy.isSafePath(receiptPath, root)) {
                throw new TargetFailure(EllieGPSMigrationResult.FailureReason.PATH_UNSAFE);
            }
            hooks.beforeReceiptWrite(receiptPath);
            receiptCodec.write(receiptPath, receipt, writer);
            cleanupAfterReceipt(root, workspace);
            return EllieGPSMigrationResult.completed(
                    sourceDocument.waypointCount(), identities.size(), added(journal), existing(journal));
        } catch (TargetFailure failure) {
            return EllieGPSMigrationResult.failed(failure.reason,
                    sourceDocument.waypointCount(), identities.size(), added(journal), existing(journal));
        } catch (IOException failure) {
            return EllieGPSMigrationResult.failed(
                    EllieGPSMigrationResult.FailureReason.ATOMIC_WRITE_FAILED,
                    sourceDocument.waypointCount(), identities.size(), added(journal), existing(journal));
        } catch (RuntimeException failure) {
            return EllieGPSMigrationResult.failed(
                    EllieGPSMigrationResult.FailureReason.INTERNAL_MIGRATION_FAILURE,
                    sourceDocument.waypointCount(), identities.size(), added(journal), existing(journal));
        }
    }

    private ProcessedTarget processTarget(
            Path root,
            Path source,
            Path workspace,
            EllieGPSMigrationDocument sourceDocument,
            EllieGPSMigrationPathPolicy.Identity identity,
            EllieGPSMigrationJournal.Entry previous,
            EllieGPSMigrationJournal journal,
            boolean adoptIndependentBaseline) throws IOException, TargetFailure {
        Path target = identity.location().authoritativeFile();
        if (target.toAbsolutePath().normalize().equals(source.toAbsolutePath().normalize())) {
            throw new TargetFailure(EllieGPSMigrationResult.FailureReason.PATH_UNSAFE);
        }
        if (!EllieGPSMigrationPathPolicy.isSafePath(target, root)
                || !EllieGPSMigrationPathPolicy.isRealDirectory(identity.characterDirectory(),
                Player2NpcPersistencePaths.persistentDataRoot(root))) {
            throw new TargetFailure(EllieGPSMigrationResult.FailureReason.PATH_UNSAFE);
        }
        boolean present = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
        if (present && (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(target))) {
            throw new TargetFailure(EllieGPSMigrationResult.FailureReason.TARGET_UNAVAILABLE);
        }
        byte[] baselineBytes = present ? Files.readAllBytes(target) : null;
        String currentHash = baselineBytes == null ? null : EllieGPSMigrationDocument.sha256(baselineBytes);

        boolean adoptBaseline = false;
        if (previous != null) {
            boolean matchesPlanned = present && previous.plannedOutputHash().equals(currentHash);
            boolean matchesBaseline = previous.originalState() == EllieGPSMigrationJournal.OriginalState.ABSENT
                    ? !present
                    : present && previous.baselineHash().equals(currentHash);
            if (matchesPlanned) {
                if (previous.status() != EllieGPSMigrationJournal.Status.COMMITTED) {
                    EllieGPSMigrationJournal.Entry committed = previous.withStatus(
                            EllieGPSMigrationJournal.Status.COMMITTED);
                    journal = replaceEntry(journal, committed);
                    writeJournal(root, workspace, journal);
                    previous = committed;
                }
                return new ProcessedTarget(journal, previous);
            }
            if (!matchesBaseline) {
                if (!adoptIndependentBaseline || !present) {
                    throw new TargetFailure(EllieGPSMigrationResult.FailureReason.PARTIAL_TARGET_CHANGED);
                }
                // A valid independently edited target is the new proven baseline on a same-source
                // retry.  Its exact bytes are backed up below before any replacement is attempted.
                adoptBaseline = true;
            }
        }

        EllieGPSMigrationDocument targetDocument = null;
        if (present) {
            try {
                targetDocument = documentCodec.decode(baselineBytes);
            } catch (EllieGPSMigrationDocumentCodec.CodecException invalidTarget) {
                throw new TargetFailure(EllieGPSMigrationResult.FailureReason.TARGET_SCHEMA_INVALID);
            }
            if (targetDocument.schemaVersion() != sourceDocument.schemaVersion()) {
                throw new TargetFailure(EllieGPSMigrationResult.FailureReason.SCHEMA_MISMATCH);
            }
        }

        EllieGPSMigrationJournal.Entry entry = previous;
        if (adoptBaseline) {
            String scopeHash = EllieGPSMigrationDocument.sha256(
                    EllieGPSMigrationAtomicFiles.utf8(identity.canonicalScope()));
            String backup = "originals/" + scopeHash + ".json";
            Path backupPath = workspace.resolve(backup).normalize();
            if (!EllieGPSMigrationPathPolicy.isSafePath(backupPath, root)) {
                throw new TargetFailure(EllieGPSMigrationResult.FailureReason.PATH_UNSAFE);
            }
            writer.write(backupPath, baselineBytes);
            entry = new EllieGPSMigrationJournal.Entry(
                    identity.canonicalScope(), identity.ownerUuid(), identity.characterId().value(),
                    EllieGPSMigrationJournal.OriginalState.PRESENT, currentHash, backup,
                    EllieGPSMigrationDocument.sha256(new byte[]{0}),
                    EllieGPSMigrationJournal.Status.PREPARED, 0, 0);
            previous = entry;
            journal = replaceEntry(journal, entry);
            writeJournal(root, workspace, journal);
        }
        if (entry == null) {
            EllieGPSMigrationJournal.OriginalState state = present
                    ? EllieGPSMigrationJournal.OriginalState.PRESENT
                    : EllieGPSMigrationJournal.OriginalState.ABSENT;
            String backup = null;
            if (present) {
                String scopeHash = EllieGPSMigrationDocument.sha256(
                        EllieGPSMigrationAtomicFiles.utf8(identity.canonicalScope()));
                backup = "originals/" + scopeHash + ".json";
                Path backupPath = workspace.resolve(backup).normalize();
                if (!EllieGPSMigrationPathPolicy.isSafePath(backupPath, root)) {
                    throw new TargetFailure(EllieGPSMigrationResult.FailureReason.PATH_UNSAFE);
                }
                writer.write(backupPath, baselineBytes);
            }
            entry = new EllieGPSMigrationJournal.Entry(
                    identity.canonicalScope(), identity.ownerUuid(), identity.characterId().value(),
                    state, currentHash, backup, EllieGPSMigrationDocument.sha256(new byte[]{0}),
                    EllieGPSMigrationJournal.Status.PREPARED, 0, 0);
        }

        byte[] output;
        int added;
        int existing;
        if (targetDocument == null) {
            output = sourceDocument.sourceBytes();
            added = sourceDocument.waypointCount();
            existing = 0;
        } else {
            JsonObject merged = sourceDocument.mergeTargetWins(targetDocument);
            output = documentCodec.encode(merged);
            added = countMissing(sourceDocument, targetDocument);
            existing = targetDocument.waypointCount();
        }
        String plannedHash = EllieGPSMigrationDocument.sha256(output);
        entry = new EllieGPSMigrationJournal.Entry(
                identity.canonicalScope(), identity.ownerUuid(), identity.characterId().value(),
                entry.originalState(), entry.baselineHash(), entry.originalBackup(), plannedHash,
                EllieGPSMigrationJournal.Status.PREPARED, added, existing);
        journal = replaceEntry(journal, entry);
        writeJournal(root, workspace, journal);

        boolean outputAlreadyPresent = present && plannedHash.equals(currentHash);
        if (!outputAlreadyPresent) {
            try {
                hooks.beforeTargetReplace(target);
                writer.write(target, output);
                hooks.afterTargetReplaceBeforeJournal(target);
            } catch (IOException failure) {
                throw new TargetFailure(EllieGPSMigrationResult.FailureReason.ATOMIC_WRITE_FAILED);
            }
        }
        entry = entry.withStatus(EllieGPSMigrationJournal.Status.COMMITTED);
        journal = replaceEntry(journal, entry);
        writeJournal(root, workspace, journal);
        return new ProcessedTarget(journal, entry);
    }

    private EllieGPSMigrationResult rollbackChangedSource(
            Path root,
            Path workspace,
            EllieGPSMigrationJournal journal) {
        ArrayList<RollbackItem> owned = new ArrayList<>();
        try {
            for (EllieGPSMigrationJournal.Entry entry : journal.entries()) {
                EllieGPSMigrationPathPolicy.Identity identity = resolveIdentity(root, entry);
                if (identity == null) {
                    return EllieGPSMigrationResult.failed(
                            EllieGPSMigrationResult.FailureReason.PATH_UNSAFE,
                            journal.sourceWaypointCount(), journal.targetCount(), added(journal), existing(journal));
                }
                Path target = identity.location().authoritativeFile();
                if (!EllieGPSMigrationPathPolicy.isSafePath(target, root)) {
                    return EllieGPSMigrationResult.failed(
                            EllieGPSMigrationResult.FailureReason.PATH_UNSAFE,
                            journal.sourceWaypointCount(), journal.targetCount(), added(journal), existing(journal));
                }
                boolean present = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
                if (present && (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                        || Files.isSymbolicLink(target))) {
                    return EllieGPSMigrationResult.failed(
                            EllieGPSMigrationResult.FailureReason.PARTIAL_TARGET_CHANGED,
                            journal.sourceWaypointCount(), journal.targetCount(), added(journal), existing(journal));
                }
                String currentHash = present
                        ? EllieGPSMigrationDocument.sha256(Files.readAllBytes(target)) : null;
                boolean planned = present && entry.plannedOutputHash().equals(currentHash);
                boolean baseline = entry.originalState() == EllieGPSMigrationJournal.OriginalState.ABSENT
                        ? !present : present && entry.baselineHash().equals(currentHash);
                if (!planned && !baseline) {
                    return EllieGPSMigrationResult.failed(
                            EllieGPSMigrationResult.FailureReason.PARTIAL_TARGET_CHANGED,
                            journal.sourceWaypointCount(), journal.targetCount(), added(journal), existing(journal));
                }
                if (planned) {
                    owned.add(new RollbackItem(identity, entry));
                }
            }
            for (RollbackItem item : owned) {
                Path target = item.identity().location().authoritativeFile();
                if (item.entry().originalState() == EllieGPSMigrationJournal.OriginalState.ABSENT) {
                    if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                        Files.delete(target);
                    }
                } else {
                    Path backup = workspace.resolve(item.entry().originalBackup()).normalize();
                    if (!EllieGPSMigrationPathPolicy.isSafePath(backup, root)
                            || !Files.isRegularFile(backup, LinkOption.NOFOLLOW_LINKS)) {
                        return EllieGPSMigrationResult.failed(
                                EllieGPSMigrationResult.FailureReason.ROLLBACK_UNAVAILABLE,
                                journal.sourceWaypointCount(), journal.targetCount(), added(journal), existing(journal));
                    }
                    writer.write(target, Files.readAllBytes(backup));
                }
            }
            return null;
        } catch (IOException | RuntimeException failure) {
            return EllieGPSMigrationResult.failed(
                    EllieGPSMigrationResult.FailureReason.ROLLBACK_UNAVAILABLE,
                    journal.sourceWaypointCount(), journal.targetCount(), added(journal), existing(journal));
        }
    }

    private EllieGPSMigrationPathPolicy.Identity resolveIdentity(
            Path root, EllieGPSMigrationJournal.Entry entry) {
        try {
            CompanionCharacterId character = CompanionCharacterId.of(entry.characterId());
            if (!EllieGPSMigrationPathPolicy.canonicalScope(entry.ownerUuid(), character)
                    .equals(entry.canonicalScope())) {
                return null;
            }
            Path characterDirectory = Player2NpcPersistencePaths.characterDirectory(
                    root, entry.ownerUuid(), character);
            if (!EllieGPSMigrationPathPolicy.isRealDirectory(
                    characterDirectory, Player2NpcPersistencePaths.persistentDataRoot(root))) {
                return null;
            }
            EllieGPSStorageScope scope = EllieGPSStorageScope.scoped(entry.ownerUuid(), character);
            EllieGPSStorageLocation location =
                    Player2NpcPersistencePaths.ellieGpsStorageLocation(root, scope);
            return new EllieGPSMigrationPathPolicy.Identity(
                    entry.ownerUuid(), character, characterDirectory, location);
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private EllieGPSMigrationJournal readJournal(Path workspace) throws JournalReadFailure {
        Path attempt = workspace.resolve("attempt.json").normalize();
        if (!Files.exists(attempt, LinkOption.NOFOLLOW_LINKS)) return null;
        try {
            return EllieGPSMigrationJournal.parse(Files.readAllBytes(attempt));
        } catch (IOException | RuntimeException invalid) {
            throw new JournalReadFailure();
        }
    }

    private void writeJournal(Path root, Path workspace, EllieGPSMigrationJournal journal) throws IOException {
        Path persistenceRoot = Player2NpcPersistencePaths.persistentDataRoot(root);
        if (!EllieGPSMigrationPathPolicy.isSafePath(workspace, root)
                || !EllieGPSMigrationPathPolicy.isSafePath(workspace.resolve("attempt.json"), root)) {
            throw new IOException("JOURNAL_PATH_UNSAFE");
        }
        Files.createDirectories(workspace);
        writer.write(workspace.resolve("attempt.json"), journal.toBytes());
    }

    private void cleanupAfterReceipt(Path root, Path workspace) {
        try {
            cleanupWorkspace(root, workspace);
        } catch (IOException ignored) {
            // Receipt remains authoritative; a later startup may clean this migration-owned workspace.
        }
    }

    private void cleanupWorkspace(Path root, Path workspace) throws IOException {
        if (!EllieGPSMigrationPathPolicy.isSafePath(workspace, root)) {
            throw new IOException("WORKSPACE_PATH_UNSAFE");
        }
        EllieGPSMigrationAtomicFiles.deleteTree(workspace);
    }

    private boolean sourceUnchanged(Path source, EllieGPSMigrationDocument document) {
        try {
            if (!document.sourcePresent()) {
                return !Files.exists(source, LinkOption.NOFOLLOW_LINKS);
            }
            if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) return false;
            return document.sourceHash().equals(EllieGPSMigrationDocument.sha256(Files.readAllBytes(source)));
        } catch (IOException | RuntimeException failure) {
            return false;
        }
    }

    private byte[] readSourceBytes(Path source) throws SourceReadFailure {
        try {
            if (!Files.exists(source, LinkOption.NOFOLLOW_LINKS)) return null;
            if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)
                    || Files.isSymbolicLink(source)) throw new SourceReadFailure();
            return Files.readAllBytes(source);
        } catch (IOException failure) {
            throw new SourceReadFailure();
        }
    }

    private RetainedCapture captureSource(Path root) {
        Path source = Player2NpcPersistencePaths.ellieGpsWaypointsFile(root);
        try {
            if (!Files.exists(source, LinkOption.NOFOLLOW_LINKS)) {
                return new RetainedCapture(true, false, EllieGPSMigrationDocument.absent(), null);
            }
            if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)
                    || Files.isSymbolicLink(source)) {
                return new RetainedCapture(false, true, EllieGPSMigrationDocument.absent(), null);
            }
            byte[] bytes = Files.readAllBytes(source);
            EllieGPSMigrationDocument document = documentCodec.decode(bytes);
            return new RetainedCapture(true, true, document, document.sourceHash());
        } catch (IOException | EllieGPSMigrationDocumentCodec.CodecException | RuntimeException invalid) {
            return new RetainedCapture(false, true, EllieGPSMigrationDocument.absent(), null);
        }
    }

    private void rememberSource(EllieGPSMigrationDocument document) {
        lastAttemptSourceKnown = true;
        lastAttemptSourcePresent = document.sourcePresent();
        lastAttemptSourceHash = document.sourceHash();
    }

    private static boolean sameSource(EllieGPSMigrationJournal journal, byte[] bytes) {
        if (journal.sourcePresent() != (bytes != null)) return false;
        return !journal.sourcePresent() || journal.sourceHash().equals(EllieGPSMigrationDocument.sha256(bytes));
    }

    private static int countMissing(EllieGPSMigrationDocument source, EllieGPSMigrationDocument target) {
        int count = 0;
        for (String id : source.waypointIds()) {
            if (target.waypoint(id) == null) count++;
        }
        return count;
    }

    private static EllieGPSMigrationJournal replaceEntry(
            EllieGPSMigrationJournal journal,
            EllieGPSMigrationJournal.Entry replacement) {
        ArrayList<EllieGPSMigrationJournal.Entry> next = new ArrayList<>(journal.entries());
        boolean replaced = false;
        for (int i = 0; i < next.size(); i++) {
            if (next.get(i).canonicalScope().equals(replacement.canonicalScope())) {
                next.set(i, replacement);
                replaced = true;
                break;
            }
        }
        if (!replaced) next.add(replacement);
        return journal.withEntries(next);
    }

    private static int added(EllieGPSMigrationJournal journal) {
        int total = 0;
        for (EllieGPSMigrationJournal.Entry entry : journal.entries()) total += entry.addedRecordCount();
        return total;
    }

    private static int existing(EllieGPSMigrationJournal journal) {
        int total = 0;
        for (EllieGPSMigrationJournal.Entry entry : journal.entries()) total += entry.existingRecordCount();
        return total;
    }

    private static EllieGPSMigrationResult sourceFailure(
            EllieGPSMigrationDocumentCodec.CodecException failure,
            int sourceCount,
            int targetCount) {
        EllieGPSMigrationResult.FailureReason reason = switch (failure.reason()) {
            case UNSUPPORTED_SOURCE_SCHEMA -> EllieGPSMigrationResult.FailureReason.UNSUPPORTED_SOURCE_SCHEMA;
            case DUPLICATE_MEMBER, DUPLICATE_WAYPOINT_ID, MALFORMED_WAYPOINT,
                    INVALID_KNOWN_PAYLOAD, ROOT_NOT_OBJECT, MISSING_SCHEMA_VERSION,
                    MISSING_WAYPOINTS, INVALID_JSON, TOO_MANY_WAYPOINTS
                    -> EllieGPSMigrationResult.FailureReason.MALFORMED_SOURCE;
        };
        return EllieGPSMigrationResult.failed(reason, sourceCount, targetCount, 0, 0);
    }

    private static Path normalize(Path path) {
        return Objects.requireNonNull(path, "worldRoot").toAbsolutePath().normalize();
    }

    private record ProcessedTarget(EllieGPSMigrationJournal journal,
                                   EllieGPSMigrationJournal.Entry entry) {
    }

    private record RollbackItem(
            EllieGPSMigrationPathPolicy.Identity identity,
            EllieGPSMigrationJournal.Entry entry) {
    }

    private record RetainedCapture(
            boolean valid,
            boolean present,
            EllieGPSMigrationDocument document,
            String hash) {
    }

    private static final class SourceReadFailure extends Exception {
    }

    private static final class JournalReadFailure extends Exception {
    }

    private static final class TargetFailure extends Exception {
        private final EllieGPSMigrationResult.FailureReason reason;

        private TargetFailure(EllieGPSMigrationResult.FailureReason reason) {
            this.reason = reason;
        }
    }
}
