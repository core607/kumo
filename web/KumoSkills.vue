<script setup>
import KumoImpact, { resourceImpact } from "./KumoImpact.vue";
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch } from "vue";
import { ArrowLeft, FileText, Plus, Search } from "@lucide/vue";

const props = defineProps({ request: { type: Function, required: true }, can: { type: Function, required: true } });
const emit = defineEmits(["refresh", "navigate"]);
const catalog = shallowRef(null), selected = shallowRef(null), preview = shallowRef(null);
const query = ref(""), mode = ref(""), draft = ref({}), busy = ref(false), error = ref(""), notice = ref("");
const headings = { view: "查看 Skill", create: "新增 Skill", edit: "发布新版本",
  enable: "启用版本", disable: "停用版本", delete: "删除版本" };
const editing = computed(() => mode.value === "create" || mode.value === "edit");
const impact = computed(() => resourceImpact(catalog.value, selected.value && selected.value.id + "@" + selected.value.version));
const blocked = computed(() => mode.value === "delete" && impact.value.blocker);
const rows = computed(() => catalog.value?.items.filter(s =>
  (s.id + "@" + s.version).toLowerCase().includes(query.value.trim().toLowerCase())) || []);
const size = computed(() => new TextEncoder().encode(draft.value.text || "").length);
const issue = computed(() => {
  const { id, version, text } = draft.value;
  if (id && !/^[a-z][a-z0-9_-]{0,39}$/.test(id)) return "名称须以小写字母开头，可用小写字母、数字、短横线和下划线。";
  if (version && !/^[A-Za-z0-9][A-Za-z0-9._-]{0,39}$/.test(version)) return "版本号须以英文字母或数字开头，可加点、短横线和下划线。";
  if (text?.includes("\0") || size.value > 8192) return "请使用不含空字符且不超过 8192 字节的正文。";
  return "";
});
const valid = computed(() => draft.value.id && draft.value.version && draft.value.text?.trim() && !issue.value);
const reference = ({ id, version, sha256 }) => ({ id, version, sha256 });
const lifetime = new AbortController();
onBeforeUnmount(() => lifetime.abort());
watch(draft, () => { preview.value = null; error.value = ""; }, { deep: true });

async function call(path, body) {
  if (busy.value) return;
  busy.value = true;
  error.value = notice.value = "";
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
  if (mode.value || busy.value || !props.can("skills.view")) return;
  const value = await call("/skills", null);
  if (value) catalog.value = value;
}
defineExpose({ reload });
onMounted(reload);

async function open(action, item) {
  if (busy.value) return;
  let text = "";
  if (action === "view" || action === "edit") {
    const result = await call("/skills/read", reference(item));
    if (!result) return;
    text = result.text;
  }
  error.value = notice.value = "";
  selected.value = item;
  mode.value = action;
  draft.value = { id: item?.id || "", version: action === "edit" ? "" : item?.version || "1", text };
}
function close() {
  mode.value = error.value = "";
  selected.value = preview.value = null;
  draft.value = {};
}
async function importFile(event) {
  const file = event.target.files[0];
  event.target.value = "";
  if (!file || busy.value) return;
  preview.value = null;
  error.value = "";
  if (!/^SKILL\.md$/i.test(file.name) || file.size > 8192) {
    error.value = "请选择不超过 8192 字节的 SKILL.md。";
    return;
  }
  busy.value = true;
  try {
    const text = new TextDecoder("utf-8", { fatal: true }).decode(await file.arrayBuffer());
    if (!text.trim() || text.includes("\0")) throw new Error();
    if (!lifetime.signal.aborted) draft.value.text = text;
  } catch {
    error.value = "请使用非空的 UTF-8 文本文件。原稿已保留。";
  } finally {
    busy.value = false;
  }
}
async function test() {
  if (!valid.value || !props.can("skills.test")) return;
  preview.value = await call("/skills/test", { ...draft.value });
}
async function publish() {
  if (busy.value || blocked.value || editing.value && !valid.value) return;
  const action = mode.value;
  const permission = ["enable", "disable"].includes(action) ? "edit" : action;
  if (action === "view" || !props.can("skills." + permission)) return;
  const fields = editing.value ? draft.value : reference(selected.value);
  const result = await call("/skills", { action, revision: catalog.value.revision, ...fields });
  if (!result) return;
  catalog.value = { ...catalog.value, ...result };
  notice.value = fields.id + "@" + fields.version + " " +
    ({ create: "已发布", edit: "已发布", enable: "已启用", disable: "已停用", delete: "已删除" })[action];
  close();
  emit("refresh");
}
</script>

