package com.tianmu.agent.preparation;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class VideoDiscoveryTest {
    @Test void titleAndLastWeekArePublicationFiltersNotAnArbitraryVideoSelection(){
        var q=VideoDiscovery.request("分析我上周那个小鸭视频的评论",LocalDate.of(2026,11,3)).orElseThrow();
        assertEquals("小鸭",q.query());assertEquals(LocalDate.of(2026,10,26),q.startDate());assertEquals(LocalDate.of(2026,11,2),q.endDate());
        assertTrue(VideoDiscovery.request("分析视频1001昨天的评论",LocalDate.of(2026,11,3)).isEmpty());
        assertTrue(VideoDiscovery.request("视频创作应该怎么做",LocalDate.of(2026,11,3)).isEmpty());
        assertTrue(VideoDiscovery.request("就是现在的视频",LocalDate.of(2026,11,3)).isEmpty());
        assertTrue(VideoDiscovery.request("我发现最近一周我的视频没有评论，帮我复盘看看视频画面",LocalDate.of(2026,11,3)).isEmpty());
        assertEquals("木榫",VideoDiscovery.request("讲木榫的视频",LocalDate.of(2026,11,3)).orElseThrow().query());
        assertEquals("摔100次 露营灯",VideoDiscovery.request("摔100次测露营灯的视频",LocalDate.of(2026,11,3)).orElseThrow().query());
        assertEquals("摇两百次 保温壶",VideoDiscovery.request("我那条摇两百次测保温壶的视频",LocalDate.of(2026,11,3)).orElseThrow().query());
        assertTrue(VideoDiscovery.request("分析这个视频上周的评论",LocalDate.of(2026,11,3)).isEmpty());
        assertEquals("分析上周的评论和视频内容",VideoDiscovery.analysisText("分析上周的评论和视频内容"));
        assertEquals("分析我那个小鸭视频昨天的评论",VideoDiscovery.analysisText("分析我上周那个小鸭视频昨天的评论"));
        assertEquals("分析视频1001上周的评论",VideoDiscovery.analysisText("分析视频1001上周的评论"));
    }
    @org.junit.jupiter.api.Test void discoversVideoTitlesWithoutExactIdAndIgnoresCalendarYears(){
        var date=LocalDate.of(2026,11,7);
        assertEquals("各国龙的 AI 形象大比拼",VideoDiscovery.request("帮我看下各国龙的 AI 形象大比拼这期视频的留言",date).orElseThrow().query());
        assertEquals("各国龙的 AI 形象大比拼",VideoDiscovery.request("分析《各国龙的 AI 形象大比拼》的评论",date).orElseThrow().query());
        assertFalse(com.tianmu.agent.core.DanmakuTarget.matcher("视频2026年11月3日的留言").find());
    }
    @Test void recentReportReferenceDoesNotTurnNewReportRequestsIntoLookups(){
        assertTrue(VideoDiscovery.historicalReport("把刚才那份报告里的原话翻出来，顺便说下报告什么时候生成的"));
        assertTrue(VideoDiscovery.historicalReport("我刚刚生成的这份复盘在哪？"));
        assertFalse(VideoDiscovery.historicalReport("我刚才看了视频，帮我给观众反馈写份报告"));
    }
    @Test void stage8aStripsShunshouShundaoAndNarrowsCrossEpisodeBySeriesStem(){
        var date=LocalDate.of(2026,11,10);
        String o086="行第二集我看完心里有数了，顺手把第一集近30天的评论弹幕加画面也照同样格式帮我出一遍。";
        assertEquals("第一集",VideoDiscovery.candidateSearch(o086,date).orElseThrow().query());
        assertEquals("第一集",VideoDiscovery.candidateSearch("先别写报告了，顺手把第一集也找出来看看里面评价怎么样",date).orElseThrow().query());
        assertEquals("第3期",VideoDiscovery.candidateSearch("顺道把第3期也找出来看看评价",date).orElseThrow().query());

        var boris1=new com.tianmu.agent.query.VideoSearchPort.Candidate("10007","【鲍里斯：红色利刃】红色警戒电影级AI短片 第一集 坐标",220000,Instant.now());
        var other1=new com.tianmu.agent.query.VideoSearchPort.Candidate("20001","海豹纪录片 第一集",180000,Instant.now());
        com.tianmu.agent.query.VideoSearchPort.Page narrowed=VideoDiscovery.searchWithSeriesContext(
                new com.tianmu.agent.query.VideoSearchPort.Search("第一集",null,null,0,5),
                "【鲍里斯：红色利刃】红色警戒电影级AI短片第二集",
                search->{
                    if(search.query().contains("鲍里斯") || search.query().contains("红色警戒"))
                        return new com.tianmu.agent.query.VideoSearchPort.Page(List.of(boris1),1,false);
                    return new com.tianmu.agent.query.VideoSearchPort.Page(List.of(boris1,other1),2,false);
                });
        assertEquals(1,narrowed.items().size());
        assertEquals("10007",narrowed.items().get(0).videoId());

        com.tianmu.agent.query.VideoSearchPort.Page fallback=VideoDiscovery.searchWithSeriesContext(
                new com.tianmu.agent.query.VideoSearchPort.Search("第一集",null,null,0,5),
                "完全不相干的新系列第二集",
                search->search.query().equals("第一集")
                        ?new com.tianmu.agent.query.VideoSearchPort.Page(List.of(boris1,other1),2,false)
                        :new com.tianmu.agent.query.VideoSearchPort.Page(List.of(),0,false));
        assertEquals(2,fallback.items().size());
    }
}
