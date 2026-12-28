<script setup>
import { computed, nextTick, ref, shallowRef, watch } from "vue";
import { Inbox, Plus, Search, X } from "@lucide/vue";

const props = defineProps({ page: String, identity: Object, request: Function });
const users = computed(() => props.page === "users");
const kind = computed(() => users.value ? "用户" : "角色");
const key = computed(() => users.value ? "username" : "id");
const admin = computed(() => props.identity.permissions.includes("*"));
const can = action => admin.value || props.identity.permissions.includes(props.page + "." + action);
const protectedRow = row => row[key.value] === "admin" || (users.value && row.role === "admin" && !admin.value);
const isSelf = row => users.value && row.username === props.identity.username;
const data = shallowRef(null), query = ref(""), notice = ref(""), saved = ref("");
const dialog = ref(null), mode = ref(""), form = ref(null), error = ref(""), conflict = ref(false), saving = ref(false);
const roleNames = computed(() => new Map(data.value.roles.map(role => [role.id, role.name])));
const roleName = id => id ? roleNames.value.get(id) || id : "未分配";
const rows = computed(() => {
  const term = query.value.trim().toLowerCase();
  return data.value[props.page].filter(row => {
    const fields = users.value ? [row.name, row.username, row.department, roleName(row.role)] : [row.name];
    return fields.join(" ").toLowerCase().includes(term);
  });
});
const modulesFor = role => data.value.modules.filter(m => role.permissions.includes(m.id + ".view"))
  .map(m => m.name).join("、") || "未授权";

let controller;
async function reload(message = "") {
  if (mode.value || !can("view")) return;
  controller?.abort();
  controller = new AbortController();
  const { signal } = controller;
  notice.value = "";
  saved.value = message;
  data.value = null;
  try {
    const result = await props.request("/" + props.page, null, signal);
    if (!signal.aborted) data.value = result;
  } catch (cause) {
    if (!signal.aborted) notice.value = cause.message;
  }
}
defineExpose({ reload });
watch([() => props.page, () => props.identity.username, () => props.identity.permissions.join(" ")], (_, __, cleanup) => {
  cleanup(() => controller?.abort());
  saving.value = false;
  dismiss();
  data.value = null;
  query.value = notice.value = saved.value = "";
  reload();
}, { immediate: true });

const title = computed(() => ({
  create: "新增" + kind.value, edit: "编辑" + kind.value, delete: "删除" + kind.value,
  view: "角色权限", password: "重置密码", toggle: form.value?.enabled ? "启用用户" : "停用用户",
})[mode.value]);
function open(action, row) {
  saved.value = "";
  const empty = users.value ? { username: "", name: "", department: "", role: "", enabled: true, version: 0 }
    : { id: "", name: "", permissions: [], version: 0 };
  form.value = row ? structuredClone(row) : empty;
  if (action === "toggle") form.value.enabled = !row.enabled;
  mode.value = action;
  error.value = "";
  conflict.value = false;
  nextTick(() => {
    if (!dialog.value || !mode.value) return;
    dialog.value.showModal();
    dialog.value.querySelector("input:enabled:not([readonly])")?.focus();
    dialog.value.scrollTop = 0;
  });
}
function dismiss() {
  if (dialog.value?.open) dialog.value.close();
  mode.value = "";
  form.value = null;
}
function close() {
  if (saving.value) return;
  dismiss();
  if (conflict.value) reload();
}
function grant(module, action, checked) {
  const permissions = new Set(form.value.permissions);
  const prefix = module.id + ".";
  if (checked) {
    permissions.add(prefix + "view");
    permissions.add(prefix + action);
  } else if (action === "view") {
    for (const item of module.actions) permissions.delete(prefix + item.id);
  } else permissions.delete(prefix + action);
  form.value.permissions = [...permissions];
}
const passwordRequired = computed(() => users.value && ["create", "password"].includes(mode.value));
const blocked = computed(() => saving.value || conflict.value || !form.value?.name.trim() ||
  (users.value && !form.value.username.trim()) || (passwordRequired.value && !form.value.password?.trim()));
async function save() {
  if (blocked.value || mode.value === "view") return;
  const remove = mode.value === "delete";
  const body = remove ? { [key.value]: form.value[key.value], version: form.value.version } : { ...form.value };
  const { signal } = controller;
  saving.value = true;
  error.value = "";
  try {
    await props.request("/" + props.page + (remove ? "/delete" : ""), body, signal);
    if (signal.aborted) return;
    const message = title.value + "成功";
    saving.value = false;
    dismiss();
    reload(message);
  } catch (cause) {
    if (signal.aborted) return;
    saving.value = false;
    conflict.value = cause.status === 409;
    error.value = cause.message;
    dialog.value.scrollTop = 0;
  }
}
</script>

