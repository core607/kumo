<script setup>
import { computed, onBeforeUnmount, onMounted, ref, shallowRef } from "vue";
import { Inbox, Search } from "@lucide/vue";

const props = defineProps({ request: { type: Function, required: true } });
const fields = {
  version: "版本", enabled: "启用", concurrency: "并发上限", timeoutSeconds: "超时秒数", role: "角色",
  capacity: "并发容量", cpuMillis: "CPU（毫核）", memoryMiB: "内存（MiB）", engine: "执行引擎",
  thinking: "思考设置", contextLength: "上下文长度", maxOutputTokens: "最大输出长度", hasKey: "已配置凭证",
  model: "模型", defaultModel: "默认模型", environment: "执行环境", skills: "Skill 数", mcpTools: "MCP 工具数",
  agents: "Agent 数", applications: "应用数", bindings: "绑定数", grants: "授权数", permissions: "权限数",
  users: "账号数", roles: "角色数", disabledSkills: "停用 Skill 数", disabledTools: "停用工具数",
  disabledModels: "停用模型数", passwordChanged: "密码修改", credentialChanged: "凭证修改", promptChanged: "提示词修改",
};
const blank = () => ({ actor: "", module: "", action: "", from: "", to: "" });
const draft = ref(blank()), result = shallowRef(null), detail = shallowRef(null);
const pending = ref(false), error = ref("");
const pages = computed(() => Math.max(1, Math.ceil(result.value.total / result.value.pageSize)));
const changes = computed(() => {
  const { before, after } = detail.value;
  const quotas = Object.keys(before).filter(key => key.startsWith("allocation:"));
  return [...Object.keys(fields), ...quotas].filter(key => before[key] !== after[key]);
});
const fieldName = key => fields[key] || "固定额度 · " + key.slice("allocation:".length);
const clock = new Intl.DateTimeFormat("sv-SE", { dateStyle: "short", timeStyle: "medium" });
const show = v => v === "true" ? "是" : v === "false" ? "否" : v === "" ? "跟随部署" : v ?? "—";
let reader, filters = {};

function boundary(date, next) {
  if (!date) return "";
  const start = new Date(date + "T00:00");
  if (next) start.setDate(start.getDate() + 1);
  return start.toISOString();
}
function search() {
  const { from, to } = draft.value;
  filters = { ...draft.value, from: boundary(from), to: boundary(to, true) };
  reload();
}
async function load(page, snapshot) {
  reader?.abort();
  reader = new AbortController();
  const { signal } = reader;
  detail.value = null;
  error.value = "";
  pending.value = true;
  try {
    const body = { ...filters, page };
    if (snapshot != null) body.snapshot = snapshot;
    const data = await props.request("/audit/search", body, signal);
    if (!signal.aborted) result.value = data;
  } catch (cause) {
    if (!signal.aborted) error.value = cause.message || "无法读取审计记录。";
  } finally {
    if (!signal.aborted) pending.value = false;
  }
}
const reload = () => load(1);
defineExpose({ reload });
onMounted(reload);
onBeforeUnmount(() => reader?.abort());
</script>

<template>
  <form @submit.prevent="search">
    <label>操作者<input type="search" name="actor" v-model.trim="draft.actor" placeholder="输入用户名" maxlength="128" /></label>
    <label>模块<select name="module" v-model="draft.module">
      <option value="">全部模块</option>
      <option v-for="name in result?.modules" :key="name">{{ name }}</option>
    </select></label>
    <label>操作类型<select name="action" v-model="draft.action">
      <option value="">全部操作</option>
      <option v-for="name in result?.actions" :key="name">{{ name }}</option>
    </select></label>
    <label>开始日期<input name="from" v-model="draft.from" type="date" :max="draft.to" /></label>
    <label>结束日期<input name="to" v-model="draft.to" type="date" :min="draft.from" /></label>
    <button class="primary"><Search />查询</button>
    <button type="button" @click="draft = blank(); search()">重置</button>
  </form>
  <p v-if="error" role="alert">{{ error }} <button @click="reload">重新加载</button></p>
  <p v-else-if="pending" role="status">正在读取审计记录…</p>
  <template v-else-if="result">
    <div v-if="!result.items.length" class="empty"><Inbox />暂无匹配的审计记录</div>
    <div v-else class="table">
      <table>
        <thead><tr><th>时间</th><th>操作者</th><th>模块</th><th>操作类型</th><th>对象</th><th>结果</th><th></th></tr></thead>
        <tbody v-for="(item, index) in result.items" :key="index">
          <tr>
            <td>{{ clock.format(new Date(item.time)) }}</td>
            <td>{{ item.actor }}</td><td>{{ item.module }}</td><td>{{ item.action }}</td><td>{{ item.target }}</td>
            <td><span class="badge" :class="item.status < 300 ? 'green' : 'red'">
              {{ item.status < 300 ? "成功" : "失败" }} · {{ item.status }}
            </span></td>
            <td><button class="text" :aria-expanded="item === detail" @click="detail = detail === item ? null : item">
              {{ item === detail ? "收起" : "详情" }}
            </button></td>
          </tr>
          <tr v-if="detail === item"><td colspan="7" class="diff">
            <template v-if="changes.length">
              <div><b>字段</b><b>变更前</b><b>变更后</b></div>
              <div v-for="key in changes" :key="key">
                <span>{{ fieldName(key) }}</span><span>{{ show(item.before[key]) }}</span><span>{{ show(item.after[key]) }}</span>
              </div>
            </template>
            <small v-else>无可展示的字段变更</small>
          </td></tr>
        </tbody>
      </table>
    </div>
    <footer v-if="result.total">
      <small>共 {{ result.total }} 条 · 第 {{ result.page }} / {{ pages }} 页</small>
      <button :disabled="result.page <= 1" @click="load(result.page - 1, result.snapshot)">上一页</button>
      <button :disabled="result.page >= pages" @click="load(result.page + 1, result.snapshot)">下一页</button>
    </footer>
  </template>
</template>

<style scoped>
form { display: flex; align-items: end; gap: 12px; flex-wrap: wrap; margin-bottom: 18px; }
label { display: grid; gap: 6px; flex: 1 1 136px; min-width: 0; }
input, select, form button { height: 36px; }
td { max-width: 24ch; white-space: normal; overflow-wrap: anywhere; }
td:first-child, td:nth-child(6) { white-space: nowrap; }
.diff:first-child { white-space: normal; background: #f6f9fe; }
.diff div { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 10px; padding: 4px 0; }
@container kumo (max-width: 800px) {
  table, tbody { display: block; }
  thead { position: absolute; clip-path: inset(50%); }
  tbody + tbody { border-top: 1px solid var(--line); }
  tr { display: grid; grid-template-columns: minmax(0,1fr) auto; gap: 6px 12px; align-items: center; padding: 12px; }
  td { max-width: none; border: 0; padding: 0; }
  td:first-child { grid-column: 1/-1; }
  td:nth-child(5)::before { content: "对象 "; color: var(--muted); }
  td:nth-child(6) { grid-area: 2 / 2; }
  td:last-child:not(.diff) { text-align: right; }
  .diff { padding: 10px; }
}
</style>
