package com.tianmu.agent.model.deepseek;

import com.tianmu.agent.core.AgentException;
import com.tianmu.agent.core.AgentTypes.*;
import com.tianmu.agent.core.ExecutionPolicySnapshot.Context;
import com.tianmu.agent.model.ModelPort;
import com.tianmu.agent.prompt.PromptCatalog;
import com.tianmu.agent.runtime.control.*;
import com.fasterxml.jackson.databind.*;
import java.time.*;
import java.util.*;
import java.util.stream.Stream;
import static com.tianmu.agent.model.deepseek.StructuredModelOutput.*;

public final class DeepSeekHarnessModel implements ModelPort {
    private final DeepSeekClient client;
    private final DeepSeekProperties config;
    private final ObjectMapper mapper;
    private final String systemPrompt;
    private final PromptCatalog prompts;
    public DeepSeekHarnessModel(DeepSeekClient client, DeepSeekProperties config, ObjectMapper mapper, PromptCatalog prompts) {
        this.client = client; this.config = config; this.mapper = mapper;this.prompts=prompts;
        systemPrompt = prompts.text("harness.system");
    }
    public boolean streamsText(){return true;}
    public String modelName() { return config.harnessModel(); }
    public Decision decide(ModelContext context) {
        return decide(context, new CallControl(Instant.now().plusSeconds(30), new CancellationToken()));
    }
    public Decision decide(ModelContext context, CallControl control) {
        boolean creatorDraft=context.task()!=null && "creator.draft".equals(context.task().specification().type());
        String requiredTool=context.finalizing() || context.availableTools().isEmpty()?null:
                creatorDraft?"required":com.tianmu.agent.application.ResourceSelection.requiredTool(context);
        boolean semantic=context.task()!=null && com.tianmu.agent.application.ResourceSelection.semanticLookup(context.task().specification());
        String action = semantic?switch (Objects.toString(requiredTool,"")) {
            case "read_skill" -> "先读取 resource-discovery Skill，以获得本人视频查找工具。";
            case "search_my_videos" -> com.tianmu.agent.application.ResourceSelection.hasEmptyFilteredVideoSearch(context.observations())
                    ? "上次按关键词或日期筛选查得 0 条视频（原标题未必包含用户口语说法）。请立刻再次调用 search_my_videos，严禁传入 query、start_date、end_date，只传 {\"limit\": 20} 列出作者全部近期视频，再从中按含义挑出候选。"
                    : "原标题查找没有结果。直接调用 search_my_videos 列出最近的本人视频：只传 {\"limit\": 20}，不要传 query、start_date 或 end_date。";
            default -> "依据已获得的本人视频标题，挑出所有合理候选并用 ask_clarification 请用户确认。候选写明“视频”加真实 ID，不能猜 ID，也不能声称见过片内情节。没有合理候选时只询问更准确的片名。";
        }:switch (Objects.toString(requiredTool,"")) {
            case "read_skill" -> "本轮先读取 resource-discovery Skill，以开放已有报告读取工具。";
            case "read_report" -> "已有报告链接已在当前问题或历史工具结果中给出，不要再搜索历史。提取该链接的 run_id 与 artifact_id，读取报告；找原话时用报告证据调用 search_feedback，回答选题与结论时读取 topics。";
            case "search_feedback" -> "用 read_report 返回的 evidence_id 调用 search_feedback。query 填用户正在找的一个原话关键词，不加引号、不写成一句问题。系统直接向用户展示命中的原话、可证实的回复上文和时间字段。";
            case "ask_clarification" -> "当前可读历史已检索结束，没有找到可验证的报告引用。请用户提供报告链接，不猜测报告编号。";
            default -> "";
        };
        String projection = client.harnessProjection(control);
        boolean legacy=Context.LEGACY_PROJECTION.equals(projection);
        String instruction=legacy && !action.isEmpty()?systemPrompt+"\n"+action:systemPrompt;
        var tools = toolDefinitions(context, projection);
        JsonNode result=prompts.trace("harness.system",context.finalizing()?"FINALIZE":requiredTool==null?"NATIVE_TOOLS":"RESOURCE_REQUIRED",instruction,List.of(),
                ()->client.completeHarness(config.harnessModel(),client.harnessMessages(instruction,context,control,action),tools,config.harnessMaxTokens(),control,requiredTool));
        try {
            if(result.path("tool_calls").isArray()) {
                var calls=result.path("tool_calls");
                if(calls.isEmpty() || calls.size()>4)throw new IllegalArgumentException("Native call batch too large");
                var parsed=new ArrayList<ToolCall>();Set<String> ids=new HashSet<>();String group=calls.size()>1?text(calls.get(0),"id"):null;
                for(var nativeCall:calls) {
                    var call=nativeCall.path("function");String name=text(call,"name"),id=text(nativeCall,"id");
                    if(!"function".equals(text(nativeCall,"type")) || id.length()>160 || !id.matches("[A-Za-z0-9_.:-]+") || !ids.add(id)
                            || context.availableTools().stream().noneMatch(t->t.name().equals(name)))throw new IllegalArgumentException("Unknown native tool");
                    var args=client.toolArguments(text(call,"arguments"));
                    parsed.add(new ToolCall(name,mapper.convertValue(args,new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){}),id,group,result.path("content").asText(""),result.hasNonNull("reasoning_content")?result.path("reasoning_content").asText():null));
                }
                return new Decision(Kind.TOOL,parsed.get(0),null,null,parsed.subList(1,parsed.size()));
            }
            String content=text(result,"content").strip();
            if(content.contains("<｜｜DSML｜｜"))throw new IllegalArgumentException("Tool syntax in text response");
            if(!content.startsWith("{") && !content.startsWith("[")) {
                // The host attaches only evidence actually admitted in this run; the model need not copy opaque IDs.
                var ids=context.observations().stream().flatMap(r->r.allEvidenceIds().stream()).distinct().toList();
                return Decision.answer(content,ids);
            }
            result=client.toolArguments(content);
            return switch (text(result, "kind")) {
                case "CLARIFY" -> { fields(result, "kind", "clarification"); yield Decision.clarify(text(result, "clarification")); }
                case "ANSWER" -> {
                    fields(result, "kind", "answer"); JsonNode answer = result.path("answer"); fields(answer, "text", "evidenceIds");
                    if (!answer.path("evidenceIds").isArray()) throw new IllegalArgumentException("Invalid evidence IDs");
                    List<String> ids = new ArrayList<>();
                    for (JsonNode id : answer.path("evidenceIds")) { if (!id.isTextual()) throw new IllegalArgumentException("Invalid evidence ID"); ids.add(id.textValue()); }
                    yield Decision.answer(text(answer, "text"), ids);
                }
                default -> throw new IllegalArgumentException("Unknown decision");
            };
        } catch (RuntimeException e) { throw new AgentException("INVALID_DECISION", "Invalid structured model decision"); }
    }

    private List<ToolDefinition> toolDefinitions(ModelContext context, String projection) {
        var available = context.availableTools();
        if (Context.LEGACY_PROJECTION.equals(projection)) return available;
        var order = context.capabilities().toolOrder();
        if (Context.usesStableToolOrder(projection) && order != null) {
            var byName = new LinkedHashMap<String, ToolDefinition>();
            available.forEach(tool -> byName.put(tool.name(), tool));
            var ordered = new ArrayList<ToolDefinition>();
            Stream.concat(order.publicTools().stream(), order.skillTools().stream())
                    .map(byName::remove).filter(Objects::nonNull).forEach(ordered::add);
            ordered.addAll(byName.values());
            return ordered;
        }
        var publicNames = new HashSet<String>();
        context.capabilities().publicTools().forEach(tool -> publicNames.add(tool.name()));
        return available.stream().sorted(Comparator.comparing((ToolDefinition tool) -> !publicNames.contains(tool.name()))
                .thenComparing(ToolDefinition::name)).toList();
    }
}
