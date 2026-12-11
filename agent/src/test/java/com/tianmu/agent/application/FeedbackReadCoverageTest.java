package com.tianmu.agent.application;

import com.tianmu.agent.core.*;
import com.tianmu.agent.core.AgentTypes.*;
import com.tianmu.agent.preparation.TaskMeaning;
import com.tianmu.agent.runtime.ExecutionState;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class FeedbackReadCoverageTest {
    final TaskTypes.Specification spec=TaskMeaning.defaults().resolve("分析视频1001的评论，不需要报告，也不读取视频内容",LocalDate.now());
    final Evidence evidence=new Evidence("ev_feedback",UUID.randomUUID(),new AccessScope("demo","alice",Set.of(1001L)),null,null,null,null,null,
            new FeedbackAnalysis.Binding(UUID.randomUUID(),FeedbackTaskPolicy.request(spec),new FeedbackAnalysis.Counts(2,0,0,0,2),Instant.now(),"snapshot","model","policy"));
    ToolExchange page(String evidenceId,String section,int offset,int size,boolean complete){
        return new ToolExchange(new ToolCall("read_result",Map.of("result_id",evidenceId,"section",section,"offset",offset)),
                new ToolResult("read_result",Map.of("topics",Collections.nCopies(size,Map.of("title","topic")),"next_offset",offset+size,"complete",complete),evidenceId));
    }
    void accepted(List<ToolExchange> exchanges){assertDoesNotThrow(()->AnalysisExecutionPolicy.requireTopicsRead(spec,List.of(evidence),exchanges));}
    void rejected(List<ToolExchange> exchanges){assertEquals("INVALID_EVIDENCE",assertThrows(AgentException.class,
            ()->AnalysisExecutionPolicy.requireTopicsRead(spec,List.of(evidence),exchanges)).code());}
    @Test void requiresContiguousPagesForTheCitedEvidence(){
        var first=page(evidence.id(),"topics",0,1,false);var last=page(evidence.id(),"topics",1,1,true);
        rejected(List.of());rejected(List.of(first));rejected(List.of(last));
        rejected(List.of(last,first));rejected(List.of(page("ev_other","topics",0,2,true)));
        rejected(List.of(page(evidence.id(),"summary",0,2,true)));rejected(List.of(page(evidence.id(),"children",0,2,true)));
        accepted(List.of(first,last));accepted(List.of(first,first,last));
    }
    @Test void emptyPageCannotBypassTheReadingRulesForANonemptySnapshot(){
        accepted(List.of(page(evidence.id(),"topics",0,0,true)));
        rejected(List.of(page(evidence.id(),"topics",100,0,true)));
    }
    @Test void verifiedZeroRecordSnapshotNeedsNoEmptyTopicRoundTripButNonEmptyStillDoes(){
        var b=evidence.feedback();
        var empty=new Evidence("ev_empty",evidence.runId(),evidence.owner(),null,null,null,null,null,
                new FeedbackAnalysis.Binding(b.jobId(),b.request(),new FeedbackAnalysis.Counts(0,0,0,0,0),b.dataAsOf(),b.snapshotHash(),b.model(),b.policyHash()));
        assertDoesNotThrow(()->AnalysisExecutionPolicy.requireComplete(spec,List.of(empty)));
        assertDoesNotThrow(()->AnalysisExecutionPolicy.requireTopicsRead(spec,List.of(empty),List.of()));
        rejected(List.of());
    }
    @Test void restoredContinuationUsesTheSameReadCoverage(){
        var state=new ExecutionState();var pages=List.of(page(evidence.id(),"topics",0,1,false),page(evidence.id(),"topics",1,1,true));
        state.restore(new PendingOperation.Continuation(new PendingOperation(UUID.randomUUID(),"feedback-analysis",Instant.now().plusSeconds(30)),
                Set.of("audience-report"),pages,MemoryTypes.View.empty(),new PendingOperation.Budget(100,0,0,0,0,false)));
        accepted(state.exchanges());
        state.rollbackOperation(new PendingOperation.Continuation(new PendingOperation(UUID.randomUUID(),"feedback-analysis",Instant.now().plusSeconds(30)),
                Set.of("audience-report"),pages.subList(0,1),MemoryTypes.View.empty(),new PendingOperation.Budget(100,0,0,0,0,false)));
        rejected(state.exchanges());
    }
    @Test void reportRenderingDoesNotRequireMainModelToReadEveryTopic(){
        var report=TaskMeaning.defaults().resolve("视频1001的评论报告，不读取视频内容",LocalDate.now());
        assertTrue(report.analysis().reportRequired());
        assertDoesNotThrow(()->AnalysisExecutionPolicy.requireTopicsRead(report,List.of(evidence),List.of()));
    }
    @Test void quickChatAllowsTargetedSearchOrOriginalsReadWithoutTopicsPaging(){
        assertEquals(com.tianmu.agent.feedback.FeedbackCompression.QUICK_CHAT_VERSION,evidence.feedback().request().rulesVersion());
        var first=page(evidence.id(),"topics",0,10,false);
        var search=new ToolExchange(new ToolCall("search_feedback",Map.of("result_id",evidence.id(),"query","咸蛋黄")),
                new ToolResult("search_feedback",Map.of("query","咸蛋黄","matches",List.of(),"complete",true),evidence.id()));
        var originals=new ToolExchange(new ToolCall("read_result",Map.of("result_id",evidence.id(),"section","originals","topic_id","w:T1","offset",0)),
                new ToolResult("read_result",Map.of("originals",List.of(),"next_offset",0,"complete",true),evidence.id()));
        var failedSearch=new ToolExchange(new ToolCall("search_feedback",Map.of("result_id",evidence.id(),"query","咸蛋黄")),
                new ToolResult("search_feedback",Map.of("error_code","INVALID_ARGUMENTS"),evidence.id()));
        var otherSearch=new ToolExchange(new ToolCall("search_feedback",Map.of("result_id","ev_other","query","咸蛋黄")),
                new ToolResult("search_feedback",Map.of("matches",List.of()),"ev_other"));

        rejected(List.of(first));
        accepted(List.of(search));
        accepted(List.of(originals));
        rejected(List.of(failedSearch));
        rejected(List.of(otherSearch));
        rejected(List.of(first,failedSearch));
        rejected(List.of(first,otherSearch));
        accepted(List.of(first,search));
        accepted(List.of(first,originals));

        var legacyReq=new FeedbackAnalysis.Request(evidence.feedback().request().query(),evidence.feedback().request().sources(),
                evidence.feedback().request().grounding(),null,null,"feedback-analysis-v1");
        var legacyEvidence=new Evidence("ev_legacy",evidence.runId(),evidence.owner(),null,null,null,null,null,
                new FeedbackAnalysis.Binding(evidence.feedback().jobId(),legacyReq,evidence.feedback().counts(),
                        evidence.feedback().dataAsOf(),evidence.feedback().snapshotHash(),evidence.feedback().model(),evidence.feedback().policyHash()));
        var legacyFirst=page(legacyEvidence.id(),"topics",0,10,false);
        var legacySearch=new ToolExchange(new ToolCall("search_feedback",Map.of("result_id",legacyEvidence.id(),"query","咸蛋黄")),
                new ToolResult("search_feedback",Map.of("matches",List.of()),legacyEvidence.id()));
        assertEquals("INVALID_EVIDENCE",assertThrows(AgentException.class,
                ()->AnalysisExecutionPolicy.requireTopicsRead(spec,List.of(legacyEvidence),List.of(legacySearch))).code());
        assertEquals("INVALID_EVIDENCE",assertThrows(AgentException.class,
                ()->AnalysisExecutionPolicy.requireTopicsRead(spec,List.of(legacyEvidence),List.of(legacyFirst,legacySearch))).code());
    }
}
