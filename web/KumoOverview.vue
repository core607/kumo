<script>
const calendar = new Intl.DateTimeFormat("sv-SE", { dateStyle: "short" });
export const dayOf = time => time && Number.isFinite(new Date(time).getTime()) ? calendar.format(new Date(time)) : "";
export const abnormal = run => ["failed", "timeout", "cleanup_pending"].includes(run.status);
export function tokens({ usage }) {
  if (Number.isFinite(usage?.inputTokens) && Number.isFinite(usage?.outputTokens)) {
    return usage.inputTokens + usage.outputTokens;
  }
}
</script>

<script setup>
import { computed } from "vue";
import { Activity, ArrowRight, ChevronRight, CircleAlert, Coins, FileText, Inbox, List } from "@lucide/vue";

const props = defineProps({
  active: Array, queue: Array, history: Array, recent: Array, now: Number, format: Object, readOnly: Boolean,
});
const emit = defineEmits(["open", "all", "select"]);
const usage = computed(() => {
  const values = props.history.map(tokens).filter(Number.isFinite);
  return { count: values.length, total: values.reduce((a, b) => a + b, 0) };
});
const failures = computed(() => props.history.filter(abnormal).length);
const stats = computed(() => [
  { name: "运行任务", icon: Activity, value: props.active.length, note: "含取消中的任务", section: "runs" },
  { name: "等待队列", icon: List, value: props.queue.length, note: "等待调度", section: "queue" },
  { name: "异常任务", icon: CircleAlert, value: failures.value, note: "失败、超时或待回收", filter: "abnormal" },
  { name: "Token 用量", icon: Coins, value: usage.value.count ? usage.value.total.toLocaleString() : "—",
    note: usage.value.count + " 个任务有记录", filter: "metered" },
]);
const trend = computed(() => {
  const days = new Map();
  for (let i = 6; i >= 0; i--) {
    const date = new Date(props.now);
    date.setDate(date.getDate() - i);
    const key = dayOf(date);
    days.set(key, { key, count: 0, errors: 0 });
  }
  for (const run of props.history) {
    const day = days.get(dayOf(run.finishedAt));
    if (!day) continue;
    day.count++;
    if (abnormal(run)) day.errors++;
  }
  const series = [...days.values()];
  const peak = Math.max(...series.map(day => day.count));
  const step = Math.max(1, Math.ceil(peak / 6));
  const intervals = Math.max(4, Math.floor(peak / step) + 1);
  const ticks = Array.from({ length: intervals + 1 }, (_, i) => (intervals - i) * step);
  const highest = peak && series.findLast(day => day.count === peak);
  // Each 100-unit column is also a native button, so labels and dots stay crisp at any width.
  const points = series.map((day, i) => ({
    ...day, x: i * 100 + 50, y: 100 - day.count * 100 / ticks[0], peak: day === highest,
    title: day.key + " 结束 " + day.count + " 个任务，异常 " + day.errors + " 个",
  }));
  return { points, ticks, empty: !peak, line: points.map(p => p.x + "," + p.y).join(" ") };
});
const results = computed(() => {
  let offset = 0;
  return [
    ["已完成", "succeeded", props.history.filter(r => r.status === "succeeded").length, "#2670ff"],
    ["异常", "abnormal", failures.value, "#ff746b"],
    ["已取消", "cancelled", props.history.filter(r => r.status === "cancelled").length, "#b7c1d2"],
  ].map(([name, status, count, color]) => {
    const share = props.history.length ? count * 100 / props.history.length : 0;
    const percentage = props.history.length ? "(" + Number(share.toFixed(1)) + "%)" : "—";
    const segment = { name, status, count, color, share, offset, percentage };
    offset += share;
    return segment;
  });
});
function businessName(run) {
  const title = run.businessTitle?.trim() || run.requirementId;
  if (!title) return !run.appId && run.action !== "invoke" ? "固定示例" : props.format.operation(run) || "—";
  return /^[\da-f]{8}-(?:[\da-f]{4}-){3}[\da-f]{12}$/i.test(title) ? "REQ-" + title.slice(0, 6).toUpperCase() : title;
}
function submitted(run) {
  const date = run.createdAt || run.startedAt;
  const time = props.format.time(date);
  return dayOf(date) === dayOf(props.now) ? time.slice(-8) : time.slice(-14);
}
</script>

