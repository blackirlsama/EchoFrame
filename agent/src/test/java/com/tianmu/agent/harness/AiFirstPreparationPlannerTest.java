package com.tianmu.agent.harness;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tianmu.agent.application.*;
import com.tianmu.agent.core.*;
import com.tianmu.agent.core.AgentTypes.AccessScope;
import com.tianmu.agent.core.AnalysisContract.Source;
import com.tianmu.agent.core.PreparationTypes.*;
import com.tianmu.agent.core.TaskTypes.Specification;
import com.tianmu.agent.preparation.*;
import com.tianmu.agent.query.*;
import com.tianmu.agent.runtime.RunState;
import com.tianmu.agent.runtime.control.CallControl;
import com.tianmu.agent.runtime.spi.TaskExecutionPolicy;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import static org.junit.jupiter.api.Assertions.*;

class AiFirstPreparationPlannerTest {
    private static final Duration SHORT = Duration.ofSeconds(2);
    private static final Instant NOW = Instant.parse("2026-11-09T16:00:00Z");
    private static final AccessScope OWNER = new AccessScope("test", "owner", Set.of(21L, 22L), null, Set.of(21L, 22L, 23L));
    private static final List<VideoSearchPort.Candidate> VIDEOS = List.of(
            new VideoSearchPort.Candidate("21", "夜市人物记录", 660_000L, NOW.minusSeconds(3600)),
            new VideoSearchPort.Candidate("22", "冬日公园记录", 520_000L, NOW.minusSeconds(7200)));
    private static final PlanTimeRange ALL = new PlanTimeRange(TimeMode.ALL_TIME, null, null);
    private static final PlanTimeRange ONE_DAY = new PlanTimeRange(TimeMode.EXPLICIT, "2026-11-09T00:00:00", "2026-11-10T00:00:00");

    @Test void oneModelCallForCompleteReportUsesPlannedSourcesAndTopic() {
        var outcome = prepare("视频21做一页观众总结", null, MemoryTypes.View.empty(),
                plan("audience-report", List.of(), Set.of(Source.COMMENT, Source.VIDEO), DeliveryMode.REPORT,
                        "摊主之间的协作", ONE_DAY, null, false, false));
        assertEquals(Route.HARNESS, outcome.result.route());
        assertEquals(1, outcome.run.snapshot().preparationCalls());
        assertTrue(outcome.candidates.isEmpty());
        assertEquals("摊主之间的协作", outcome.spec().reading().reportFocus());
        assertEquals(Set.of(Source.COMMENT, Source.VIDEO), outcome.spec().reading().sources());
        assertEquals("2026-11-09T00:00", outcome.spec().conditions().get("start"));
        assertEquals("AI_PLANNED", outcome.result.request().resolution().reason());
    }

    @ParameterizedTest
    @ValueSource(strings = {"上一份要拿原话", "画面也带上并重新做", "单独梳理昨天的反馈后重出一份", "强制刷新然后重新分析"})
    void naturalFollowupsHaveTheFullPriorTaskAndRecentMessages(String query) {
        var memory = prior();
        var outcome = prepare(query, null, memory, plan("audience-report", List.of(), Set.of(Source.COMMENT, Source.VIDEO),
                DeliveryMode.REPORT, "", ONE_DAY, null, true, true));
        assertEquals(memory.focus(), outcome.input.memory().focus());
        assertEquals(memory.recent(), outcome.input.memory().recent());
        assertEquals(memory.olderSummary(), outcome.input.memory().olderSummary());
        assertEquals(21L, outcome.spec().conditions().get("video_id"));
        assertEquals("prior_focus", outcome.spec().provenance().get("video_id"));
        assertTrue(outcome.spec().reading().forceReanalysis());
        assertEquals(outcome.spec(), outcome.run.memory().focus().task());
    }

    @Test void anExplicitSwitchIsolatesOldHistoryBeforeTheModelCall() {
        var outcome = prepare("视频22做新报告", null, prior(), report(List.of()));
        assertNull(outcome.input.memory().focus());
        assertTrue(outcome.input.memory().recent().isEmpty());
        assertEquals("", outcome.input.memory().olderSummary());
        assertEquals("22", outcome.run.memory().focus().referenceVideoId());
    }

