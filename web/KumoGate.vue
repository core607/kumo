<script>
// Demo can unmount and re-enter while the server is invalidating this session.
const signingOut = new Map();
</script>

<script setup>
import { onBeforeUnmount, onMounted, ref, shallowRef } from "vue";
import { ChevronDown, Cloud, Eye, EyeOff, KeyRound, LockKeyhole, LogOut, UserRound } from "@lucide/vue";
import KumoConsole from "./KumoConsole.vue";

const props = defineProps({ base: { type: String, required: true }, embedded: Boolean });
const identity = shallowRef(null);
const pending = ref(""), retry = ref(""), error = ref(""), notice = ref("");
const visible = ref(false), menu = ref(false), trigger = ref(null), dialog = ref(null);
let active, channel;

function reset(message = "") {
  active?.abort();
  identity.value = null;
  visible.value = menu.value = false;
  pending.value = retry.value = error.value = "";
  notice.value = message;
}
function expired() {
  reset("登录已过期，请重新登录。");
}

async function auth(action, body) {
  if (pending.value) return;
  if (action === "logout") reset();
  active = new AbortController();
  const { signal } = active;
  pending.value = action;
  retry.value = error.value = notice.value = "";
  try {
    if (action === "session" && signingOut.has(props.base)) {
      const logout = await signingOut.get(props.base);
      if (signal.aborted) return;
      if (!logout.ok) {
        error.value = "退出登录未完成，请重试。";
        retry.value = "logout";
        return;
      }
      signingOut.delete(props.base);
    }
    const timeout = AbortSignal.timeout(15000);
    const call = fetch(props.base + "api/kumo/auth/" + action, {
      cache: "no-store", mode: "same-origin", redirect: "error",
      keepalive: action === "logout",
      signal: action === "logout" ? timeout : AbortSignal.any([signal, timeout]),
      ...(body && { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body) }),
    });
    if (action === "logout") signingOut.set(props.base, call.catch(() => ({ ok: false })));
    const response = await call;
    if (action === "logout" && response.ok) signingOut.delete(props.base);
    if (signal.aborted) return;
    if (response.status === 401 && action !== "login") {
      if (action === "password") expired();
      return;
    }
    const result = await response.json();
    if (signal.aborted) return;
    if (!response.ok) {
      error.value = result.error || "操作失败，请重试。";
      return;
    }
    if (action === "session" || action === "login") {
      if (typeof result.username !== "string" || !result.username.trim() || !Array.isArray(result.permissions)) {
        throw new Error("Invalid Kumo identity");
      }
      identity.value = result;
      visible.value = false;
    } else {
      reset(action === "password" ? "密码已修改，请重新登录。" : "已退出登录。");
    }
    if (action !== "session") channel?.postMessage("changed");
  } catch {
    if (!signal.aborted) error.value = "无法确认操作结果，请检查网络后重试。";
  } finally {
    if (!signal.aborted) {
      pending.value = "";
      if (error.value && (action === "session" || action === "logout")) retry.value ||= action;
    }
  }
}

async function login(event) {
  const { username, password } = event.currentTarget.elements;
  visible.value = false;
  await auth("login", { username: username.value.trim(), password: password.value });
  if (error.value && password.isConnected) {
    password.value = "";
    password.focus();
  }
}
function editPassword() {
  menu.value = false;
  error.value = "";
  dialog.value.showModal();
}
function changePassword(event) {
  const { currentPassword, newPassword, confirmPassword } = event.currentTarget.elements;
  if (newPassword.value !== confirmPassword.value) {
    error.value = "两次输入的新密码不一致。";
    confirmPassword.focus();
    return;
  }
  auth("password", { currentPassword: currentPassword.value, newPassword: newPassword.value });
}

// The cookie is shared by both entry points. Recheck it without sending account data across tabs.
function recheck() {
  reset();
  auth("session");
}
function restore(event) {
  if (event.persisted) recheck();
}
onMounted(() => {
  if (typeof BroadcastChannel !== "undefined") {
    channel = new BroadcastChannel("kumo-auth:" + props.base);
    channel.onmessage = recheck;
  }
  window.addEventListener("pageshow", restore);
  auth("session");
});
onBeforeUnmount(() => {
  active?.abort();
  channel?.close();
  window.removeEventListener("pageshow", restore);
});
</script>

