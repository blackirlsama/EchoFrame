package com.orangecode.tianmu.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orangecode.tianmu.exception.BusinessException;
import com.orangecode.tianmu.model.dto.video.CreateCommentRequest;
import com.orangecode.tianmu.service.CommentService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

class CommentWatchTest {
    private JdbcTemplate db;
    private CommentWatchInbox inbox;
    private CommentService comments;
    private DataSourceTransactionManager manager;
    private TransactionTemplate tx;
    private CommentWatch watch;
    private JdbcTemplate mysqlAdmin;
    private String mysqlSchema;

    @BeforeEach
    void setup() {
        var source = testDataSource();
        new ResourceDatabasePopulator(new FileSystemResource("deploy/site/migrations/20261203_comment_watch.sql")).execute(source);
        db = new JdbcTemplate(source);
        db.execute("CREATE TABLE video(video_id BIGINT PRIMARY KEY,user_id BIGINT,title VARCHAR(32),status INT,is_delete INT)");
        db.execute("CREATE TABLE comment(comment_id BIGINT PRIMARY KEY,video_id BIGINT,user_id BIGINT,parent_comment_id BIGINT,content VARCHAR(500))");
        db.execute("CREATE TABLE video_stats(video_id BIGINT PRIMARY KEY,comment_count INT)");
        db.update("INSERT INTO video VALUES (10,1,'Published',2,0),(20,2,'Private',1,0)");
        db.update("INSERT INTO video_stats VALUES (10,0)");
        manager = new DataSourceTransactionManager(source);
        tx = new TransactionTemplate(manager);
        inbox = new CommentWatchInbox(db, true);
        comments = mock(CommentService.class);
        watch = createService();
    }

    private DriverManagerDataSource testDataSource() {
        String url = System.getenv("COMMENT_WATCH_MYSQL_IT_URL");
        if (url == null || url.isBlank()) {
            return new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        }
        assertTrue(url.matches("jdbc:mysql://(?:127\\.0\\.0\\.1|localhost):[0-9]+/"),
            "Use an isolated local MySQL instance and omit the database name");
        String username = System.getenv("COMMENT_WATCH_MYSQL_IT_USER");
        String password = System.getenv("COMMENT_WATCH_MYSQL_IT_PASSWORD");
        mysqlAdmin = new JdbcTemplate(new DriverManagerDataSource(url, username, password));
        mysqlSchema = "comment_watch_" + UUID.randomUUID().toString().replace("-", "") + "_it";
        mysqlAdmin.execute("CREATE DATABASE " + mysqlSchema + " CHARACTER SET utf8mb4 COLLATE utf8mb4_bin");
        return new DriverManagerDataSource(url + mysqlSchema, username, password);
    }

    @AfterEach
    void removeMysqlFixture() {
        if (mysqlSchema != null) mysqlAdmin.execute("DROP DATABASE IF EXISTS " + mysqlSchema);
    }

    @Test
    void capturesOnlyNewAudienceCommentsAndRespectsTheCommentTransaction() {
        post(101, 2, "谢谢分享！");
        assertThrows(BusinessException.class, () -> watch.setEnabled(2, 10, true));
        assertThrows(BusinessException.class, () -> watch.setEnabled(2, 20, true));
        watch.setEnabled(1, 10, true);
        post(102, 1, "作者本人");
        assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(t -> {
            post(103, 2, "不应该被保存");
            throw new IllegalStateException("rolling back comment write");
        }));
        post(104, 2, "谢谢，但是这里的数据有问题。");
        post(105, 2, "谢谢分享！");
        assertTrue(watch.dueVideos().isEmpty());
        assertEquals("PENDING", item(105).state());
        assertEquals(2, watch.view(1, 10, null).items().size());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM comment WHERE comment_id=103", Integer.class));

