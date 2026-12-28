<script>
export function resourceImpact(catalog, key) {
  const read = map => key && Array.isArray(map?.[key]) ? map[key] : [];
  const references = read(catalog?.references), active = read(catalog?.active);
  const blocker = references.length && active.length ? "请先解除配置引用，并等待关联任务结束后再删除。" :
    references.length ? "请先解除配置引用后再删除。" : active.length ? "请等待关联任务结束后再删除。" : "";
  return { references, active, blocker };
}
</script>

<script setup>
import { computed } from "vue";

const props = defineProps({ impact: Object, target: String, can: Function, busy: Boolean });
defineEmits(["navigate"]);
const labels = {
  agents: ["关联 Agent", "Agent 管理"], bindings: ["关联节点", "节点绑定"],
  environments: ["关联执行环境", "执行环境"], tasks: ["未结束的任务", "任务管理"],
};
const groups = computed(() => [
  { page: props.target, names: props.impact.references },
  { page: "tasks", names: props.impact.active },
].filter(group => group.names.length));
const visible = computed(() => groups.value.filter(({ page, names }) =>
  props.can(page + ".view") && !names.includes("存在关联记录")));
</script>

<template>
  <div v-if="groups.length" class="impact">
    <div v-for="{ page, names } in visible" :key="page">
      <div class="heading">
        <strong>{{ labels[page][0] }}</strong>
        <button type="button" class="text" :disabled="busy" @click="$emit('navigate', page)">前往{{ labels[page][1] }}</button>
      </div>
      <ul><li v-for="(name, i) in names" :key="i">{{ name }}</li></ul>
    </div>
    <p v-if="visible.length < groups.length">存在关联记录，当前账号无权查看详情。</p>
  </div>
</template>

<style scoped>
.impact { display: grid; gap: 12px; min-width: 0; overflow-wrap: anywhere; }
.heading { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 8px; }
ul { margin: 4px 0 0; padding-left: 1.4em; line-height: 1.7; overflow: auto; max-height: 8.5em; }
</style>
