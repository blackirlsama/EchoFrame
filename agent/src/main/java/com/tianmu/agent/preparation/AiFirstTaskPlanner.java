package com.tianmu.agent.preparation;

import com.tianmu.agent.application.PreparationContextResolver.PlannerContext;
import com.tianmu.agent.application.ResourceSelection;
import com.tianmu.agent.core.*;
import com.tianmu.agent.core.AnalysisContract.Source;
import com.tianmu.agent.core.PreparationTypes.*;
import com.tianmu.agent.core.TaskTypes.Specification;
import com.tianmu.agent.query.VideoSearchPort;
import java.time.*;
import java.util.*;
import java.util.function.LongFunction;
import java.util.regex.Pattern;

/** Converts an untrusted plan into an executable specification using authorized host facts. */
final class AiFirstTaskPlanner {
    private static final Set<String> ANALYSIS = Set.of("audience-report", "comment-analysis", "danmaku-analysis",
            "video-content", "video-metrics");
    private static final Set<String> DRAFTS = Set.of("smart-comment", "smart-danmaku");
    private static final String DATE = "(?:\\d{4}[-年/])?\\d{1,2}(?:[-月./])\\d{1,2}(?:日|号)?";
    private static final Pattern ONE_SIDED = Pattern.compile("(?:从|自)\\s*" + DATE
            + "(?:[ T]+\\d{1,2}:\\d{2}(?::\\d{2})?)?\\s*(?:开始|起|以来)?(?=[，。；！？,;!?]|$)");
    private static final Pattern END = Pattern.compile("(?:到|至)(?:今|现在|目前|当下|截稿|发稿|"
            + DATE + ")|(?:为止|截至|截止到?)");
    private static final Pattern MONTH_DAY_SPAN = Pattern.compile(
            "(?<![\\d年])([1-9][0-9]?)月([1-9][0-9]?)(?:日|号)?\\s*(?:到|至|～|~|—|-)\\s*"
            + "([1-9][0-9]?)月([1-9][0-9]?)(?:日|号)?(?![0-9])");
    private static final Pattern SPECIFIED_YEAR = Pattern.compile("(?:去年|前年|上年|明年|后年|\\d{4}\\s*(?:年|[-./]))");
    private static final Pattern SOURCE_CHANGE = Pattern.compile(
            "评论|弹幕|(?:只|仅|单)(?:看|读|分析|读取|要)|不(?:看|读|用|要|需要)|别看|排除|换成");
    private final TaskMeaning meaning;

    AiFirstTaskPlanner(TaskMeaning meaning) {
        this.meaning = meaning;
    }

    record Outcome(IntentRecognition recognition, Specification specification, String clarification, String reason) {}
    private record Target(long id, String provenance, Long durationMs) {}

    static List<Long> explicitVideoIds(String query) {
        return DanmakuTarget.matcher(query).results().map(match -> {
            try {
                long id = Long.parseLong(match.group(1));
                if (id > 0) return id;
            } catch (NumberFormatException ignored) {
                // Out-of-range numeric text cannot identify a video.
            }
            throw new AgentException("INVALID_REQUEST", "Invalid explicit video ID");
        }).distinct().toList();
    }

