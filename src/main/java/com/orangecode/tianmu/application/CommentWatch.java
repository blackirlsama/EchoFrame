package com.orangecode.tianmu.application;

import cn.hutool.core.util.IdUtil;
import com.orangecode.tianmu.common.ErrorCode;
import com.orangecode.tianmu.constants.SnowflakeConstant;
import com.orangecode.tianmu.exception.BusinessException;
import com.orangecode.tianmu.model.dto.video.CreateCommentRequest;
import com.orangecode.tianmu.service.CommentService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Service
public class CommentWatch {
    private static final int BATCH_SIZE = 32;
    private static final int PAGE_SIZE = 20;
    private static final Duration WINDOW = Duration.ofHours(72);
    private static final Set<String> THANKS = Set.of(
        "谢谢", "谢谢分享", "感谢分享", "感谢", "谢谢up", "感谢up",
        "太棒了", "讲得真好", "辛苦了", "thanks", "thank you");
    private static final String THANKS_DRAFT = "谢谢你的支持，很高兴这期视频对你有帮助！";

    public record Item(String commentId, String content, String state, String category,
                       String draft, String approvedText, String replyId) {}
    public record Page(boolean available, String videoTitle, boolean published, String state,
                       String endsAt, String nextRunAt, List<Item> items, String nextBefore) {}
    public record Delivery(long videoId, long commentId, int attempts) {}
    private record Video(long ownerId, String title, int status, boolean deleted) {
        boolean published() { return status == 2 && !deleted; }
    }
    private record Plan(long ownerId, String state, LocalDateTime startedAt, LocalDateTime endsAt, LocalDateTime nextRunAt) {
        boolean active() { return state.equals("ACTIVE"); }
    }
    record Pending(long commentId, String content) {}
    record ReviewBatch(LocalDateTime startedAt, LocalDateTime nextRunAt, List<Pending> items) {}
    enum SuggestionType { REPLY, MANUAL }
    record Suggestion(SuggestionType type, String draft) {}
    private record Approval(String state, String text, Long replyId, int attempts) {}

    private final JdbcTemplate db;
    private final CommentWatchInbox inbox;
    private final CommentService comments;

    public CommentWatch(JdbcTemplate db, CommentWatchInbox inbox, CommentService comments) {
        this.db = db;
        this.inbox = inbox;
        this.comments = comments;
    }

    public Page view(long actor, long videoId, Long before) {
        Video video = requireOwner(videoId, actor, false);
        Plan plan = inbox.enabled() ? plan(videoId) : null;
        if (plan == null || plan.ownerId() != actor)
            return new Page(inbox.enabled(), video.title(), video.published(), "NONE", null, null, List.of(), null);

        var rows = db.query("""
            SELECT i.comment_id,c.content,i.state,i.category,i.draft,i.approved_text,i.reply_id
            FROM comment_watch_item i
            LEFT JOIN comment c ON c.comment_id=i.comment_id AND c.video_id=i.video_id
            WHERE i.video_id=? AND i.comment_id<? ORDER BY i.comment_id DESC LIMIT ?
            """, (r, n) -> new Item(r.getString(1), r.getString(2), r.getString(3), r.getString(4),
                r.getString(5), r.getString(6), r.getString(7)), videoId, before == null ? Long.MAX_VALUE : before, PAGE_SIZE + 1);
        List<Item> items = List.copyOf(rows.subList(0, Math.min(PAGE_SIZE, rows.size())));
        String next = rows.size() > PAGE_SIZE ? items.get(PAGE_SIZE - 1).commentId() : null;
        return new Page(true, video.title(), video.published(), plan.state(), plan.endsAt().toInstant(ZoneOffset.UTC).toString(),
            plan.active() ? plan.nextRunAt().toInstant(ZoneOffset.UTC).toString() : null, items, next);
    }

    @Transactional
    public void setEnabled(long actor, long videoId, boolean enabled) {
        requireFeature();
        Video video = requireOwner(videoId, actor, true);
        Plan current = plan(videoId);
        if (current != null && current.ownerId() != actor) throw missing();
        if (!enabled) {
            inbox.stop(videoId);
            return;
        }
        if (!video.published()) throw operation("只有公开稿件可以开启评论值守");
        LocalDateTime now = now();
        if (current != null && current.active() && now.isBefore(current.endsAt())) return;
        LocalDateTime end = now.plus(WINDOW);
        LocalDateTime firstRun = now.plusMinutes(5);
        if (current == null) {
            db.update("""
                INSERT INTO comment_watch_plan(video_id,owner_id,state,started_at,ends_at,next_run_at)
                VALUES (?,?,'ACTIVE',?,?,?)
                """, videoId, actor, now, end, firstRun);
        } else {
            db.update("""
                UPDATE comment_watch_plan SET state='ACTIVE',started_at=?,ends_at=?,next_run_at=? WHERE video_id=?
                """, now, end, firstRun, videoId);
        }
    }

