<script setup>
import KumoImpact, { resourceImpact } from "./KumoImpact.vue";
import { computed, onBeforeUnmount, onMounted, ref, shallowRef } from "vue";
import { ArrowLeft, Plus, Plug } from "@lucide/vue";

const props = defineProps({ request: Function, can: Function });
const emit = defineEmits(["refresh", "navigate"]);
const data = shallowRef(null), draft = ref(null), tools = shallowRef([]), selected = shallowRef(null);
const error = ref(""), busy = ref(false), message = ref("");
const impact = computed(() => resourceImpact(data.value, selected.value?.id));
const disabling = computed(() => draft.value?.action === "disable" ||
  draft.value?.action === "save" && selected.value?.enabled && !draft.value.enabled);
const blocked = computed(() => draft.value?.action === "delete" && impact.value.blocker);
const lifetime = new AbortController();
onBeforeUnmount(() => lifetime.abort());

async function call(path, body) {
  if (busy.value) return;
  busy.value = true;
  message.value = error.value = "";
  try {
    const value = await props.request(path, body, lifetime.signal);
    if (!lifetime.signal.aborted) return value;
  } catch (cause) {
    if (!lifetime.signal.aborted) error.value = cause.message || "操作失败，请重试。";
  } finally {
    busy.value = false;
  }
}
async function reload() {
  if (busy.value || draft.value || !props.can("mcp.view")) return;
  const next = await call("/mcp", null);
  if (next) data.value = next;
}
defineExpose({ reload });
onMounted(reload);

function open(item, action = "save") {
  selected.value = item;
  error.value = message.value = "";
  tools.value = item?.tools || [];
  const target = { action, id: item?.id || "", version: item?.version || 0 };
  draft.value = action === "save" ? { ...target, name: item?.name || "", url: item?.url || "", token: "",
    enabled: item?.enabled ?? true, allowed: [...(item?.allowed || [])] } : target;
}
function resetTools() {
  draft.value.allowed = [];
  tools.value = [];
  message.value = "";
}
async function discover() {
  const result = await call("/mcp/test", { ...draft.value });
  if (!result) return;
  draft.value.allowed = draft.value.allowed.filter(name => result.tools.some(t => t.name === name &&
    JSON.stringify(t) === JSON.stringify(tools.value.find(old => old.name === name))));
  tools.value = result.tools;
  message.value = "连接成功，发现 " + tools.value.length + " 个工具。未调用工具。";
}
async function save() {
  if (blocked.value) return;
  if (!props.can(!selected.value ? "mcp.create" : draft.value.action === "delete" ? "mcp.delete" : "mcp.edit")) return;
  const result = await call("/mcp", { ...draft.value });
  if (!result) return;
  draft.value = null;
  data.value = { ...data.value, ...result };
  emit("refresh");
}
</script>