<template>
  <div class="overview" :class="{ readonly: readOnly }">
    <section class="stats" aria-label="运行指标">
      <button v-for="stat in stats" :key="stat.name" :data-metric="stat.filter || stat.section" :title="stat.note"
              :disabled="readOnly" @click="emit('open', stat.section || 'history', stat.filter)">
        <span><component :is="stat.icon" aria-hidden="true" />{{ stat.name }}</span>
        <strong>{{ stat.value }}</strong>
        <small>{{ stat.note }}</small>
      </button>
    </section>
    <div class="insights">
      <section aria-label="按本地结束日期统计">
        <h2>近 7 日执行趋势</h2>
        <div class="plot">
          <div class="axis" aria-hidden="true"><span v-for="tick in trend.ticks" :key="tick">{{ tick }}</span></div>
          <div class="bars">
            <svg viewBox="0 0 700 100" preserveAspectRatio="none" aria-hidden="true">
              <defs>
                <linearGradient id="trend-fill" x2="0" y2="1">
                  <stop stop-color="#337bff" stop-opacity=".21" />
                  <stop offset="1" stop-color="#337bff" stop-opacity=".05" />
                </linearGradient>
              </defs>
              <line v-for="tick in trend.ticks" :key="tick" x2="700" :y1="100 - tick * 100 / trend.ticks[0]"
                    :y2="100 - tick * 100 / trend.ticks[0]" vector-effect="non-scaling-stroke" />
              <polygon :points="'50,100 ' + trend.line + ' 650,100'" fill="url(#trend-fill)" />
              <polyline :points="trend.line" fill="none" stroke="currentColor" vector-effect="non-scaling-stroke" />
            </svg>
            <small v-if="trend.empty">近 7 日暂无结束的任务</small>
            <button v-for="day in trend.points" :key="day.key" :data-day="day.key" :title="day.title" :aria-label="day.title"
                    :style="{ '--y': day.y + '%' }" :disabled="readOnly" @click="emit('open','history','',day.key)">
              <span :class="{ peak: day.peak }">{{ day.count }}</span>
              <time :datetime="day.key">{{ day.key.slice(5).replace('-', '/') }}</time>
            </button>
          </div>
        </div>
      </section>
      <section>
        <h2>执行结果</h2>
        <div class="results">
          <button class="ring" :disabled="readOnly" :aria-label="'已结束 ' + history.length + ' 个任务'" @click="emit('open','history')">
            <svg viewBox="0 0 100 100" aria-hidden="true">
              <circle cx="50" cy="50" r="43" stroke="#eef2f8" />
              <circle v-for="r in results" :key="r.status" cx="50" cy="50" r="43" pathLength="100"
                      :stroke="r.color" :stroke-dasharray="r.share + ' 100'" :stroke-dashoffset="-r.offset" />
            </svg>
            <strong>{{ history.length }}</strong>{{ history.length ? '总任务' : '暂无结果' }}
          </button>
          <div>
            <button v-for="r in results" :key="r.status" class="outcome" :style="{ '--color': r.color }"
                    :disabled="readOnly" @click="emit('open','history',r.status)">
              {{ r.name }}<span>{{ r.count }}</span><span>{{ r.percentage }}</span>
            </button>
          </div>
        </div>
      </section>
    </div>
    <section class="latest">
      <div class="heading"><h2>最近任务</h2><button v-if="!readOnly" class="text" @click="emit('all')">查看全部 <ArrowRight /></button></div>
      <table v-if="recent.length" aria-label="最近任务">
        <thead><tr><th>业务名称</th><th>Agent</th><th>状态</th><th>耗时</th><th>提交时间</th><th></th></tr></thead>
        <tbody>
          <tr v-for="r in recent" :key="r.caseId + ':' + r.id" :class="{link: !readOnly}" @click="!readOnly && emit('select', r)">
            <td><button :data-run="r.id" :disabled="readOnly" :title="businessName(r)"><FileText aria-hidden="true" /><span>{{ businessName(r) }}</span></button></td>
            <td :title="format.agentLabel(r)">{{ format.agentName(r) }}</td>
            <td><span class="badge" :class="format.tone(r)">{{ format.label(r) }}</span></td>
            <td>{{ r.status === 'queued' ? '—' : format.duration(r) }}</td>
            <td :title="format.time(r.createdAt || r.startedAt)">{{ submitted(r) }}</td>
            <td><ChevronRight v-if="!readOnly" aria-hidden="true" /></td>
          </tr>
        </tbody>
      </table>
      <div v-else class="empty"><Inbox />暂无任务记录</div>
    </section>
  </div>
