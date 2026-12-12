package com.tianmu.agent.preparation;

import com.tianmu.agent.core.PreparationTypes.*;
import com.tianmu.agent.core.TaskTypes.Specification;
import com.tianmu.agent.query.VideoSearchPort;
import com.tianmu.agent.runtime.control.CallControl;
import java.util.List;

/** Independent intent and clarification/condition candidates, plus optional emotion. */
public interface PreparationModelPort {
    default String revision(){return "preparation-v1";}
    default String revision(String projection){return revision();}
    default String revision(String projection, boolean aiFirst) { return revision(projection); }
    default PreparationPlan plan(Input input, List<VideoSearchPort.Candidate> candidates, CallControl control) {
        throw new com.tianmu.agent.core.AgentException("MODEL_UNAVAILABLE", "Unified preparation is not configured");
    }
    Intent intent(Input input, CallControl control);
    default IntentRecognition recognizeIntent(Input input, CallControl control) {
        return new IntentRecognition(intent(input,control),null,java.util.List.of(),input.intentCandidates());
    }
    Understanding understand(Input input, CallControl control);
    /** Independent clarification recognition; older adapters retain their structured condition contract. */
    default Understanding clarification(Input input, CallControl control) { return understand(input, control); }
    default Understanding clarification(Input input, Specification taskCandidate, boolean requiresClarification, CallControl control) {
        return clarification(input, control);
    }
    /** Suggest owned-video ids only from the host-provided candidate list; the host re-authorizes. */
    default List<Long> matchOwnedVideos(Input input, List<VideoSearchPort.Candidate> candidates, CallControl control) {
        return List.of();
    }
    Emotion emotion(Input input, CallControl control);
}
