<script setup>
import { computed, nextTick, onBeforeUnmount, ref, shallowRef, watch } from "vue";
import { ArrowLeft, ArrowUpRight, Download, FileText, Search, X } from "@lucide/vue";
import Document from "./Document.vue";
import { appName, businessCode, businessName, conversationKey, nodeKey, nodeName, objectKey,
  projectName, runKey, usageOf } from "./KumoSessionList.vue";

const props = defineProps({ group: Object, focus: Object, base: String, format: Object, request: Function, canRun: Boolean, backLabel: String });
const emit = defineEmits(["run", "back"]);
const latest = computed(() => props.group.latest);
const link = computed(() => {
  const item = latest.value;
  if (!item.businessUrl) return "";
  try {
    const url = item.appId === "sample" ? new URL(item.businessUrl, props.base) : new URL(item.businessUrl);
    if (["http:", "https:"].includes(url.protocol) && !url.username && !url.password) return url.href;
  } catch { /* Missing or malformed upstream links stay unavailable. */ }
  return "";
});
const node = ref(""), channel = ref(""), draft = ref(""), query = ref("");
const page = ref(1), retry = ref(0), failed = ref(""), result = shallowRef(null);
const nodes = computed(() => new Map(props.group.runs.map(r => [nodeKey(r), nodeName(r)]).reverse()));
const byNode = computed(() => props.group.runs.filter(r => !node.value || nodeKey(r) === node.value));
const channels = computed(() => new Map(byNode.value.filter(r => r.sessionId).map(r => [conversationKey(r), r])));
const scope = computed(() => byNode.value.filter(r => !channel.value || conversationKey(r) === channel.value));
const usage = computed(() => usageOf(scope.value));
const artifacts = computed(() => new Map(props.group.runs.filter(r => r.artifactId).map(r => [r.artifactId, r])));
const events = { approve: "人工批准", return: "退回修改", restart: "重新开始会话", cancel: "申请取消" };
const focused = computed(() => props.focus && runKey(props.focus));
const list = ref(null);

watch([() => props.group.key, focused], () => {
  node.value = props.focus ? nodeKey(props.focus) : "";
  channel.value = props.focus?.sessionId ? conversationKey(props.focus) : "";
  query.value = draft.value = "";
  const index = scope.value.findIndex(r => runKey(r) === focused.value);
  page.value = 1 + Math.floor(Math.max(0, index) / 10);
}, { immediate: true });

function search() {
  query.value = draft.value.trim();
  page.value = 1;
  retry.value++;
}
const signature = computed(() => JSON.stringify(scope.value.map(r => [runKey(r), r.status, r.reviewSequence, r.stage])));
watch([() => props.group.key, signature, node, channel, query, page, retry], async (_, previous, cleanup) => {
  const reader = new AbortController();
  const { signal } = reader;
  cleanup(() => reader.abort());
  result.value = null;
  failed.value = "";
  const selected = channels.value.get(channel.value);
  const body = { caseId: latest.value.caseId, id: latest.value.id, page: page.value, query: query.value,
    node: selected ? nodeKey(selected) : node.value, sessionId: selected?.sessionId || "" };
  try {
    const data = await props.request("/sessions/search", body, signal);
    if (signal.aborted) return;
    const expected = new Map(scope.value.map(r => [runKey(r), conversationKey(r)]));
    const lastPage = Math.max(1, Math.ceil(data.total / data.pageSize));
    if (data.page !== Math.min(lastPage, page.value) || data.items.some(r => objectKey(r) !== props.group.key ||
        expected.get(runKey(r)) !== conversationKey(r))) throw new Error("返回的任务与当前会话不符");
    result.value = data;
    await nextTick();
    if (!signal.aborted) list.value?.querySelector(".focused")?.scrollIntoView?.({ block: "nearest" });
  } catch (cause) {
    if (!signal.aborted) failed.value = cause.message;
  }
}, { immediate: true });