<template>
  <section v-if="can('mcp.view')">
    <p v-if="!draft && error" role="alert">{{ error }} <button @click="reload">重新加载</button></p>
    <template v-if="!draft">
      <div class="toolbar">
        <span>仅向 Agent 提供已授权且已绑定的工具。</span>
        <button class="primary" v-if="can('mcp.create')" :disabled="busy || !data" @click="open()"><Plus />新增 MCP 服务</button>
      </div>
      <p v-if="busy" role="status">正在读取服务…</p>
      <div v-else-if="data?.items.length" class="table">
        <table>
          <thead><tr><th>服务 / 地址</th><th>认证</th><th>已授权工具</th><th>状态</th><th>操作</th></tr></thead>
          <tbody><tr v-for="item in data.items" :key="item.id">
            <td><b>{{ item.name }} · v{{ item.version }}</b><small>{{ item.url }}</small></td>
            <td>{{ item.hasToken ? "Bearer" : "无" }}</td>
            <td>{{ item.allowed.join("、") || "—" }}<small class="mono">{{ item.id }}</small></td>
            <td><span class="badge" :class="{green:item.enabled}">{{ item.enabled ? "已启用" : "已停用" }}</span></td>
            <td><div class="actions">
              <button v-if="can('mcp.edit') || can('mcp.test')" @click="open(item)">{{ can('mcp.edit') ? "编辑" : "测试" }}</button>
              <button v-if="can('mcp.edit')" @click="open(item,item.enabled ? 'disable' : 'enable')">{{ item.enabled ? "停用" : "启用" }}</button>
              <button v-if="can('mcp.delete')" @click="open(item,'delete')">删除</button>
            </div></td>
          </tr></tbody>
        </table>
      </div>
      <div v-else-if="data" class="empty"><Plug />暂无远程 MCP 服务</div>
    </template>
    <form v-else @submit.prevent="save">
      <button type="button" class="text" :disabled="busy" @click="draft = null; reload()"><ArrowLeft />返回 MCP 服务</button>
      <h2>{{ selected?.name || "新增 MCP 服务" }}</h2>
      <fieldset v-if="draft.action === 'save'" :disabled="busy">
        <label>服务名称<input name="name" v-model.trim="draft.name" required maxlength="60" /></label>
        <label>Streamable HTTP 地址<input type="url" name="url" v-model.trim="draft.url" required
            placeholder="https://example.org/mcp" maxlength="2048" @input="draft.token = ''; resetTools()" /></label>
        <label>Bearer 令牌<input type="password" name="token" autocomplete="off" v-model="draft.token" maxlength="4096"
          :placeholder="selected?.hasToken ? '留空保留原令牌，更换地址必须重新填写' : '无需认证时留空'" @input="resetTools" /></label>
        <button v-if="can('mcp.test')" type="button" :disabled="!draft.url" @click="discover">测试连接并发现工具</button>
        <p v-if="message" role="status">{{ message }}</p>
        <h3>工具授权</h3>
        <p>仅勾选可信工具。撤销授权后，等待执行的任务也无法使用该工具。</p>
        <label class="check" v-for="tool in tools" :key="tool.name">
          <input type="checkbox" name="allowed" v-model="draft.allowed" :value="tool.name" />
          <span>{{ tool.name }}<small>{{ tool.description }}</small></span>
        </label>
        <label class="check"><input type="checkbox" name="enabled" v-model="draft.enabled" />启用服务</label>
      </fieldset>
      <p v-else-if="draft.action === 'delete'">确认删除服务？请先解除 Agent 的工具绑定。</p>
      <p v-else-if="draft.action === 'enable'">确认重新启用此服务和已授权工具？</p>
      <p v-if="disabling">停用会阻止新任务使用此服务。已受理任务保留原有授权。</p>
      <KumoImpact v-if="disabling || draft.action === 'delete'" :impact="impact" target="agents"
                  :can="can" :busy="busy" @navigate="emit('navigate', $event)" />
      <p v-if="blocked" role="alert">{{ blocked }}</p>
      <p v-if="error" role="alert">{{ error }}</p>
      <footer v-if="can(!selected ? 'mcp.create' : draft.action === 'delete' ? 'mcp.delete' : 'mcp.edit')">
        <button :class="draft.action === 'delete' ? 'danger' : 'primary'" :disabled="busy || !!blocked">
          {{ ({ save: "保存服务", enable: "确认启用", disable: "确认停用", delete: "确认删除" })[draft.action] }}
        </button>
      </footer>
    </form>
  </section>
</template>

<style scoped>
section { overflow-wrap: anywhere; }
form { max-width: 760px; margin: auto; }
h2, h3, p { margin: 14px 0; }
.toolbar button { margin-left: auto; }
td { white-space: normal; max-width: 32ch; }
small { display: block; }
.actions { flex-wrap: wrap; }
.check { margin: 12px 0; }
[role=status] { color: var(--blue); }
@container kumo (max-width: 600px) { td:last-child { grid-column: 1/-1; } }
</style>