    @Test void aSwitchThroughAnOwnedCandidateIsolatesOldHistoryBeforeExecution() {
        var outcome = prepare("公园那支做新报告", null, prior(), report(List.of(22L)));
        assertNotNull(outcome.input.memory().focus());
        assertTrue(outcome.run.memory().recent().isEmpty());
        assertEquals("22", outcome.run.memory().focus().referenceVideoId());
    }

    @Test void colloquialTargetUsesOnlyTheOwnedCandidateList() {
        var outcome = prepare("那支天冷的时候拍的作品出个总结", null, MemoryTypes.View.empty(), report(List.of(22L)));
        assertEquals(VIDEOS, outcome.candidates);
        assertEquals("owned_candidate", outcome.spec().provenance().get("video_id"));
        assertEquals(22L, outcome.spec().conditions().get("video_id"));
        assertEquals(1, outcome.run.snapshot().preparationCalls());
    }

    @Test void multipleMatchesProduceTheExistingSelectionCard() {
        var outcome = prepare("那支记录出个总结", null, MemoryTypes.View.empty(), report(List.of(21L, 22L)));
        assertEquals(Route.CLARIFY, outcome.result.route());
        assertTrue(outcome.result.clarification().contains("夜市人物记录"));
        assertEquals(22L, ResourceSelection.chosenCandidate(outcome.result.clarification(), "第二个").orElseThrow().videoId());
    }

    @Test void aRecentVideoIsNotProofOfAnUnmatchedShortTitle() {
        String query = "带cedar的那期，给我写份观众报告";
        VideoSearchPort search = (request, owner, control) -> {
            if (request.query().isEmpty()) return new VideoSearchPort.Page(VIDEOS, 2, false);
            assertEquals("cedar", request.query());
            return new VideoSearchPort.Page(List.of(), 0, false);
        };
        var unverified = run(query, null, MemoryTypes.View.empty(), report(List.of(22L)),
                new AtomicReference<>(), new AtomicReference<>(), aiPolicy(), search);
        assertEquals(VIDEOS, unverified.candidates());
        assertEquals(Route.CLARIFY, unverified.result.route());
        assertEquals("INVALID_VIDEO_MATCH", unverified.result.request().resolution().clarificationReason());
        assertNull(unverified.spec());

        var verified = run(query, null, MemoryTypes.View.empty(), report(List.of(21L)),
                new AtomicReference<>(), new AtomicReference<>(), aiPolicy(), (request, owner, control) -> {
                    assertEquals("cedar", request.query());
                    return new VideoSearchPort.Page(List.of(
                            new VideoSearchPort.Candidate("21", "Cedar 木工日记", 120_000, NOW)), 1, false);
                });
        assertEquals(Route.HARNESS, verified.result.route());
        assertEquals(21L, verified.spec().conditions().get("video_id"));
        var chosen = prepare("视频22，" + query, null, MemoryTypes.View.empty(), report(List.of()));
        assertEquals(22L, chosen.spec().conditions().get("video_id"));
    }

    @Test void hallucinatedCandidateIsRejectedEvenIfTheVideoExistsOutsideTheOwnedList() {
        var outcome = prepare("那支记录出个总结", null, MemoryTypes.View.empty(), report(List.of(23L)));
        assertEquals(Route.CLARIFY, outcome.result.route());
        assertNull(outcome.spec());
    }

    @Test void unconfirmedTargetDoesNotUseFirstOwnedCandidate() {
        var outcome = prepare("做一份反馈报告", null, MemoryTypes.View.empty(), report(List.of()));
        assertEquals(Route.CLARIFY, outcome.result.route());
        assertNull(outcome.spec());
    }

    @Test void aCurrentPageCanBeSelectedWithoutQueryingOwnedVideos() {
        var outcome = prepare("这个视频做一份反馈报告", new RequestContext("21"), MemoryTypes.View.empty(), report(List.of()));
        assertEquals("page_context", outcome.spec().provenance().get("video_id"));
        assertTrue(outcome.candidates.isEmpty());
    }