const modal = ref(null), target = shallowRef(null), documentText = ref(""), previewError = ref("");
let preview;
function clearPreview() {
  preview?.abort();
  documentText.value = previewError.value = "";
  target.value = null;
}
onBeforeUnmount(clearPreview);
watch(() => props.group.key, () => modal.value?.close());
async function openDocument(run) {
  clearPreview();
  target.value = run;
  preview = new AbortController();
  const { signal } = preview;
  if (!modal.value.open) modal.value.showModal();
  try {
    const path = "/runs/" + encodeURIComponent(run.caseId) + "/" + encodeURIComponent(run.id);
    const detail = await props.request(path, null, signal);
    if (signal.aborted) return;
    if (runKey(run) !== runKey(detail) || objectKey(detail) !== props.group.key ||
        conversationKey(run) !== conversationKey(detail) || run.artifactId !== detail.artifactId ||
        run.version !== detail.version) throw new Error("返回的文档与所选版本不符");
    if (!detail.output) throw new Error("该记录没有可预览的正文。");
    documentText.value = detail.output;
  } catch (cause) {
    if (!signal.aborted) previewError.value = cause.message;
  }
}
function download() {
  const anchor = document.createElement("a");
  anchor.href = URL.createObjectURL(new Blob([documentText.value], { type: "text/markdown;charset=utf-8" }));
  anchor.download = "Kumo-" + (target.value.version ? "v" + target.value.version : "回复") + ".md";
  anchor.click();
  setTimeout(() => URL.revokeObjectURL(anchor.href), 0);
}
</script>

