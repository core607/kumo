<script setup>
import KumoImpact, { resourceImpact } from "./KumoImpact.vue";
import { computed, nextTick, onBeforeUnmount, ref, shallowRef, watch } from "vue";
import { Inbox, Plus, Search, X } from "@lucide/vue";

const props = defineProps({ request: Function, can: Function, allocationApp: String });
const emit = defineEmits(["refresh", "navigate"]);
const root = "/execution-environments";
const allowed = key => props.can("environments." + key);
const catalog = shallowRef(null), loading = ref(false), notice = ref(""), saved = ref("");
const query = ref(""), location = ref("");
const dialog = ref(null), mode = ref(""), form = ref(null), result = shallowRef(null);
const pending = ref(false), error = ref(""), uncertain = ref(false);
let reader, operation;
const titles = { view: "环境详情", create: "新增环境", edit: "编辑环境", test: "测试环境", enable: "启用", disable: "停用", delete: "删除" };
const labels = { local: "本机进程", kubernetes: "Kubernetes Job" };
const checks = { passed: "通过", failed: "失败", skipped: "跳过" };
const permission = computed(() => ["enable", "disable"].includes(mode.value) ? "edit" : mode.value);
const editing = computed(() => ["create","edit"].includes(mode.value));
const clusters = computed(() => (catalog.value?.clusters || []).filter(c => c.enabled));
const cluster = id => catalog.value.clusters.find(c => c.id === id);
const preferred = computed(() => clusters.value.find(c => c.id === "in-cluster") || (clusters.value.length === 1 && clusters.value[0]));
const possible = computed(() => catalog.value?.localAvailable || clusters.value.length > 0);
const rows = computed(() => (catalog.value?.environments || []).filter(e =>
  (!location.value || location.value === e.location) &&
  [e.name, cluster(e.clusterId)?.name, e.namespace].some(s => s?.toLowerCase().includes(query.value.trim().toLowerCase()))));
const current = computed(() => catalog.value?.environments.find(e => e.id === form.value?.id));
const targetApp = computed(() => props.allocationApp && allowed("edit") &&
  catalog.value?.applications.find(a => a.id === props.allocationApp));
const impact = computed(() => resourceImpact(catalog.value, form.value?.id));
const total = quantities => Object.values(quantities || {}).reduce((sum, n) => sum + Number(n), 0);
const used = env => total(env?.used) + (env?.testing || 0);
const value = (map, id) => map && Object.hasOwn(map,id) ? map[id] : 0;
const allocated = computed(() => total(form.value.allocations));
const retired = computed(() => Object.keys(current.value?.allocations || {}).filter(id =>
  !catalog.value.applications.some(a => a.id === id)));