<template>
  <section v-if="can('skills.view')" class="skills">
    <template v-if="!mode">
      <div class="toolbar">
        <label><Search /><input type="search" v-model="query" aria-label="搜索 Skill" placeholder="搜索 Skill 名称或版本" /></label>
        <small>离线可编辑和测试载入。实际执行需要配置模型。</small>
        <button v-if="can('skills.create')" class="primary" :disabled="busy || !catalog" @click="open('create')">
          <Plus />新增 Skill
        </button>
      </div>
      <p v-if="notice" role="status">{{ notice }}</p>
      <p v-if="error" role="alert">{{ error }} <button @click="reload">重新加载</button></p>
      <p v-if="!catalog && busy" role="status">正在读取 Skill…</p>
      <div v-if="catalog" class="table">
        <table>
          <thead><tr><th>Skill</th><th>版本</th><th>来源</th><th>状态</th><th>操作</th></tr></thead>
          <tbody>
            <tr v-for="item in rows" :key="item.sha256 + item.id + '@' + item.version">
              <td><button class="text" :disabled="busy" @click="open('view',item)">{{ item.id }}</button>
                <small>{{ item.bytes }} 字节</small></td>
              <td>{{ item.version }}</td>
              <td>{{ item.source === "deployment" ? "部署目录" : "后台发布" }}</td>
              <td><span class="badge" :class="{ green: item.enabled }">{{ item.enabled ? "已启用" : "已停用" }}</span></td>
              <td><div class="actions">
                <button :disabled="busy" @click="open('view',item)">查看</button>
                <template v-if="can('skills.edit')">
                  <button :disabled="busy" @click="open('edit',item)">编辑</button>
                  <button :disabled="busy" @click="open(item.enabled ? 'disable' : 'enable',item)">{{ item.enabled ? "停用" : "启用" }}</button>
                </template>
                <button v-if="item.source === 'console' && can('skills.delete')" :disabled="busy" @click="open('delete',item)">删除</button>
              </div></td>
            </tr>
          </tbody>
        </table>
        <div v-if="!rows.length" class="empty"><FileText />{{ query ? "没有匹配的 Skill" : "暂无 Skill" }}</div>
      </div>
    </template>
    <form v-else @submit.prevent="publish">
      <button type="button" class="text" :disabled="busy" @click="close(); reload()"><ArrowLeft />返回 Skill 列表</button>
      <h2>{{ headings[mode] }}</h2>
      <p v-if="selected" class="mono">{{ selected.id }}@{{ selected.version }} · {{ selected.sha256 }}</p>
      <fieldset v-if="editing" :disabled="busy">
        <div class="identity">
          <label>Skill 名称<input v-model.trim="draft.id" name="id" :readonly="!!selected" maxlength="40"
                              placeholder="小写字母开头，可用数字、短横线和下划线" required /></label>
          <label>版本号<input v-model.trim="draft.version" name="version" maxlength="40"
                           placeholder="填写未使用过的版本号" required /></label>
        </div>
        <label>导入 SKILL.md<input type="file" accept=".md" @change="importFile" /></label>
        <label>指令正文<textarea v-model="draft.text" name="text" rows="10" placeholder="填写 Skill 的使用条件和指令，避免写入凭证。" required /></label>
        <small :class="{ red: size > 8192 }">{{ size }} / 8192 字节 · UTF-8</small>
        <p v-if="issue" role="alert">{{ issue }}</p>
        <p v-if="selected">原版本和现有 Agent 绑定保持不变。要使用新版本，请更新 Agent 配置。</p>
      </fieldset>
      <pre v-else-if="mode === 'view'">{{ draft.text }}</pre>
      <p v-else-if="mode === 'delete'">确认删除该版本？仍有 Agent 引用时无法删除，删除后版本号不可复用。</p>
      <p v-else-if="mode === 'disable'">停用后，引用此版本的 Agent 无法接受新任务。已受理的任务继续使用原配置。</p>
      <p v-else>启用后，Agent 可以再次使用这个版本。</p>
      <KumoImpact v-if="['disable','delete'].includes(mode)" :impact="impact" target="agents"
                  :can="can" :busy="busy" @navigate="emit('navigate', $event)" />
      <p v-if="blocked" role="alert">{{ blocked }}</p>
      <p v-if="error" role="alert">{{ error }}</p>
      <footer>
        <button v-if="(editing || mode === 'view') && can('skills.test')" type="button" :disabled="busy || !valid" @click="test">
          测试载入
        </button>
        <button v-if="mode !== 'view'" :class="mode === 'delete' ? 'danger' : 'primary'" :disabled="busy || !!blocked || (editing && !valid)">
          {{ editing ? "发布版本" : "确认" + headings[mode] }}
        </button>
      </footer>
      <section v-if="preview" class="preview">
        <h3>载入测试通过 · {{ preview.bytes }} 字节</h3>
        <p>已校验文本并组装 Worker 指令。未调用模型，实际效果需通过模型执行验证。</p>
        <small class="mono">{{ preview.sha256 }}</small>
        <pre>{{ preview.text }}</pre>
      </section>
    </form>
  </section>
</template>

<style scoped>
.skills { overflow-wrap: anywhere; }
.toolbar button { margin-left: auto; }
.toolbar small { display: block; margin-left: 0; }
[role=status] { color: var(--blue); margin-block: 12px; }
form { max-width: 800px; margin: 0 auto; }
h2, p, pre, fieldset { margin-block: 14px; }
.mono { color: var(--muted); }
.identity { display: grid; gap: 16px; grid-template-columns: minmax(0,2fr) minmax(0,1fr); }
.actions { flex-wrap: wrap; }
td { white-space: normal; }
td button.text { white-space: normal; text-align: left; }
.preview { margin-top: 20px; }
@container kumo (max-width: 640px) {
  .identity { grid-template-columns: 1fr; gap: 0; }
  .actions { gap: 12px; }
  td:last-child { grid-column: 1/-1; }
}
</style>