<template>
  <div class="session" ref="list">
    <div class="heading">
      <button class="text" @click="emit('back')"><ArrowLeft />{{ backLabel || "返回会话管理" }}</button>
      <a v-if="link" :href="link" rel="noreferrer">原业务页面 <ArrowUpRight /></a>
    </div>
    <h2>{{ businessName(latest) }}</h2>
    <p class="context">{{ appName(latest) }} · {{ projectName(latest) }}<template v-if="businessCode(latest)"> · {{ businessCode(latest) }}</template></p>
    <form @submit.prevent="search">
      <select v-model="node" aria-label="节点" @change="channel = ''; page = 1">
        <option value="">全部节点</option>
        <option v-for="[key, name] in nodes" :key="key" :value="key">{{ name }}</option>
      </select>
      <select v-model="channel" aria-label="会话" @change="page = 1">
        <option value="">全部会话</option>
        <option v-for="([key, r], i) in channels" :key="key" :value="key">{{ nodeName(r) }} · 会话 {{ channels.size - i }}</option>
      </select>
      <input type="search" v-model="draft" aria-label="搜索会话内容" placeholder="搜索会话内容" maxlength="128" />
      <button class="primary"><Search />搜索</button>
      <button v-if="query" type="button" @click="draft = ''; search()">清除</button>
    </form>
    <div class="counts">
      <span>{{ channel ? 1 : channels.size }} 个会话 · {{ scope.length }} 个任务</span>
      <span :title="usage.count ? '输入 ' + usage.input + ' · 输出 ' + usage.output : ''">{{ usage.total }} Token
        <small v-if="usage.count && usage.count < scope.length">（{{ usage.count }} 次有记录）</small>
      </span>
    </div>
    <p v-if="failed" role="alert">{{ failed }} <button @click="retry++">重试</button></p>
    <p v-else-if="!result" role="status">正在读取记录…</p>
    <template v-else>
      <p v-if="!result.items.length" class="empty">没有匹配的会话记录。</p>
      <p v-else-if="query" class="matches" role="status">“{{ query }}” 匹配 {{ result.total }} 条记录</p>
      <article v-for="r in result.items" :key="runKey(r)" class="record" :class="{ focused: runKey(r) === focused }">
        <div class="heading">
          <h3><template v-if="nodeName(r) !== format.agentName?.(r)">{{ nodeName(r) }} · </template>{{ format.agentLabel(r) }}</h3>
          <small>{{ format.time(r.startedAt || r.createdAt) }}</small>
          <span class="badge" :class="format.tone(r)">{{ format.label(r) }}</span>
        </div>
        <p class="input" v-if="r.instruction"><b>指令</b>{{ r.instruction }}</p>
        <p v-if="r.inputExcerpt"><b>材料</b>{{ r.inputExcerpt }}</p>
        <p class="reply"><b>回复</b>{{ r.output || r.diagnostic?.message || "—" }}</p>
        <p v-for="event in r.reviewEvents" :key="event.sequence" class="decision">{{ events[event.action] }} · v{{ event.version }}
          <span v-if="event.note">{{ event.note }}</span></p>
        <div class="heading">
          <button v-if="r.artifactId || r.output" class="text" @click="openDocument(r)">
            <FileText />{{ r.artifactId ? "交付物 v" + r.version : "预览回复" }}
          </button>
          <button v-if="artifacts.has(r.inputArtifact)" class="text" @click="openDocument(artifacts.get(r.inputArtifact))">
            引用文档 v{{ artifacts.get(r.inputArtifact).version }}
          </button>
          <small>{{ usageOf([r]).total }} Token</small>
          <button v-if="canRun" class="text" @click="emit('run',r)">查看详情</button>
        </div>
      </article>
      <footer v-if="result.page > 1 || result.total > result.pageSize">
        <small>共 {{ result.total }} 条 · 第 {{ result.page }} 页</small>
        <button :disabled="result.page === 1" @click="page = result.page - 1">上一页</button>
        <button :disabled="result.page * result.pageSize >= result.total" @click="page = result.page + 1">下一页</button>
      </footer>
    </template>
    <dialog ref="modal" aria-labelledby="k-preview" @close="clearPreview">
      <header>
        <h2 id="k-preview">{{ target?.version ? "交付物 v" + target.version : "回复原文" }}</h2>
        <button v-if="documentText" @click="download"><Download />下载</button>
        <button aria-label="关闭预览" @click="modal.close()"><X /></button>
      </header>
      <p v-if="previewError" role="alert">{{ previewError }} <button @click="openDocument(target)">重试</button></p>
      <Document v-else-if="documentText" :text="documentText" />
      <p v-else role="status">正在读取文档…</p>
    </dialog>
  </div>
</template>

<style scoped>
.session { max-width: 1080px; margin: auto; overflow-wrap: anywhere; }
.heading, form, .counts { display: flex; align-items: center; flex-wrap: wrap; gap: 10px; }
.session > .heading, .counts { justify-content: space-between; margin-bottom: 16px; }
.context { margin-top: 4px; color: var(--muted); }
.matches { margin-bottom: 12px; color: var(--blue); }
a { display: inline-flex; align-items: center; gap: 4px; text-decoration: none; color: var(--blue); }
form { margin: 22px 0 14px; }
form select { flex: 1 1 128px; }
form select + select, form input { flex: 2 1 200px; }
.record { padding: 16px 20px; border: 1px solid var(--line); border-radius: 8px; }
.record.focused { border-color: var(--blue); }
article + article { margin-top: 12px; }
article p { display: grid; grid-template-columns: 3em minmax(0, 1fr); margin: 12px 0; white-space: pre-wrap; line-height: 1.75; }
article b { color: var(--muted); }
article .decision { display: block; padding: 9px 12px; background: #f5f7fb; color: #455670; border-radius: 6px; }
.decision span { margin-left: 8px; }
article .heading:last-child small { margin-left: auto; }
dialog { width: min(840px,100%); }
dialog :deep(.markdown h1) { display: block; }
@container kumo (max-width: 600px) {
  .record { padding: 12px; }
  .heading h3 { flex-basis: 100%; }
}
</style>