<template>
  <section class="people">
    <p v-if="saved" class="saved" role="status">{{ saved }}</p>
    <p v-if="!can('view')" role="alert">没有查看{{ kind }}的权限。</p>
    <p v-else-if="notice" role="alert">{{ notice }} <button @click="reload()">重新加载</button></p>
    <p v-else-if="!data" role="status">正在读取{{ kind }}列表…</p>
    <template v-else>
      <div class="toolbar">
        <label><Search /><input v-model="query" type="search" :aria-label="'搜索' + kind"
          :placeholder="users ? '搜索姓名、账号、部门或角色' : '搜索角色名称'" /></label>
        <small>共 {{ rows.length }} 条</small>
        <button v-if="can('create')" class="primary" @click="open('create')"><Plus />新增{{ kind }}</button>
      </div>
      <div class="table">
        <table :aria-label="kind + '列表'">
          <thead><tr>
            <template v-if="users"><th>姓名</th><th>账号</th><th>部门</th><th>角色</th><th>状态</th></template>
            <template v-else><th>角色名称</th><th>授权页面</th><th>操作权限</th></template>
            <th>操作</th>
          </tr></thead>
          <tbody><tr v-for="row in rows" :key="row[key]">
            <td><b :title="row.name">{{ row.name }}</b><small v-if="row[key] === 'admin'">内置{{ kind }}</small></td>
            <template v-if="users">
              <td class="mono" data-field="账号">{{ row.username }}</td>
              <td data-field="部门">{{ row.department || "—" }}</td>
              <td data-field="角色">{{ roleName(row.role) }}</td>
              <td class="status"><span class="badge" :class="{ green: row.enabled }">{{ row.enabled ? "已启用" : "已停用" }}</span></td>
            </template>
            <template v-else>
              <td class="pages" data-field="授权页面">{{ row.permissions.includes("*") ? "全部页面" : modulesFor(row) }}</td>
              <td data-field="操作权限">{{ row.permissions.includes("*") ? "全部权限" : row.permissions.length + " 项" }}</td>
            </template>
            <td><div class="actions">
              <button v-if="!users" @click="open('view',row)">查看权限</button>
              <small v-if="users && (protectedRow(row) || (!can('edit') && !can('delete')))">只读</small>
              <template v-if="!protectedRow(row)">
                <template v-if="can('edit')">
                  <button @click="open('edit',row)">编辑</button>
                  <button v-if="users && !isSelf(row)" @click="open('password',row)">重置密码</button>
                  <button v-if="users && !isSelf(row)" @click="open('toggle',row)">{{ row.enabled ? "停用" : "启用" }}</button>
                </template>
                <button v-if="can('delete') && !isSelf(row)" class="danger" @click="open('delete',row)">删除</button>
              </template>
            </div></td>
          </tr></tbody>
        </table>
        <div v-if="!rows.length" class="empty">
          <Inbox />{{ query ? "没有匹配的" + kind : "暂无" + kind }}
          <button v-if="query" class="text" @click="query = ''">清除搜索</button>
        </div>
      </div>
      <p v-if="users && !admin && (can('create') || can('edit') || can('delete'))" class="hint">
        只有超级管理员可以分配管理员角色或修改管理员账号。内置账号不可更改。
      </p>
    </template>
    <dialog ref="dialog" aria-labelledby="people-title" @cancel.prevent="close"
            @keydown.enter.capture="$event.repeat && $event.preventDefault()">
      <template v-if="mode">
        <header><h2 id="people-title">{{ title }}</h2><button aria-label="关闭" :disabled="saving" @click="close"><X /></button></header>
        <p v-if="error" role="alert">{{ error }} <span v-if="conflict">关闭后重新加载列表。</span></p>
        <form @submit.prevent="save">
          <fieldset :disabled="saving || conflict">
            <p v-if="['delete','toggle','password'].includes(mode)" class="summary">
              <b>{{ form.name }}</b><span v-if="users"> · {{ form.username }}</span>
            </p>
            <p v-if="mode === 'delete'">确定删除此{{ kind }}？删除后无法恢复。</p>
            <p v-else-if="mode === 'toggle'">{{ form.enabled ? "确认启用此账号？" : "停用后，此用户将无法登录后台。" }}</p>
            <template v-else-if="users">
              <template v-if="mode !== 'password'">
                <label>账号<input name="username" v-model.trim="form.username" required :readonly="mode === 'edit'"
                  maxlength="64" pattern="[A-Za-z][A-Za-z0-9_.\-]{0,63}" autocomplete="off"
                  placeholder="英文字母开头，可含数字、点、下划线和短横线" /></label>
                <label>姓名<input name="name" v-model.trim="form.name" required /></label>
                <label>部门<input name="department" v-model.trim="form.department" /></label>
              <label>角色<select name="role" v-model="form.role" :disabled="mode === 'edit' && isSelf(form)">
                  <option value="">未分配</option>
                  <option v-for="role in data.roles.filter(r => admin || r.id !== 'admin')" :key="role.id" :value="role.id">{{ role.name }}</option>
                </select></label>
              </template>
              <label v-if="passwordRequired">{{ mode === "create" ? "初始密码" : "新密码" }}
                <input name="password" type="password" v-model="form.password" autocomplete="new-password"
                       pattern="[^\x00-\x1f\x7f-\x9f]{8,256}" maxlength="256" required placeholder="8 至 256 个字符" />
              </label>
              <label v-if="mode === 'create'" class="check"><input type="checkbox" name="enabled" v-model="form.enabled" />启用账号</label>
            </template>
            <template v-else>
              <h3 v-if="mode === 'view'">{{ form.name }}</h3>
              <label v-else>角色名称<input name="name" v-model.trim="form.name" required /></label>
              <h3>页面与操作权限</h3>
              <p v-if="mode !== 'view'" class="hint">勾选操作会同时授予查看权限。取消查看会清除该页面的所有权限。</p>
              <div class="matrix">
                <div v-for="m in data.modules" :key="m.id" class="module" role="group" :aria-label="m.name">
                  <b>{{ m.name }}</b>
                  <div class="options">
                    <label v-for="a in m.actions" :key="a.id" class="check">
                      <input type="checkbox" :name="m.id + '.' + a.id" :disabled="mode === 'view'"
                        :checked="form.permissions.includes('*') || form.permissions.includes(m.id + '.' + a.id)"
                        @change="grant(m,a.id,$event.target.checked)" />{{ a.name }}
                    </label>
                  </div>
                </div>
              </div>
            </template>
          </fieldset>
          <footer v-if="mode !== 'view'">
            <button type="button" :disabled="saving" @click="close">取消</button>
            <button type="submit" :class="mode === 'delete' ? 'danger' : 'primary'" :disabled="blocked">
              {{ saving ? "处理中…" : mode === "delete" ? "确认删除" : mode === "toggle" ? (form.enabled ? "确认启用" : "确认停用") :
                mode === "password" ? "确认重置" : "保存" }}
            </button>
          </footer>
        </form>
      </template>
    </dialog>
  </section>
