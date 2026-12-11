package com.tianmu.agent.runtime.spi;

import com.tianmu.agent.core.ReportTaskState;
import com.tianmu.agent.core.ExecutionPolicySnapshot;
import com.tianmu.agent.core.AgentTypes.*;
import com.tianmu.agent.core.TaskTypes.PreparedTask;
import java.util.*;

/** Read-only task-owned execution hints; cannot grant access or mutate the execution ledger. */
public interface TaskExecutionPolicy {
    record Input(PreparedTask task,int modelCallLimit,Map<String,Evidence> evidence,Set<String> registeredArtifacts,
                 ExecutionPolicySnapshot acceptedPolicy) {
        public Input(PreparedTask task,int modelCallLimit,Map<String,Evidence> evidence,Set<String> registeredArtifacts) {
            this(task,modelCallLimit,evidence,registeredArtifacts,null);
        }
        public Input { evidence=Map.copyOf(evidence);registeredArtifacts=Set.copyOf(registeredArtifacts); }
    }
    int maxTurns(Input input,int configured);
    ReportTaskState project(Input input);
    default Optional<ToolCall> initialTool(Input input) { return Optional.empty(); }
    default boolean presentTool(Input input, Set<String> activeSkills, String name) { return true; }
    default boolean presentSkill(Input input, Set<String> activeSkills, String name) { return true; }
}
