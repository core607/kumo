<script setup>
import { computed, nextTick, onMounted, onUnmounted, ref, shallowRef } from "vue";
import RunHistory from "./RunHistory.vue";

const steps = [
  ["draft", "起草", "起草需求", "请需求分析 Agent 按原始需求起草第一版。", "本案例使用固定指令，无需连接模型。"],
  ["ask", "追问", "发起追问", "能否增加手机号？", "只记录答复，保留 v1 原文。"],
  ["return", "退回", "退回修改", "去掉金额", "退回 v1 并记录意见，暂不生成新稿。"],
  ["revise", "修订", "生成修订稿", "每次最多 500 条", "结合 v1 和退回意见生成 v2。"],
  ["approve", "批准", "批准 v2", "确认采用修订稿？", "批准后由你发起技术设计。"],
  ["design", "设计", "生成技术设计", "将 v2 交给技术设计 Agent。", "只传递获批的正文，讨论记录留在需求分析节点。"],
].map(([action, label, button, prompt, hint]) => ({ action, label, button, prompt, hint }));

const state = shallowRef({ version: 0, drafts: [], runs: [] });
const loaded = ref(false);
const busy = ref(false);
const error = ref("");
const next = ref(null);
const refresh = ref(null);
const designInput = ref(null);
const history = ref(null);

const runs = computed(() => Object.fromEntries(state.value.runs.map(run => [run.action, run])));
const running = computed(() => state.value.runs.some(run => run.status === "running"));
const status = computed(() => {
  const { version, approved, feedback } = state.value;
  return approved ? "已批准 v2" : version === 2 ? "待批准" : feedback ? "已退回" : version ? "待评审" : "原始需求";
});
const done = computed(() => ({
  draft: state.value.version >= 1,
  ask: runs.value.ask?.status === "succeeded",
  return: !!state.value.feedback,
  revise: state.value.version >= 2,
  approve: state.value.approved === 2,
  design: runs.value.design?.status === "succeeded",
}));
// A failed question has no answer, but the reviewer can still return the original draft.
const questionFailed = computed(() => runs.value.ask?.status === "failed");
const skipped = action => action === "ask" &&
  (questionFailed.value || (!runs.value.ask && !!state.value.feedback));
const index = computed(() => steps.findIndex(({ action }) => !done.value[action] && !skipped(action)));
const failed = computed(() => {
  const current = runs.value[steps[index.value]?.action];
  return current?.status === "failed" ? current : null;
});
const panel = computed(() => {
  if (!loaded.value) return { caption: "本地演示", prompt: "正在读取进度…", button: "加载中…" };
  if (failed.value) return { caption: "本次运行失败", prompt: "请检查运行记录",
    button: "查看运行记录", hint: "使用新的数据目录可重新演示。" };
  const step = steps[index.value];
  if (!step) return { caption: "交接完成", prompt: "技术设计已生成",
    button: "查看技术设计", hint: "可展开实际输入，核对它与获批的 v2。" };
  return { ...step, caption: "0" + (index.value + 1) + " / 06　" + step.label };
});

const lifetime = new AbortController();
let poll;
let returnFocus = false;

async function request(path, options) {
  const signal = AbortSignal.any([lifetime.signal, AbortSignal.timeout(10000)]);
  const response = await fetch(path, { ...options, cache: "no-store", signal });
  const result = await response.json();
  if (!response.ok) throw new Error(result.error || "请求失败");
  return result;
}

async function sync(action, allowCaseChange = false) {
  if (busy.value || lifetime.signal.aborted) return;
  clearTimeout(poll);
  busy.value = true;
  error.value = "";
  try {
    if (action) {
      returnFocus = document.activeElement === next.value;
      const path = action === "return" || action === "approve" ? "/api/review" : "/runs";
      const { version, caseId } = state.value;
      const body = new URLSearchParams({ action, version, caseId });
      await request(path, { method: "POST", body });
    }
    const snapshot = await request("/api/case");
    if (lifetime.signal.aborted) return;
    if (!snapshot.caseId) throw new Error("未返回案例标识");
    if (loaded.value && !allowCaseChange && state.value.caseId !== snapshot.caseId) {
      throw new Error("案例已切换，请刷新进度并核对当前稿件。");
    }
    state.value = snapshot;
    loaded.value = true;
    if (running.value) poll = setTimeout(() => sync(), 500);
  } catch (cause) {
    if (lifetime.signal.aborted) return;
    error.value = cause.message.includes("刷新进度") ? cause.message : cause.message + "。请刷新进度，核对当前状态。";
  } finally {
    busy.value = false;
  }
  await nextTick();
  if (returnFocus && (error.value || !running.value) && !lifetime.signal.aborted) {
    if (document.activeElement === document.body || document.activeElement === next.value) {
      (error.value ? refresh.value : next.value).focus({ preventScroll: true });
    }
    returnFocus = false;
  }
}

function guardRepeat(event) {
  // Native Enter clicks have detail 0 even after focus returns to a different action.
  if (event.repeat) event.preventDefault();
}