</template>

<style scoped>
.table, .matrix { background: white; }
.pages { white-space: normal; min-width: 12em; max-width: 42em; }
.actions .danger { color: #ae3026; }
.hint { margin-top: 10px; color: var(--muted); font-size: 13px; }
.saved { margin-bottom: 12px; color: #10734c; }
.matrix { border: 1px solid var(--line); border-radius: 8px; font-size: 13px; }
.module { display: grid; grid-template-columns: 9em 1fr; align-items: center; padding: 9px 12px; gap: 8px; }
.module + .module { border-top: 1px solid var(--line); }
.module:hover { background: #f7faff; }
.options { display: flex; gap: 4px 14px; flex-wrap: wrap; }
.options .check { cursor: pointer; margin: 0; font-weight: 400; min-height: 26px; gap: 4px; }
.options input { margin: 0; }
header { z-index: 1; }
footer { position: sticky; bottom: -26px; background: white; padding-bottom: 16px; }
@container kumo (max-width: 600px) {
  .toolbar label { flex-basis: 60%; }
  tr { grid-template-columns: repeat(2,minmax(0,1fr)); }
  td:first-child { grid-column: auto; }
  td[data-field]::before { content: attr(data-field) " "; color: var(--muted); font-size: 12px; }
  td.mono, td.pages, td:last-child { grid-column: 1/-1; }
  td.status { grid-area: 1/2; justify-self: end; }
  .actions { flex-wrap: wrap; }
  .module { grid-template-columns: 1fr; }
}
</style>
