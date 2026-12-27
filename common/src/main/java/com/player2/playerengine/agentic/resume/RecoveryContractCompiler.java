package com.player2.playerengine.agentic.resume;

import com.player2.playerengine.agentic.AgenticPlan;
import com.player2.playerengine.agentic.AgenticSchemas;
import com.player2.playerengine.agentic.AgenticStepSpec;
import com.player2.playerengine.agentic.resume.StepRecoveryContractRegistry.Registration;
import com.player2.playerengine.agentic.resume.StepRecoveryContractRegistry.StepCompileContext;
import com.player2.playerengine.agentic.resume.StepRecoveryContractRegistry.StepContractDraft;
import com.player2.playerengine.agentic.resume.StepRecoveryContractRegistry.StepIdentity;
import com.player2.playerengine.agentic.resume.protocol.RecoveryProtocolRegistry;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Compiles an accepted wire plan into a server-authored, fail-closed durable snapshot. */
public final class RecoveryContractCompiler {

    private final StepRecoveryContractRegistry contracts;
    private final RecoveryProtocolRegistry protocols;

    public RecoveryContractCompiler(
            StepRecoveryContractRegistry contracts,
            RecoveryProtocolRegistry protocols
    ) {
        this.contracts = Objects.requireNonNull(contracts, "contracts");
        this.protocols = Objects.requireNonNull(protocols, "protocols");
    }

    /** This method never throws for malformed model-authored plan content. */
    public CompilationResult compile(AgenticPlan plan, CompilationRequest request) {
        Objects.requireNonNull(request, "request");
        List<Failure> failures = new ArrayList<>();
        if (plan == null) return CompilationResult.ineligible(Failure.plan(FailureCode.PLAN_MISSING, "plan_missing"));
        if (plan.schemaVersion() != AgenticSchemas.PLAN_SCHEMA_VERSION) {
            return CompilationResult.ineligible(Failure.plan(FailureCode.UNKNOWN_SCHEMA, "plan_schema"));
        }
        List<AgenticStepSpec> wireSteps = plan.steps();
        int effectiveCap = Math.min(request.acceptedPlanStepCap(), RecoverySchema.MAX_STEPS);
        if (wireSteps == null || wireSteps.isEmpty() || wireSteps.size() > effectiveCap) {
            return CompilationResult.ineligible(Failure.plan(FailureCode.BOUNDS, "step_count"));
        }

        List<StepIdentity> identities = new ArrayList<>(wireSteps.size());
        Set<String> seenIds = new HashSet<>();
        for (int i = 0; i < wireSteps.size(); i++) {
            AgenticStepSpec step = wireSteps.get(i);
            if (step == null) {
                failures.add(Failure.plan(FailureCode.INVALID_STEP, "null_step"));
                continue;
            }
            String stepId;
            String stepKind;
            try {
                stepId = RecoverySchema.requireStepId(step.id(), "stepId");
                stepKind = RecoverySchema.requireToken(step.kind(), "stepKind");
            } catch (RuntimeException rejected) {
                failures.add(Failure.plan(FailureCode.INVALID_STEP, "step_identity"));
                continue;
            }
            if (!seenIds.add(stepId)) {
                failures.add(Failure.at(FailureCode.DUPLICATE_STEP_ID, stepId, "duplicate_step"));
            }
            Registration registration = contracts.registration(stepKind);
            if (registration == null) {
                failures.add(Failure.at(FailureCode.UNKNOWN_STEP_CODEC, stepId, "step_codec"));
            }
            identities.add(new StepIdentity(stepId, stepKind, i));
        }
        if (!failures.isEmpty()) return CompilationResult.ineligible(failures);

        List<StepRecoveryContract> steps = new ArrayList<>(wireSteps.size());
        List<ResourceBinding> bindings = new ArrayList<>();
        for (int i = 0; i < wireSteps.size(); i++) {
            AgenticStepSpec wireStep = wireSteps.get(i);
            Registration registration = contracts.registration(wireStep.kind());
            StepCompileContext context = new StepCompileContext(
                    wireStep.id(), wireStep.kind(), i, registration.codecVersion(), identities);
            try {
                StepContractDraft draft = Objects.requireNonNull(
                        registration.factory().compile(wireStep, context), "contract draft");
                StepRecoveryContract contract = draft.contract();
                if (!contract.stepId().equals(wireStep.id())
                        || !contract.kind().equals(wireStep.kind())
                        || contract.order() != i
                        || contract.codecVersion() != registration.codecVersion()) {
                    failures.add(Failure.at(FailureCode.INVALID_FACTORY_OUTPUT, wireStep.id(), "contract_identity"));
                    continue;
                }
                steps.add(contract);
                bindings.addAll(draft.bindings());
                if (bindings.size() > RecoverySchema.MAX_BINDINGS) {
                    failures.add(Failure.plan(FailureCode.BOUNDS, "binding_count"));
                    break;
                }
            } catch (ArithmeticException overflow) {
                failures.add(Failure.at(FailureCode.ARITHMETIC_OVERFLOW, wireStep.id(), "factory_arithmetic"));
            } catch (RuntimeException rejected) {
                // Exception text is deliberately not retained; only a controlled reason token survives.
                failures.add(Failure.at(FailureCode.FACTORY_REJECTED, wireStep.id(), "contract_fields"));
            }
        }
        if (!failures.isEmpty()) return CompilationResult.ineligible(failures);

        List<RecoveryContractValidator.Issue> issues;
        try {
            issues = RecoveryContractValidator.validate(steps, bindings, protocols);
        } catch (ArithmeticException overflow) {
            return CompilationResult.ineligible(
                    Failure.plan(FailureCode.ARITHMETIC_OVERFLOW, "contract_arithmetic"));
        } catch (RuntimeException rejected) {
            return CompilationResult.ineligible(
                    Failure.plan(FailureCode.CONTRACT_INVALID, "contract_validation"));
        }
        if (!issues.isEmpty()) {
            for (RecoveryContractValidator.Issue issue : issues) {
                failures.add(new Failure(
                        FailureCode.CONTRACT_INVALID,
                        issue.location(),
                        issue.code().name().toLowerCase()));
            }
            return CompilationResult.ineligible(failures);
        }
        try {
            DurableChainSnapshot snapshot = DurableChainSnapshot.create(
                    request.operationId(),
                    request.executionId(),
                    request.completionReceiptId(),
                    steps,
                    bindings,
                    request.hardDeadlineEpochMs(),
                    request.originalActiveTickBudget());
            return CompilationResult.eligible(snapshot);
        } catch (ArithmeticException overflow) {
            return CompilationResult.ineligible(
                    Failure.plan(FailureCode.ARITHMETIC_OVERFLOW, "semantic_encoding"));
        } catch (RuntimeException rejected) {
            return CompilationResult.ineligible(
                    Failure.plan(FailureCode.CONTRACT_INVALID, "snapshot_fields"));
        }
    }

