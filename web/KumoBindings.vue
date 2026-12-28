<script>
export const skillKey = skill => skill.id + "@" + skill.version;
const sameSkill = (a, b) => skillKey(a) === skillKey(b) && a.sha256 === b.sha256;
export const effectiveModel = (data, agent) => agent?.model || (data.policy ? data.policy.defaultModel : data.model) || "";
export const operator = id => ({ deployment: "部署预置", "shared-admin": "共享管理员" })[id] || id || "未记录";

export function bindingIssue(data, agent) {
  if (!agent) return "请选择已发布并启用的 Agent";
  if (!data.environments.some(e => e.id === agent.environment)) return "执行环境不可用，请先配置环境或改选现有模板。";
  return capabilityIssue(data, agent);
}

export function capabilityIssue(data, agent) {
  const { capabilities, policy } = data;
  if (!capabilities) return agent.model || agent.skills?.length || agent.mcpTools?.length
    ? "缺少部署能力清单，无法校验已有绑定。" : "";
  const model = effectiveModel(data, agent);
  if (!model && capabilities.models.length) return "请先设置平台默认模型，或为此 Agent 指定模型。";
  if (model && (!capabilities.models.includes(model) || policy?.disabledModels.includes(model)))
    return "模型 " + model + " 不可用，请重新选择。";
  const skills = agent.skills || [];
  if (skills.length > 4 || new Set(skills.map(s => s.id)).size !== skills.length) return "最多绑定四个 Skill，每个只选一个版本。";
  for (const skill of skills) {
    if (!capabilities.skills.some(s => sameSkill(s, skill)) || policy?.disabledSkills.includes(skillKey(skill)))
      return "Skill " + skillKey(skill) + " 已禁用、缺失或内容已变更，请核对绑定。";
  }
  for (const tool of agent.mcpTools || []) {
    if (!capabilities.mcpTools.includes(tool) || policy?.disabledTools.includes(tool)) return "MCP 工具 " + tool + " 不可用。";
  }
  return "";
}

// Submit the exact reviewed references. Do not infer an old task's settings from the current catalog.
export function agentRequest(agent, supportsBindings) {
  const { id, name, prompt, environment, enabled, version, model, skills, mcpTools } = agent;
  const request = { id, name: name.trim(), prompt: prompt || "", environment, enabled, version };
  if (supportsBindings || model || skills?.length || mcpTools?.length) {
    request.model = model || "";
    request.skills = (skills || []).map(({ id, version, sha256 }) => ({ id, version, sha256 }));
    request.mcpTools = [...(mcpTools || [])];
  }
  return request;
}
</script>

<script setup>
import { computed } from "vue";

const props = defineProps({ deployment: Object, editable: Boolean, compact: Boolean });
const item = defineModel();
const catalog = computed(() => props.deployment?.capabilities);
const policy = computed(() => props.deployment?.policy);
const modelName = id => props.deployment?.modelNames?.[id] || id;
const toolName = id => props.deployment?.toolNames?.[id] || id;
const selected = skill => item.value.skills.some(s => sameSkill(s, skill));
const allowed = skill => catalog.value.skills.some(s => sameSkill(s, skill)) && !policy.value?.disabledSkills.includes(skillKey(skill));
const skills = computed(() => [...catalog.value.skills,
  ...item.value.skills.filter(s => !catalog.value.skills.some(option => sameSkill(option, s)))]);
const tools = computed(() => [...new Set([...catalog.value.mcpTools, ...item.value.mcpTools])]);
const available = tool => catalog.value.mcpTools.includes(tool) && !policy.value?.disabledTools.includes(tool);
const canAdd = skill => allowed(skill) && item.value.skills.length < 4 && !item.value.skills.some(s => skill.id === s.id);
</script>

<template>
  <template v-if="editable && catalog">
    <label>模型服务
      <select name="model" v-model="item.model">
        <option value="">跟随平台默认 {{ modelName(effectiveModel(deployment)) }}</option>
        <option v-if="item.model && !catalog.models.includes(item.model)" :value="item.model" disabled>{{ item.model }} · 不可用</option>
        <option v-for="id in catalog.models" :key="id" :value="id" :disabled="policy?.disabledModels.includes(id)">
          {{ modelName(id) }}{{ policy?.disabledModels.includes(id) ? " · 已禁用" : "" }}
        </option>
      </select>
    </label>
    <details class="binding-options">
      <summary>Skill 与 MCP　<small>已选 {{ item.skills.length }} 个 Skill · {{ item.mcpTools.length }} 个工具</small></summary>
      <h3>Skill</h3>
      <small v-if="skills.length">最多四个，每个只选一个版本。内容变更后需移除旧绑定再选择。</small>
      <small v-else>当前部署未提供 Skill。</small>
      <label class="check" v-for="s in skills" :key="skillKey(s) + s.sha256">
        <input type="checkbox" name="skills" :value="s" v-model="item.skills" :disabled="!selected(s) && !canAdd(s)" />
        <span>{{ skillKey(s) }} <small v-if="!allowed(s)">不可用</small>
          <small class="mono" :title="s.sha256">{{ s.sha256?.slice(0, 12) }}</small></span>
      </label>
      <h3>MCP 工具</h3>
      <small v-if="!tools.length">当前部署未提供 MCP 工具。</small>
      <label class="check" v-for="id in tools" :key="id">
        <input type="checkbox" name="mcpTools" :value="id" v-model="item.mcpTools"
               :disabled="(!available(id) || item.mcpTools.length >= 8) && !item.mcpTools.includes(id)" />
        {{ toolName(id) }} <small v-if="!available(id)">不可用</small>
      </label>
    </details>
  </template>
  <dl v-else-if="!editable && item && (item.skills || item.mcpTools || item.model != null)" class="bindings">
    <template v-if="!compact"><dt>模型服务</dt><dd>{{ modelName(item.model) ?? "未记录" }}{{ item.model === "" ? "跟随平台默认" : "" }}</dd></template>
    <dt>Skill</dt>
    <dd>
      <div v-for="s in item.skills" :key="skillKey(s)">
        {{ skillKey(s) }} <small class="mono" v-if="s.sha256">{{ compact ? s.sha256.slice(0,12) : s.sha256 }}</small>
      </div>
      <template v-if="!item.skills?.length">{{ item.skills ? "无" : "未记录" }}</template>
    </dd>
    <dt>MCP 工具</dt><dd>{{ item.mcpTools?.map(toolName).join("、") || (item.mcpTools ? "无" : "未记录") }}</dd>
  </dl>
</template>

<style scoped>
.binding-options { padding: 0 0 12px; margin-bottom: 14px; }
.binding-options label { margin: 8px 0 0; }
.bindings small { overflow-wrap: anywhere; }
</style>