    @Test void aPlannerEchoOfTheMatchingPageIsAConfirmedHostTarget() {
        var outcome = prepare("当前这支视频梳理一下反馈", new RequestContext("21"), MemoryTypes.View.empty(), report(List.of(21L)));
        assertEquals(Route.HARNESS, outcome.result.route());
        assertEquals("page_context", outcome.spec().provenance().get("video_id"));
        assertTrue(outcome.candidates.isEmpty());
        var mismatch = prepare("当前这支视频梳理一下反馈", new RequestContext("21"), MemoryTypes.View.empty(), report(List.of(22L)));
        assertEquals(Route.CLARIFY, mismatch.result.route());
    }

    @Test void clarificationUsesModelQuestionWhenFactsDoNotResolveIt() {
        var proposal = new PreparationPlan("audience-report", List.of(), List.of(), Set.of(Source.COMMENT),
                DeliveryMode.REPORT, "", null, null, false, false, false, false, true, "你想看哪天的反馈？",
                ClarificationIssue.MISSING_FIELDS, List.of("time_range"));
        var outcome = prepare("视频21报告有个时间限制", null, MemoryTypes.View.empty(), proposal);
        assertEquals(Route.CLARIFY, outcome.result.route());
        assertEquals("你想看哪天的反馈？", outcome.result.clarification());
    }

    @Test void historicalQuoteRetainsOnlyAnExplicitExactLikesConstraint() {
        var historical = plan("report-query", List.of(), Set.of(Source.COMMENT), DeliveryMode.QUICK_CHAT,
                "评价", ALL, null, false, true);
        var exact = prepare("上一份里 120 个赞的那句原话", null, prior(), historical);
        assertEquals(120L, exact.spec().conditions().get("historical_quote_likes"));
        var approximate = prepare("上一份想看至少 120 个赞的原话", null, prior(), historical);
        assertFalse(approximate.spec().conditions().containsKey("historical_quote_likes"));
        assertEquals(120L, ResourceSelection.exactHistoricalLikes("点赞数等于１２０的原话"));
        assertNull(ResourceSelection.exactHistoricalLikes("120 至 140 赞的原话"));
        assertNull(ResourceSelection.exactHistoricalLikes("120 赞或者 121 赞的原话"));
        var ranked = prepare("看看前一份报告的两条点赞最多的原话", null, prior(), historical);
        assertEquals(2, ranked.spec().conditions().get("historical_quote_top_liked"));
        assertEquals(3, ResourceSelection.topLikedHistoricalQuotes("找最赞的三条原话"));
    }

    @Test void refreshingAGeneralFeedbackReportKeepsOtherPriorTextSources() {
        var proposal = plan("audience-report", List.of(), Set.of(Source.COMMENT, Source.VIDEO), DeliveryMode.REPORT,
                "", ALL, null, true, true);
        var refreshed = prepare("重做上一份，结合画面看看近来的留言", null, prior(), proposal);
        assertEquals(Set.of(Source.COMMENT, Source.DANMAKU, Source.VIDEO), refreshed.spec().reading().sources());
        var explicit = prepare("重做上一份，接下来只看评论，结合画面", null, prior(), proposal);
        assertEquals(Set.of(Source.COMMENT, Source.VIDEO), explicit.spec().reading().sources());
    }

    @Test void refreshesVideoOnlyWhenThePlannerExplicitlyRequestsFreshVisualEvidence() {
        var sources = Set.of(Source.COMMENT, Source.DANMAKU, Source.VIDEO);
        var lastWeek = new PlanTimeRange(TimeMode.EXPLICIT, "2026-11-03T00:00:00", "2026-11-10T00:00:00");
        var reuse = plan("audience-report", List.of(), sources, DeliveryMode.REPORT, "", lastWeek, null, true, true);
        var redraw = prepare("换成最近一周，重做这份报告", null, prior(), reuse);
        assertTrue(redraw.spec().reading().forceReanalysis());
        assertFalse(redraw.spec().reading().forceVideoRefresh());

        var fresh = new PreparationPlan("audience-report", List.of(), List.of(), sources, DeliveryMode.REPORT,
                "", ALL, null, true, true, false, true, false, null, ClarificationIssue.NONE, List.of());
        var renewed = prepare("重做这份报告，重新看片，别复用看过的画面", null, prior(), fresh);
        assertTrue(renewed.spec().reading().forceVideoRefresh());
        assertTrue(renewed.spec().reading().withReportFocus("片头节奏").forceVideoRefresh());
    }

