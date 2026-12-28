<script>
import MarkdownIt from "markdown-it";

// Treat model output as untrusted text. Keep URLs visible without loading or navigating to them.
const md = new MarkdownIt({ html: false, linkify: false, breaks: true })
  .disable(["image", "link", "autolink"]);
</script>

<script setup>
import { computed } from "vue";

const props = defineProps({ text: { type: String, default: "" } });
const html = computed(() => md.render(props.text));
</script>

<template>
  <div class="markdown" v-html="html"></div>
</template>

<style scoped>
.markdown { color: var(--ink); font-size: 14px; line-height: 1.75; overflow-wrap: anywhere; max-width: 100%; overflow-x: auto; }
.markdown :deep(:is(h1, h2, h3, h4, h5, h6)) {
  display: block;
  margin: 1.25em 0 .35em;
  line-height: 1.45;
  font-weight: 700;
  font-size: 1.12em;
}
.markdown :deep(:is(h1, h2)) { font-size: 1.24em; }
.markdown :deep(:is(p, ul, ol, blockquote, pre, table)) { margin: .6em 0; }
.markdown :deep(> :first-child) { margin-top: 0; }
.markdown :deep(:is(ul, ol)) { padding-left: 1.3em; }
.markdown :deep(li) { display: list-item; color: inherit; font: inherit; }
.markdown :deep(li::after) { content: none; }
.markdown :deep(ul > li::marker) { color: var(--blue); }
.markdown :deep(blockquote) { padding-left: 14px; color: var(--muted); border-left: 3px solid var(--line); }
.markdown :deep(code) { font: .93em/1.65 Consolas, monospace; background: #f2f5fa; padding: 1px 4px; border-radius: 4px; }
.markdown :deep(pre) { overflow-x: auto; background: #f2f5fa; padding: 14px; border-radius: 6px; }
.markdown :deep(pre code) { padding: 0; }
.markdown :deep(table) { width: 100%; border-spacing: 0; border: 1px solid var(--line); border-radius: 6px; overflow: hidden; }
.markdown :deep(:is(th, td)) { padding: 6px 14px; text-align: left; font-size: .96em; }
.markdown :deep(th) { background: #eef3fa; }
.markdown :deep(td) { border-top: 1px solid var(--line); }
.markdown :deep(:is(th, td) + :is(th, td)) { border-left: 1px solid var(--line); }
.markdown :deep(hr) { border: 0; border-top: 1px solid var(--line); }
</style>