    @Transactional
    public void approve(long actor, long videoId, long commentId, String text) {
        requireFeature();
        Video video = requireOwner(videoId, actor, true);
        Plan plan = plan(videoId);
        if (plan == null || plan.ownerId() != actor) throw missing();
        String reply = text == null ? "" : text.strip();
        if (reply.isBlank() || reply.length() > 500)
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "回复须填写 1 至 500 个字符");
        Approval item = approval(videoId, commentId);
        if (item == null) throw missing();
        if (Set.of("APPROVED", "FAILED", "SENT").contains(item.state())) {
            if (!reply.equals(item.text())) throw operation("已确认的回复正文不能修改");
            if (!item.state().equals("FAILED")) return;
        } else if (!item.state().equals("REVIEW")) {
            throw operation("这条评论当前无法确认");
        }
        if (!video.published() || plan.state().equals("STOPPED")) throw operation("这条评论当前无法发送");
        long replyId = item.replyId() != null ? item.replyId()
            : IdUtil.getSnowflake(SnowflakeConstant.WORKER_ID, SnowflakeConstant.DATA_CENTER_ID).nextId();
        db.update("""
            UPDATE comment_watch_item SET state='APPROVED',approved_text=?,reply_id=?,send_attempts=0,
                send_after=? WHERE video_id=? AND comment_id=?
            """, reply, replyId, now(), videoId, commentId);
    }

    @Transactional
    public void dismiss(long actor, long videoId, long commentId) {
        requireFeature();
        requireOwner(videoId, actor, true);
        Plan plan = plan(videoId);
        if (plan == null || plan.ownerId() != actor) throw missing();
        if (db.update("""
            UPDATE comment_watch_item SET state='DISMISSED'
            WHERE video_id=? AND comment_id=? AND state IN ('REVIEW','FAILED')
            """, videoId, commentId) == 0) throw operation("这条评论当前无法忽略");
    }

    public List<Long> dueVideos() {
        return db.queryForList("""
            SELECT video_id FROM comment_watch_plan WHERE state='ACTIVE' AND next_run_at<=?
            ORDER BY next_run_at,video_id LIMIT 8
            """, Long.class, now());
    }

    ReviewBatch reviewBatch(long videoId) {
        Plan plan = plan(videoId);
        if (plan == null || !plan.active() || now().isBefore(plan.nextRunAt())) return null;
        Video video = video(videoId, "");
        if (video == null || !video.published() || video.ownerId() != plan.ownerId()) return null;
        return new ReviewBatch(plan.startedAt(), plan.nextRunAt(), pending(videoId, BATCH_SIZE));
    }

    @Transactional
    public void process(long videoId) {
        process(videoId, null, Map.of());
    }

    @Transactional
    public void process(long videoId, ReviewBatch reviewed, Map<Long, Suggestion> suggestions) {
        Video video = video(videoId, " FOR UPDATE SKIP LOCKED");
        if (video == null) return;
        Plan plan = plan(videoId);
        if (plan == null || !plan.active()) return;
        if (!video.published() || video.ownerId() != plan.ownerId()) {
            inbox.stop(videoId);
            return;
        }
        LocalDateTime now = now();
        if (now.isBefore(plan.nextRunAt())) return;
        if (reviewed != null && (!reviewed.startedAt().equals(plan.startedAt())
                || !reviewed.nextRunAt().equals(plan.nextRunAt()))) return;
        List<Pending> batch = pending(videoId, BATCH_SIZE + 1);
        Map<Long, String> reviewedContent = new HashMap<>();
        if (reviewed != null) {
            for (Pending item : reviewed.items()) reviewedContent.put(item.commentId(), item.content());
        }
        boolean remaining = batch.size() > BATCH_SIZE;
        for (Pending item : batch.subList(0, Math.min(batch.size(), BATCH_SIZE))) {
            if (item.content() == null) {
                inbox.commentDeleted(videoId, item.commentId());
                continue;
            }
            if (reviewed != null && !Objects.equals(item.content(), reviewedContent.get(item.commentId()))) {
                remaining = true;
                continue;
            }
            Suggestion suggestion = suggestions.get(item.commentId());
            String category;
            String draft;
            if (suggestion != null) {
                category = suggestion.type() == SuggestionType.REPLY ? "SUGGESTED" : "MANUAL";
                draft = suggestion.draft();
            } else {
                String normalized = item.content().strip().toLowerCase(Locale.ROOT).replaceAll("[\\p{P}\\p{Z}]+$", "");
                boolean thanks = THANKS.contains(normalized);
                category = thanks ? "THANKS" : "MANUAL";
                draft = thanks ? THANKS_DRAFT : null;
            }
            db.update("UPDATE comment_watch_item SET state='REVIEW',category=?,draft=? WHERE comment_id=?",
                category, draft, item.commentId());
        }
        if (remaining) {
            // Leave this video due but let earlier videos make progress too.
            db.update("UPDATE comment_watch_plan SET next_run_at=? WHERE video_id=?", now, videoId);
        } else if (!now.isBefore(plan.endsAt())) {
            db.update("UPDATE comment_watch_plan SET state='ENDED' WHERE video_id=?", videoId);
        } else {
            Duration elapsed = Duration.between(plan.startedAt(), now);
            long minutes = elapsed.toHours() < 2 ? 5 : elapsed.toHours() < 24 ? 30 : 120;
            LocalDateTime next = now.plusMinutes(minutes);
            db.update("UPDATE comment_watch_plan SET next_run_at=? WHERE video_id=?",
                next.isBefore(plan.endsAt()) ? next : plan.endsAt(), videoId);
        }
    }

    private List<Pending> pending(long videoId, int limit) {
        return db.query("""
            SELECT i.comment_id,c.content FROM comment_watch_item i
            LEFT JOIN comment c ON c.comment_id=i.comment_id AND c.video_id=i.video_id
            WHERE i.video_id=? AND i.state='PENDING' ORDER BY i.comment_id LIMIT ?
            """, (r, n) -> new Pending(r.getLong(1), r.getString(2)), videoId, limit);
    }

    public List<Delivery> dueDeliveries() {
        return db.query("""
            SELECT video_id,comment_id,send_attempts FROM comment_watch_item
            WHERE state='APPROVED' AND send_after<=? ORDER BY send_after,comment_id LIMIT 16
            """, (r, n) -> new Delivery(r.getLong(1), r.getLong(2), r.getInt(3)), now());
    }

    @Transactional
    public void deliver(Delivery delivery) {
        long videoId = delivery.videoId(), commentId = delivery.commentId();
        Video video = video(videoId, " FOR UPDATE SKIP LOCKED");
        if (video == null) return;
        Approval item = approval(videoId, commentId);
        if (item == null || !item.state().equals("APPROVED") || item.attempts() != delivery.attempts()) return;
        Plan plan = plan(videoId);
        if (!video.published() || plan == null || plan.ownerId() != video.ownerId() || plan.state().equals("STOPPED")) {
            inbox.commentDeleted(videoId, commentId);
            return;
        }
        var parent = db.queryForList("SELECT user_id FROM comment WHERE video_id=? AND comment_id=?", Long.class, videoId, commentId);
        if (parent.isEmpty() || parent.get(0) == video.ownerId()
                || !db.queryForList("SELECT comment_id FROM comment WHERE video_id=? AND parent_comment_id=? AND user_id=? LIMIT 1",
                    Long.class, videoId, commentId, video.ownerId()).isEmpty()) {
            inbox.commentDeleted(videoId, commentId);
            return;
        }
        var request = new CreateCommentRequest();
        request.setVideoId(videoId);
        request.setParentCommentId(commentId);
        request.setUserId(video.ownerId());
        request.setContent(item.text());
        comments.createAuthorComment(request, item.replyId());
        db.update("UPDATE comment_watch_item SET state='SENT' WHERE comment_id=?", commentId);
    }

    public void retryLater(Delivery job) {
        int attempts = job.attempts() + 1;
        db.update("""
            UPDATE comment_watch_item SET state=?,send_attempts=?,send_after=?
            WHERE video_id=? AND comment_id=? AND state='APPROVED' AND send_attempts=?
            """, attempts >= 3 ? "FAILED" : "APPROVED", attempts,
            now().plusSeconds(15L * attempts), job.videoId(), job.commentId(), job.attempts());
    }

    private Approval approval(long videoId, long commentId) {
        return db.query("""
            SELECT state,approved_text,reply_id,send_attempts FROM comment_watch_item WHERE video_id=? AND comment_id=? FOR UPDATE
            """, (r, n) -> new Approval(r.getString(1), r.getString(2), r.getObject(3, Long.class), r.getInt(4)),
            videoId, commentId).stream().findFirst().orElse(null);
    }

    private Plan plan(long videoId) {
        return db.query("SELECT owner_id,state,started_at,ends_at,next_run_at FROM comment_watch_plan WHERE video_id=?",
            (r, n) -> new Plan(r.getLong(1), r.getString(2), r.getObject(3, LocalDateTime.class),
                r.getObject(4, LocalDateTime.class), r.getObject(5, LocalDateTime.class)), videoId).stream().findFirst().orElse(null);
    }

    private Video video(long videoId, String lockClause) {
        return db.query("SELECT user_id,title,status,is_delete FROM video WHERE video_id=?" + lockClause,
            (r, n) -> new Video(r.getLong(1), r.getString(2), r.getInt(3), r.getInt(4) != 0),
            videoId).stream().findFirst().orElse(null);
    }

    private Video requireOwner(long videoId, long actor, boolean lock) {
        Video video = video(videoId, lock ? " FOR UPDATE" : "");
        if (video == null || video.deleted() || video.ownerId() != actor) throw missing();
        return video;
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }

    private void requireFeature() {
        if (!inbox.enabled()) throw operation("评论值守尚未启用");
    }

    private static BusinessException missing() { return new BusinessException(ErrorCode.NOT_FOUND_ERROR); }
    private static BusinessException operation(String message) { return new BusinessException(ErrorCode.OPERATION_ERROR, message); }
}