    Outcome resolve(Input input, PreparationPlan plan, PlannerContext context, Long explicit,
                    LongFunction<Long> durationLookup) {
        var recognition = IntentCandidateCatalog.validate(input,
                new IntentRecognition(Intent.UNKNOWN, plan.primary(), plan.related(), input.intentCandidates()));
        var candidates = context.candidates().items();
        var matched = plan.matchedVideoIds();
        var available = new HashMap<Long, VideoSearchPort.Candidate>();
        for (var candidate : candidates) available.put(Long.parseLong(candidate.videoId()), candidate);
        if (matched.size() == 1 && !available.containsKey(matched.get(0))) {
            var trusted = target(input, context, explicit, List.of(), available, plan.continuePriorFocus());
            if (trusted != null && trusted.id() == matched.get(0)) matched = List.of();
        }
        if (!available.keySet().containsAll(matched))
            return clarify(recognition, "没能确认是哪条视频，请提供视频号或完整片名。", "INVALID_VIDEO_MATCH");

        String primary = plan.primary();
        boolean analysis = ANALYSIS.contains(primary);
        boolean draft = DRAFTS.contains(primary);
        if (analysis || draft) {
            if (explicit == null && context.filteredCandidates() && (context.candidates().hasMore() || candidates.size() > 1)) {
                String question = candidates.isEmpty() ? "找到了不止一条可能的视频，请补充完整片名或视频号。"
                        : ResourceSelection.candidateQuestion(candidates, context.candidates().hasMore());
                return clarify(recognition, question, "AMBIGUOUS_TARGET");
            }
            if (explicit == null && matched.size() > 1)
                return clarify(recognition, ResourceSelection.candidateQuestion(matched.stream().map(available::get).toList(), false),
                        "AMBIGUOUS_TARGET");
        }

        var target = target(input, context, explicit, matched, available, plan.continuePriorFocus());
        if (plan.needsClarification() && !(target != null && plan.issue() == ClarificationIssue.MISSING_FIELDS
                && plan.missingFields().equals(List.of("video_id")) && (analysis || draft)))
            return clarify(recognition, plan.clarificationQuestion(), plan.issue().name());
        if ("unknown".equals(primary))
            return clarify(recognition, "你想让我查什么，或帮你完成哪项工作？", "UNKNOWN_GOAL");
        if ("report-query".equals(primary) || "video-discovery".equals(primary)) {
            var fields = new LinkedHashMap<String, Object>();
            fields.put("selection_required", false);
            fields.put("report_reference_required", "report-query".equals(primary));
            boolean historicalQuotes = "report-query".equals(primary) && ResourceSelection.requestsQuotes(input.query());
            fields.put("historical_quotes_requested", historicalQuotes);
            if (historicalQuotes) {
                Long likes = ResourceSelection.exactHistoricalLikes(input.query());
                if (likes != null) fields.put("historical_quote_likes", likes);
                else {
                    Integer top = ResourceSelection.topLikedHistoricalQuotes(input.query());
                    if (top != null) fields.put("historical_quote_top_liked", top);
                }
            }
            if (target != null) fields.put("video_id", target.id());
            return ready(recognition, new Specification("resource.lookup", fields, Map.of()));
        }
        if (!analysis && !draft) return ready(recognition, new Specification("unclassified", Map.of(), Map.of()));

        if (target == null) {
            String question = candidates.isEmpty() ? "你想分析哪条视频？请告诉我视频号或片名。"
                    : ResourceSelection.recentQuestion(candidates, context.candidates().hasMore());
            return clarify(recognition, question, "MISSING_VIDEO");
        }
        if (draft) return draft(input, recognition, target);
        if (plan.sources().isEmpty())
            return clarify(recognition, "你想看评论、弹幕还是视频画面？", "MISSING_SOURCES");
        long id = target.id();
        var sources = refreshSources(input, plan, id);
        boolean text = sources.contains(Source.COMMENT) || sources.contains(Source.DANMAKU);
        if (text && !input.scope().videoIds().contains(id))
            throw new AgentException("FORBIDDEN", "Feedback access requires author permission for the selected video");

        boolean report = plan.deliveryMode() == DeliveryMode.REPORT;
        PlanPlaybackRange playback;
        try {
            playback = sources.contains(Source.VIDEO) ? playback(input, plan, target, report, durationLookup) : null;
        } catch (IllegalArgumentException invalid) {
            return clarify(recognition, "请给出片长内的播放起止位置，单次最多看 120 秒。", "INVALID_PLAYBACK_RANGE");
        }

        boolean screenTextOnly = "video-content".equals(primary) && sources.equals(Set.of(Source.VIDEO))
                && !report && playback != null && plan.screenTextOnly();
        var reading = new AnalysisContract(sources, report,
                playback == null ? null : playback.startMs(), playback == null ? null : playback.endMs(),
                plan.forceReanalysis(), plan.reportFocus(), sources.contains(Source.VIDEO) && plan.forceVideoRefresh(), screenTextOnly);
        var provenance = new LinkedHashMap<String, String>();
        provenance.put("video_id", target.provenance());
        provenance.put("sources", sources.equals(plan.sources()) ? "ai_planner" : "prior_focus_refresh");
        if (report) provenance.put("report_template", "skill_default");
        if (!text) {
            var fields = new LinkedHashMap<String, Object>();
            fields.put("video_id", id);
            if (playback != null) {
                fields.put("start_ms", playback.startMs());
                fields.put("end_ms", playback.endMs());
            }
            return ready(recognition, new Specification("video.content", fields, provenance, reading));
        }
        DanmakuTypes.Query dates;
        try {
            dates = feedbackRange(input, plan.timeRange(), id);
        } catch (AgentException invalid) {
            if (!"DATE_OUT_OF_RANGE".equals(invalid.code())) throw invalid;
            return clarify(recognition, TaskTimeText.REPORT_TIME_GUIDANCE, "INVALID_TIME_RANGE");
        } catch (IllegalArgumentException | DateTimeException invalid) {
            return clarify(recognition, "请确认反馈的开始和结束日期，结束时间需要晚于开始时间。", "INVALID_TIME_RANGE");
        }
        if ("video-metrics".equals(primary) && reading.sources().equals(Set.of(Source.DANMAKU))
                && !report && dates.start().equals(dates.start().toLocalDate().atStartOfDay())
                && dates.end().equals(dates.start().plusDays(1))) {
            return ready(recognition, new Specification("video.metric",
                    Map.of("video_id", id, "date", dates.start().toLocalDate().toString(), "metric", "bullet_count"),
                    provenance, reading));
        }
        String type = report || reading.sources().size() > 1 ? "audience.report"
                : reading.includes(Source.COMMENT) ? "comments.analysis" : "danmaku.overview";
        provenance.put("start", dates.allTime() ? "skill_default" : "ai_planner");
        provenance.put("end", dates.allTime() ? "request_time" : "ai_planner");
        return ready(recognition, new Specification(type, DanmakuReportTask.specification(dates).conditions(), provenance, reading));
    }