</template>

<style scoped>
:global(.console main.overview-page) { background: #f4f7fc; padding: 10px clamp(12px,1.3cqw,20px) 18px; }
.overview {
  container: overview / inline-size;
  display: grid; grid-template-columns: 100%; gap: clamp(12px,1.2cqw,18px);
  font-variant-numeric: tabular-nums; color: #16233d; --accent: #115aff; --border: 1px solid #d5e0f0;
}
section { background: white; border: var(--border); border-radius: 11px; min-width: 0; }
h2 { font-size: clamp(17px,1.6cqw,22px); line-height: 1.45; }
button { padding: 0; border: 0; background: transparent; }
.readonly button:disabled { opacity: 1; cursor: default; }
strong { font-size: clamp(26px,2.85cqw,40px); line-height: 1.15; font-weight: 650; }
.stats { display: grid; grid-template-columns: repeat(4,minmax(0,1fr)); padding-block: clamp(14px,1.5cqw,22px); }
.stats button { display: grid; justify-items: start; justify-content: start; gap: 8px; padding-inline: 3cqw 1cqw; border-radius: 0; }
.stats button + button { border-left: var(--border); }
.stats span { display: flex; align-items: center; gap: 1em; font-size: clamp(14px,1.35cqw,19px); }
.stats svg { color: var(--accent); width: 1.55em; height: 1.55em; }
.stats [data-metric=abnormal] svg { color: #ef443c; }
.stats strong { white-space: normal; overflow-wrap: anywhere; text-align: left; }
.stats small { position: absolute; clip-path: inset(50%); width: 1px; height: 1px; overflow: hidden; }
.insights { display: grid; grid-template-columns: 1.62fr 1fr; gap: inherit; }
.insights section { padding: clamp(12px,1cqw,15px) clamp(12px,1.4cqw,20px) 18px; }
.plot, .results { display: grid; height: clamp(177px,25vh,236px); margin-top: 12px; }
.plot { grid-template-columns: auto 1fr; gap: 1em; padding-block: 30px 26px; font-size: clamp(12px,1.15cqw,16px); }
.axis { display: flex; flex-direction: column; justify-content: space-between; text-align: right; line-height: 0; }
.bars { position: relative; display: grid; grid-template-columns: repeat(7,minmax(0,1fr)); color: var(--accent); }
.bars svg { width: 100%; height: 100%; position: absolute; overflow: visible; }
.bars line { stroke: #c7d6ed; stroke-width: 1.2; stroke-dasharray: 5 3; }
.bars line:last-of-type { stroke-dasharray: none; }
.bars polyline { stroke-width: 2.7; }
.bars small { position: absolute; place-self: center; padding: 3px 10px; background: white; pointer-events: none; }
.bars button { position: relative; color: var(--ink); border-radius: 0; }
.bars button:is(:hover,:focus-visible) { background: #246fff0a; }
.bars button::before {
  content: ""; position: absolute; top: var(--y); transform: translateY(-50%); width: .84em; height: .84em;
  border: 2px solid var(--accent); background: white; border-radius: 50%;
}
.bars span { position: absolute; top: var(--y); transform: translateY(calc(-100% - .5em)); font-size: 1.18em; font-weight: 600; }
.bars .peak, .bars button:is(:hover,:focus-visible) span { background: var(--accent); color: white; padding: 0 .64em; border-radius: 5px; }
.bars .peak::after {
  content: ""; position: absolute; top: 100%; left: 50%; transform: translateX(-50%);
  border: .28em solid transparent; border-top-color: var(--accent);
}
.bars time { position: absolute; top: calc(100% + 8px); }
.results {
  grid-template-columns: minmax(0,min(22vh,210px)) max-content; gap: 2cqw;
  align-items: center; justify-content: center; font-size: clamp(14px,1.35cqw,19px);
}
.ring { position: relative; width: 100%; aspect-ratio: 1; border-radius: 50%; flex-direction: column; gap: .1em; }
.ring svg { position: absolute; inset: 0; width: 100%; height: 100%; fill: none; stroke-width: 13; transform: rotate(-90deg); }
.outcome { width: 100%; display: grid; grid-template-columns: .84em 3em 1fr 4em; gap: .55em; min-height: 2.6em; text-align: left; }
.outcome::before { content: ""; width: .84em; height: .84em; border-radius: .2em; background: var(--color); }
.outcome span:first-child { text-align: right; }
.latest { padding: clamp(12px,1.1cqw,16px) clamp(12px,1.1cqw,16px) clamp(16px,2cqw,28px); }
.latest .heading { justify-content: space-between; margin: 0 .3em clamp(10px,1.2cqw,17px); }
.latest .text { font-size: clamp(14px,1.3cqw,18px); }
.latest svg { width: 1.2em; height: 1.2em; }
table { table-layout: fixed; font-size: clamp(13px,1.27cqw,18px); }
th, td { padding: 0 clamp(8px,1.35cqw,20px); height: clamp(39px,4.9vh,46px); }
th { background: #eff3f9; }
th:first-child { width: 25%; border-radius: 7px 0 0; }
th:nth-child(2) { width: 20%; }
th:nth-child(3) { width: 17%; }
th:nth-child(4) { width: 15%; }
th:last-child { width: 3em; border-radius: 0 7px 0 0; }
td { min-width: 0; border-top: 0; border-bottom: var(--border); }
td button { max-width: 100%; gap: 1em; }
td button span, td:nth-child(2) { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
td:last-child { text-align: right; }
.badge { font-size: .92em; border-radius: 8px; gap: .6em; padding: .12em .7em; }
.badge::before { width: .6em; height: .6em; }
.empty { min-height: 175px; }
@container overview (max-width: 850px) {
  .insights { grid-template-columns: 100%; }
  .results { gap: 4cqw; }
  .outcome { min-height: 44px; }
  .stats span { gap: .55em; }
  .stats button { padding-left: 2cqw; }
}
@container overview (max-width: 750px) {
  .stats { grid-template-columns: repeat(2,minmax(0,1fr)); row-gap: 18px; }
  .stats button { padding-left: 5cqw; }
  .stats button:nth-child(odd) { border: none; }
  .latest { padding-bottom: 8px; }
  .latest .heading { margin-bottom: 4px; }
  table, tbody { display: block; }
  thead { position: absolute; clip-path: inset(50%); width: 1px; overflow: hidden; }
  tr { display: grid; grid-template-columns: minmax(0,1fr) auto auto; gap: 4px 10px; padding: 10px 3px; align-items: center; }
  tr + tr { border-top: var(--border); }
  td { padding: 0; border: 0; height: auto; }
  td:first-child { grid-column: 1/3; }
  td button { gap: 6px; font-size: 14px; }
  td:nth-child(3) { grid-area: 1/3; justify-self: end; }
  td:nth-child(5) { text-align: right; color: var(--muted); }
  td:last-child { display: none; }
}
@container overview (max-width: 400px) {
  .stats strong { font-size: 6cqw; }
  .plot { gap: 5px; font-size: clamp(10px,3.2cqw,12px); }
  .bars .peak, .bars button:is(:hover,:focus-visible) span { padding-inline: .35em; }
  .results { font-size: 13px; height: auto; gap: 3cqw; }
  .ring strong { font-size: 7cqw; }
  .outcome { gap: .35em; }
}
@container overview (max-width: 305px) {
  .results { grid-template-columns: 100%; justify-items: center; }
  .ring { width: 130px; }
  .results > div { width: 100%; }
}
</style>
