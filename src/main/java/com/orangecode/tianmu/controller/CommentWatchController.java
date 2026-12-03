package com.orangecode.tianmu.controller;

import com.orangecode.tianmu.application.CommentWatch;
import com.orangecode.tianmu.application.CurrentUser;
import com.orangecode.tianmu.common.BaseResponse;
import com.orangecode.tianmu.common.ErrorCode;
import com.orangecode.tianmu.common.ResultUtils;
import com.orangecode.tianmu.exception.BusinessException;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/creator/videos/{videoId}/comment-watch")
public class CommentWatchController {
    private final CommentWatch watch;
    private final CurrentUser user;

    public CommentWatchController(CommentWatch watch, CurrentUser user) {
        this.watch = watch;
        this.user = user;
    }

    public record Settings(Boolean enabled) {}
    public record Reply(String text) {}

    @GetMapping
    public ResponseEntity<BaseResponse<CommentWatch.Page>> view(@PathVariable long videoId, @RequestParam(required = false) Long before) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(ResultUtils.success(watch.view(user.requireUserId(), videoId, before)));
    }

    @PutMapping
    public BaseResponse<Boolean> settings(@PathVariable long videoId, @RequestBody Settings settings) {
        long actor = user.requireUserId();
        if (settings.enabled() == null) throw new BusinessException(ErrorCode.PARAMS_ERROR);
        watch.setEnabled(actor, videoId, settings.enabled());
        return ResultUtils.success(true);
    }

    @PostMapping("/{commentId}/approve")
    public BaseResponse<Boolean> approve(@PathVariable long videoId, @PathVariable long commentId, @RequestBody Reply reply) {
        watch.approve(user.requireUserId(), videoId, commentId, reply.text());
        return ResultUtils.success(true);
    }

    @PostMapping("/{commentId}/dismiss")
    public BaseResponse<Boolean> dismiss(@PathVariable long videoId, @PathVariable long commentId) {
        watch.dismiss(user.requireUserId(), videoId, commentId);
        return ResultUtils.success(true);
    }
}
