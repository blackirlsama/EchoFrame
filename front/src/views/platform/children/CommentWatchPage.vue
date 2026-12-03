<script setup>
/* global defineProps */
import { onBeforeUnmount, onMounted, reactive, ref, watch } from "vue";
import { ElMessageBox } from "element-plus";
import request from "@/lib/request";
import { useUserStore } from "@/store/user";

const props = defineProps({ videoId: { type: String, required: true } });
const user = useUserStore();
const data = ref(null);
const loading = ref(false);
const saving = ref(false);
const error = ref("");
const previous = ref([]);
const before = ref(null);
const edits = reactive({});
const labels = {
  PENDING: "等待巡检",
  REVIEW: "待确认",
  APPROVED: "等待发送",
  SENT: "已回复",
  FAILED: "发送失败",
  DISMISSED: "已忽略",
  INVALID: "已失效",
};
const planLabels = { NONE: "未开启", ACTIVE: "值守中", ENDED: "已结束", STOPPED: "已停止" };
const formatTime = (value) => value && new Date(value).toLocaleString("zh-CN", { hour12: false });
const replyFor = (item) => edits[item.commentId] ?? item.draft ?? "";
let session;
let timer;

async function load(sessionAtStart, quiet = false) {
  if (!sessionAtStart || loading.value) return;
  loading.value = true;
  if (!quiet) error.value = "";
  try {
    const response = await request({
      url: sessionAtStart.url,
      params: { before: before.value },
      signal: sessionAtStart.controller.signal,
      authUserId: sessionAtStart.actor,
    });
    if (session !== sessionAtStart) return;
    data.value = response.data;
    if (!quiet) error.value = "";
  } catch (failure) {
    if (session === sessionAtStart && !quiet) {
      error.value = typeof failure === "string" ? failure : "加载失败，请重试";
    }
  } finally {
    if (session === sessionAtStart) loading.value = false;
  }
}

async function mutate(path, method, body, commentId) {
  if (!session || saving.value || loading.value) return;
  const current = session;
  saving.value = true;
  error.value = "";
  try {
    await request({
      url: current.url + path,
      method,
      data: body,
      signal: current.controller.signal,
      authUserId: current.actor,
    });
    if (session !== current) return;
    if (commentId) delete edits[commentId];
    await load(current);
  } catch (failure) {
    if (session === current) {
      error.value = typeof failure === "string" ? failure : "操作失败，请重试";
    }
  } finally {
    if (session === current) saving.value = false;
  }
}

async function setEnabled(enabled) {
  const current = session;
  if (!enabled) {
    try {
      await ElMessageBox.confirm("停止后，尚未发送的回复和待处理项将失效。", "停止评论值守", {
        confirmButtonText: "停止值守",
        cancelButtonText: "继续值守",
      });
    } catch {
      return;
    }
  }
  if (session === current) await mutate("", "PUT", { enabled });
}

function approve(item) {
  const text = item.state === "FAILED" ? item.approvedText : replyFor(item);
  return mutate("/" + item.commentId + "/approve", "POST", { text }, item.commentId);
}

function dismiss(item) {
  return mutate("/" + item.commentId + "/dismiss", "POST", null, item.commentId);
}

function paginate(forward) {
  if (loading.value || saving.value) return;
  if (forward) {
    previous.value.push(before.value);
    before.value = data.value.nextBefore;
  } else {
    before.value = previous.value.pop();
  }
  load(session);
}

watch(() => [props.videoId, user.isLogin, user.user.userId], ([videoId, loggedIn, actor]) => {
  session?.controller.abort();
  data.value = null;
  loading.value = false;
  saving.value = false;
  error.value = "";
  before.value = null;
  previous.value = [];
  for (const id of Object.keys(edits)) delete edits[id];
  session = loggedIn ? { actor, controller: new AbortController(), url: "/creator/videos/" + videoId + "/comment-watch" } : null;
  load(session);
}, { immediate: true });

onMounted(() => {
  timer = setInterval(() => {
    if (!saving.value && !document.hidden && (data.value?.state === "ACTIVE"
        || data.value?.items.some((item) => item.state === "APPROVED"))) {
      load(session, true);
    }
  }, 10000);
});
onBeforeUnmount(() => {
  session?.controller.abort();
  session = null;
  clearInterval(timer);
});
</script>

