import { createApp } from "vue";
import KumoGate from "./KumoGate.vue";
import "./console.css";

const assets = import.meta.url;

// Hosts own their routes and slot. Loading this module never changes the host document.
export function mount(container, { base = new URL(".", assets).href, embedded = true } = {}) {
  const api = new URL(base, document.location.href);
  if (api.origin !== document.location.origin || api.username || api.password ||
      !api.pathname.endsWith("/") || api.search || api.hash) {
    throw new Error("Expected a same-origin Kumo base URL ending in /");
  }
  const shadow = container.shadowRoot || container.attachShadow({ mode: "open" });
  if (shadow.childNodes.length) throw new Error("Kumo is already mounted");
  const link = document.createElement("link");
  link.rel = "stylesheet";
  link.href = new URL("console.css", assets).href;
  const root = document.createElement("div");
  root.className = "kumo-root";
  root.hidden = true;
  let app;
  link.onload = () => {
    app = createApp(KumoGate, { base: api.href, embedded });
    app.mount(root);
    root.hidden = false;
  };
  link.onerror = () => {
    root.textContent = "管理后台样式加载失败，请刷新重试。";
    root.hidden = false;
  };
  shadow.append(link, root);
  return () => {
    link.onload = link.onerror = null;
    app?.unmount();
    app = null;
    root.remove();
    link.remove();
  };
}