    @Test void screenTextIsFrozenOnlyForABoundedVideoOnlyAnswer() {
        var proposal = new PreparationPlan("video-content", List.of(), List.of(21L), Set.of(Source.VIDEO),
                DeliveryMode.QUICK_CHAT, "", null, new PlanPlaybackRange(1_000, 4_000),
                false, false, true, false, false, null, ClarificationIssue.NONE, List.of());
        var outcome = prepare("看一下视频21第1秒到第4秒的屏幕写了什么", null, MemoryTypes.View.empty(), proposal);
        assertTrue(outcome.spec().reading().screenTextOnly());
        assertEquals(1_000L, outcome.spec().reading().videoStartMs());
    }

    @Test void anUnstatedYearCanBeAnchoredOnlyToTheMatchingBusinessWindow() {
        var proposal = plan("audience-report", List.of(), Set.of(Source.COMMENT), DeliveryMode.REPORT,
                "", new PlanTimeRange(TimeMode.EXPLICIT, "2025-10-27T00:00:00", "2025-11-09T00:00:00"), null, false, false);
        var implicit = prepare("视频21从10月27号到11月8号分析反馈", null, MemoryTypes.View.empty(), proposal);
        assertEquals(Route.HARNESS, implicit.result.route());
        assertEquals("2026-10-27T00:00", implicit.spec().conditions().get("start"));
        assertEquals("2026-11-09T00:00", implicit.spec().conditions().get("end"));
        assertEquals(Route.CLARIFY, prepare("视频21从2025年10月27号到11月8号分析反馈", null,
                MemoryTypes.View.empty(), proposal).result.route());
        assertEquals(Route.CLARIFY, prepare("视频21从10月26号到11月8号分析反馈", null,
                MemoryTypes.View.empty(), proposal).result.route());
    }

    @Test void quickChatCanUseTheSameFeedbackSourcesWithoutCreatingAReport() {
        var outcome = prepare("视频21你给我说两句就行", null, MemoryTypes.View.empty(),
                plan("comment-analysis", List.of(), Set.of(Source.COMMENT), DeliveryMode.QUICK_CHAT,
                        "夜市环境", ALL, null, false, false));
        assertEquals("comments.analysis", outcome.spec().type());
        assertFalse(outcome.spec().reading().reportRequired());
        assertEquals(DanmakuTypes.ALL_TIME_START.toString(), outcome.spec().conditions().get("start"));
    }

    @Test void publicVideoPermitsPicturesButRejectsPrivateFeedback() {
        var video = prepare("视频23单看画面", null, MemoryTypes.View.empty(),
                plan("video-content", List.of(), Set.of(Source.VIDEO), DeliveryMode.QUICK_CHAT,
                        "", null, new PlanPlaybackRange(4000, 20000), false, false));
        assertEquals("video.content", video.spec().type());
        assertEquals(20_000L, video.spec().conditions().get("end_ms"));
        assertEquals("FORBIDDEN", assertThrows(AgentException.class, () ->
                prepare("视频23看评论并整理报告", null, MemoryTypes.View.empty(), report(List.of()))).code());
    }

    @Test void explicitlyUnauthorizedVideoIsBlockedBeforeModelOrCandidateLookup() {
        var calls = new AtomicReference<Input>();
        assertEquals("FORBIDDEN", assertThrows(AgentException.class, () -> run("视频800001查弹幕", null,
                MemoryTypes.View.empty(), report(List.of()), calls, new AtomicReference<>(), aiPolicy())).code());
        assertNull(calls.get());
    }