    public record CompilationRequest(
            UUID operationId,
            UUID executionId,
            UUID completionReceiptId,
            long hardDeadlineEpochMs,
            long originalActiveTickBudget,
            int acceptedPlanStepCap
    ) {
        public CompilationRequest {
            RecoveryIds.requireDistinct("compilation request", operationId, executionId, completionReceiptId);
            if (hardDeadlineEpochMs <= 0L) throw new IllegalArgumentException("deadline must be positive");
            if (originalActiveTickBudget < 1L
                    || originalActiveTickBudget > RecoverySchema.MAX_ACTIVE_TICK_BUDGET) {
                throw new IllegalArgumentException("active-tick budget out of bounds");
            }
            if (acceptedPlanStepCap < 1) throw new IllegalArgumentException("plan step cap must be positive");
        }

        public static CompilationRequest create(long hardDeadlineEpochMs, long activeTickBudget, int planStepCap) {
            return new CompilationRequest(
                    RecoveryIds.newOperationId(),
                    RecoveryIds.newExecutionId(),
                    RecoveryIds.newCompletionReceiptId(),
                    hardDeadlineEpochMs,
                    activeTickBudget,
                    planStepCap);
        }
    }

    public record CompilationResult(boolean eligible, DurableChainSnapshot snapshot, List<Failure> failures) {
        public CompilationResult {
            failures = List.copyOf(Objects.requireNonNull(failures, "failures"));
            if (eligible != (snapshot != null) || (eligible && !failures.isEmpty())) {
                throw new IllegalArgumentException("inconsistent compilation result");
            }
        }
        static CompilationResult eligible(DurableChainSnapshot snapshot) {
            return new CompilationResult(true, Objects.requireNonNull(snapshot, "snapshot"), List.of());
        }
        static CompilationResult ineligible(Failure failure) {
            return ineligible(List.of(failure));
        }
        static CompilationResult ineligible(List<Failure> failures) {
            return new CompilationResult(false, null, failures);
        }
    }

    public record Failure(FailureCode code, String location, String detailToken) {
        public Failure {
            Objects.requireNonNull(code, "code");
            location = RecoverySchema.requireToken(location, "failure.location");
            detailToken = RecoverySchema.requireToken(detailToken, "failure.detailToken");
        }
        static Failure plan(FailureCode code, String detail) { return new Failure(code, "plan", detail); }
        static Failure at(FailureCode code, String location, String detail) {
            return new Failure(code, location, detail);
        }
    }

    public enum FailureCode {
        PLAN_MISSING,
        UNKNOWN_SCHEMA,
        BOUNDS,
        INVALID_STEP,
        DUPLICATE_STEP_ID,
        UNKNOWN_STEP_CODEC,
        FACTORY_REJECTED,
        INVALID_FACTORY_OUTPUT,
        ARITHMETIC_OVERFLOW,
        CONTRACT_INVALID
    }
}