const apps = computed(() => {
  const names = new Map(catalog.value.applications.map(a => [a.id, a.name || a.id]));
  for (const id of retired.value) if (mode.value === "view") names.set(id,id + "（已移除）");
  return [...names].map(([id, name]) => ({ id, name, used: value(current.value?.used,id) }));
});
const withdrawals = computed(() => {
  if (mode.value !== "edit" || !current.value) return [];
  return apps.value.filter(a => current.value.allocations[a.id] > 0 && form.value.allocations[a.id] === 0)
    .map(a => ({ id: a.id, name: a.name, from: current.value.allocations[a.id],
      nodes: catalog.value.allocationNodes?.[current.value.id]?.[a.id] || [] }));
});
const confirmed = ref(false);
watch(() => JSON.stringify(withdrawals.value), () => { confirmed.value = false; });
const unavailable = e => e.location === "local" ? !catalog.value.localAvailable : !cluster(e.clusterId)?.enabled;
const integer = (x, max) => Number.isInteger(x) && x >= 1 && x <= max;
const issue = computed(() => {
  const e = form.value;
  if (!e || mode.value === "view") return "";
  if (e.id && e.version !== current.value?.version) return "环境已更新，请关闭后重新打开。";
  if (mode.value === "delete") return e.id === "default" ? "不能删除默认环境。" :
    impact.value.blocker || (used(current.value) ? "请等待占用的名额释放后再删除。" : "");
  if (mode.value === "disable") return "";
  if (unavailable(e)) return e.location === "local" ? "当前部署不支持本机进程。" : "请选择已启用的集群。";
  if (mode.value === "test") {
    if (used(current.value) >= e.capacity) return "并发名额已满，请等待任务结束。";
  }
  if (!editing.value) return "";
  if (e.location === "kubernetes") {
    if (!/^[a-z0-9](?:[-a-z0-9]{0,61}[a-z0-9])?$/.test(e.namespace.trim())) return "请填写有效的命名空间。";
    if (e.pullSecret.trim() && !e.pullSecret.trim().split(".").every(s => /^[a-z0-9](?:[-a-z0-9]*[a-z0-9])?$/.test(s)))
      return "请仅填写 Secret 名称。";
    if (!integer(e.cpuMillis,64000) || !integer(e.memoryMiB,262144)) return "CPU 和内存必须是范围内的正整数。";
  }
  if (!integer(e.timeoutSeconds,3600) || !integer(e.capacity,256)) return "请设置 1 至 3600 秒超时及 1 至 256 的并发容量。";
  if (used(current.value) > e.capacity) return "总容量不能低于使用中的名额。";
  for (const app of apps.value) {
    const n = e.allocations[app.id];
    if (!Number.isInteger(n) || n < 0) return "系统额度须为非负整数。";
    if (n < app.used) return app.name + " 正在使用 " + app.used + " 个名额，不能分配更低额度。";
  }
  return allocated.value > e.capacity ? "已分配额度超过总容量，请重新分配。" : "";
});
const blocked = computed(() => pending.value || loading.value || !!notice.value || uncertain.value || !!issue.value ||
  (withdrawals.value.length > 0 && !confirmed.value) ||
  !allowed(permission.value) || (editing.value && !form.value.name.trim()));

async function reload() {
  if (!allowed("view") || pending.value) return;
  reader?.abort();
  reader = new AbortController();
  const { signal } = reader;
  try {
    loading.value = true;
    const response = await props.request(root, null, signal);
    if (signal.aborted) return;
    catalog.value = response;
    notice.value = "";
    if (form.value) fillAllocations();
  } catch (cause) {
    if (!signal.aborted) notice.value = cause.message || "无法读取执行环境。";
  } finally {
    if (!signal.aborted) loading.value = false;
  }
}
defineExpose({ reload });
function fillAllocations() {
  const map = form.value.allocations;
  form.value.allocations = Object.fromEntries(apps.value.map(({ id }) => [id, value(map,id)]));
}
function resetNamespace() {
  form.value.namespace = cluster(form.value.clusterId)?.namespace || "";
  form.value.pullSecret = "";
}
function changeLocation() {
  form.value.clusterId = form.value.location === "kubernetes" ? preferred.value?.id || "" : "";
  resetNamespace();
}
function open(next, item = null) {
  saved.value = error.value = "";
  mode.value = next;
  result.value = null;
  uncertain.value = false;
  form.value = {
    id: item?.id || "", version: item?.version || 0, name: item?.name || "", enabled: item?.enabled ?? true,
    location: item?.location || (catalog.value.localAvailable ? "local" : "kubernetes"),
    clusterId: item?.clusterId || "", namespace: item?.namespace || "", pullSecret: item?.pullSecret || "",
    cpuMillis: item?.cpuMillis ?? 500, memoryMiB: item?.memoryMiB ?? 1024,
    timeoutSeconds: item?.timeoutSeconds ?? 120, capacity: item?.capacity ?? 2, allocations: { ...item?.allocations },
  };
  if (!item) changeLocation();
  fillAllocations();
  nextTick(() => {
    if (mode.value && !dialog.value?.open) dialog.value?.showModal();
    if (editing.value && targetApp.value) {
      const field = dialog.value.querySelector("form").elements.namedItem("quota-" + targetApp.value.id);
      field?.focus();
      field?.select();
    }
  });
}
function close() {
  operation?.abort();
  if (dialog.value?.open) dialog.value.close();
  mode.value = error.value = "";
  pending.value = false;
  form.value = result.value = null;
}
function payload() {
  const e = form.value;
  if (["delete","test"].includes(mode.value)) return { id: e.id, version: e.version };
  const job = e.location === "kubernetes";
  return { ...e, name: e.name.trim(), allocations: { ...e.allocations },
    enabled: editing.value ? e.enabled : mode.value === "enable",
    clusterId: job ? e.clusterId : "", namespace: job ? e.namespace.trim() : "", pullSecret: job ? e.pullSecret.trim() : "" };
}
async function submit() {
  if (!mode.value || mode.value === "view" || blocked.value || !allowed("view") || result.value) return;
  const test = mode.value === "test";
  const path = root + (test ? "/test" : mode.value === "delete" ? "/delete" : "");
  operation = new AbortController();
  const { signal } = operation;
  pending.value = true;
  error.value = "";
  try {
    const response = await props.request(path, payload(), signal);
    if (signal.aborted) return;
    if (test) result.value = response;
    else {
      operation = null;
      saved.value = "已更新执行环境";
      close();
    }
  } catch (cause) {
    if (signal.aborted) return;
    error.value = cause.message || "操作失败。";
    uncertain.value = !cause.status || cause.status >= 500;
    if (uncertain.value) error.value += test ? " 未确认测试资源是否已回收，请核对后再试。" : " 结果未确认，请刷新列表核实。";
  } finally {
    if (!signal.aborted) {
      pending.value = false;
      await reload();
      if (!test) emit("refresh");
    }
  }
}
watch(() => allowed("view"), visible => {
  if (visible) reload();
  else { reader?.abort(); close(); catalog.value = null; }
}, { immediate: true });
watch(() => allowed(permission.value), permitted => { if (!permitted && mode.value) close(); });
onBeforeUnmount(() => { reader?.abort(); close(); });
</script>