<template>
  <template v-if="identity">
    <KumoConsole v-bind="props" :identity="identity" @expired="expired">
      <template #account>
        <div class="account" @keydown.esc="menu = false; trigger.focus()"
             @focusout="!$event.currentTarget.contains($event.relatedTarget) && (menu = false)">
          <button ref="trigger" class="profile" aria-label="账号菜单" :aria-expanded="menu"
                  :title="identity.name || identity.username" @click="menu = !menu">
            <b aria-hidden="true">{{ Array.from(identity.name || identity.username)[0] }}</b>
            <span>{{ identity.name || identity.username }}</span><ChevronDown />
          </button>
          <div v-if="menu" class="options">
            <strong>{{ identity.name || identity.username }}</strong>
            <small v-if="identity.name !== identity.username">{{ identity.username }}</small>
            <button @click="editPassword"><KeyRound />修改密码</button>
            <button @click="auth('logout', {})"><LogOut />退出登录</button>
          </div>
        </div>
      </template>
    </KumoConsole>
    <dialog ref="dialog" aria-labelledby="k-password" @cancel="pending && $event.preventDefault()"
            @close="$event.target.querySelector('form').reset(); error = ''; trigger?.focus()">
      <h2 id="k-password">修改密码</h2>
      <p>修改后需重新登录。</p>
      <form method="post" @submit.prevent="changePassword">
        <input hidden autocomplete="username" :value="identity.username" />
        <fieldset :disabled="!!pending">
          <label>当前密码<input type="password" name="currentPassword" autocomplete="current-password" required autofocus /></label>
          <label>新密码<input type="password" name="newPassword" autocomplete="new-password" required
                           minlength="8" maxlength="256" placeholder="8 至 256 个字符" /></label>
          <label>确认新密码<input type="password" name="confirmPassword" autocomplete="new-password" required /></label>
        </fieldset>
        <p v-if="error" role="alert">{{ error }}</p>
        <footer>
          <button type="button" :disabled="!!pending" @click="dialog.close()">取消</button>
          <button class="primary" :disabled="!!pending">{{ pending ? "正在修改…" : "确认修改" }}</button>
        </footer>
      </form>
    </dialog>
  </template>
  <main v-else class="gate">
    <section>
      <div class="mark"><Cloud />Kumo</div>
      <h1>登录管理后台</h1>
      <p v-if="notice" role="status">{{ notice }}</p>
      <p v-if="error" role="alert">{{ error }}</p>
      <button v-if="retry" @click="auth(retry, retry === 'logout' ? {} : null)">
        {{ retry === "logout" ? "重试退出" : "重新检查登录状态" }}
      </button>
      <p v-else-if="pending === 'session' || pending === 'logout'" role="status">
        {{ pending === "session" ? "正在检查登录状态…" : "正在退出…" }}
      </p>
      <form v-else method="post" @submit.prevent="login">
        <fieldset :disabled="!!pending">
          <label>用户名
            <span><UserRound /><input name="username" autocomplete="username" autocapitalize="none" required /></span>
          </label>
          <label for="k-login-password">密码</label>
          <span>
            <LockKeyhole />
            <input id="k-login-password" name="password" :type="visible ? 'text' : 'password'" autocomplete="current-password" required />
            <button type="button" :aria-label="visible ? '隐藏密码' : '显示密码'" @click="visible = !visible">
              <EyeOff v-if="visible" /><Eye v-else />
            </button>
          </span>
          <button class="primary">{{ pending ? "正在登录…" : "登录" }}</button>
        </fieldset>
      </form>
    </section>
  </main>
</template>

<style scoped>
.gate {
  display: grid; grid-template-columns: minmax(0, 1fr); height: 100%; place-items: center; padding: 20px;
  background: radial-gradient(ellipse at top, #e7f0ff, transparent 70%), #f6f9fe;
}
.gate section, dialog, .options {
  width: min(392px, 100%); padding: clamp(20px, 5cqw, 36px); background: white;
  border: 1px solid var(--line); border-radius: 14px; box-shadow: 0 12px 40px #1f457210;
}
.mark { display: flex; align-items: center; gap: 9px; font-size: 22px; font-weight: 700; color: #123575; }
.mark svg { width: 34px; height: 34px; padding: 5px; stroke-width: 2.25; border-radius: 9px; background: #123575; color: white; }
h1 { margin: 24px 0; }
[role=status] { color: var(--blue); margin-bottom: 16px; }
.gate span { display: flex; align-items: center; position: relative; }
.gate span > svg { position: absolute; left: 12px; color: var(--muted); pointer-events: none; }
.gate input { width: 100%; height: 44px; padding-inline: 39px 12px; font-size: 16px; }
.gate label[for] { margin-bottom: 7px; }
.gate input[name=password] { padding-right: 44px; }
.gate span button { position: absolute; right: 1px; width: 42px; height: 42px; border: 0; color: var(--muted); }
.gate .primary { width: 100%; height: 44px; margin-top: 26px; font-size: 15px; }
.gate .primary:active { background: #123575; }
dialog { margin: auto; height: fit-content; width: min(400px, 100%); }
dialog > p { color: var(--muted); margin: 6px 0 20px; }
.account { position: relative; }
.account .profile { padding: 3px; gap: 7px; }
.profile b {
  display: grid; place-items: center; width: 30px; height: 30px; border-radius: 50%;
  background: var(--tint); color: var(--blue);
}
.profile span { max-width: 7em; overflow: hidden; text-overflow: ellipsis; }
.options { position: absolute; top: calc(100% + 6px); right: 0; z-index: 3; width: 184px; padding: 6px; border-radius: 9px; }
.options :is(strong, small) { display: block; padding-inline: 10px; overflow-wrap: anywhere; }
.options strong { margin-top: 7px; }
.options button { border: 0; justify-content: start; width: 100%; gap: 10px; min-height: 40px; }
.options button:first-of-type { margin-top: 9px; }
@container kumo (max-width: 720px) {
  .profile :is(span, svg) { display: none; }
}
@container kumo (max-width: 350px) {
  :global(.console > header > small) { display: none; }
}
</style>
