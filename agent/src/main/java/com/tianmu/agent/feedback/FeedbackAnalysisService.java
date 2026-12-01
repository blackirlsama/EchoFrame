package com.tianmu.agent.feedback;

import com.tianmu.agent.core.*;
import com.tianmu.agent.core.AgentTypes.AccessScope;
import com.tianmu.agent.core.FeedbackAnalysis.*;
import com.tianmu.agent.feedback.FeedbackModels.*;
import com.tianmu.agent.runtime.control.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Application workflow. The main agent never transports page history or chooses retry/lease policy. */
public final class FeedbackAnalysisService {
    private final com.tianmu.agent.feedback.FeedbackRuntimeProperties governance;
    private static final com.fasterxml.jackson.databind.ObjectMapper PRESENTATION=new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules().disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private final FeedbackJobStore store;private final FeedbackObjects objects;private final FeedbackSnapshotPort source;
    private final FeedbackModels models;private final FeedbackPolicy policy;private final FeedbackPlanner planner;
    private final FeedbackTopicDirectory directory;
    private FeedbackResultCache resultCache;
    public void resultCache(FeedbackResultCache cache){this.resultCache=Objects.requireNonNull(cache);}
    /** Business-date clock injection for the evaluation wiring (batch 3): ONLY the submit-time
     *  30-day rule reads it. Defaults to the system clock, so production behavior is unchanged.
     *  Execution deadlines and leases deliberately stay on the real clock and must not be frozen. */
    private Clock clock=Clock.systemUTC();
    public void clock(Clock value){this.clock=Objects.requireNonNull(value);}
    private final Map<UUID,Set<CancellationToken>> running=new ConcurrentHashMap<>();
    public int parallelism(){return policy.readParallelism();}
    public int dispatchSlots(FeedbackJobStore.Job job){return pipeline(job.request()) && job.phase()==Phase.ANALYZING && policy.readParallelism()>1 && store.completedRange(job.id(),0,0,1).size()==1?policy.readParallelism():1;}
    private record CacheKey(String tenant,String user,Request request,String snapshot,String model,String policy,VideoContent.Facts video){}
    private final com.github.benmanes.caffeine.cache.Cache<CacheKey,List<ResultNode>> completed=com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
            .maximumSize(16).expireAfterWrite(Duration.ofHours(1)).build();
    private CacheKey cacheKey(FeedbackJobStore.Job j){return new CacheKey(j.owner().tenantId(),j.owner().userId(),j.request(),j.snapshot().contentHash(),j.model(),j.policyHash(),j.video());}
    public FeedbackAnalysisService(FeedbackJobStore store,FeedbackObjects objects,FeedbackSnapshotPort source,FeedbackModels models,FeedbackPolicy policy) { this(store, objects, source, models, policy, com.tianmu.agent.feedback.FeedbackRuntimeProperties.defaults()); }
    @org.springframework.beans.factory.annotation.Autowired
    public FeedbackAnalysisService(FeedbackJobStore store,FeedbackObjects objects,FeedbackSnapshotPort source,FeedbackModels models,FeedbackPolicy policy, com.tianmu.agent.feedback.FeedbackRuntimeProperties governance) { this.governance=governance;
        this.store=store;this.objects=objects;this.source=source;this.models=models;this.policy=policy;planner=new FeedbackPlanner(objects,policy);directory=new FeedbackTopicDirectory(store,objects,governance);
    }
    private String compressionRevision="disabled",fiveCompressionRevision="disabled",rerankCompressionRevision="disabled";
    private java.util.function.Function<UUID,Map<String,Object>> representativeMethod=id->{throw new AgentException("RESULT_NOT_FOUND","Representative method unavailable");};
    public void representativeMethodProvider(java.util.function.Function<UUID,Map<String,Object>> provider){representativeMethod=Objects.requireNonNull(provider);}
    public void fiveCompressionRevision(String revision){this.fiveCompressionRevision=Objects.requireNonNull(revision);}
    public void rerankCompressionRevision(String revision){this.rerankCompressionRevision=Objects.requireNonNull(revision);}
    public void compressionRevision(String revision){this.compressionRevision=Objects.requireNonNull(revision);}
    public void verifyProtocol(FeedbackJobStore.Job job){if(!job.model().equals(models.modelName()) || !job.policyHash().equals(policyHash(job.request())))throw new AgentException("RESOURCE_VERSION_MISMATCH","Feedback protocol changed");}
    public FeedbackJobStore.Job submit(UUID run,AccessScope owner,Request request,VideoContent.Facts video) {
        return submit(run,owner,request,video,Instant.now().plus(policy.timeout()));
    }
    public FeedbackJobStore.Job submit(UUID run,AccessScope owner,Request request,VideoContent.Facts video,Instant executionDeadline) {
        if(!owner.videoIds().contains(request.query().videoId()))throw new AgentException("FORBIDDEN","Video outside current authorization");
        request.query().checkTime(clock.instant());source.authorize(owner,request.query().videoId());
        if(!FeedbackCompression.representativeVersion(request.rulesVersion()) && request.grounding()==Grounding.VIDEO_GROUNDED && (video==null || video.videoId()!=request.query().videoId()
                || request.videoStartMs()!=null && (video.startMs()!=request.videoStartMs() || video.endMs()!=request.videoEndMs())))
            throw new AgentException("INVALID_EVIDENCE","Read the required video evidence before starting analysis");
        if(request.grounding()==Grounding.FEEDBACK_ONLY && video!=null)throw new AgentException("TASK_CONSTRAINT_VIOLATION","Video was not selected");
        var now=Instant.now();var proposed=new FeedbackJobStore.Job(UUID.randomUUID(),run,owner,request,Phase.QUEUED,now,min(now.plus(policy.timeout()),executionDeadline),policy.maxTokens(),policy.maxModelCalls(),0,0,
                models.modelName(),policyHash(request),null,null,video,null,0,0);
        var job=store.create(proposed);
        if(!job.owner().tenantId().equals(owner.tenantId()) || !job.owner().userId().equals(owner.userId()) || !job.request().equals(request) || !Objects.equals(job.video(),video))throw new AgentException("TASK_CONSTRAINT_VIOLATION","An existing analysis has different frozen conditions");
        return job;
    }
    public FeedbackJobStore.Job owned(UUID id,AccessScope caller) {
        var j=store.get(id);if(j==null || !j.owner().tenantId().equals(caller.tenantId()) || !j.owner().userId().equals(caller.userId()))throw new AgentException("RESULT_NOT_FOUND","Analysis not found");
        if(!caller.videoIds().contains(j.request().query().videoId()))throw new AgentException("FORBIDDEN","Analysis video outside current scope");
        source.authorize(caller,j.request().query().videoId());return j;
    }
    public FeedbackJobStore.Job forRun(UUID id){return store.forRun(id);}
    public FeedbackJobStore.Job forJob(UUID id){return store.get(id);}
    public SharedFeedbackSnapshot sharedSnapshots(){return new SharedFeedbackSnapshot(source,objects,policy);}
    public void preparationFailed(UUID id,String code){
        var job=store.get(id);
        if(job!=null && Set.of("UNAUTHORIZED","AUTH_CONTEXT_EXPIRED","AUTHORIZATION_EXPIRED").contains(code))store.phase(id,job.version(),Phase.WAITING_AUTH);
        else store.fail(id,code);
    }
    public void initializePrepared(FeedbackJobStore.Job job,Snapshot snapshot,List<Blob> inputs){
        if(!pipeline(job.request()))throw new AgentException("TASK_CONSTRAINT_VIOLATION","Prepared source contract required");
        source.authorize(job.owner(),job.request().query().videoId());
        store.initialize(job.id(),job.version(),snapshot,job.video(),inputs);
    }
    public void initializeCompressed(FeedbackJobStore.Job job,Snapshot snapshot,VideoContent.Facts video,List<Blob> inputs){
        if(!FeedbackCompression.representativeVersion(job.request().rulesVersion()))throw new AgentException("TASK_CONSTRAINT_VIOLATION","Representative contract required");
        source.authorize(job.owner(),job.request().query().videoId());store.initialize(job.id(),job.version(),snapshot,video,inputs);
    }
    private static boolean pipeline(Request r){return FeedbackPreparationService.VERSION.equals(r.rulesVersion()) || FeedbackCompression.representativeVersion(r.rulesVersion());}
    private static boolean reranked(Request r){return FeedbackCompression.RERANK_VERSION.equals(r.rulesVersion());}
    private String policyHash(Request r){
        if(reranked(r))return FeedbackObjects.sha((models.rerankConfirmationHash()+rerankCompressionRevision).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return FeedbackCompression.representativeVersion(r.rulesVersion())?FeedbackObjects.sha((models.pipelinePolicyHash()+(FeedbackCompression.FIVE_VERSION.equals(r.rulesVersion())?fiveCompressionRevision:compressionRevision)).getBytes(java.nio.charset.StandardCharsets.UTF_8)):pipeline(r)?models.pipelinePolicyHash():models.policyHash();
    }
    public List<FeedbackJobStore.Job> active(){return store.active(32);}
    public void cancel(UUID id){var active=running.get(id);if(active!=null)active.forEach(token->token.cancel(StopReason.USER_CANCELLED));store.cancel(id);directory.invalidate(id);}
    public void resume(UUID id,AccessScope caller){owned(id,caller);if(!store.reauthorize(id,caller))throw new AgentException("ANALYSIS_NOT_PAUSED","Analysis is not waiting for authorization");}
    public void advance(UUID id) {advance(id,null);}
    public void advance(UUID id,CancellationToken parent) { advance(id,parent,()->{}); }
    public Optional<AgentException> advance(UUID id,CancellationToken parent,Runnable accountAttempt) {
        var token=new CancellationToken();var entered=new java.util.concurrent.atomic.AtomicBoolean();
        running.compute(id,(key,active)->{if(active==null)active=ConcurrentHashMap.newKeySet();if(active.size()<policy.readParallelism()){active.add(token);entered.set(true);}return active;});if(!entered.get())return Optional.empty();
        // The callback only propagates the fast signal; durable cancellation stays on this worker.
        var registration=parent==null?null:parent.onCancel(()->token.cancel(parent.reason()));
        FeedbackJobStore.Work work=null;Input input=null;FeedbackResultCache.Lease reuseLease=null;FeedbackJobStore.Job observed=null;
        try {
            token.checkpoint();
            var j=store.get(id);observed=j;if(j==null || !MemoryFeedbackJobStore.active(j.phase()))return Optional.empty();
            if(!Instant.now().isBefore(j.deadline())){throw new AgentException("DEADLINE_EXCEEDED","Analysis deadline exceeded");}
            if(!j.model().equals(models.modelName()) || !j.policyHash().equals(policyHash(j.request()))){throw new AgentException("RESOURCE_VERSION_MISMATCH","Analysis resource version changed");}
            source.authorize(j.owner(),j.request().query().videoId());
            if(j.snapshot()==null) {
                if(pipeline(j.request()))return Optional.empty(); // Source tools own the shared snapshot and preparation barrier.
                var collector=planner.collector(id,j.request());
                var receipt=source.export(j.request(),j.owner(),new CallControl(min(j.deadline(),Instant.now().plusSeconds(governance.exportTimeoutSeconds())),token),rows->{token.checkpoint();collector.accept(rows);});
                var planned=collector.finish(receipt);token.checkpoint();
                if(store.initialize(id,j.version(),planned.snapshot(),j.video(),planned.inputs())){
                    var cached=completed.getIfPresent(cacheKey(store.get(id)));
                    if(cached!=null && cached.size()==planned.inputs().size())for(var result:cached){
                        token.checkpoint();var claim=store.claim(id,Instant.now(),Duration.ofSeconds(governance.snapshotLeaseSeconds()));if(claim==null)break;
                        var batch=objects.get(claim.input(),Input.class);
                        var proposals=result.topics().stream().map(t->new Proposal(topicKey(t),t.title(),t.observation(),t.recommendation(),t.members())).toList();
                        var verified=planner.validate(claim.id().toString(),batch,proposals);if(!store.complete(claim,objects.put(id,verified)))break;
                    }
                }
                return Optional.empty();
            }
            work=store.claim(id,Instant.now(),Duration.ofSeconds(policy.modelTimeout().toSeconds()+governance.modelLeaseMarginSeconds()),pipeline(j.request())?policy.readParallelism():1);
            if(work!=null) {
                com.tianmu.agent.harness.trace.TraceAttributes.apply(io.opentelemetry.api.trace.Span.current(),Map.of("analysis.work_id",work.id().toString(),"analysis.batch_ordinal",work.ordinal(),
                        "analysis.work_kind",work.kind().name(),"execution.attempt",work.attempts(),"execution.retry_count",Math.max(0,work.attempts()-1)));
                Input stored=objects.get(work.input(),Input.class);
                if(reranked(j.request())){
                    if(work.kind()==WorkKind.MERGE)writeConfirmedReport(j,work,stored,token,accountAttempt);
                    else confirmReranked(j,work,stored,token,accountAttempt);
                    return Optional.empty();
                }
                input=new Input(stored.kind(),stored.groups(),stored.kind()==WorkKind.CLASSIFY?List.of():stored.children(),(stored.kind()==WorkKind.MERGE && !stored.groups().isEmpty()) || stored.kind()==WorkKind.CLASSIFY && (!pipeline(j.request()) || FeedbackCompression.representativeVersion(j.request().rulesVersion()) || stored.groups().stream().anyMatch(g->g.source()==Source.DANMAKU))?j.video():null,stored.correction(),
                        work.kind()==WorkKind.CLASSIFY?(pipeline(j.request()) && policy.readParallelism()>1?directory.seeded(work,token):directory.before(work,token)):List.of());
                com.tianmu.agent.harness.trace.TraceAttributes.apply(io.opentelemetry.api.trace.Span.current(),correctionAttributes(input));
                com.tianmu.agent.evaluation.admission.EvaluationFeeGate.beforeFeedbackAttempt(work.attempts());
                var claim=work;CallControl control=new CallControl(min(j.deadline(),Instant.now().plus(policy.modelTimeout())),token,new FeedbackBudget(store,work,governance.tokenReservation()),accountAttempt);
                List<Proposal> proposals=null;boolean cacheHit=false;
                String reuseKey=pipeline(j.request()) && resultCache!=null?resultCache.key(j,input):null;
                if(reuseKey!=null && !j.request().forceReanalysis() && input.correction()==null){
                    reuseLease=resultCache.awaitOrLead(reuseKey,j,control);var cached=reuseLease.entry();
                    if(cached!=null)try{
                        var restored=FeedbackResultCache.restore(input,cached);planner.validate(work.id().toString(),input,restored);FeedbackNarrativePolicy.validate(input,restored);FeedbackRepresentativeReview.validate(input,restored);
                        proposals=restored;cacheHit=true;
                        try{var producer=store.get(cached.sourceJob());if(producer!=null && producer.owner().tenantId().equals(j.owner().tenantId()) && producer.owner().userId().equals(j.owner().userId()))com.tianmu.agent.harness.trace.TraceAttributes.apply(io.opentelemetry.api.trace.Span.current(),Map.of("analysis.cache_source_job_model_calls",producer.modelCalls()));}catch(RuntimeException unavailable){/* Diagnostic lookup never changes an accepted cache hit. */}
                    }catch(AgentException rejected){resultCache.invalidate(reuseKey,j);throw new AgentException("INVALID_ANALYSIS","Cached analysis failed current evidence validation");}
                }
                com.tianmu.agent.harness.trace.TraceAttributes.apply(io.opentelemetry.api.trace.Span.current(),Map.of("analysis.cache_hit",cacheHit,"analysis.force_reanalysis",j.request().forceReanalysis()));
                if(!cacheHit){
                if(input.kind()==WorkKind.MERGE && pipeline(j.request()) && input.children().size()==1 && input.groups().isEmpty()){
                    var child=input.children().get(0);
                    proposals=List.of(new Proposal("T1",child.title(),child.observation(),child.recommendation(),List.of(child.id())));
                }else if(input.kind()==WorkKind.MERGE && !pipeline(j.request())){
                    var leaves=new ArrayList<Topic>();
                    for(var batch:store.completedLevel(id,0))leaves.addAll(objects.get(batch.result(),ResultNode.class).topics());
                    if(!leaves.stream().map(Topic::id).toList().equals(input.children().stream().map(Topic::id).toList()))
                        throw new AgentException("STORAGE_CORRUPT","Aggregation references differ from accepted batch notes");
                    proposals=combine(leaves).stream().map(t->new Proposal(t.id(),t.title(),t.observation(),t.recommendation(),t.members())).toList();
                }
                else { var modelInput=input;var attrs=new HashMap<String,Object>(correctionAttributes(input));attrs.putAll(Map.of("analysis.job_id",id.toString(),"analysis.work_id",work.id().toString(),"analysis.batch_ordinal",work.ordinal(),"analysis.work_kind",work.kind().name(),"execution.attempt",work.attempts(),"execution.retry_count",Math.max(0,work.attempts()-1)));proposals=com.tianmu.agent.harness.trace.TraceModelCall.call("feedback.model",attrs,()->pipeline(j.request())?models.analyzePipeline(modelInput,control):models.analyze(modelInput,control)); }
                }
                token.checkpoint();source.authorize(j.owner(),j.request().query().videoId());var result=planner.validate(work.id().toString(),input,proposals);
                if(pipeline(j.request()))FeedbackNarrativePolicy.validate(input,proposals);
                FeedbackRepresentativeReview.validate(input,proposals);
                boolean accepted=store.complete(work,objects.put(id,result,control));
                if(input.correction()!=null)com.tianmu.agent.harness.trace.TraceAttributes.apply(io.opentelemetry.api.trace.Span.current(),Map.of("correction.state",accepted?"ACCEPTED":"NOT_ACCEPTED"));
                if(accepted && !cacheHit && reuseKey!=null && proposals.stream().noneMatch(p->p.selection()!=null && "EXCLUDED".equals(p.selection().coherence())))resultCache.put(reuseKey,j,input,proposals,reuseLease);
                com.tianmu.agent.harness.trace.TraceAttributes.apply(io.opentelemetry.api.trace.Span.current(),Map.of("analysis.result_accepted",accepted));return Optional.empty();
            }
            finishWithRecovery(j,token);
        } catch(FeedbackCorrectionException e) {
            com.tianmu.agent.evaluation.admission.EvaluationFeeGate.feedbackFailed(e.code(),diagnosticReason(e),diagnosticStage(work));
            com.tianmu.agent.harness.trace.TraceAttributes.apply(io.opentelemetry.api.trace.Span.current(),Map.of("analysis.result_accepted",false,"analysis.validation_issue",e.correction().issue()));
            if(token.cancelled())store.cancel(id);
            else if(work!=null && input!=null && work.attempts()<governance.maxAttempts())
                store.retry(work,e.code(),retryAt(work),governance.maxAttempts(),
                    objects.put(id,new Input(input.kind(),input.groups(),input.children(),null,nextCorrection(input,e.correction()))));
            else store.fail(id,e.code());
            return Optional.of(e);
        } catch(AgentException e) {
            // The compensation decision is made ONCE here, at the boundary that knows the typed
            // cause and the durable job's remaining budget, and then used for the record, the
            // enqueue time, the attempt ceiling, the stop cause and the trace. In evaluation mode
            // the policy answers this same call; in production the same helper applies the
            // historical three-attempt rule.
            var fault=com.tianmu.agent.model.TransportFailure.faultOf(e);
            var dispatchCall=com.tianmu.agent.model.TransportFailure.callOf(e);
            var j=store.get(id);
            long remaining=j==null?-1:Math.max(0,Duration.between(Instant.now(),j.deadline()).toMillis());
            var plan=work!=null && fault!=null
                    ? com.tianmu.agent.evaluation.admission.EvaluationFeeGate.planAnalysisRetry(
                            fault,dispatchCall,work.attempts(),governance.maxAttempts(),remaining)
                    : null;
            boolean compensated=plan!=null && plan.retryable();
            if (work != null) com.tianmu.agent.evaluation.admission.EvaluationFeeGate.feedbackFailed(
                    e.code(),plan!=null && !plan.retryable()?plan.reason():diagnosticReason(e),
                    diagnosticStage(work),compensated);
            if (plan != null) com.tianmu.agent.harness.trace.TraceAttributes.apply(
                    io.opentelemetry.api.trace.Span.current(),Map.of(
                            "analysis.retry_allowed",plan.retryable(),
                            "analysis.retry_wait_ms",plan.delayMillis(),
                            "analysis.retry_reason",plan.reason(),
                            "analysis.retry_ceiling",plan.maxAttempts(),
                            "analysis.deadline_remaining_ms",remaining));
            if(j!=null && reranked(j.request()) && work!=null && !token.cancelled()){
                if("ANALYSIS_LEASE_LOST".equals(e.code()))return Optional.of(e);
                if(Set.of("UNAUTHORIZED","AUTH_CONTEXT_EXPIRED","AUTHORIZATION_EXPIRED").contains(e.code()))
                    store.transitionClaim(work,Phase.WAITING_AUTH,null);
                else if(plan!=null && !plan.retryable())
                    store.transitionClaim(work,Phase.FAILED,plan.reason());
                else if(Set.of("BUSINESS_TIMEOUT","BUSINESS_UNAVAILABLE","OBJECT_STORE_UNAVAILABLE","STORAGE_UNAVAILABLE").contains(e.code()))
                    store.retry(work,e.code(),retryAt(work),governance.maxAttempts());
                else store.transitionClaim(work,Phase.FAILED,e.code());
                return Optional.of(e);
            }
            if(token.cancelled())store.cancel(id);
            else if(j!=null && Set.of("UNAUTHORIZED","AUTH_CONTEXT_EXPIRED","AUTHORIZATION_EXPIRED").contains(e.code()))
                store.phase(id,reranked(j.request()) && observed!=null?observed.version():j.version(),Phase.WAITING_AUTH);
            else if(work!=null && plan!=null){
                if(plan.retryable()){
                    if(store.retry(work,e.code(),Instant.now().plusMillis(plan.delayMillis()),plan.maxAttempts()))
                        return Optional.of(e);
                    // The grant was recorded before the enqueue; if the fence refused it, seal the
                    // envelope too so the unused grant cannot authorise a later unrelated attempt.
                    com.tianmu.agent.evaluation.admission.EvaluationFeeGate.feedbackFailed(
                            e.code(),plan.reason(),diagnosticStage(work),false);
                    store.fail(id,plan.reason());
                }
                else store.fail(id,plan.reason());
            }
            else if(work!=null && Set.of("MODEL_UNAVAILABLE","MODEL_ERROR","MODEL_CALL_TIMEOUT","INVALID_ANALYSIS","BUSINESS_TIMEOUT","BUSINESS_UNAVAILABLE","OBJECT_STORE_UNAVAILABLE","STORAGE_UNAVAILABLE").contains(e.code())){
                var schedule=durableSchedule(work.attempts(),governance.maxAttempts(),governance.retryStepSeconds(),governance.retryMaxDelaySeconds(),null,remaining);
                if(schedule.retryable())store.retry(work,e.code(),Instant.now().plusMillis(schedule.waitMillis()),governance.maxAttempts());
                else store.fail(id,schedule.reason());
            }
            else store.fail(id,e.code());
            return Optional.of(e);
        } catch(RuntimeException e){org.slf4j.LoggerFactory.getLogger(getClass()).warn("feedback_work_failed job={} type={} location={}",id,e.getClass().getSimpleName(),Arrays.stream(e.getStackTrace()).filter(f->f.getClassName().startsWith("com.tianmu.")).limit(5).toList());
            var job=store.get(id);
            if(job!=null && reranked(job.request()) && work!=null)store.transitionClaim(work,Phase.FAILED,"ANALYSIS_FAILED");
            else store.fail(id,"ANALYSIS_FAILED");
            return Optional.of(new AgentException("ANALYSIS_FAILED","Analysis work failed"));}
        finally {if(reuseLease!=null)reuseLease.close();if(registration!=null)registration.close();running.computeIfPresent(id,(key,active)->{active.remove(token);return active.isEmpty()?null:active;});}
        return Optional.empty();
    }
    private void confirmReranked(FeedbackJobStore.Job job,FeedbackJobStore.Work work,Input stored,CancellationToken token,Runnable accountAttempt){
        var control=new CallControl(min(job.deadline(),Instant.now().plus(policy.modelTimeout())),token,
                new FeedbackBudget(store,work,governance.tokenReservation()),accountAttempt)
                .withDispatchBarrier(()->source.authorize(job.owner(),job.request().query().videoId()));
        var input=new Input(WorkKind.CLASSIFY,stored.groups(),List.of(),job.video(),null,null,stored.rerankDegraded());
        String key=resultCache!=null && !stored.rerankDegraded() && !job.request().forceReanalysis()?resultCache.key(job,input):null;
        List<Proposal> proposals=List.of();
        FeedbackResultCache.Entry cached=key==null?null:resultCache.get(key,job);
        if(cached!=null)proposals=FeedbackResultCache.restore(input,cached);
        else if(store.get(job.id()).modelCalls()==0 && !input.groups().isEmpty()){
            try{
                reductionBarrier(control);
                proposals=com.tianmu.agent.harness.trace.TraceModelCall.call("feedback.model",
                        Map.of("analysis.job_id",job.id().toString(),"analysis.work_id",work.id().toString(),
                                "analysis.work_kind","CONFIRM_RERANKED","execution.attempt",work.attempts()),
                        ()->models.confirmReranked(input,control));
            }catch(AgentException failure){
                if(!Set.of("MODEL_UNAVAILABLE","MODEL_ERROR","MODEL_CALL_TIMEOUT","MODEL_OUTPUT_LIMIT","MODEL_CONTEXT_TOO_LARGE",
                        "MODEL_TOKEN_BUDGET_EXCEEDED","MODEL_CALL_BUDGET_EXCEEDED","MODEL_QUOTA_EXHAUSTED","MODEL_DISPATCH_ALREADY_RESERVED",
                        "INVALID_ANALYSIS").contains(failure.code()))throw failure;
                com.tianmu.agent.harness.trace.TraceAttributes.apply(io.opentelemetry.api.trace.Span.current(),Map.of("analysis.validation_issue",failure.code()));
                throw failure; // A provider failure must not become a successful empty report.
            }
        } else if(!input.groups().isEmpty()) {
            throw new AgentException("ANALYSIS_CONFIRMATION_UNAVAILABLE","Confirmation has no durable result; report generation did not complete");
        }
        var completion=new CallControl(job.deadline(),token)
                .withDispatchBarrier(()->source.authorize(job.owner(),job.request().query().videoId()));
        reductionBarrier(completion);
        var result=FeedbackRerankConfirmation.validate(work.id().toString(),input,proposals);
        if(!proposals.isEmpty() && result.topics().isEmpty())
            throw new AgentException("INVALID_ANALYSIS","No proposed topics passed evidence validation; no report was delivered");
        boolean completed=store.complete(work,objects.put(job.id(),result,completion));
        if(completed && cached==null && key!=null && !result.topics().isEmpty() && result.topics().size()==proposals.size())
            resultCache.put(key,job,input,proposals);
    }
    private void writeConfirmedReport(FeedbackJobStore.Job job,FeedbackJobStore.Work work,Input input,CancellationToken token,Runnable accountAttempt){
        var control=new CallControl(min(job.deadline(),Instant.now().plus(policy.modelTimeout())),token,
                new FeedbackBudget(store,work,governance.tokenReservation()),accountAttempt)
                .withDispatchBarrier(()->source.authorize(job.owner(),job.request().query().videoId()));
        reductionBarrier(control);
        var proposals=com.tianmu.agent.harness.trace.TraceModelCall.call("feedback.model",
                Map.of("analysis.job_id",job.id().toString(),"analysis.work_id",work.id().toString(),"analysis.work_kind","WRITE_REPORT"),
                ()->models.writeReport(input,control));
        var result=FeedbackReportWriting.validate(work.id().toString(),input,proposals);
        var completion=new CallControl(job.deadline(),token).withDispatchBarrier(()->source.authorize(job.owner(),job.request().query().videoId()));
        reductionBarrier(completion);store.complete(work,objects.put(job.id(),result,completion));
    }
    /** Retry deterministic reduction only, never a paid model call. */
    private void finishWithRecovery(FeedbackJobStore.Job initial,CancellationToken token){
        var control=new CallControl(initial.deadline(),token).withDispatchBarrier(()->source.authorize(initial.owner(),initial.request().query().videoId()));
        for(int attempt=1;attempt<=governance.maxAttempts();attempt++){
            reductionBarrier(control);
            try{var job=store.get(initial.id());if(job==null || !MemoryFeedbackJobStore.active(job.phase()))return;finishLevel(job,control);return;}
            catch(AgentException failure){
                if(!Set.of("OBJECT_STORE_UNAVAILABLE","STORAGE_UNAVAILABLE").contains(failure.code()) || attempt==governance.maxAttempts())throw failure;
                long delay=Math.min(governance.retryMaxDelaySeconds(),attempt*(long)governance.retryStepSeconds())*1000;
                delay=Math.min(delay,Math.max(0,Duration.between(Instant.now(),initial.deadline()).toMillis()));
                var wake=new java.util.concurrent.CountDownLatch(1);
                try(var registration=token.onCancel(wake::countDown)){wake.await(delay,java.util.concurrent.TimeUnit.MILLISECONDS);}
                catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new AgentException("CANCELLED","Reduction interrupted");}
                control.checkpoint();
            }
        }
    }
    private static void reductionBarrier(CallControl control){control.beforeDispatch();if(!Instant.now().isBefore(control.deadline()))throw new AgentException("DEADLINE_EXCEEDED","Reduction deadline exceeded");}
    private void finishLevel(FeedbackJobStore.Job job,CallControl control) {
        if(job==null || !MemoryFeedbackJobStore.active(job.phase()))return;
        if(pipeline(job.request())){finishPipeline(job,control);return;}
        if(job.snapshot().counts().total()==0){saveAsset(job,List.of(),control);return;}
        var rows=store.completedLevel(job.id(),0);
        if(rows.isEmpty())return;
        if(store.hasLevel(job.id(),1)){
            rows=store.completedLevel(job.id(),1);if(rows.isEmpty())return;
            if(rows.size()!=1)throw new AgentException("STORAGE_CORRUPT","Expected one code aggregation result");
        }
        if(rows.size()==1){
            var root=objects.get(rows.get(0).result(),ResultNode.class);
            if(root.covered()!=job.snapshot().counts().total() || root.authorCovered()!=job.snapshot().counts().authorComments()+job.snapshot().counts().authorDanmaku())
                throw new AgentException("INVALID_ANALYSIS","Root coverage differs from snapshot");
            saveAsset(job,List.of(rows.get(0).result()),control);return;
        }
        // One deterministic fold by stable topic key. Historical leaf detail stays in its own result object.
        var children=new ArrayList<Topic>();
        for(var row:rows)children.addAll(objects.get(row.result(),ResultNode.class).topics());
        // Store references and weights, not another potentially huge copy of all accepted prose.
        var compact=children.stream().map(t->new Topic(t.id(),t.title(),"","",t.members(),t.messages(),t.authorMessages())).toList();
        var prepared=objects.put(job.id(),new Input(WorkKind.MERGE,List.of(),compact,null),control);reductionBarrier(control);store.planLevel(job.id(),job.version(),1,List.of(prepared));
    }
    private void finishPipeline(FeedbackJobStore.Job job,CallControl control) {
        if(reranked(job.request())){
            var completed=store.completedLevel(job.id(),0);
            if(store.hasLevel(job.id(),1)){
                var written=store.completedLevel(job.id(),1);
                if(written.size()==1)saveAsset(job,List.of(written.get(0).result()),control);
            }else if(completed.size()==1){
                var topics=objects.get(completed.get(0).result(),ResultNode.class).topics();
                if(topics.isEmpty()){saveAsset(job,List.of(completed.get(0).result()),control);return;}
                var evidence=objects.get(completed.get(0).input(),Input.class).groups();
                var prepared=objects.put(job.id(),new Input(WorkKind.MERGE,evidence,topics,job.video()),control);
                reductionBarrier(control);store.planLevel(job.id(),job.version(),1,List.of(prepared));
            }
            return;
        }
        if(job.snapshot().counts().total()==0){saveAsset(job,List.of(),control);return;}
        int level=0;while(store.hasLevel(job.id(),level+1))level++;
        var rows=store.completedLevel(job.id(),level);if(rows.isEmpty())return;
        if(FeedbackCompression.FIVE_VERSION.equals(job.request().rulesVersion()) && level==0){
            long covered=0,authors=0;var roots=new ArrayList<Blob>();
            for(var row:rows){var node=objects.get(row.result(),ResultNode.class);covered+=node.covered();authors+=node.authorCovered();roots.add(row.result());}
            if(covered!=job.snapshot().counts().total() || authors!=job.snapshot().counts().authorComments()+job.snapshot().counts().authorDanmaku())throw new AgentException("INVALID_ANALYSIS","Bucket coverage differs from snapshot");
            if(models.representativeReviewEnabled()){
                var children=new ArrayList<Topic>();var groups=new ArrayList<Group>();
                for(var row:rows){children.addAll(objects.get(row.result(),ResultNode.class).topics());groups.addAll(objects.get(row.input(),Input.class).groups());}
                var prepared=objects.put(job.id(),new Input(WorkKind.MERGE,groups,children,job.video()),control);reductionBarrier(control);store.planLevel(job.id(),job.version(),1,List.of(prepared));
            }else saveAsset(job,roots,control);return;
        }
        if(rows.size()==1 && level>0){
            var result=objects.get(rows.get(0).result(),ResultNode.class);
            if(result.covered()!=job.snapshot().counts().total() || result.authorCovered()!=job.snapshot().counts().authorComments()+job.snapshot().counts().authorDanmaku())
                throw new AgentException("INVALID_ANALYSIS","Report synthesis coverage differs from shared snapshot");
            saveAsset(job,List.of(rows.get(0).result()),control);return;
        }
        if(level>=16)throw new AgentException("FULL_ANALYSIS_TOO_LARGE","Report reduction exceeded bounded depth");
        var children=new ArrayList<Topic>();for(var row:rows)children.addAll(objects.get(row.result(),ResultNode.class).topics());
        var inputs=FeedbackSynthesis.batches(children,objects::bytes).stream().map(input->objects.put(job.id(),input,control)).toList();
        reductionBarrier(control);store.planLevel(job.id(),job.version(),level+1,inputs);
    }
    static Correction nextCorrection(Input input,Correction correction){int round=input.correction()==null?1:input.correction().round()==0?0:input.correction().round()+1;return new Correction(correction.previousTopics(),correction.missing(),correction.duplicates(),correction.unknown(),correction.issue(),round);}
    static Map<String,Object> correctionAttributes(Input input){var c=input.correction();if(c==null)return Map.of("correction.state","NOT_APPLICABLE");var attrs=new HashMap<String,Object>();attrs.put("correction.state","REQUESTED");attrs.put("correction.kind",c.issue().startsWith("REPRESENTATIVE_")?"THEME_REVIEW":"ANALYSIS_VALIDATION");attrs.put("correction.round_state",c.round()==0?"LEGACY_UNKNOWN":"RECORDED");if(c.round()>0)attrs.put("correction.round",c.round());return attrs;}
    private Instant retryAt(FeedbackJobStore.Work work){
        var schedule=durableSchedule(work.attempts(),governance.maxAttempts(),governance.retryStepSeconds(),
                governance.retryMaxDelaySeconds(),null,-1);
        com.tianmu.agent.harness.trace.TraceAttributes.apply(io.opentelemetry.api.trace.Span.current(),
                Map.of("analysis.retry_wait_ms",schedule.waitMillis(),"execution.retryable",schedule.retryable()));
        return Instant.now().plusMillis(schedule.waitMillis());
    }
    /**
     * One durable retry decision: how long to wait, whether the entry may be retried at all, and the
     * fixed reason when it may not. A wait that cannot be honoured is refused here rather than
     * silently shortened; callers must use {@code retryable}, not just {@code waitMillis}.
     */
    record Schedule(long waitMillis,boolean retryable,String reason){}
    static Schedule durableSchedule(int attempts,int maxAttempts,int stepSeconds,int maxDelaySeconds,
            com.tianmu.agent.model.TransportFault fault,long remainingMillis){
        boolean attemptsLeft=attempts<maxAttempts;
        if(fault==null){
            long wait=attemptsLeft?Math.min(maxDelaySeconds,attempts*(long)stepSeconds)*1000:0;
            if(attemptsLeft && remainingMillis>=0 && wait>=remainingMillis)
                return new Schedule(0,false,"RETRY_BEYOND_DEADLINE");
            return new Schedule(wait,attemptsLeft,attemptsLeft?"RETRYABLE_BACKOFF":"ATTEMPTS_EXHAUSTED");
        }
        if(!fault.recoverable())
            return new Schedule(0,false,"NOT_RECOVERABLE_"+fault.kind().name());
        if(!attemptsLeft)
            return new Schedule(0,false,"ATTEMPTS_EXHAUSTED");
        long wait=com.tianmu.agent.model.ModelRecovery.compensationDelayMillis(fault,remainingMillis);
        if(wait==com.tianmu.agent.model.ModelRecovery.UNPAYABLE_DELAY){
            // The provider asked for longer than one logical call may wait. Never schedule a
            // shortened retry: it would look like the provider's interval had been honoured.
            return new Schedule(0,false,"RETRY_AFTER_BEYOND_WAIT_BUDGET");
        }
        return new Schedule(wait,true,"RECOVERABLE_"+fault.kind().name());
    }
    static Schedule durableSchedule(int attempts,int maxAttempts,int stepSeconds,int maxDelaySeconds,
            com.tianmu.agent.model.TransportFault fault){
        return durableSchedule(attempts,maxAttempts,stepSeconds,maxDelaySeconds,fault,-1);
    }
    private static String topicKey(Topic t){return t.id().substring(t.id().lastIndexOf(':')+1);}
    private static List<Topic> combine(List<Topic> topics){
        var grouped=new LinkedHashMap<String,List<Topic>>();
        for(var t:topics)grouped.computeIfAbsent(topicKey(t),ignored->new ArrayList<>()).add(t);
        return grouped.entrySet().stream().map(entry->{var rows=entry.getValue();
            return new Topic(entry.getKey(),rows.get(0).title(),
                    FeedbackTopicNotes.present(rows.stream().map(Topic::observation).toList(),2400,"观察"),
                    FeedbackTopicNotes.present(rows.stream().map(Topic::recommendation).toList(),1200,"建议"),
                    rows.stream().map(Topic::id).toList(),rows.stream().mapToLong(Topic::messages).reduce(0,Math::addExact),
                    rows.stream().mapToLong(Topic::authorMessages).reduce(0,Math::addExact));
        }).toList();
    }
    private void saveAsset(FeedbackJobStore.Job j,List<Blob> roots,CallControl control) {
        var batches=store.completedLevel(j.id(),0).stream().map(w->objects.get(w.result(),ResultNode.class)).toList();
        var asset=new Asset(j.id(),j.runId(),j.owner().tenantId(),j.owner().userId(),j.request(),j.snapshot(),roots,j.model(),j.policyHash(),j.video(),
                batches.stream().map(b->b.topics().size()).toList());
        var prepared=objects.put(j.id(),asset,control);reductionBarrier(control);
        if(store.ready(j.id(),j.version(),prepared)){completed.put(cacheKey(j),batches);directory.invalidate(j.id());}
    }
    public Asset asset(UUID id,AccessScope caller,Request expected) {
        var j=owned(id,caller);if(j.phase()!=Phase.READY || j.asset()==null)throw new AgentException("ANALYSIS_NOT_READY","Analysis is not complete");
        Asset asset=objects.get(j.asset(),Asset.class);asset.requireCompatible(caller,expected);
        if(!asset.model().equals(models.modelName()) || !asset.policyHash().equals(policyHash(asset.request())))throw new AgentException("RESOURCE_VERSION_MISMATCH","Analysis rules or model changed");
        return asset;
    }
    public List<Topic> topics(Asset asset){return FeedbackCompression.FIVE_VERSION.equals(asset.request().rulesVersion())?asset.roots().stream().flatMap(root->objects.get(root,ResultNode.class).topics().stream()).toList():asset.roots().isEmpty()?List.of():objects.get(asset.roots().get(0),ResultNode.class).topics();}
    public Asset historicalAsset(UUID id,AccessScope caller){
        var job=owned(id,caller);if(job.phase()!=Phase.READY || job.asset()==null)throw new AgentException("RESULT_NOT_FOUND","Completed analysis not found");
        var asset=objects.get(job.asset(),Asset.class);asset.requireCompatible(caller,asset.request());return asset;
    }
    public Map<String,Object> search(Asset asset,String query,int offset,int limit){
        representativeReadBarrier(asset);
        if(query==null || query.isBlank() || query.length()>120 || offset<0 || offset>100000 || limit<1 || limit>10)throw new AgentException("INVALID_ARGUMENTS","Invalid feedback search");
        var literal=java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(query.strip()),java.util.regex.Pattern.CASE_INSENSITIVE|java.util.regex.Pattern.UNICODE_CASE);
        int matches=0;var selected=new ArrayList<Unit>();
        for(var chunk:asset.snapshot().chunks())for(var unit:objects.get(chunk,Unit[].class)){
            if(literal.matcher(unit.text()).find() || literal.matcher(unit.replyContext()).find()){
                if(matches>=offset && selected.size()<limit)selected.add(unit);matches++;
            }
        }
        var wanted=selected.stream().map(Unit::id).collect(java.util.stream.Collectors.toSet());var leafByOriginal=new HashMap<String,String>();
        for(var work:wanted.isEmpty()?List.<FeedbackJobStore.Work>of():store.completedLevel(asset.jobId(),0)){
            var input=objects.get(work.input(),Input.class);var result=objects.get(work.result(),ResultNode.class);
            for(var topic:result.topics())for(var group:input.groups())if(topic.members().contains(group.id()))for(String original:group.originalIds())if(wanted.contains(original))leafByOriginal.put(original,topic.id());
            if(leafByOriginal.size()==wanted.size())break;
        }
        if(leafByOriginal.size()!=wanted.size())throw new AgentException("STORAGE_CORRUPT","Search hit lacks accepted classification provenance");
        var records=selected.stream().map(u->{var row=new LinkedHashMap<String,Object>(originalView(u));row.put("topic_id",leafByOriginal.get(u.id()));
            String text=literal.matcher(u.text()).find()?u.text():u.replyContext();var hit=literal.matcher(text);hit.find();
            int from=Math.max(0,hit.start()-60),to=Math.min(text.length(),hit.end()+60);
            if(from>0 && Character.isLowSurrogate(text.charAt(from)))from--;if(to<text.length() && Character.isLowSurrogate(text.charAt(to)))to++;
            row.put("match_excerpt",text.substring(from,to));return row;}).toList();
        int next=Math.min(matches,offset+records.size());
        var result=new LinkedHashMap<String,Object>(Map.of("query",query,"matches",records,"matched_records",matches,"snapshot_counts",asset.snapshot().counts(),"request",asset.request(),"data_as_of",asset.snapshot().dataAsOf(),
                "coverage","MATCHED_RECORDS_ONLY","match_method","LITERAL_TEXT_OR_REPLY_CONTEXT","next_offset",next,"complete",next==matches));
        result.put("reply_context_scope","PARENT_CHAIN_ONLY");result.put("child_reply_presence","NOT_QUERIED");
        return com.tianmu.agent.core.LookupFacts.normalize(result);
    }
    public Map<String,Object> notes(Asset asset,int offset,int limit){
        if(offset<0 || limit<1 || limit>10)throw new AgentException("INVALID_ARGUMENTS","Invalid observation page");
        if(asset.observationCounts()==null){
            // Old assets have no counts: stream only through the requested page, without rewriting history.
            var topics=store.completedLevel(asset.jobId(),0).stream().flatMap(w->objects.get(w.result(),ResultNode.class).topics().stream()).iterator();
            int from=0;while(from<offset && topics.hasNext()){topics.next();from++;}
            return page("observations",topics,from,limit,FeedbackAnalysisService::topicView);
        }
        var counts=asset.observationCounts();
        int total=counts.stream().mapToInt(Integer::intValue).sum(),from=Math.min(offset,total),to=Math.min(total,from+limit);
        if(from==total)return Map.of("observations",List.of(),"next_offset",total,"complete",true);
        int first=0,start=0;
        while(start+counts.get(first)<=from){start+=counts.get(first);first++;}
        int last=first,end=start;
        while(end<to){end+=counts.get(last);last++;}
        final int firstBatch=first;
        var batches=store.completedRange(asset.jobId(),0,first,last-first);
        if(batches.size()!=last-first)throw new AgentException("STORAGE_CORRUPT","Observation index differs from accepted batches");
        for(int i=0;i<batches.size();i++)if(batches.get(i).ordinal()!=first+i)
            throw new AgentException("STORAGE_CORRUPT","Observation batch sequence is incomplete");
        // The durable ledger supplies ordered references; only intersecting result objects are fetched.
        var topics=new AbstractList<Topic>(){
            int loaded=-1;List<Topic> current;
            public int size(){return total;}
            public Topic get(int index){
                Objects.checkIndex(index,total);int start=0;
                for(int batch=0;batch<counts.size();batch++){
                    int end=start+counts.get(batch);
                    if(index<end){
                        if(loaded!=batch){
                            current=objects.get(batches.get(batch-firstBatch).result(),ResultNode.class).topics();loaded=batch;
                            if(current.size()!=counts.get(batch))throw new AgentException("STORAGE_CORRUPT","Observation count differs from accepted result");
                        }
                        return current.get(index-start);
                    }
                    start=end;
                }
                throw new IndexOutOfBoundsException(index);
            }
        };
        return page("observations",topics,offset,limit,FeedbackAnalysisService::topicView);
    }
    public byte[] report(Asset asset){return FeedbackReportRenderer.render(reportDocument(asset));}
    public FeedbackReportDocument reportDocument(Asset asset){
        if(FeedbackCompression.representativeVersion(asset.request().rulesVersion()))throw new AgentException("STRUCTURED_REPORT_REQUIRED","Render the persisted representative report JSON");
        var roots=topics(asset);var graph=new LinkedHashMap<String,Topic>();
        var leaves=new LinkedHashMap<String,List<Group>>();var loaded=new HashSet<UUID>();
        var batches=store.completedLevel(asset.jobId(),0);
        if(asset.snapshot().counts().total()>0 && batches.isEmpty())throw new AgentException("STORAGE_CORRUPT","Accepted batch notes are missing");
        for(var work:batches){
            loaded.add(work.id());var input=objects.get(work.input(),Input.class);var result=objects.get(work.result(),ResultNode.class);
            for(var topic:result.topics()){
                graph.put(topic.id(),topic);
                leaves.put(topic.id(),input.groups().stream().filter(g->topic.members().contains(g.id())).toList());
            }
        }
        var pending=new ArrayDeque<Topic>(roots);var visited=new HashSet<String>();
        while(!pending.isEmpty()){
            var topic=pending.remove();if(!visited.add(topic.id()))throw new AgentException("STORAGE_CORRUPT","Cyclic report topic references");
            graph.putIfAbsent(topic.id(),topic);if(leaves.containsKey(topic.id()))continue;
            for(var id:topic.members()){
                if(!graph.containsKey(id)){
                    var work=topicWork(asset,id);
                    if(loaded.add(work.id()))for(var child:objects.get(work.result(),ResultNode.class).topics())graph.put(child.id(),child);
                }
                var child=graph.get(id);if(child==null)throw new AgentException("STORAGE_CORRUPT","Missing report child topic");pending.add(child);
            }
        }
        var daily=new TreeMap<String,Long>();
        for(var chunk:asset.snapshot().chunks())for(Unit unit:objects.get(chunk,Unit[].class))if(unit.createdAt()!=null)daily.merge(unit.createdAt().atZone(DanmakuTypes.ZONE).toLocalDate().toString(),1L,Long::sum);
        // All-retained ranges may span years; collapse older days into monthly buckets before rendering.
        if(daily.size()>90){var monthly=new TreeMap<String,Long>();daily.forEach((day,n)->monthly.merge(day.substring(0,7),n,Long::sum));daily=monthly;}
        return FeedbackReportDocument.build(asset,roots,graph,leaves,daily);
    }
    public FeedbackReportJson compressedReport(Asset asset,FeedbackCompression.Material material){
        if(!FeedbackCompression.representativeVersion(asset.request().rulesVersion()))throw new AgentException("INVALID_EVIDENCE","Representative analysis required");
        return FeedbackReportJson.build(asset,material,topics(asset),topic->representativeGroups(asset,topic,new HashSet<>()));
    }
    private List<Group> representativeGroups(Asset asset,Topic topic,Set<String> seen){
        if(!seen.add(topic.id()))throw new AgentException("STORAGE_CORRUPT","Cyclic report references");
        var work=topicWork(asset,topic.id());var input=objects.get(work.input(),Input.class);
        if(work.kind()==WorkKind.CLASSIFY)return input.groups().stream().filter(g->topic.members().contains(g.id())).toList();
        var groups=new ArrayList<Group>();for(var id:topic.members()){var childWork=topicWork(asset,id);var child=objects.get(childWork.result(),ResultNode.class).topics().stream().filter(t->t.id().equals(id)).findFirst().orElseThrow(()->new AgentException("STORAGE_CORRUPT","Missing child topic"));groups.addAll(representativeGroups(asset,child,seen));}return groups;
    }
    public Map<String,Object> read(Asset asset,String section,int offset,int limit) {
        return read(asset,section,null,offset,limit);
    }
    private FeedbackJobStore.Work topicWork(Asset asset,String topic){
        try{
            int at=topic.lastIndexOf(":T");var work=store.work(UUID.fromString(topic.substring(0,at)));
            if(work==null || !work.jobId().equals(asset.jobId()) || !work.state().equals("COMPLETE"))throw new IllegalArgumentException();return work;
        }catch(RuntimeException invalid){throw new AgentException("RESULT_NOT_FOUND","Topic is not part of this analysis");}
    }
    public Topic topic(Asset asset,String id){return objects.get(topicWork(asset,id).result(),ResultNode.class).topics().stream().filter(t->t.id().equals(id)).findFirst().orElseThrow(()->new AgentException("RESULT_NOT_FOUND","Topic not found"));}
    private static String preview(String s,int max){return s.substring(0,s.offsetByCodePoints(0,Math.min(max,s.codePointCount(0,s.length()))));}
    private static Map<String,Object> topicView(Topic t){return Map.of("id",t.id(),"title",t.title(),"observation",t.observation(),"recommendation",t.recommendation(),"messages",t.messages(),"author_messages",t.authorMessages());}
    private static Map<String,Object> groupView(Group g){return Map.of("id",g.id(),"source",g.source().name(),"text_preview",preview(g.text(),240),"context_preview",preview(g.replyContext(),240),"messages",g.messages(),"author",g.author());}
    private static Map<String,Object> originalView(Unit u){var m=new LinkedHashMap<String,Object>();m.put("id",u.id());m.put("source",u.source().name());m.put("text_preview",preview(u.text(),240));m.put("context_preview",preview(u.replyContext(),240));m.put("author",u.author());m.put("playback_ms",u.playbackMs());return m;}
    private static <T> Map<String,Object> page(String key,List<T> all,int offset,int limit,java.util.function.Function<T,Map<String,Object>> view){
        int from=Math.min(offset,all.size());
        return page(key,all.listIterator(from),from,limit,view);
    }
    private static <T> Map<String,Object> page(String key,Iterator<T> items,int from,int limit,java.util.function.Function<T,Map<String,Object>> view){
        int end=from,bytes=0;var out=new ArrayList<Map<String,Object>>();boolean withheld=false;
        while(out.size()<limit && items.hasNext()){
            var item=view.apply(items.next());int n=PRESENTATION.valueToTree(item).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if(!out.isEmpty() && bytes+n>16000){withheld=true;break;}
            out.add(item);bytes+=n;end++;
        }
        return Map.of(key,out,"next_offset",end,"complete",!withheld && !items.hasNext());
    }
    public Map<String,Object> originalText(Asset asset,String topicId,String originalId,int offset,int limit){
        representativeReadBarrier(asset);
        var selected=topic(asset,topicId);var work=topicWork(asset,topicId);
        if(work.kind()!=WorkKind.CLASSIFY || objects.get(work.input(),Input.class).groups().stream().filter(g->selected.members().contains(g.id())).noneMatch(g->g.originalIds().contains(originalId)))throw new AgentException("RESULT_NOT_FOUND","Original is outside this leaf topic");
        for(Blob chunk:asset.snapshot().chunks())for(Unit unit:objects.get(chunk,Unit[].class))if(unit.id().equals(originalId)){
            try{var visible=new LinkedHashMap<String,Object>();visible.put("id",unit.id());visible.put("source",unit.source());visible.put("text",unit.text());visible.put("reply_context",unit.replyContext());visible.put("author",unit.author());visible.put("playback_ms",unit.playbackMs());visible.put("created_at",unit.createdAt());
                return Map.of("original_id",originalId,"format","json","page",com.tianmu.agent.resource.TextPage.read(PRESENTATION.writeValueAsString(visible),offset,limit));}
            catch(com.fasterxml.jackson.core.JsonProcessingException invalid){throw new AgentException("STORAGE_CORRUPT","Invalid original");}
        }
        throw new AgentException("STORAGE_CORRUPT","Original not found");
    }
    private static void representativeReadBarrier(Asset asset){if(FeedbackCompression.representativeVersion(asset.request().rulesVersion()))throw new AgentException("REPRESENTATIVE_ONLY","This analysis exposes sealed representatives; full-original model expansion is disabled");}
    public Map<String,Object> read(Asset asset,String section,String topicId,int offset,int limit) {
        return PRESENTATION.convertValue(readRaw(asset,section,topicId,offset,limit),new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){});
    }
    private Map<String,Object> readRaw(Asset asset,String section,String topicId,int offset,int limit) {
        if(section.equals("originals") || section.equals("original_text"))representativeReadBarrier(asset);
        if(offset<0 || limit<1 || limit>10)throw new AgentException("INVALID_ARGUMENTS","Invalid analysis result page");
        if(section.equals("summary")){
            if(reranked(asset.request())){
                var method=new LinkedHashMap<>(representativeMethod.apply(asset.jobId()));
                long confirmed=topics(asset).stream().flatMap(topic->representativeGroups(asset,topic,new HashSet<>()).stream())
                        .flatMap(group->group.originalIds().stream()).distinct().count();
                method.put("confirmed_records",confirmed);
                method.put("unclassified",((Number)method.get("eligible")).longValue()-confirmed);
                return Map.of("job_id",asset.jobId(),"status","READY","method",method,"request",asset.request(),
                        "data_as_of",asset.snapshot().dataAsOf(),"model",asset.model(),"grounding",asset.request().grounding(),
                        "limitations","Topic counts cover confirmed evidence only; unconfirmed feedback remains in the snapshot.");
            }
            if(FeedbackCompression.FIVE_VERSION.equals(asset.request().rulesVersion()))return Map.of("job_id",asset.jobId(),"status","READY","assigned_counts",asset.snapshot().counts(),"method",representativeMethod.apply(asset.jobId()),"request",asset.request(),"data_as_of",asset.snapshot().dataAsOf(),"model",asset.model(),"grounding",asset.request().grounding(),"limitations","Assigned counts are approximate vector-bucket membership; unclassified feedback is excluded from these counts. The model did not read every original.");
            return Map.of("job_id",asset.jobId(),"status","READY","counts",asset.snapshot().counts(),"request",asset.request(),"data_as_of",asset.snapshot().dataAsOf(),"model",asset.model(),"grounding",asset.request().grounding(),"limitations",FeedbackCompression.representativeVersion(asset.request().rulesVersion())?"Representative-based interpretation; full original texts were not read. Counts represent cluster membership, not individually verified semantic agreement.":"Coverage is checked by code; topic meaning is model-generated. Sampled video frames do not verify sound or continuous actions.");
        }
        if(section.equals("children")){
            if(topicId==null)throw new AgentException("INVALID_ARGUMENTS","Select a topic before reading its children");
            var selected=topic(asset,topicId);var work=topicWork(asset,topicId);
            if(work.kind()==WorkKind.MERGE)
                return page("topics",selected.members(),offset,limit,id->topicView(topic(asset,id)));
            var input=objects.get(work.input(),Input.class);var groups=input.groups().stream().filter(g->selected.members().contains(g.id())).toList();
            return page("groups",groups,offset,limit,FeedbackAnalysisService::groupView);
        }
        if(section.equals("originals")){
            if(topicId==null)throw new AgentException("INVALID_ARGUMENTS","Select a leaf topic before reading originals");
            var selected=topic(asset,topicId);var work=topicWork(asset,topicId);
            if(work.kind()!=WorkKind.CLASSIFY)throw new AgentException("INVALID_ARGUMENTS","Descend through children to a leaf topic first");
            var ids=objects.get(work.input(),Input.class).groups().stream().filter(g->selected.members().contains(g.id())).flatMap(g->g.originalIds().stream()).toList();
            int from=Math.min(offset,ids.size()),end=Math.min(ids.size(),from+limit);var wanted=new HashSet<>(ids.subList(from,end));Map<String,Unit> found=new HashMap<>();
            for(Blob chunk:asset.snapshot().chunks()){
                for(Unit unit:objects.get(chunk,Unit[].class))if(wanted.contains(unit.id()))found.put(unit.id(),unit);
                if(found.size()==wanted.size())break;
            }
            if(found.size()!=wanted.size())throw new AgentException("STORAGE_CORRUPT","Original evidence coverage mismatch");
            return Map.of("originals",ids.subList(from,end).stream().map(found::get).map(FeedbackAnalysisService::originalView).toList(),"next_offset",end,"complete",end==ids.size());
        }
        if(!section.equals("topics"))throw new AgentException("INVALID_ARGUMENTS","Read summary, topics, children or originals");
        return page("topics",topics(asset),offset,limit,FeedbackAnalysisService::topicView);
    }
    /** Fixed-enum reason for the evaluation observer; never the raw exception text. */
    private static String diagnosticReason(AgentException failure) {
        if (failure instanceof FeedbackCorrectionException correction)
            return safeReason(correction.correction().issue());
        // Typed transport cause, when the client recorded one at the boundary that knew it. The
        // fixed enum is already diagnostic-safe, so the reason does not depend on message prose or
        // on trace details being enabled.
        com.tianmu.agent.model.TransportFault fault = com.tianmu.agent.model.TransportFailure.faultOf(failure);
        if (fault != null) return fault.kind().name();
        String message = failure.getMessage() == null ? "" : failure.getMessage();
        var provider = java.util.regex.Pattern.compile(
                "^Provider analysis validation failed: ([A-Z0-9_]{1,64})(?:\\s.*)?$").matcher(message);
        if (provider.matches()) return safeReason(provider.group(1));
        String planner = "Planner rejected: ";
        if (message.startsWith(planner)) return safeReason(message.substring(planner.length()));
        return switch (message) {
            case "Cached analysis failed current evidence validation" -> "CACHED_ANALYSIS_REJECTED";
            case "No proposed topics passed evidence validation; no report was delivered" -> "CONFIRMATION_EMPTY";
            case "Root coverage differs from snapshot" -> "ROOT_COVERAGE";
            case "Bucket coverage differs from snapshot" -> "BUCKET_COVERAGE";
            case "Report synthesis coverage differs from shared snapshot" -> "SYNTHESIS_COVERAGE";
            case "Incomplete report writing" -> "REPORT_TOPIC_COUNT";
            case "Unknown report topic" -> "REPORT_TOPIC_ALIAS";
            case "Invalid report prose" -> "REPORT_PROSE";
            case "Invalid confirmation schema" -> "CONFIRMATION_SCHEMA";
            default -> "UNCLASSIFIED";
        };
    }
    private static String diagnosticStage(FeedbackJobStore.Work work) {
        return work == null ? "UNKNOWN" : work.kind().name() + ":" + work.ordinal() + ":attempt" + work.attempts();
    }
    private static String safeReason(String reason) {
        if (reason == null) return "UNCLASSIFIED";
        String text = reason.trim();
        return text.matches("[A-Z0-9_]{1,64}") ? text : "UNCLASSIFIED";
    }
    private static Instant min(Instant a,Instant b){return a.isBefore(b)?a:b;}
}