<template>
  <section v-if="allowed('view')" class="environments">
    <p v-if="targetApp" class="allocation">
      为「{{ targetApp.name }}」分配额度。请编辑一个已启用的环境，设置此系统的固定额度。
      <button v-if="can('bindings.view')" type="button" class="text"
              @click="emit('navigate','bindings',targetApp.id)">返回节点绑定</button>
    </p>
    <div class="toolbar">
      <label><Search /><input type="search" placeholder="搜索环境、集群或命名空间" aria-label="搜索执行环境" v-model="query" /></label>
      <select v-model="location" aria-label="执行方式筛选">
        <option value="">全部方式</option>
        <option v-for="(text,id) in labels" :key="id" :value="id">{{ text }}</option>
      </select>
      <small>共 {{ rows.length }} 个环境</small>
      <button v-if="allowed('create')" id="k-new" class="primary" :disabled="!possible || loading || !!notice" @click="open('create')">
        <Plus />新增环境</button>
    </div>
    <p v-if="notice" role="alert">{{ notice }} <button @click="reload">重新加载</button></p>
    <p v-else-if="loading && !catalog" role="status">正在读取执行环境…</p>
    <p v-else-if="catalog && !possible" role="status">本机进程不可用，请先配置并启用集群。</p>
    <p v-else-if="saved" role="status">{{ saved }}</p>
    <template v-if="catalog">
      <table class="list" v-if="rows.length" aria-label="执行环境">
        <thead><tr><th>环境名称</th><th>执行方式</th><th>并发名额</th><th>超时</th><th>状态</th><th>操作</th></tr></thead>
        <tbody>
          <tr v-for="e in rows" :key="e.id">
            <td><button class="name text" @click="open('view',e)">{{ e.name }}</button><small>v{{ e.version }}</small></td>
            <td>{{ labels[e.location] }}<small v-if="e.clusterId">{{ cluster(e.clusterId)?.name || "集群不可用" }} / {{ e.namespace }}</small></td>
            <td>使用中 {{ used(e) }} / {{ e.capacity }}<small>已分配 {{ total(e.allocations) }} · 未分配 {{ e.capacity - total(e.allocations) }}</small></td>
            <td>{{ e.timeoutSeconds }} 秒</td>
            <td><span class="badge" :class="{green:e.enabled}">{{ e.enabled ? "已启用" : "已停用" }}</span>
              <small class="warning" v-if="unavailable(e)">资源不可用</small></td>
            <td><fieldset class="actions" :disabled="loading || !!notice">
              <button v-if="allowed('edit')" @click="open('edit',e)">编辑</button>
              <button v-if="allowed('test')" @click="open('test',e)">测试环境</button>
              <button v-if="allowed('edit')" @click="open(e.enabled ? 'disable' : 'enable',e)">{{ e.enabled ? '停用' : '启用' }}</button>
              <button class="warning" v-if="allowed('delete') && e.id !== 'default'" @click="open('delete',e)">删除</button>
            </fieldset></td>
          </tr>
        </tbody>
      </table>
      <div v-else class="empty"><Inbox />{{ catalog.environments.length ? "没有匹配的环境" : "暂无执行环境" }}
        <button class="text" v-if="catalog.environments.length" @click="query = location = ''">清除筛选</button></div>
    </template>

    <dialog ref="dialog" :class="{compact: !editing && mode !== 'view'}" aria-labelledby="environment-title" @cancel.prevent="!pending && close()">
      <template v-if="form">
        <header><h2 id="environment-title">{{ titles[mode] }}</h2><button aria-label="关闭" :disabled="pending" @click="close"><X /></button></header>
        <form @submit.prevent="editing && submit()">
          <fieldset v-if="editing" :disabled="pending">
            <label>环境名称<input v-model="form.name" name="name" required maxlength="60" /></label>
            <label>执行方式<select name="location" v-model="form.location" @change="changeLocation">
              <option v-if="catalog.localAvailable || form.location === 'local'" value="local" :disabled="!catalog.localAvailable">本机进程</option>
              <option v-if="clusters.length || form.location === 'kubernetes'" value="kubernetes" :disabled="!clusters.length">Kubernetes Job</option>
            </select></label>
            <template v-if="form.location === 'kubernetes'">
              <div class="pair">
                <label>集群<select name="clusterId" v-model="form.clusterId" @change="resetNamespace" required>
                  <option disabled value="">选择已启用的集群</option>
                  <option v-if="form.clusterId && !cluster(form.clusterId)?.enabled" disabled :value="form.clusterId">原集群不可用</option>
                  <option v-for="c in clusters" :key="c.id" :value="c.id">{{ c.name }}</option>
                </select></label>
                <label>命名空间<input name="namespace" v-model="form.namespace" maxlength="63" required /></label>
              </div>
              <label>镜像拉取凭证<input name="pullSecret" v-model="form.pullSecret" maxlength="253" placeholder="可选，填写该命名空间中的 Secret 名称" /></label>
              <div class="pair">
                <label>CPU（毫核）<input name="cpuMillis" type="number" v-model.number="form.cpuMillis" min="1" max="64000" required /></label>
                <label>内存（MiB）<input name="memoryMiB" type="number" v-model.number="form.memoryMiB" min="1" max="262144" required /></label>
              </div>
            </template>
            <div class="pair">
              <label>超时（秒）<input type="number" name="timeoutSeconds" v-model.number="form.timeoutSeconds" min="1" max="3600" required /></label>
              <label>总并发容量<input type="number" name="capacity" v-model.number="form.capacity" min="1" max="256" required /></label>
            </div>
            <label v-if="mode === 'create'" class="check"><input type="checkbox" name="enabled" v-model="form.enabled" />保存后启用</label>
          </fieldset>
          <template v-else>
            <h3>{{ form.name }} · v{{ form.version }}</h3>
            <dl>
              <dt>执行方式</dt><dd>{{ labels[form.location] }}</dd>
              <template v-if="form.location === 'kubernetes'">
                <dt>集群</dt><dd>{{ cluster(form.clusterId)?.name || "集群不可用" }}</dd>
                <dt>命名空间</dt><dd>{{ form.namespace }}</dd>
                <dt>拉取凭证</dt><dd>{{ form.pullSecret || "—" }}</dd>
                <dt>资源</dt><dd>{{ form.cpuMillis }} 毫核 · {{ form.memoryMiB }} MiB</dd>
              </template>
              <dt>超时</dt><dd>{{ form.timeoutSeconds }} 秒</dd>
              <dt>总并发容量</dt><dd>{{ form.capacity }}</dd>
            </dl>
          </template>
          <template v-if="editing || mode === 'view'">
            <h3>系统额度</h3>
            <div class="totals">
              <span>已分配 <b>{{ allocated }}</b></span><span>未分配 <b>{{ Math.max(0,form.capacity - allocated) }}</b></span>
              <span>使用中 <b>{{ used(current) }}</b></span>
            </div>
            <small>各系统使用独立的固定额度，不能借用其他系统的空闲名额。</small>
            <p v-if="current?.testing">环境测试占用 {{ current.testing }} 个名额。</p>
            <table class="quotas" aria-label="系统额度">
              <thead><tr><th>接入系统</th><th>使用中</th><th>固定额度</th></tr></thead>
              <tbody><tr v-for="a in apps" :key="a.id" :class="{ highlighted: targetApp?.id === a.id }">
                <td>{{ a.name }}</td><td>{{ a.used }}</td>
                <td><input v-if="editing" :aria-label="a.name + ' 固定额度'" :name="'quota-' + a.id" type="number"
                      v-model.number="form.allocations[a.id]" :min="a.used" :max="form.capacity" :disabled="pending" required />
                  <template v-else>{{ form.allocations[a.id] }}</template></td>
              </tr></tbody>
            </table>
          </template>
          <template v-else-if="mode === 'test'">
            <template v-if="result">
              <p :role="result.success && result.cleanupConfirmed ? 'status' : 'alert'">
                {{ result.success && result.cleanupConfirmed ? "测试通过" : "测试未通过" }} · {{ result.stage }}　{{ result.message }}
              </p>
              <div v-for="step in result.checks" :key="step.name" class="step">
                <span class="badge" :class="{green:step.status === 'passed',red:step.status === 'failed'}">{{ checks[step.status] }}</span>
                <div>{{ step.name }}<small>{{ step.message }}</small></div>
              </div>
              <p :role="result.cleanupConfirmed ? 'status' : 'alert'">{{ result.cleanupConfirmed ? '已确认回收测试资源' : '测试资源回收未确认，请核对后再试。' }}</p>
            </template>
            <p v-else class="summary">将启动临时{{ form.location === "local" ? "进程" : " Kubernetes Job" }}，占用一个并发名额。仅检查执行环境，不调用模型。</p>
          </template>
          <template v-else>
            <p v-if="mode === 'disable'">停用后，新任务无法使用此环境。保留已有绑定，已受理的任务继续使用原配置。</p>
            <p v-if="mode === 'enable'">启用后，已有绑定可以再次使用此环境。</p>
            <p v-if="mode === 'delete'">删除后无法恢复。历史任务使用的版本仍会保留。</p>
            <KumoImpact :impact="impact" target="bindings" :can="can" :busy="pending"
                        @navigate="emit('navigate', $event)" />
            <p v-if="used(current)">正在使用 {{ used(current) }} 个并发名额。</p>
          </template>
          <p v-if="retired.length && ['edit','enable','disable'].includes(mode)" class="warning">
            保存后将收回已移除系统的额度。如果仍有任务使用这些额度，请等待任务结束。
          </p>
          <div v-if="withdrawals.length" class="withdrawal">
            <p role="alert">收回额度后，以下系统将无法在此环境启动新任务。</p>
            <div v-for="(a,i) in withdrawals" :key="i">
              <strong>{{ a.name }} · {{ a.from }} → 0</strong>
              <div v-if="a.nodes.length">{{ a.nodes.join("、") }}</div>
            </div>
            <label class="check"><input type="checkbox" v-model="confirmed" :disabled="pending" />确认收回以上系统的额度</label>
          </div>
          <p v-if="error || notice || (!result && issue)" role="alert">{{ error || notice || issue }}</p>
          <footer>
            <button type="button" :disabled="pending" @click="close">{{ result ? "完成" : mode === "view" ? "返回" : "取消" }}</button>
            <button type="button" class="primary" v-if="mode === 'view' && allowed('edit') && current" @click="open('edit',current)">编辑</button>
            <button v-else-if="editing" class="primary" :disabled="blocked">保存</button>
            <button v-else-if="mode !== 'view' && !result" type="button" :class="['delete','disable'].includes(mode) ? 'danger' : 'primary'"
                    :disabled="blocked" @click="submit()">
              {{ mode === "test" ? (pending ? "正在测试…" : "开始测试") : "确认" + titles[mode] }}
            </button>
          </footer>
        </form>
      </template>
    </dialog>
  </section>