    private static Target target(Input input, PlannerContext context, Long explicit, List<Long> matched,
                                 Map<Long, VideoSearchPort.Candidate> available, boolean continuePrior) {
        var page = input.memory().environment();
        var prior = input.memory().focus();
        Long pageId = page == null ? null : Long.valueOf(page.videoId());
        if (explicit != null)
            return new Target(explicit, "user_input", explicit.equals(pageId) ? context.pageDurationMs() : null);
        if (matched.size() == 1) {
            long id = matched.get(0);
            return new Target(id, "owned_candidate", available.get(id).durationMs());
        }
        if (continuePrior && prior != null && prior.referenceVideoId() != null) {
            long id = Long.parseLong(prior.referenceVideoId());
            if (!input.scope().readableVideoIds().contains(id))
                throw new AgentException("FORBIDDEN", "Previously discussed video is outside the authenticated scope");
            return new Target(id, "prior_focus", Objects.equals(pageId, id) ? context.pageDurationMs() : null);
        }
        return pageId != null && context.matchingPage() ? new Target(pageId, "page_context", context.pageDurationMs()) : null;
    }

    private Outcome draft(Input input, IntentRecognition recognition, Target target) {
        if (!input.scope().videoIds().contains(target.id()))
            throw new AgentException("FORBIDDEN", "Draft generation requires author permission");
        var targetPage = new RequestContext(Long.toString(target.id()));
        try {
            var spec = meaning.resolve(input.query(), input.businessDate(), input.requestedAt(), targetPage);
            if ("creator.draft".equals(spec.type()) && Objects.equals(target.id(), spec.conditions().get("video_id")))
                return ready(recognition, spec);
        } catch (AgentException invalid) {
            if (!"AMBIGUOUS_ANALYSIS_SOURCES".equals(invalid.code())) throw invalid;
            return clarify(recognition, invalid.getMessage(), "DRAFT_DETAILS_REQUIRED");
        }
        return clarify(recognition, "你想为这个视频起草评论，还是起草一条带播放位置的弹幕？", "DRAFT_DETAILS_REQUIRED");
    }

    private static Set<Source> refreshSources(Input input, PreparationPlan plan, long id) {
        var prior = input.memory().focus();
        if (!plan.continuePriorFocus() || !plan.forceReanalysis() || plan.deliveryMode() != DeliveryMode.REPORT
                || prior == null || !Long.toString(id).equals(prior.referenceVideoId())
                || prior.task() == null || prior.task().reading() == null) return plan.sources();
        String query = AnalysisSourceSelection.stripMixedSecondaryClauses(input.query());
        if (!(query.contains("留言") || query.contains("反馈")) || SOURCE_CHANGE.matcher(query).find()) return plan.sources();
        var inherited = EnumSet.copyOf(plan.sources());
        inherited.addAll(prior.task().reading().textSources());
        return inherited;
    }

