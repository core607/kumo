<script setup>
import { ref } from "vue";

const props = defineProps({ runs: Array, steps: Array });
const status = { running: "运行中", succeeded: "已完成", failed: "失败" };
const labels = Object.fromEntries(props.steps.map(step => [step.action, step.label]));
const list = ref(null);
defineExpose({ rowFor: id => list.value.children[props.runs.findIndex(run => run.id === id)] });

function clock(value) {
  const d = new Date(value);
  return value && Number.isFinite(d.getTime()) ?
    d.toLocaleTimeString("zh-CN", { hour12: false }) + "." +
      String(d.getMilliseconds()).padStart(3, "0") : "—";
}

function record(run) {
  return ["运行 " + run.id, run.inputVersion ? "输入 v" + run.inputVersion : "输入 原始需求",
    "启动 " + run.startedAt, "退出 " + (run.finishedAt || "—"), run.output].join("\n");
}
</script>

<template>
  <section class="history">
    <h2>运行记录 <span id="count">{{ runs.length }} 次</span></h2>
    <div id="runs" ref="list">
      <details v-for="run in runs" :key="run.id" :class="{ 'failed-run': run.status === 'failed' }">
        <summary>
          <strong>{{ run.role === "designer" ? "技术设计" : "需求分析" }} · {{ labels[run.action] }}</strong>
          <span>本地 PID {{ run.pid || "—" }}</span>
          <span>{{ clock(run.startedAt) }} → {{ clock(run.finishedAt) }}</span>
          <b :class="run.status">{{ status[run.status] }}</b>
        </summary>
        <p>{{ record(run) }}</p>
      </details>
      <template v-if="!runs.length">尚未运行。每次调用都会启动独立进程，等待审批时不占用进程。</template>
    </div>
  </section>
</template>
