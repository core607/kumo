const container = document.getElementById("kumo");
import("../console.js")
  .then(({ mount }) => mount(container, { embedded: false }))
  .catch(() => { container.textContent = "加载 Kumo 失败，请刷新重试。"; });