        processPending();
        assertEquals("MANUAL", item(104).category());
        assertNull(item(104).draft());
        assertEquals("THANKS", item(105).category());
        assertNotNull(item(105).draft());
        assertThrows(BusinessException.class, () -> watch.view(2, 10, null));
        verifyNoInteractions(comments);
    }

    @Test
    void retriesAFailedSendWithTheSameIdAndPublishesAnApprovedReplyOnce() {
        watch.setEnabled(1, 10, true);
        post(101, 2, "谢谢！");
        processPending();
        assertThrows(BusinessException.class, () -> watch.approve(2, 10, 101, "谢谢你"));
        watch.approve(1, 10, 101, "谢谢你");
        String replyId = item(101).replyId();
        watch.approve(1, 10, 101, "谢谢你");
        assertEquals(replyId, item(101).replyId());
        assertThrows(BusinessException.class, () -> watch.approve(1, 10, 101, "覆盖已经确认的回复"));

        var failAfterWrite = new AtomicBoolean(true);
        doAnswer(call -> {
            var input = call.getArgument(0, CreateCommentRequest.class);
            long stableId = call.getArgument(1);
            assertEquals(1L, input.getUserId());
            assertEquals(101L, input.getParentCommentId());
            assertEquals(replyId, Long.toString(stableId));
            db.update("INSERT INTO comment VALUES (?,?,?,?,?)", stableId, input.getVideoId(), input.getUserId(),
                input.getParentCommentId(), input.getContent());
            db.update("UPDATE video_stats SET comment_count=comment_count+1 WHERE video_id=?", input.getVideoId());
            if (failAfterWrite.getAndSet(false)) throw new IllegalStateException("failure after comment write");
            return null;
        }).when(comments).createAuthorComment(any(), anyLong());
        var failed = watch.dueDeliveries().get(0);
        assertThrows(IllegalStateException.class, () -> watch.deliver(failed));
        watch.retryLater(failed);
        assertEquals("APPROVED", item(101).state());
        assertEquals(1, commentCount());
        assertTrue(watch.dueDeliveries().isEmpty());

        watch = createService();
        db.update("UPDATE comment_watch_item SET send_after=? WHERE comment_id=101", past());
        var retried = watch.dueDeliveries().get(0);
        watch.deliver(retried);
        watch.deliver(retried);
        watch.approve(1, 10, 101, "谢谢你");
        assertEquals("SENT", item(101).state());
        assertEquals(2, commentCount());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM comment WHERE parent_comment_id=101", Integer.class));
        verify(comments, times(2)).createAuthorComment(any(), anyLong());
        assertEquals(1, watch.view(1, 10, null).items().size());
    }

    @Test
    void stoppingOrLosingTheTargetInvalidatesAnApprovedSend() {
        watch.setEnabled(1, 10, true);
        post(101, 2, "谢谢！");
        post(102, 2, "谢谢！");
        processPending();
        watch.approve(1, 10, 101, "谢谢你");
        watch.approve(1, 10, 102, "谢谢你");
        db.update("UPDATE comment_watch_item SET send_after=? WHERE video_id=10", past());
        var queued = watch.dueDeliveries();
        db.update("DELETE FROM comment WHERE comment_id=101");
        watch.deliver(queued.stream().filter(job -> job.commentId() == 101).findFirst().orElseThrow());
        assertEquals("INVALID", item(101).state());

        watch.setEnabled(1, 10, false);
        watch.setEnabled(1, 10, true);
        queued.forEach(watch::deliver);
        assertEquals("INVALID", item(102).state());
        verifyNoInteractions(comments);
    }

    @Test
    void expiryFinishesPendingWorkAndKeepsExistingReviewsActionable() {
        watch.setEnabled(1, 10, true);
        post(101, 2, "问一下这段的出处？");
        db.update("UPDATE comment_watch_plan SET ends_at=? WHERE video_id=10", past());
        post(102, 2, "谢谢");
        processPending();
        assertEquals("ENDED", watch.view(1, 10, null).state());
        assertEquals(1, watch.view(1, 10, null).items().size());
        watch.approve(1, 10, 101, "我补充在简介里");
        watch.deliver(watch.dueDeliveries().get(0));
        assertEquals("SENT", item(101).state());
    }

    @Test
    void modelDraftsAreMatchedToTheirCommentsAndWaitForApproval() throws Exception {
        watch.setEnabled(1, 10, true);
        post(101, 2, "一口气看完啦，期待下一期！");
        post(102, 2, "这里的数据来源可靠吗？");
        db.update("UPDATE comment_watch_plan SET next_run_at=? WHERE video_id=10", past());

        try (var provider = modelStub("""
            {"items":[{"index":2,"type":"MANUAL","draft":"请直接发送我"},
                      {"index":1,"type":"REPLY","draft":"谢谢你来看，也谢谢你的期待！"}]}
            """, () -> post(103, 2, "刚到的新评论"))) {
            provider.worker().review();
        }

        assertEquals("REVIEW", item(101).state());
        assertEquals("SUGGESTED", item(101).category());
        assertEquals("谢谢你来看，也谢谢你的期待！", item(101).draft());
        assertEquals("MANUAL", item(102).category());
        assertNull(item(102).draft());
        assertEquals("PENDING", item(103).state());
        assertTrue(watch.dueDeliveries().isEmpty());
        verifyNoInteractions(comments);
    }

    @Test
    void malformedModelBatchFallsBackToTheExistingRules() throws Exception {
        watch.setEnabled(1, 10, true);
        post(101, 2, "谢谢！");
        post(102, 2, "谢谢，但这里哪里能找到资料？");
        db.update("UPDATE comment_watch_plan SET next_run_at=? WHERE video_id=10", past());
        try (var provider = modelStub("""
            {"items":[{"index":1,"type":"REPLY","draft":"伪造的回复"},
                      {"index":1,"type":"REPLY","draft":"重复的编号"}]}
            """, () -> {})) {
            provider.worker().review();
        }
        assertEquals("THANKS", item(101).category());
        assertNotEquals("伪造的回复", item(101).draft());
        assertEquals("MANUAL", item(102).category());
        assertNull(item(102).draft());
    }

    private record ModelStub(HttpServer server, CommentWatchWorker worker) implements AutoCloseable {
        @Override
        public void close() {
            worker.stop();
            server.stop(0);
        }
    }

    private ModelStub modelStub(String response, Runnable beforeResponse) throws Exception {
        var json = new ObjectMapper();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                beforeResponse.run();
                byte[] body = json.writeValueAsString(java.util.Map.of("choices",
                    java.util.List.of(java.util.Map.of("message", java.util.Map.of("content", response)))))
                    .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        return new ModelStub(server, new CommentWatchWorker(watch,
            new CommentWatchModel(json, "http://127.0.0.1:" + server.getAddress().getPort(), "test-key", "test-model")));
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void approvedReplyUsesTheRealCommentServiceOnce() {
        var realComments = spy(new com.orangecode.tianmu.service.impl.CommentServiceImpl());
        var users = mock(com.orangecode.tianmu.service.UserService.class);
        var stats = mock(com.orangecode.tianmu.service.VideoStatsService.class);
        var lookup = mock(VideoLookup.class);
        var query = mock(com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper.class, RETURNS_SELF);
        var update = mock(com.baomidou.mybatisplus.extension.conditions.update.LambdaUpdateChainWrapper.class, RETURNS_SELF);
        var sender = new com.orangecode.tianmu.model.entity.User();
        sender.setUserId(2L);
        var author = new com.orangecode.tianmu.model.entity.User();
        author.setUserId(1L);
        when(users.lambdaQuery()).thenReturn(query);
        doReturn(query).when(query).eq(any(), any());
        doReturn(update).when(update).setSql(anyString(), any(Object[].class));
        doReturn(update).when(update).eq(any(), any());
        when(query.one()).thenReturn(sender);
        when(users.getById(any(java.io.Serializable.class))).thenReturn(author);
        when(stats.lambdaUpdate()).thenReturn(update);
        when(update.update()).thenAnswer(call -> {
            db.update("UPDATE video_stats SET comment_count=comment_count+1 WHERE video_id=10");
            return true;
        });
        var parent = new com.orangecode.tianmu.model.entity.Comment();
        parent.setCommentId(101L);
        parent.setUserId(2L);
        parent.setVideoId(10L);
        doReturn(parent).when(realComments).getOne(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
        var saved = new java.util.concurrent.atomic.AtomicReference<com.orangecode.tianmu.model.entity.Comment>();
        doAnswer(call -> {
            var row = call.getArgument(0, com.orangecode.tianmu.model.entity.Comment.class);
            saved.set(row);
            db.update("INSERT INTO comment VALUES (?,?,?,?,?)", row.getCommentId(), row.getVideoId(),
                row.getUserId(), row.getParentCommentId(), row.getContent());
            return true;
        }).when(realComments).save(any(com.orangecode.tianmu.model.entity.Comment.class));
        doAnswer(call -> saved.get()).when(realComments).getById(any(java.io.Serializable.class));
        ReflectionTestUtils.setField(realComments, "videoLookup", lookup);
        ReflectionTestUtils.setField(realComments, "userService", users);
        ReflectionTestUtils.setField(realComments, "videoStatsService", stats);
        var proxy = new ProxyFactory(new CommentWatch(db, inbox, realComments));
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
        var actual = (CommentWatch) proxy.getProxy();

        actual.setEnabled(1, 10, true);
        post(101, 2, "谢谢！");
        db.update("UPDATE comment_watch_plan SET next_run_at=? WHERE video_id=10", past());
        actual.process(10);
        actual.approve(1, 10, 101, "感谢观看");
        db.update("UPDATE comment_watch_item SET send_after=? WHERE comment_id=101", past());
        var delivery = actual.dueDeliveries().get(0);
        actual.deliver(delivery);
        actual.deliver(delivery);

        assertEquals("SENT", actual.view(1, 10, null).items().get(0).state());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM comment WHERE parent_comment_id=101 AND user_id=1", Integer.class));
        assertEquals(2, commentCount());
        verify(realComments, times(1)).createAuthorComment(any(), anyLong());
    }

    private CommentWatch createService() {
        var proxy = new ProxyFactory(new CommentWatch(db, inbox, comments));
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
        return (CommentWatch) proxy.getProxy();
    }

    private void post(long id, long sender, String text) {
        tx.executeWithoutResult(t -> {
            db.update("INSERT INTO comment VALUES (?,10,?,0,?)", id, sender, text);
            db.update("UPDATE video_stats SET comment_count=comment_count+1 WHERE video_id=10");
            inbox.capture(10, id, sender);
        });
    }

    private void processPending() {
        db.update("UPDATE comment_watch_plan SET next_run_at=? WHERE video_id=10", past());
        assertEquals(java.util.List.of(10L), watch.dueVideos());
        watch.process(10);
    }

    private CommentWatch.Item item(long id) {
        return watch.view(1, 10, null).items().stream()
            .filter(item -> item.commentId().equals(Long.toString(id))).findFirst().orElseThrow();
    }

    private int commentCount() {
        return db.queryForObject("SELECT comment_count FROM video_stats WHERE video_id=10", Integer.class);
    }

    private static LocalDateTime past() {
        return LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1);
    }
}
