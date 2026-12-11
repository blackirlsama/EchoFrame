package com.tianmu.agent.application;

import com.tianmu.agent.core.ReportTaskState;
import com.tianmu.agent.core.AgentTypes.ToolCall;
import com.tianmu.agent.preparation.PreparationPolicy;
import com.tianmu.agent.preparation.VideoDiscovery;
import com.tianmu.agent.runtime.spi.TaskExecutionPolicy;
import org.springframework.stereotype.Component;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@Component
public final class BusinessTaskExecutionPolicy implements TaskExecutionPolicy {
    private static final String REPORT_SKILL = "audience-report";
    private static final Set<String> REPORT_TOOLS = Set.of("read_skill", "ask_clarification", "read_result",
            "prepare_feedback_materials", "analyze_video_content", "generate_feedback_report");
    private final boolean reportRouting;

    public BusinessTaskExecutionPolicy() { this.reportRouting = false; }
    @org.springframework.beans.factory.annotation.Autowired
    public BusinessTaskExecutionPolicy(PreparationPolicy preparation) {
        this.reportRouting = preparation.reportRuleRouting();
    }

    public int maxTurns(Input input,int configured) {
        return AnalysisExecutionPolicy.maxTurns(input.task()==null?null:input.task().specification(),configured,input.modelCallLimit());
    }
    public ReportTaskState project(Input input) { return new ReportTaskStateView(input).build(); }

    @Override public Optional<ToolCall> initialTool(Input input) {
        if (scopedReport(input)) return Optional.of(new ToolCall("read_skill", Map.of("name", REPORT_SKILL)));
        var task = input.task();
        if (ruleRoutingEnabled(input) && task != null && "resource.lookup".equals(task.specification().type())
                && Boolean.TRUE.equals(task.specification().conditions().get("report_reference_required"))) {
            return Optional.of(new ToolCall("read_skill", Map.of("name", "resource-discovery")));
        }
        return Optional.empty();
    }

    @Override public boolean presentTool(Input input, Set<String> activeSkills, String name) {
        return !activeSkills.contains(REPORT_SKILL) || !scopedReport(input) || REPORT_TOOLS.contains(name);
    }

    @Override public boolean presentSkill(Input input, Set<String> activeSkills, String name) {
        return !activeSkills.contains(REPORT_SKILL) || !scopedReport(input) || REPORT_SKILL.equals(name);
    }

    private boolean ruleRoutingEnabled(Input input) {
        return input.acceptedPolicy() == null ? reportRouting : Boolean.TRUE.equals(input.acceptedPolicy().timeouts().reportRuleRouting());
    }

    private boolean scopedReport(Input input) {
        var task = input.task();
        return ruleRoutingEnabled(input) && task != null && "audience.report".equals(task.specification().type())
                && task.specification().reading() != null && task.specification().reading().reportRequired()
                && !task.specification().reading().textSources().isEmpty()
                && !VideoDiscovery.historicalReport(task.originalQuery())
                && task.resourceVersions().containsKey(TaskAssembler.COMPRESSION_RESOURCE);
    }
}
