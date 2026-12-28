<script setup>
import KumoImpact, { resourceImpact } from "./KumoImpact.vue";
import { computed, onMounted, onBeforeUnmount, ref, shallowRef } from "vue";
import { Plus, Search, X } from "@lucide/vue";

const props = defineProps({ request: Function, can: Function });
const emit = defineEmits(["refresh", "navigate"]);
const form = ref(null), action = ref(""), modal = ref(null), query = ref("");
const pending = ref(false), error = ref(""), busy = ref(false), state = shallowRef(null);
const lifetime = new AbortController();
const filtered = computed(() => (state.value?.items || []).filter(item =>
  (item.name + " " + item.image).toLowerCase().includes(query.value.trim().toLowerCase())));
const impact = computed(() => resourceImpact(state.value, form.value?.id));
const blocked = computed(() => action.value === "删除" && impact.value.blocker);
const editing = computed(() => ["新增", "编辑"].includes(action.value));
const permission = computed(() => ({ 新增: "create", 删除: "delete" })[action.value] || "edit");

async function reload() {
  if (pending.value || form.value) return;
  pending.value = true;
  error.value = "";
  try { state.value = await props.request("/engines", null, lifetime.signal); }
  catch (cause) { error.value = cause.message; }
  finally { pending.value = false; }
}
function open(next, item = { id: "", version: 0, enabled: true, image: "", name: "" }) {
  const { id, version, enabled, image, name } = item;
  action.value = next;
  form.value = { id, version, enabled: ["启用", "停用"].includes(next) ? !enabled : enabled, image, name };
  error.value = "";
  modal.value.showModal();
}
function close() {
  if (busy.value) return;
  modal.value.close();
  form.value = null;
  error.value = "";
}
async function save() {
  if (busy.value || blocked.value || !props.can("engines." + permission.value)) return;
  const { id, version } = form.value;
  busy.value = true;
  try {
    const remove = action.value === "删除";
    await props.request(remove ? "/engines/delete" : "/engines", remove ? { id, version } : form.value, lifetime.signal);
    if (lifetime.signal.aborted) return;
    busy.value = false;
    close();
    emit("refresh");
    await reload();
  } catch (cause) { error.value = cause.message; }
  finally { busy.value = false; }
}
defineExpose({ reload });
onMounted(reload);
onBeforeUnmount(() => lifetime.abort());
</script>

<template>
  <section class="engines">
    <div class="toolbar">
      <label><Search /><input type="search" v-model="query" placeholder="搜索引擎名称或镜像" aria-label="搜索执行引擎" /></label>
      <small v-if="state">共 {{ filtered.length }} 条</small>
      <button v-if="can('engines.create')" class="primary" :disabled="!state || pending" @click="open('新增')"><Plus />新增执行引擎</button>
    </div>
    <p v-if="error && !form" role="alert">{{ error }} <button @click="reload">重试</button></p>
    <div v-if="state" class="table">
      <table><thead><tr><th>执行引擎</th><th>Worker 镜像</th><th>版本</th><th>状态</th><th>操作</th></tr></thead>
        <tbody><tr v-for="item in filtered" :key="item.id">
          <td><b>{{ item.name }}</b><small>{{ item.builtin ? "随部署提供" : "Kubernetes Job" }}</small></td>
          <td class="mono">{{ item.image || '使用部署镜像' }}</td>
          <td>v{{ item.version }}</td>
          <td><span class="badge" :class="{green:item.enabled}">{{ item.enabled ? '已启用' : '已停用' }}</span></td>
          <td><div v-if="!item.builtin" class="actions">
            <button v-if="can('engines.edit')" @click="open('编辑',item)">编辑</button>
            <button v-if="can('engines.edit')" @click="open(item.enabled ? '停用' : '启用',item)">{{ item.enabled ? '停用' : '启用' }}</button>
            <button v-if="can('engines.delete')" @click="open('删除',item)">删除</button>
          </div><small v-else>内置</small></td>
        </tr></tbody>
      </table>
      <p v-if="!filtered.length" class="empty">没有匹配的执行引擎</p>
    </div>
    <dialog ref="modal" @cancel.prevent="close" aria-labelledby="engine-title">
      <form v-if="form" @submit.prevent="save">
        <header><h2 id="engine-title">{{ action }}执行引擎</h2>
          <button type="button" aria-label="关闭" :disabled="busy" @click="close"><X /></button></header>
        <fieldset v-if="editing" :disabled="busy">
          <label>引擎名称<input required name="name" v-model.trim="form.name" maxlength="60" /></label>
          <label>Worker 镜像<input required name="image" v-model.trim="form.image" maxlength="512"
            placeholder="registry.example.com/kumo/worker:1.0" /></label>
          <small>仅支持符合 Kumo Worker 协议的 Kubernetes 镜像。镜像可读取本次任务的材料和授权凭据，请使用可信镜像，优先指定摘要。</small>
          <label class="check" v-if="!form.id"><input type="checkbox" v-model="form.enabled" />启用引擎</label>
        </fieldset>
        <p v-else>确认{{ action }}「{{ form.name }}」？</p>
        <p v-if="action === '停用'">停用将阻止关联 Agent 接受新任务。已受理的任务继续使用原配置。</p>
        <KumoImpact :impact="impact" target="agents" :can="can" :busy="busy" @navigate="emit('navigate', $event)" />
        <p v-if="blocked" role="alert">{{ blocked }}</p>
        <p v-if="error" role="alert">{{ error }}</p>
        <footer><button type="button" :disabled="busy" @click="close">取消</button>
          <button class="primary" :disabled="busy || !!blocked || !can('engines.' + permission)">{{ editing ? "保存" : "确认" + action }}</button>
        </footer>
      </form>
    </dialog>
  </section>
</template>
<style scoped>
.mono { overflow-wrap: anywhere; max-width: 36em; white-space: normal; }
@container kumo (max-width: 600px) {
  tr { display: grid; grid-template-columns: 1fr auto; gap: 8px; padding: 12px; }
  .mono, td:last-child { grid-column: 1/-1; }
}
</style>
