package com.orangecode.tianmu.client;

import com.alibaba.otter.canal.client.CanalConnector;
import com.alibaba.otter.canal.protocol.CanalEntry;
import com.alibaba.otter.canal.protocol.Message;
import com.orangecode.tianmu.agentbridge.FeedbackVectorWork;
import com.orangecode.tianmu.esdao.UserEsDao;
import com.orangecode.tianmu.esdao.VideoEsDao;
import com.orangecode.tianmu.model.es.VideoEs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class CanalVideoIndexBatchTest {
    private static final long BATCH_ID = 42L;
    private final CanalConnector connector = mock(CanalConnector.class);
    private final VideoEsDao videos = mock(VideoEsDao.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<FeedbackVectorWork> vectorWork = mock(ObjectProvider.class);
    private final CanalClient client = new CanalClient(connector, mock(UserEsDao.class), videos,
            mock(StringRedisTemplate.class), vectorWork);

    @ParameterizedTest
    @EnumSource(value = CanalEntry.EventType.class, names = {"INSERT", "UPDATE", "DELETE"})
    void rollsBackWhenVideoIndexWriteFails(CanalEntry.EventType type) {
        var unavailable = new IllegalStateException("index unavailable");
        when(videos.save(any(VideoEs.class))).thenThrow(unavailable);
        doThrow(unavailable).when(videos).deleteById(99L);
        var batch = new Message(BATCH_ID, List.of(videoEvent(type, 99L)));

        assertSame(unavailable, assertThrows(IllegalStateException.class, () -> client.processBatch(batch)));

        verify(connector).rollback(BATCH_ID);
        verify(connector, never()).ack(BATCH_ID);
    }

    @Test
    void acknowledgesReplayedBatchOnlyAfterBothVideoWritesSucceed() {
        var unavailable = new IllegalStateException("index unavailable");
        var warmup = mock(FeedbackVectorWork.class);
        when(vectorWork.getIfAvailable()).thenReturn(warmup);
        when(videos.save(argThat(video -> video.getId() == 99L)))
                .thenThrow(unavailable)
                .thenAnswer(call -> call.getArgument(0));
        var entries = List.of(
                videoEvent(CanalEntry.EventType.INSERT, 98L),
                videoEvent(CanalEntry.EventType.INSERT, 99L));
        var batch = new Message(BATCH_ID, entries);

        assertSame(unavailable, assertThrows(IllegalStateException.class, () -> client.processBatch(batch)));
        verify(connector, never()).ack(BATCH_ID);
        verifyNoInteractions(warmup);

        long replayBatchId = BATCH_ID + 1;
        client.processBatch(new Message(replayBatchId, entries));

        var order = inOrder(videos, warmup, connector);
        order.verify(videos).save(argThat(video -> video.getId() == 98L));
        order.verify(videos).save(argThat(video -> video.getId() == 99L));
        order.verify(connector).rollback(BATCH_ID);
        order.verify(videos).save(argThat(video -> video.getId() == 98L));
        order.verify(videos).save(argThat(video -> video.getId() == 99L));
        order.verify(warmup).changed(98L);
        order.verify(warmup).changed(99L);
        order.verify(connector).ack(replayBatchId);
        verifyNoMoreInteractions(warmup, connector);
    }

    @Test
    void incompleteVideoRowDoesNotBlockTheNextVideoWrite() {
        var partialUpdate = videoEvent(CanalEntry.EventType.UPDATE, 98L,
                List.of(column("title", "renamed video")));
        var batch = new Message(BATCH_ID, List.of(partialUpdate, videoEvent(CanalEntry.EventType.INSERT, 99L)));

        client.processBatch(batch);

        var order = inOrder(videos, connector);
        order.verify(videos).save(argThat(video -> video.getId() == 99L));
        order.verify(connector).ack(BATCH_ID);
        verifyNoMoreInteractions(videos, connector);
    }

    private CanalEntry.Entry videoEvent(CanalEntry.EventType type, long videoId) {
        return videoEvent(type, videoId, List.of(
                column("user_id", "1"), column("title", "sample video"),
                column("create_time", "2026-01-01 12:00:00"), column("duration", "42"),
                column("file_url", "sample.mp4"), column("cover_url", "sample.png")));
    }

    private CanalEntry.Entry videoEvent(CanalEntry.EventType type, long videoId, List<CanalEntry.Column> fields) {
        var row = CanalEntry.RowData.newBuilder();
        var id = column("video_id", Long.toString(videoId));
        if (type == CanalEntry.EventType.DELETE) {
            row.addBeforeColumns(id);
        } else {
            row.addAfterColumns(id).addAllAfterColumns(fields);
        }
        return CanalEntry.Entry.newBuilder()
                .setEntryType(CanalEntry.EntryType.ROWDATA)
                .setHeader(CanalEntry.Header.newBuilder().setSchemaName("tianmu").setTableName("video"))
                .setStoreValue(CanalEntry.RowChange.newBuilder()
                        .setEventType(type).addRowDatas(row).build().toByteString())
                .build();
    }

    private CanalEntry.Column column(String name, String value) {
        return CanalEntry.Column.newBuilder().setName(name).setValue(value).build();
    }
}
