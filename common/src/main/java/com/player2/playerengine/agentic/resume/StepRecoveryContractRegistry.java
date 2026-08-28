package com.player2.playerengine.agentic.resume;

import com.player2.playerengine.agentic.AgenticStepSpec;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Closed server-owned mapping from accepted step kinds to typed recovery contract factories. */
public final class StepRecoveryContractRegistry {

    private static final String SEMANTIC_ID_DOMAIN = "playerengine:recovery_contract_member";
    private final Map<String, Registration> registrations;

    private StepRecoveryContractRegistry(Map<String, Registration> registrations) {
        this.registrations = Collections.unmodifiableMap(new LinkedHashMap<>(registrations));
    }

    public static Builder builder() { return new Builder(); }

    public Registration registration(String stepKind) {
        return registrations.get(stepKind);
    }

    public List<String> registeredKinds() {
        return List.copyOf(registrations.keySet());
    }

    public record Registration(String stepKind, int codecVersion, StepContractFactory factory) {
        public Registration {
            stepKind = RecoverySchema.requireToken(stepKind, "stepKind");
            if (codecVersion < 1) throw new IllegalArgumentException("step codec version invalid");
            Objects.requireNonNull(factory, "factory");
        }
    }

    @FunctionalInterface
    public interface StepContractFactory {
        StepContractDraft compile(AgenticStepSpec step, StepCompileContext context);
    }

    public record StepContractDraft(StepRecoveryContract contract, List<ResourceBinding> bindings) {
        public StepContractDraft {
            Objects.requireNonNull(contract, "contract");
            bindings = List.copyOf(Objects.requireNonNull(bindings, "bindings"));
        }
    }

    public record StepIdentity(String stepId, String stepKind, int order) {
        public StepIdentity {
            stepId = RecoverySchema.requireStepId(stepId, "stepId");
            stepKind = RecoverySchema.requireToken(stepKind, "stepKind");
            if (order < 0 || order >= RecoverySchema.MAX_STEPS) throw new IllegalArgumentException("order invalid");
        }
    }

    public record StepCompileContext(
            String stepId,
            String stepKind,
            int order,
            int codecVersion,
            List<StepIdentity> planSteps
    ) {
        public StepCompileContext {
            stepId = RecoverySchema.requireStepId(stepId, "stepId");
            stepKind = RecoverySchema.requireToken(stepKind, "stepKind");
            if (order < 0 || order >= RecoverySchema.MAX_STEPS) throw new IllegalArgumentException("order invalid");
            if (codecVersion < 1) throw new IllegalArgumentException("codecVersion invalid");
            planSteps = List.copyOf(Objects.requireNonNull(planSteps, "planSteps"));
        }

        public UUID claimId(String semanticLabel) { return semanticId("claim", semanticLabel); }
        public UUID effectId(String semanticLabel) { return semanticId("effect", semanticLabel); }
        public UUID worldEffectId(String semanticLabel) { return semanticId("world_effect", semanticLabel); }
        public UUID batchGroupId(String semanticLabel) { return semanticId("batch_group", semanticLabel); }
        public UUID bindingId(String semanticLabel) { return semanticId("binding", semanticLabel); }

        public UUID semanticId(String memberKind, String semanticLabel) {
            RecoverySchema.requireToken(memberKind, "memberKind");
            RecoverySchema.requireToken(semanticLabel, "semanticLabel");
            return RecoveryIds.semanticId(SEMANTIC_ID_DOMAIN, stepId, stepKind, memberKind, semanticLabel);
        }
    }

    public static final class Builder {
        private final Map<String, Registration> registrations = new LinkedHashMap<>();
        private boolean frozen;

        public Builder register(String stepKind, int codecVersion, StepContractFactory factory) {
            if (frozen) throw new IllegalStateException("step recovery registry is frozen");
            Registration registration = new Registration(stepKind, codecVersion, factory);
            if (registrations.putIfAbsent(stepKind, registration) != null) {
                throw new IllegalArgumentException("duplicate step recovery registration");
            }
            return this;
        }

        public StepRecoveryContractRegistry freeze() {
            if (frozen) throw new IllegalStateException("step recovery registry already frozen");
            frozen = true;
            List<Map.Entry<String, Registration>> sorted = new ArrayList<>(registrations.entrySet());
            sorted.sort(Map.Entry.comparingByKey());
            Map<String, Registration> canonical = new LinkedHashMap<>();
            for (Map.Entry<String, Registration> entry : sorted) canonical.put(entry.getKey(), entry.getValue());
            return new StepRecoveryContractRegistry(canonical);
        }
    }
}
