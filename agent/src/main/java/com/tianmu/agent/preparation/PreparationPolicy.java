package com.tianmu.agent.preparation;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("agent.preparation")
public record PreparationPolicy(@DefaultValue("300ms") Duration faqTimeout,
                                @DefaultValue("8s") Duration understandingTimeout,
                                @DefaultValue("8s") Duration emotionTimeout,
                                @DefaultValue("8s") Duration intentTimeout,
                                @DefaultValue("false") boolean deterministicRouting,
                                @DefaultValue("false") boolean emotionEnabled,
                                @DefaultValue("true") boolean reportRuleRouting,
                                @DefaultValue("AI_FIRST") Mode mode,
                                @DefaultValue("true") boolean reportExecutionAcceleration) {
    public enum Mode { AI_FIRST, LEGACY_RULES, RULE_ONLY }

    public boolean aiFirst() { return mode == Mode.AI_FIRST && !deterministicRouting; }

    public PreparationPolicy(Duration faq, Duration understanding, Duration emotion, Duration intent,
                             boolean deterministicRouting, boolean emotionEnabled, boolean reportRuleRouting) {
        this(faq, understanding, emotion, intent, deterministicRouting, emotionEnabled, reportRuleRouting,
                Mode.LEGACY_RULES, reportRuleRouting);
    }
    public PreparationPolicy(Duration faq, Duration understanding, Duration emotion, Duration intent,
                             boolean deterministicRouting, boolean emotionEnabled) {
        this(faq, understanding, emotion, intent, deterministicRouting, emotionEnabled, false);
    }
    /** Retains the model-first behavior of explicitly constructed legacy pipelines. */
    public PreparationPolicy(Duration faq, Duration understanding, Duration emotion, Duration intent) { this(faq, understanding, emotion, intent, false, true); }
    public PreparationPolicy(Duration faq, Duration understanding, Duration emotion) { this(faq, understanding, emotion, understanding); }
    public PreparationPolicy(Duration faq, Duration understanding) { this(faq, understanding, understanding); }
    @org.springframework.boot.context.properties.bind.ConstructorBinding
    public PreparationPolicy {
        java.util.Objects.requireNonNull(mode);
        deterministicRouting = deterministicRouting || mode == Mode.RULE_ONLY;
        for (Duration value : new Duration[]{faqTimeout, understandingTimeout, emotionTimeout, intentTimeout})
            if (value == null || value.toMillis() < 1 || value.compareTo(Duration.ofSeconds(30)) > 0)
                throw new IllegalArgumentException("Preparation timeout must be 1ms..30s");
    }
}
