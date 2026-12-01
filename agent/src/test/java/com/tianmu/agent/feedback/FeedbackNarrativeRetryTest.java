package com.tianmu.agent.feedback;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tianmu.agent.adapters.storage.FileObjectStore;
import com.tianmu.agent.core.*;
import com.tianmu.agent.core.AgentTypes.AccessScope;
import com.tianmu.agent.core.FeedbackAnalysis.*;
import com.tianmu.agent.feedback.FeedbackModels.*;
import com.tianmu.agent.runtime.control.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class FeedbackNarrativeRetryTest {
    private static final LocalDateTime WINDOW_START = LocalDate.now(DanmakuTypes.ZONE).minusDays(2).atStartOfDay();
    @Test void durableScheduleHonoursTheStatedIntervalAndRefusesWhatItCannotWait(){
        // A stated interval inside the logical call is used exactly, so the durable retry and the
        // row that recorded it can never disagree.
        var stated=FeedbackAnalysisService.durableSchedule(1,3,2,10,
                com.tianmu.agent.model.TransportFault.http(com.tianmu.agent.model.TransportFault.Kind.HTTP_429,429,3000,12));
        assertEquals(3000,stated.waitMillis());assertTrue(stated.retryable());
        // A minute is not truncatable: no wait is scheduled and the entry may not be retried.
        var unpayable=FeedbackAnalysisService.durableSchedule(1,3,2,10,
                com.tianmu.agent.model.TransportFault.http(com.tianmu.agent.model.TransportFault.Kind.HTTP_429,429,60_000,12));
        assertEquals(0,unpayable.waitMillis());assertFalse(unpayable.retryable());
        // A connection fault states no interval, so one short wait applies to all three roles.
        var silent=FeedbackAnalysisService.durableSchedule(1,3,2,10,
                com.tianmu.agent.model.TransportFault.of(com.tianmu.agent.model.TransportFault.Kind.CONNECT_FAILED,7));
        assertEquals(500,silent.waitMillis());assertTrue(silent.retryable());
        // Without a typed fault the historical ladder is unchanged, including its exhaustion.
        assertEquals(4000,FeedbackAnalysisService.durableSchedule(2,3,2,10,null).waitMillis());
        var exhausted=FeedbackAnalysisService.durableSchedule(3,3,2,10,null);
        assertEquals(0,exhausted.waitMillis());assertFalse(exhausted.retryable());
    }

    @Test void badProseIsNeverPublishedAndCorrectionKeepsAllMembers(@TempDir Path directory)throws Exception {
        var calls=new AtomicInteger();var json=new ObjectMapper().findAndRegisterModules();
        var jobs=new MemoryFeedbackJobStore();var objects=new FeedbackObjects(new FileObjectStore(directory),json);
        var source=new FeedbackSnapshotPort(){
            public void authorize(AccessScope caller,long video){}
            public Receipt export(Request request,AccessScope caller,CallControl control,java.util.function.Consumer<List<Unit>> sink){
                var at=WINDOW_START.plusHours(9).atZone(DanmakuTypes.ZONE).toInstant();
                sink.accept(List.of(new Unit("C:1",Source.COMMENT,"1","我补充背景说明","",true,null,"author",at),
                        new Unit("C:2",Source.COMMENT,"2","不加配乐更自然","",false,null,"viewer1",at),
                        new Unit("C:3",Source.COMMENT,"3","轻一点的配乐更好","",false,null,"viewer2",at)));
                return new Receipt(Instant.now(),new Counts(3,0,1,0,2));
            }
        };
        var model=new FeedbackModels(){
            public String modelName(){return "fixture";}public String policyHash(){return "fixture-policy";}
            public List<Proposal> analyze(Input input,CallControl control){
                int call=calls.incrementAndGet();
                if(call==2){assertEquals("NARRATIVE_DATASET_COUNTS",input.correction().issue());assertEquals(1,input.correction().round());}
                return List.of(new Proposal("T1","背景说明与配乐分歧",call==1?"作者两条发言，G1说明背景。":"作者补充了背景，观众对原声与轻配乐意见不同。",
                        "可分别对比原声版与轻配乐版。",input.kind()==WorkKind.CLASSIFY?input.groups().stream().map(Group::id).toList():input.children().stream().map(Topic::id).toList()));
            }
        };
        var policy=FeedbackPolicy.defaults();var service=new FeedbackAnalysisService(jobs,objects,source,model,policy);
        var prep=new FeedbackPreparationService(service,new MemoryFeedbackPreparationStore(),objects,policy,new FeedbackClusters(null,null));
        var owner=new AccessScope("t","u",Set.of(1001L));var deadline=Instant.now().plusSeconds(20);
        var request=new Request(new DanmakuTypes.Query(1001,WINDOW_START,WINDOW_START.plusDays(1)),Set.of(Source.COMMENT),Grounding.FEEDBACK_ONLY,null,null,FeedbackPreparationService.VERSION);
        var job=prep.request(UUID.randomUUID(),owner,request,null,deadline,Source.COMMENT);var token=new CancellationToken();
        prep.advance(job.id(),FeedbackPreparationStore.Step.SNAPSHOT,token);prep.advance(job.id(),FeedbackPreparationStore.Step.COMMENT,token);
        prep.startReport(job.id(),owner,new CallControl(deadline,token));service.advance(job.id());
        assertEquals(0,jobs.get(job.id()).completedWork());assertNotEquals(Phase.READY,jobs.get(job.id()).phase());
        while(jobs.get(job.id()).phase()!=Phase.READY && Instant.now().isBefore(deadline)){service.advance(job.id());Thread.sleep(25);}
        assertEquals(Phase.READY,jobs.get(job.id()).phase());assertEquals(2,calls.get(),"A single accepted observation needs no synthesis model call");
        var asset=service.asset(job.id(),owner,request);var root=service.topics(asset).get(0);
        assertEquals(3,root.messages());assertEquals(1,root.authorMessages());
        String html=new String(service.report(asset),java.nio.charset.StandardCharsets.UTF_8);
        assertFalse(html.contains("作者两条"));assertFalse(html.contains("G1"));assertTrue(html.contains("原声"));assertTrue(html.contains("轻配乐"));
    }
    @Test void correctionRoundSurvivesSerializationWithoutCountingTransportRetries()throws Exception{
        var json=new ObjectMapper();var initial=new Input(WorkKind.CLASSIFY,List.of(),List.of(),null);var failure=new Correction(List.of(),List.of(),List.of(),List.of(),"NARRATIVE_DATASET_COUNTS");
        var first=FeedbackAnalysisService.nextCorrection(initial,failure);assertEquals(1,first.round());var stored=json.readValue(json.writeValueAsBytes(new Input(initial.kind(),List.of(),List.of(),null,first)),Input.class);assertEquals(1,stored.correction().round());
        assertEquals(1,stored.correction().round(),"Network retry reuses the same input");assertEquals(2,FeedbackAnalysisService.nextCorrection(stored,failure).round());
        var old=json.valueToTree(first);((com.fasterxml.jackson.databind.node.ObjectNode)old).remove("round");var legacy=json.treeToValue(old,Correction.class);var legacyInput=new Input(initial.kind(),List.of(),List.of(),null,legacy);assertEquals(0,legacy.round());assertEquals("LEGACY_UNKNOWN",FeedbackAnalysisService.correctionAttributes(legacyInput).get("correction.round_state"));assertFalse(FeedbackAnalysisService.correctionAttributes(legacyInput).containsKey("correction.round"));
    }
}
