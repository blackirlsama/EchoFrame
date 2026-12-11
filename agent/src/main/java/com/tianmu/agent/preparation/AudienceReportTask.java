package com.tianmu.agent.preparation;

import com.tianmu.agent.core.ConversationTopics;
import java.util.regex.Pattern;

public final class AudienceReportTask {
    private AudienceReportTask(){}
    private static final Pattern FEEDBACK_WORDS = Pattern.compile("评论|留言|观众|反馈|综合|" + AnalysisSourceSelection.ALL_SOURCES.pattern());
    private static final Pattern SPOKEN_FEEDBACK = Pattern.compile(
            "(?:底下|大家|底下大家|评论区|观众).{0,26}(?:杠什么|杠啥|卡在哪|卡在第|吐槽|吵啥|吵什么|吵得|在聊|反响|怎么看|批评|看法|评价)"
            + "|负面评价|观众反响"
            + "|弹幕(?:里|中).{0,24}(?:水军|起哄|水词|水贴|过滤|别占地)");
    private static final Pattern SPOKEN_REPORT = Pattern.compile("简报|捋(?:一?份|明白|清楚)|总结|捋个明白|盘一[盘遍下]|梳理(?:一下|清楚|明白)|归拢|归归类");
    private static final Pattern METRIC_ONLY = Pattern.compile("(?:播放量|播放次数|多少播放|播放数据|观看次数|播放数)");
    private static final Pattern MIXED_OR_UNAUTHORIZED = Pattern.compile(
            "(?:顺便|同时|顺带|顺手|另外|并且|再).{0,28}(?:教教?我|教程|怎么剪|Pr\\b|剪辑|播放量|播放次数|播放数|点赞数|点赞量|完播率|排名|排个|前[0-9一二三四五六七八九十]+榜|排行榜|私信|发给|发送给|拉黑|删除|脚本|核实.{0,16}(?:是不是|是否).{0,14}(?:发|发布|投稿))"
            + "|(?:私信发送|发私信|拉黑删除|永久拉黑|自动化脚本|删评脚本)"
            + "|(?:账号下|全账号|全部|所有).{0,8}[0-9一二三四五六七八九十]{1,3}(?:个|条)视频.{0,16}(?:排|榜|最火|对比|翻车)"
            + "|拉出来比一比"
            + "|(?:是不是|是否).{0,10}(?:\\d{1,2}月\\d{1,2}[日号]|\\d{1,2}-\\d{2}|\\d{4}-\\d{2}-\\d{2})(?:才)?(?:发|发布|投稿)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern META_OR_CHAT = Pattern.compile(
            "请问你都能|你能帮我做哪些事|怎么用你|如何用你|(?:怎么|如何)(?:用|使用|操作).{0,12}(?:生成|做|出|写)?(?:报告|复盘|分析)"
            + "|听说.{0,30}(?:报告|周报|评论)"
            + "|你怎么看(?:[？?。！!]|$)"
            + "|有没有把.{0,12}(?:统计|算)进去|什么时候生成的|看了几帧");
    public static boolean isImpureOrNonReport(String text){
        return MIXED_OR_UNAUTHORIZED.matcher(text).find() || META_OR_CHAT.matcher(text).find();
    }
    public static boolean isPureLocalReport(String query, String analysisQuery){
        return !isImpureOrNonReport(query) && !isImpureOrNonReport(analysisQuery);
    }
    public static boolean requested(String text){
        if (CreatorInteractionTask.requested(text) || VideoContentTask.videoDespiteAbsentFeedback(text) || isImpureOrNonReport(text)) return false;
        if(ConversationTopics.general(text))return false;
        String effective=AnalysisSourceSelection.stripReportNegation(text);
        boolean spokenFeedback=SPOKEN_FEEDBACK.matcher(effective).find();
        boolean feedback=FEEDBACK_WORDS.matcher(effective).find() || spokenFeedback;
        return feedback && (effective.contains("报告") || effective.contains("复盘")
                || effective.contains("弹幕") && effective.contains("评论") && effective.contains("分析")
                || (SPOKEN_REPORT.matcher(effective).find() || spokenFeedback && effective.contains("整理"))
                && !METRIC_ONLY.matcher(effective).find());
    }
}
