package com.tianmu.agent.application;

import com.tianmu.agent.core.*;
import com.tianmu.agent.runtime.RunState;
import com.tianmu.agent.runtime.store.ReportStore;
import java.util.Map;

public final class ReportArtifacts {
    private final ReportStore reports;
    private final BusinessEvidencePolicy policy = new BusinessEvidencePolicy();
    public ReportArtifacts(ReportStore reports) { this.reports = reports; }
    public DanmakuTypes.ReportRef save(RunState run,String evidenceId,byte[] html){
        return save(run,evidenceId,html,null);
    }
    DanmakuTypes.ReportRef saveRepresentative(RunState run,String evidenceId,byte[] html,long eligible){
        return save(run,evidenceId,html,eligible);
    }
    private DanmakuTypes.ReportRef save(RunState run,String evidenceId,byte[] html,Long eligible){
        var value = run.execution().evidence().get(evidenceId);
        if (value == null || !value.owner().equals(run.owner) || !value.runId().equals(run.id))
            throw new AgentException("RESULT_NOT_FOUND", "Result is not accessible in this run");
        if(value.feedback()!=null){if((eligible==null?value.feedback().counts().total():eligible)==0)throw new AgentException("RESULT_NOT_FOUND","Empty feedback has no report artifact");FeedbackTaskPolicy.require(run.task()==null?null:run.task().specification(),value.feedback().request());if(!run.task().specification().reading().reportRequired())throw new AgentException("TASK_CONSTRAINT_VIOLATION","Report was not requested");}
        else if (value.videoContent() != null && run.task()!=null && run.task().specification().analysis()!=null
                && run.task().specification().analysis().sources().equals(java.util.Set.of(AnalysisContract.Source.VIDEO))
                && run.task().specification().analysis().reportRequired())
            policy.checkVideoQuery(run,value.videoContent().videoId(),value.videoContent().startMs(),value.videoContent().endMs());
        else throw new AgentException("INVALID_EVIDENCE", "Report evidence differs from the requested artifact");
        if (reports == null) throw new AgentException("STORAGE_REQUIRED", "Report storage unavailable");
        var ref = reports.saveReport(run.id, run.owner, evidenceId, html);
        run.checkpoint(); run.execution().reportReady(evidenceId);
        run.emit("ARTIFACT_READY", Map.of("artifact_id", ref.artifactId(), "url", ref.url(), "media_type", "text/html"));
        return ref;
    }
}