function advance(event) {
  // The next click of a double-click must not approve a just-created revision.
  if (event.detail > 1 || error.value || busy.value || running.value) return;
  if (panel.value.action) return sync(panel.value.action);
  const target = failed.value ? history.value.rowFor(failed.value.id) : designInput.value;
  target.open = true;
  target.querySelector("summary").focus({ preventScroll: true });
  target.scrollIntoView({ block: "center" });
}

onMounted(() => sync());
onUnmounted(() => {
  clearTimeout(poll);
  lifetime.abort();
});
</script>

<template>
  <a class="skip" href="#next">跳至当前操作</a>
  <header>
    <div class="wrap bar">
      <svg class="mark" aria-hidden="true" viewBox="0 0 32 32">
        <path d="M10 23a6 6 0 0 1 0-12 7 7 0 0 1 13 3 4.5 4.5 0 0 1-1 9h-6" />
        <path d="m12 18 4-4m-4 4 4 4" />
      </svg>
      <b>Kumo</b><span class="product">需求评审</span>
      <span class="mode">{{ state.provider && state.provider !== "offline" ? state.provider : "离线模板" }}</span>
      <a class="admin" href="./admin/">管理后台</a>
      <button id="refresh" ref="refresh" type="button" :disabled="busy"
              @keydown.enter="guardRepeat" @click="sync(null, true)">
        <svg aria-hidden="true" viewBox="0 0 24 24"><path d="M20 10a8 8 0 1 0-1 7M20 4v6h-6"/></svg>
        刷新进度
      </button>
    </div>
  </header>
  <main class="wrap">
    <div class="intro">
      <h1>客服订单导出</h1><code>REQ-42</code>
      <code v-if="loaded" :title="state.caseId">案例 {{ state.caseId.slice(0, 8) }}</code>
      <span>固定案例 · 人工审批由示例业务页模拟</span>
    </div>
    <ol id="steps" aria-label="评审进度">
      <li v-for="({ action, label }, i) in steps" :key="action" :class="{ done: done[action] }"
          :aria-current="i === index ? 'step' : undefined">
        <span>{{ done[action] ? "✓" : skipped(action) ? "–" : i + 1 }}</span>{{ label }}
      </li>
    </ol>
    <p id="error" role="alert">{{ error }}</p>
    <div class="workspace">
      <section class="paper">
        <h2>需求文档 <span id="status">{{ status }}</span></h2>
        <p class="request">客服按筛选条件导出本人可见的订单，不含手机号。</p>
        <div v-if="!state.drafts.length" id="empty">
          <svg aria-hidden="true" viewBox="0 0 64 64">
            <path d="M9 14 38 7l10 42-29 7Z" fill="#d4eae5" stroke="none"/>
            <path d="M19 10h22l11 11v33H19Z" fill="white"/>
            <path d="M41 10v11h11M26 27h19M26 34h19M26 41h11"/>
          </svg>
          <strong>等待起草</strong>起草后可以追问、退回修改和对比版本。
        </div>
        <div id="drafts">
          <article v-for="draft in state.drafts" :key="draft.version" :class="{ previous: draft.version < state.version }">
            <h3>{{ draft.version < state.version ? "原稿" : draft.version === 2 ? "修订稿" : "初稿" }} · v{{ draft.version }}</h3>
            <p>{{ draft.text }}</p>
          </article>
        </div>
        <div v-if="done.design" id="design">
          <h3>技术设计</h3>
          <p>{{ runs.design.output }}</p>
          <details ref="designInput">
            <summary>查看实际输入 · v{{ runs.design.inputVersion }}</summary>
            <p>{{ runs.design.inputText }}</p>
          </details>
        </div>
      </section>
      <section class="action">
        <div aria-live="polite" aria-atomic="true">
          <p id="caption">{{ panel.caption }}</p>
          <h2 id="prompt">{{ panel.prompt }}</h2>
          <p id="hint">{{ panel.hint }}</p>
        </div>
        <button id="next" ref="next" type="button" :disabled="!loaded || busy || running || !!error"
                @keydown.enter="guardRepeat" @click="advance">
          {{ running ? "运行中…" : panel.button }}
        </button>
      </section>
      <section class="discussion">
        <h2>讨论与意见</h2>
        <div id="messages">
          <p v-if="runs.ask"><strong>发起人追问</strong>{{ runs.ask.instruction }}</p>
          <p v-if="done.ask"><strong>需求分析</strong>{{ runs.ask.output }}</p>
          <p v-if="questionFailed"><strong>追问失败</strong>未取得有效答复，原稿保持不变。</p>
          <p v-if="state.feedback"><strong>评审人退回</strong>{{ state.feedback }}</p>
          <p v-if="runs.revise"><strong>发起人补充</strong>{{ runs.revise.instruction }}</p>
          <template v-if="!runs.ask && !state.feedback && !runs.revise">追问和退回意见会记录在这里。</template>
        </div>
      </section>
    </div>
    <RunHistory ref="history" :runs="state.runs" :steps="steps" />
  </main>
</template>
