package kumo;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

/** Administrative restrictions can only narrow the operator's catalog and dispatch limit. */
record ResourcePolicy(int version, int concurrency, String defaultModel, List<String> disabledSkills,
                      List<String> disabledTools, List<String> disabledModels) {
    ResourcePolicy {
        if (version < 0 || concurrency < 1 || concurrency > 16 || defaultModel == null)
            throw new IllegalArgumentException();
        disabledSkills = unique(disabledSkills);
        disabledTools = unique(disabledTools);
        disabledModels = unique(disabledModels);
    }

    private static List<String> unique(List<String> ids) {
        if (ids == null || new HashSet<>(ids).size() != ids.size()) throw new IllegalArgumentException();
        return List.copyOf(ids);
    }

    static ResourcePolicy parse(JsonNode body) {
        if (body == null || !body.isObject() || body.size() != 6 || !body.path("version").isInt()
                || !body.path("concurrency").isInt() || !body.path("defaultModel").isTextual())
            throw new IllegalArgumentException();
        return new ResourcePolicy(body.get("version").intValue(), body.get("concurrency").intValue(),
                body.get("defaultModel").textValue(), ids(body.path("disabledSkills")),
                ids(body.path("disabledTools")), ids(body.path("disabledModels")));
    }

    private static List<String> ids(JsonNode array) {
        if (!array.isArray()) throw new IllegalArgumentException();
        var values = new ArrayList<String>();
        for (var item : array) {
            if (!item.isTextual() || item.textValue().isBlank()) throw new IllegalArgumentException();
            values.add(item.textValue());
        }
        return values;
    }

    private static String key(Capabilities.Skill skill) {
        return skill.id() + "@" + skill.version();
    }

    ResourcePolicy visible(Capabilities.View catalog, int limit) {
        var skills = catalog.skills().stream().map(ResourcePolicy::key).toList();
        return new ResourcePolicy(version, Math.min(concurrency, limit), defaultModel,
                disabledSkills.stream().filter(skills::contains).toList(),
                disabledTools.stream().filter(catalog.mcpTools()::contains).toList(),
                disabledModels.stream().filter(catalog.models()::contains).toList());
    }

    // Temporarily uninstalled entries are invisible to the editor. Keep their restrictions on disk.
    private static List<String> merge(List<String> old, List<String> visible, List<String> next) {
        var result = new ArrayList<>(old);
        result.removeAll(visible);
        result.addAll(next);
        return result;
    }

    ResourcePolicy update(ResourcePolicy request, Capabilities.View catalog, int limit) {
        if (version != request.version) throw new Registry.Conflict("资源策略已更新，请重新加载");
        if (!request.equals(request.visible(catalog, limit))) throw new IllegalArgumentException();
        request.checkModel(request.defaultModel, catalog);
        var current = visible(catalog, limit);
        return new ResourcePolicy(version + 1, request.concurrency, request.defaultModel,
                merge(disabledSkills, current.disabledSkills, request.disabledSkills),
                merge(disabledTools, current.disabledTools, request.disabledTools),
                merge(disabledModels, current.disabledModels, request.disabledModels));
    }

    private void checkModel(String model, Capabilities.View catalog) {
        if (catalog.models().isEmpty() ? !model.isEmpty() : !catalog.models().contains(model))
            throw new Registry.Conflict("模型不在当前部署清单中，请核对资源策略和 Agent 配置");
        if (disabledModels.contains(model)) throw new Registry.Conflict("资源策略已停用该模型");
    }

    String select(String model, List<Capabilities.Skill> skills, List<String> tools, Capabilities.View catalog) {
        String effective = model.isEmpty() ? defaultModel : model;
        checkModel(effective, catalog);
        if (skills.stream().map(ResourcePolicy::key).anyMatch(disabledSkills::contains))
            throw new Registry.Conflict("资源策略已停用所选 Skill 版本");
        if (!Collections.disjoint(disabledTools, tools)) throw new Registry.Conflict("资源策略已停用所选 MCP 工具");
        return effective;
    }
}