    private static DanmakuTypes.Query feedbackRange(Input input, PlanTimeRange candidate, long id) {
        if (ONE_SIDED.matcher(input.query()).find() && !END.matcher(input.query()).find())
            throw new IllegalArgumentException("Missing end of feedback interval");
        var now = input.requestedAt().atZone(DanmakuTypes.ZONE).toLocalDateTime().withNano(0);
        boolean explicit = candidate != null && candidate.mode() == TimeMode.EXPLICIT;
        var start = explicit ? LocalDateTime.parse(candidate.start()) : DanmakuTypes.ALL_TIME_START;
        var end = explicit ? LocalDateTime.parse(candidate.end()) : now;
        if (explicit && start.equals(DanmakuTypes.ALL_TIME_START))
            throw new IllegalArgumentException("All time requires its dedicated mode");
        var query = new DanmakuTypes.Query(id, start, end);
        try {
            query.checkTime(input.requestedAt());
            return query;
        } catch (AgentException invalid) {
            if (!explicit || !"DATE_OUT_OF_RANGE".equals(invalid.code())) throw invalid;
            var anchored = reanchorYearlessDates(input, query);
            if (anchored == null) throw invalid;
            anchored.checkTime(input.requestedAt());
            return anchored;
        }
    }

    private static DanmakuTypes.Query reanchorYearlessDates(Input input, DanmakuTypes.Query proposed) {
        String query = AnalysisSourceSelection.stripMixedSecondaryClauses(input.query());
        if (SPECIFIED_YEAR.matcher(query).find()
                || !proposed.start().toLocalTime().equals(LocalTime.MIDNIGHT)
                || !proposed.end().toLocalTime().equals(LocalTime.MIDNIGHT)) return null;
        var ranges = MONTH_DAY_SPAN.matcher(query).results().limit(2).toList();
        if (ranges.size() != 1) return null;
        var dates = ranges.get(0);
        var date = input.businessDate();
        var last = LocalDate.of(date.getYear(), Integer.parseInt(dates.group(3)), Integer.parseInt(dates.group(4)));
        if (last.isAfter(date)) last = last.minusYears(1);
        var first = LocalDate.of(last.getYear(), Integer.parseInt(dates.group(1)), Integer.parseInt(dates.group(2)));
        if (first.isAfter(last)) first = first.minusYears(1);
        var limit = last.plusDays(1);
        if (!MonthDay.from(first).equals(MonthDay.from(proposed.start()))
                || !MonthDay.from(limit).equals(MonthDay.from(proposed.end()))
                || first.getYear() - proposed.start().getYear() != limit.getYear() - proposed.end().getYear()) return null;
        return new DanmakuTypes.Query(proposed.videoId(), first.atStartOfDay(), limit.atStartOfDay());
    }

    private static PlanPlaybackRange playback(Input input, PreparationPlan plan, Target target, boolean report,
                                               LongFunction<Long> durationLookup) {
        var raw = VideoContentTask.playbackBounds(input.query(), target.id(), report);
        var bounds = plan.playbackRange();
        if (raw.isPresent()) {
            var range = raw.get();
            bounds = new PlanPlaybackRange(range.startMs(), range.endMs());
        }
        var page = input.memory().environment();
        if (bounds == null && VideoContentTask.currentSegmentRequested(input.query())) {
            if (page == null || !page.videoId().equals(Long.toString(target.id())) || page.playbackMs() == null
                    || page.playbackMs() < 1) throw new IllegalArgumentException("Missing current playback position");
            bounds = new PlanPlaybackRange(Math.max(0L, page.playbackMs() - 30_000L), page.playbackMs());
        }
        if (bounds == null) return null;
        Long duration = target.durationMs() == null ? durationLookup.apply(target.id()) : target.durationMs();
        if (bounds.startMs() < 0 || bounds.endMs() <= bounds.startMs() || bounds.endMs() - bounds.startMs() > 120_000
                || duration != null && duration > 0 && bounds.endMs() > duration)
            throw new IllegalArgumentException("Invalid playback bounds");
        return bounds;
    }

    private static Outcome ready(IntentRecognition recognition, Specification task) {
        return new Outcome(recognition, task, null, "NONE");
    }

    private static Outcome clarify(IntentRecognition recognition, String question, String reason) {
        return new Outcome(recognition, null, question, reason);
    }
}