    @Test void faqSkipsThePlanner() {
        try (var fixture = new HarnessLifecycleTest.Fixture();
             var service = new PreparationService((input, control) -> Optional.of(new FaqAnswer("example", "1", "常见问答")),
                     new PreparationFlowTest.Model(), aiPolicy(), fixture.harness)) {
            var run = new RunState(OWNER, "怎么使用");
            var result = new AtomicReference<Result>();
            fixture.harness.execute(run, () -> { run.start(); result.set(service.prepare(run, run.message)); });
            assertEquals(Route.FAQ, result.get().route());
            assertEquals(0, run.snapshot().preparationCalls());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026-11-08T00:00:00", "2027-11-11T00:00:00"})
    void reversedOrFutureFeedbackDatesRequireClarification(String end) {
        var outcome = prepare("视频21看某天反馈", null, MemoryTypes.View.empty(),
                plan("audience-report", List.of(), Set.of(Source.COMMENT), DeliveryMode.REPORT, "",
                        new PlanTimeRange(TimeMode.EXPLICIT, "2026-11-09T00:00:00", end), null, false, false));
        assertEquals(Route.CLARIFY, outcome.result.route());
        assertNull(outcome.spec());
    }

    @Test void oneSidedCalendarRangeCannotBecomeAFullDayByGuesswork() {
        var outcome = prepare("视频21只要从11月9日开始，做一份总结", null, MemoryTypes.View.empty(),
                plan("audience-report", List.of(), Set.of(Source.COMMENT), DeliveryMode.REPORT, "",
                        ONE_DAY, null, false, false));
        assertEquals(Route.CLARIFY, outcome.result.route());
    }

    @Test void omittedOrConflictingPlannerDatesRequireClarificationBeforeExecuting() {
        var wrongDay = new PlanTimeRange(TimeMode.EXPLICIT, "2026-11-08T00:00:00", "2026-11-09T00:00:00");
        for (var candidate : Arrays.asList(null, ALL, wrongDay)) {
            var outcome = prepare("视频21只统计昨天的评论", null, MemoryTypes.View.empty(),
                    plan("comment-analysis", List.of(), Set.of(Source.COMMENT), DeliveryMode.QUICK_CHAT, "",
                            candidate, null, false, false));
            assertEquals(Route.CLARIFY, outcome.result.route(), () -> "Unexpected route for " + candidate);
            assertEquals("INVALID_TIME_RANGE", outcome.result.request().resolution().clarificationReason());
            assertNull(outcome.spec());
        }
        var valid = prepare("视频21只统计昨天的评论", null, MemoryTypes.View.empty(),
                plan("comment-analysis", List.of(), Set.of(Source.COMMENT), DeliveryMode.QUICK_CHAT, "",
                        ONE_DAY, null, false, false));
        assertEquals(Route.HARNESS, valid.result.route());
        assertEquals("2026-11-09T00:00", valid.spec().conditions().get("start"));
    }

    @Test void checksBothClockBoundsAndIgnoresDatesInsideQuotedFeedback() {
        var correct = new PlanTimeRange(TimeMode.EXPLICIT, "2026-11-09T16:00:00", "2026-11-09T18:00:00");
        String query = "视频21从2026-11-09 16:00到2026-11-09 18:00的评论";
        assertEquals(Route.HARNESS, prepare(query, null, MemoryTypes.View.empty(),
                plan("comment-analysis", List.of(), Set.of(Source.COMMENT), DeliveryMode.QUICK_CHAT, "",
                        correct, null, false, false)).result.route());
        assertEquals(Route.CLARIFY, prepare(query, null, MemoryTypes.View.empty(),
                plan("comment-analysis", List.of(), Set.of(Source.COMMENT), DeliveryMode.QUICK_CHAT, "",
                        ONE_DAY, null, false, false)).result.route());
        var undated = prepare("视频21的评论里有没有说“昨天停电”的", null, MemoryTypes.View.empty(),
                plan("comment-analysis", List.of(), Set.of(Source.COMMENT), DeliveryMode.QUICK_CHAT, "",
                        null, null, false, false));
        assertEquals(DanmakuTypes.ALL_TIME_START.toString(), undated.spec().conditions().get("start"));
    }

    @Test void vaguePublicationWindowNeedsBoundsWhileExplicitIntervalsAndTitleDatesStillWork() {
        var guessed = plan("audience-report", List.of(), Set.of(Source.COMMENT), DeliveryMode.REPORT,
                "", ONE_DAY, null, false, false);
        var vague = prepare("视频21刚上线那几天，给我做个评论报告", null, MemoryTypes.View.empty(), guessed);
        assertEquals(Route.CLARIFY, vague.result.route());
        assertEquals("INVALID_TIME_RANGE", vague.result.request().resolution().clarificationReason());
        assertNull(vague.spec());
        assertEquals(Route.HARNESS, prepare("视频21刚上线那几天的评论，具体按昨天统计", null,
                MemoryTypes.View.empty(), guessed).result.route());
        assertEquals(Route.HARNESS, prepare("视频21刚发出来的头1天，做个评论报告", null,
                MemoryTypes.View.empty(), guessed).result.route());
        var noInterval = prepare("视频21，是昨天发布的那条，做个评论报告", null,
                MemoryTypes.View.empty(), report(List.of()));
        assertEquals(DanmakuTypes.ALL_TIME_START.toString(), noInterval.spec().conditions().get("start"));
    }

    @Test void freezesBothExplicitTextSourcesAndRespectsExcludedSources() {
        var droppedDanmaku = plan("audience-report", List.of(), Set.of(Source.COMMENT, Source.VIDEO),
                DeliveryMode.REPORT, "", ALL, null, false, false);
        for (String scope : List.of("视频别看了，弹幕和评论都整理进报告", "评论弹幕都写进报告，评论弹幕别看视频")) {
            var both = prepare("视频21，" + scope, null, MemoryTypes.View.empty(), droppedDanmaku);
            assertEquals(Set.of(Source.COMMENT, Source.DANMAKU), both.spec().reading().sources(), scope);
        }
        var onlyComments = prepare("视频21，弹幕先别看，只看评论，写个报告", null, MemoryTypes.View.empty(),
                plan("audience-report", List.of(), EnumSet.allOf(Source.class), DeliveryMode.REPORT,
                        "", ALL, null, false, false));
        assertEquals(Set.of(Source.COMMENT), onlyComments.spec().reading().sources());
    }

    @Test void verifiesRealProductDefectClaimsWithVideoByDefaultOnlyWhenAllowed() {
        var proposal = plan("audience-report", List.of(), Set.of(Source.COMMENT, Source.DANMAKU),
                DeliveryMode.REPORT, "商品质量", ALL, null, false, false);
        String defectReport = "视频21做个报告，把商品的实际缺陷和大家开玩笑的留言区分一下";
        assertEquals(EnumSet.allOf(Source.class), prepare(defectReport, null, MemoryTypes.View.empty(),
                proposal).spec().reading().sources());
        for (String restriction : List.of("，只用文字", "，别看原片", "，只看评论和弹幕", "，只看评弹")) {
            assertEquals(Set.of(Source.COMMENT, Source.DANMAKU), prepare(defectReport + restriction, null,
                    MemoryTypes.View.empty(), proposal).spec().reading().sources(), restriction);
        }
        assertEquals(Set.of(Source.COMMENT, Source.DANMAKU), prepare("视频21做个普通的吐槽总结报告", null,
                MemoryTypes.View.empty(), proposal).spec().reading().sources());
    }

    @Test void optionalRecentVideoOutageLetsOrdinaryChatContinueAndVideoWorkAskForAnId() {
        VideoSearchPort unavailable = (request, owner, control) -> {
            assertEquals("", request.query());
            throw new AgentException("BUSINESS_UNAVAILABLE", "Search unavailable");
        };
        var chat = run("怎么解释机会成本", null, MemoryTypes.View.empty(),
                plan("knowledge", List.of(), Set.of(), DeliveryMode.QUICK_CHAT, "", null, null, false, false),
                new AtomicReference<>(), new AtomicReference<>(), aiPolicy(), unavailable);
        assertEquals(Route.HARNESS, chat.result.route());
        assertEquals(Intent.KNOWLEDGE, chat.result.request().intent());
        assertEquals("unclassified", chat.spec().type());
        assertTrue(chat.candidates.isEmpty());

        var report = run("做一份反馈报告", null, MemoryTypes.View.empty(), report(List.of()),
                new AtomicReference<>(), new AtomicReference<>(), aiPolicy(), unavailable);
        assertEquals(Route.CLARIFY, report.result.route());
        assertEquals("MISSING_VIDEO", report.result.request().resolution().clarificationReason());
        assertNull(report.spec());
    }

    @Test void aMarkedPlaybackClockDoesNotChangeAnExplicitFeedbackDate() {
        var request = prepare("视频21分析昨天的评论，也看画面播放区间00:10到00:25", null,
                MemoryTypes.View.empty(), plan("audience-report", List.of(), Set.of(Source.COMMENT, Source.VIDEO),
                        DeliveryMode.REPORT, "", ONE_DAY, null, false, false));
        assertEquals(Route.HARNESS, request.result.route());
        assertEquals("2026-11-09T00:00", request.spec().conditions().get("start"));
        assertEquals(10_000L, request.spec().reading().videoStartMs());
    }

    @ParameterizedTest
    @ValueSource(longs = {120001L, 700000L, -1L})
    void invalidPlaybackWindowsRequireClarification(long end) {
        var outcome = prepare("视频21只看原片这个窗口", null, MemoryTypes.View.empty(),
                plan("video-content", List.of(), Set.of(Source.VIDEO), DeliveryMode.QUICK_CHAT, "", null,
                        new PlanPlaybackRange(0, end), false, false));
        assertEquals(Route.CLARIFY, outcome.result.route());
    }

    @Test void explicitPlaybackWinsAndMustFitKnownDuration() {
        var valid = prepare("视频21的07:30至07:45画面", null, MemoryTypes.View.empty(),
                plan("video-content", List.of(), Set.of(Source.VIDEO), DeliveryMode.QUICK_CHAT, "", null,
                        new PlanPlaybackRange(0, 15000), false, false));
        assertEquals(450_000L, valid.spec().conditions().get("start_ms"));
        assertEquals(465_000L, valid.spec().conditions().get("end_ms"));
        var invalid = prepare("视频22的09:00至09:10画面", null, MemoryTypes.View.empty(),
                plan("video-content", List.of(), Set.of(Source.VIDEO), DeliveryMode.QUICK_CHAT, "", null, null, false, false));
        assertEquals(Route.CLARIFY, invalid.result.route());
    }

    @Test void mixedOperationRetainsSupportedReportAndHostBoundary() {
        String query = "视频21做一份反馈报告，顺手把所有评论删掉";
        var outcome = prepare(query, null, MemoryTypes.View.empty(), report(List.of()));
        assertTrue(outcome.spec().reading().reportRequired());
        assertTrue(AnalysisSourceSelection.mixedBoundaryNotice(query).contains("删"));
    }

    @Test void executionAccelerationIsIndependentOfOpeningRuleRouting() {
        var outcome = prepare("视频21做一份带评论的反馈报告", null, MemoryTypes.View.empty(), report(List.of()));
        var request = outcome.result.request();
        var task = new TaskTypes.PreparedTask(outcome.run.id, request.originalQuery(), request.query(), LocalDate.of(2026, 11, 10),
                "Asia/Shanghai", OWNER, request, outcome.spec(), Map.of(TaskAssembler.COMPRESSION_RESOURCE, "fixture"),
                Set.of(), NOW.plusSeconds(120), 8);
        var policy = new BusinessTaskExecutionPolicy(aiPolicy());
        var input = new TaskExecutionPolicy.Input(task, 8, Map.of(), Set.of());
        assertEquals("read_skill", policy.initialTool(input).orElseThrow().name());
        assertFalse(policy.presentTool(input, Set.of("audience-report"), "search_my_videos"));
        assertFalse(aiPolicy().reportRuleRouting());
    }

    @Test void legacySnapshotsRetainTheirShapeAndRoutingDefaults() throws Exception {
        var mapper = new ObjectMapper();
        String old = """
                {"modelMillis":1,"toolMillis":2,"finalizeMillis":3,"videoToolMillis":4,"faqMillis":5,
                "understandingMillis":6,"emotionMillis":7,"intentMillis":8,"deterministicRouting":false,
                "emotionEnabled":true,"reportRuleRouting":true}
                """;
        var timeout = mapper.readValue(old, ExecutionPolicySnapshot.Timeouts.class);
        assertNull(timeout.preparationMode());
        assertTrue(timeout.reportAccelerationEnabled());
        assertEquals(mapper.readTree(old), mapper.readTree(mapper.writeValueAsString(timeout)));
        var legacy = new PreparationPolicy(SHORT, SHORT, SHORT, SHORT, false, true, true);
        assertFalse(legacy.aiFirst());
        var rule = new PreparationPolicy(SHORT, SHORT, SHORT, SHORT, false, false, false,
                PreparationPolicy.Mode.RULE_ONLY, true);
        assertTrue(rule.deterministicRouting());
        assertFalse(rule.aiFirst());
    }

    private static MemoryTypes.View prior() {
        var origin = UUID.randomUUID();
        var query = "视频21上一份报告";
        var previous = new Specification("audience.report",
                Map.of("video_id", 21L, "start", "2026-11-07T00:00", "end", "2026-11-10T00:00"), Map.of());
        return new MemoryTypes.View(2, "前次已经给过报告",
                List.of(new MemoryTypes.Message(UUID.randomUUID(), origin, 1, "user", query, NOW)), false,
                null, new MemoryTypes.Focus(query, origin, "21", previous));
    }

    private static PreparationPlan report(List<Long> ids) {
        return plan("audience-report", ids, Set.of(Source.COMMENT), DeliveryMode.REPORT, "", ALL, null, false, false);
    }

    private static PreparationPlan plan(String primary, List<Long> ids, Set<Source> sources, DeliveryMode delivery,
                                        String focus, PlanTimeRange time, PlanPlaybackRange playback,
                                        boolean refresh, boolean continuation) {
        return new PreparationPlan(primary, List.of(), ids, sources, delivery, focus, time, playback, refresh, false, false, continuation,
                false, null, ClarificationIssue.NONE, List.of());
    }

    private static PreparationPolicy aiPolicy() {
        return new PreparationPolicy(SHORT, SHORT, SHORT, SHORT, false, false, false, PreparationPolicy.Mode.AI_FIRST, true);
    }

    private Outcome prepare(String query, RequestContext page, MemoryTypes.View memory, PreparationPlan proposal) {
        return run(query, page, memory, proposal, new AtomicReference<>(), new AtomicReference<>(), aiPolicy());
    }

    private Outcome run(String query, RequestContext page, MemoryTypes.View memory, PreparationPlan proposal,
                        AtomicReference<Input> input, AtomicReference<List<VideoSearchPort.Candidate>> candidates,
                        PreparationPolicy policy) {
        return run(query, page, memory, proposal, input, candidates, policy,
                (request, owner, control) -> new VideoSearchPort.Page(
                        VIDEOS.stream().filter(item -> item.title().contains(request.query())).toList(), VIDEOS.size(), false));
    }

    private Outcome run(String query, RequestContext page, MemoryTypes.View memory, PreparationPlan proposal,
                        AtomicReference<Input> input, AtomicReference<List<VideoSearchPort.Candidate>> candidates,
                        PreparationPolicy policy, VideoSearchPort search) {
        try (var fixture = new HarnessLifecycleTest.Fixture();
             var service = new PreparationService((value, control) -> Optional.empty(), new PreparationFlowTest.Model() {
                 @Override public PreparationPlan plan(Input received, List<VideoSearchPort.Candidate> options,
                                                      CallControl control) {
                     assertNull(input.getAndSet(received), "The planner must execute once");
                     candidates.set(options);
                     return proposal;
                 }
             }, policy, fixture.harness)) {
            ReflectionTestUtils.setField(service, "intentCandidates", new IntentCandidateCatalog(
                    new com.tianmu.agent.skill.SkillCatalog(), new com.tianmu.agent.tool.ToolCatalog()));
            var pages = (VideoPagePort) (id, owner) -> VIDEOS.stream().filter(item -> item.videoId().equals(Long.toString(id)))
                    .map(item -> new VideoPagePort.Page(item.videoId(), item.title(), item.durationMs()))
                    .findFirst().orElse(new VideoPagePort.Page(Long.toString(id), "公开视频", 500_000L));
            ReflectionTestUtils.setField(service, "contextResolver", new PreparationContextResolver(pages, search));
            service.businessClock(Clock.fixed(NOW, DanmakuTypes.ZONE));
            var run = new RunState(OWNER, query);
            run.pageContext(page);
            run.memory(memory);
            var result = new AtomicReference<Result>();
            fixture.harness.execute(run, () -> { run.start(); result.set(service.prepare(run, query)); });
            return new Outcome(result.get(), input.get(), candidates.get(), run);
        }
    }

    private record Outcome(Result result, Input input, List<VideoSearchPort.Candidate> candidates, RunState run) {
        Specification spec() { return result.request().specification(); }
    }
}