</template>

<style scoped>
.environments { container: environments / inline-size; background: white; border: 1px solid var(--line); padding: 18px; border-radius: 10px; overflow-wrap: anywhere; }
.toolbar input { width: 100%; }
.allocation, .withdrawal { margin: 0 0 14px; padding: 10px 12px; border-radius: 6px; background: #eff5ff; line-height: 1.7; }
.highlighted td { background: #eff5ff; }
.withdrawal { background: #fff6e5; color: #884300; margin-top: 14px; }
.withdrawal p { margin: 0 0 6px; }
.withdrawal .check { margin: 8px 0 0; }
.list { table-layout: fixed; white-space: normal; font-size: 14px; }
th { background: #eff3f9; }
.list :is(td,th) { padding: 13px clamp(8px,1cqw,16px); }
.list th:first-child, .list th:last-child { width: 20%; }
.list th:nth-child(4), .list th:nth-child(5) { width: 11%; }
.name { white-space: normal; text-align: left; font-weight: 600; }
.actions { flex-wrap: wrap; gap: 0 14px; }
.actions .warning, .warning { color: #a52c23; }
.compact { margin: auto; width: min(460px,96%); height: fit-content; max-height: 90%; border-radius: 12px; }
.pair { display: grid; grid-template-columns: repeat(2,minmax(0,1fr)); gap: 12px; }
.totals { display: flex; flex-wrap: wrap; gap: 10px 20px; padding: 14px; border-radius: 7px; background: #f3f7ff; margin: 12px 0; }
.totals b { font-size: 19px; margin-left: 6px; }
.quotas { display: table; margin-top: 12px; white-space: normal; }
.quotas thead { position: static; clip-path: none; }
.quotas tbody { display: table-row-group; }
.quotas tr { display: table-row; }
.quotas :is(th,td) { padding: 8px; }
.quotas input { width: min(95px,20cqw); padding-inline: 7px; }
.step { display: flex; align-items: center; gap: 12px; border-bottom: 1px solid var(--line); padding-block: 10px; }
.step small { display: block; }
p { margin-block: 12px; }
[role=status] { color: #10734c; }
@container environments (max-width: 850px) {
  .list, .list tbody { display: block; }
  .list thead { position: absolute; clip-path: inset(50%); width: 1px; overflow: hidden; }
  .list tr { display: grid; grid-template-columns: minmax(0,1fr) auto; gap: 8px; padding: 12px 0; }
  .list tr + tr { border-top: 1px solid var(--line); }
  .list td { min-width: 0; border: 0; padding: 0; }
  .list td:first-child { grid-column: 1; }
  .list td:nth-child(5) { grid-area: 1/2; justify-self: end; }
  .list td:nth-child(4)::before { content: "超时 · "; }
  .list td:last-child { grid-column: 1/-1; }
}
@container environments (max-width: 440px) {
  .toolbar label { flex-basis: 100%; }
  .toolbar .primary { margin-left: auto; }
  .pair { grid-template-columns: 100%; gap: 0; }
}
</style>