<template>
  <section class="watch-page">
    <router-link to="/platform/manuscripts" class="back-link">返回稿件管理</router-link>
    <header class="watch-header">
      <div>
        <h1>评论值守</h1>
        <p v-if="data">{{ data.videoTitle }}</p>
      </div>
      <el-button v-if="data?.available && data.published" type="primary" :disabled="saving || loading"
        @click="setEnabled(data.state !== 'ACTIVE')">
        {{ data.state === "ACTIVE" ? "停止值守" : "开启值守" }}
      </el-button>
    </header>

    <p v-if="error" class="watch-error" role="alert">{{ error }}</p>
    <p v-if="loading && !data" role="status">正在加载…</p>
    <el-button v-if="!data && error" @click="load(session)">重试</el-button>
    <p v-if="data && !data.available" class="notice">此站点尚未启用评论值守。</p>

    <template v-if="data?.available">
      <div class="watch-status">
        <strong>{{ planLabels[data.state] }}</strong>
        <span v-if="data.state === 'ACTIVE'">下次巡检 {{ formatTime(data.nextRunAt) }}</span>
        <span v-if="data.state === 'ACTIVE'">值守截止 {{ formatTime(data.endsAt) }}</span>
      </div>
      <p v-if="data.state === 'NONE' || data.state === 'STOPPED'" class="notice">
        开启后收集接下来 72 小时的新评论。回复会在你确认后发送。
      </p>

      <div class="list-heading">
        <h2>值守记录</h2>
        <el-button :disabled="loading || saving" @click="load(session)">刷新</el-button>
      </div>
      <p v-if="!data.items.length" class="notice">当前没有值守记录。</p>
      <article v-for="item in data.items" :key="item.commentId" class="watch-item">
        <div class="item-heading">
          <strong>{{ labels[item.state] }}</strong>
          <span v-if="item.category === 'MANUAL' && item.state === 'REVIEW'">需要人工处理</span>
          <span v-if="item.category === 'SUGGESTED' && item.state === 'REVIEW'">模型拟稿，待确认</span>
        </div>
        <p class="original">{{ item.content ?? "原评论已删除" }}</p>
        <template v-if="item.state === 'REVIEW'">
          <label class="reply-editor">
            回复正文
            <textarea :value="replyFor(item)" :disabled="saving" maxlength="500" rows="3"
              placeholder="输入你要回复的内容" @input="edits[item.commentId] = $event.target.value" />
          </label>
          <div class="item-actions">
            <el-button :disabled="saving || loading" @click="dismiss(item)">忽略</el-button>
            <el-button type="primary" :disabled="saving || loading || !replyFor(item).trim() || !data.published"
              @click="approve(item)">确认发送</el-button>
          </div>
        </template>
        <p v-else-if="item.approvedText" class="saved-reply">确认回复：{{ item.approvedText }}</p>
        <div v-if="item.state === 'FAILED'" class="item-actions">
          <el-button :disabled="saving || loading" @click="dismiss(item)">忽略</el-button>
          <el-button :disabled="saving || loading || !data.published" @click="approve(item)">重试发送</el-button>
        </div>
      </article>
      <div v-if="previous.length || data.nextBefore" class="item-actions pagination">
        <el-button :disabled="!previous.length || loading || saving" @click="paginate(false)">上一页</el-button>
        <el-button :disabled="!data.nextBefore || loading || saving" @click="paginate(true)">下一页</el-button>
      </div>
    </template>
  </section>
</template>

<style scoped>
.watch-page { max-width: 960px; margin: 0 auto; padding: 28px; }
.back-link { color: #a94d31; font-size: 13px; }
.watch-header, .list-heading, .item-heading { display: flex; justify-content: space-between; align-items: center; gap: 12px; }
.watch-header { margin: 18px 0; }
h1 { margin: 0; font-size: 24px; }
h2 { margin: 0; font-size: 17px; }
.watch-header p, .notice, .item-heading span { color: #666d78; font-size: 14px; }
.watch-header p { margin: 6px 0 0; overflow-wrap: anywhere; }
.watch-status { display: flex; flex-wrap: wrap; gap: 8px 20px; padding: 12px; background: #f7f8fa; border-radius: 6px; font-size: 13px; }
.list-heading { margin: 24px 0 8px; }
.watch-item { border-top: 1px solid #edf0f3; padding: 14px 0; }
.original, .saved-reply { white-space: pre-wrap; overflow-wrap: anywhere; }
.saved-reply { color: #666d78; }
.reply-editor { display: grid; gap: 6px; font-size: 13px; }
.reply-editor textarea { resize: vertical; min-width: 0; border: 1px solid #d7dbe1; border-radius: 6px; padding: 10px; font: inherit; color: inherit; }
.item-actions { display: flex; justify-content: flex-end; margin-top: 10px; }
.watch-error { color: #a52c21; overflow-wrap: anywhere; }
.pagination { padding: 12px 0; }
@media (max-width: 699px) {
  .watch-page { padding: 16px; }
  .watch-header { align-items: flex-start; }
}
</style>
