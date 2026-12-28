package kumo;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Maps the example ledger to console records. Session keys describe demo context, not SDK sessions. */
record RunIndex(Demo fixed) {
    private record Source(String id, Demo demo) {}
    private List<Source> sources() {
        return List.of(new Source(fixed.snapshot().caseId(), fixed));
    }

    List<Map<String, Object>> runs() {
        return select(null, null);
    }

    Map<String, Object> detail(String caseId, String id) {
        if (caseId == null || id == null) return null;
        var matches = select(caseId, id);
        return matches.size() == 1 ? matches.getFirst() : null;
    }

    private List<Map<String, Object>> select(String caseId, String id) {
        var rows = new ArrayList<Map<String, Object>>();
        for (var source : sources()) {
            var state = source.demo().snapshot();
            if (caseId != null && !state.caseId().equals(caseId)) continue;
            String conversation = "0", priorAnalyst = null, priorDesigner = null;
            String designContext = "";
            var drafts = new LinkedHashMap<Integer, String>();
            int designs = 0;
            for (var run : state.runs()) {
                boolean design = run.action().equals("design");
                String agent = run.pin() == null ? run.role() : run.pin().agentId();
                if (design) {
                    if (priorDesigner != null && !priorDesigner.equals(agent)) designContext = ":" + run.id();
                    priorDesigner = agent;
                } else {
                    if (priorAnalyst != null && !priorAnalyst.equals(agent)) conversation = run.id();
                    priorAnalyst = agent;
                }
                String input = drafts.get(run.inputVersion());
                int version = 0;
                if ("succeeded".equals(run.status()) && run.output() != null && !run.output().isBlank()) {
                    if (design) version = ++designs;
                    else if (run.action().equals("draft") || run.action().equals("revise")) {
                        int next = run.inputVersion() + 1;
                        if (next <= state.drafts().size() && state.drafts().get(next - 1).text().equals(run.output())) {
                            version = next;
                            drafts.put(version, run.id());
                        }
                    }
                }
                if (id != null && !id.equals(run.id())) continue;
                String session = state.caseId() + (design
                        ? ":designer:" + run.inputVersion() + designContext : ":analyst:" + conversation);
                var row = project(run, state.caseId(), source.id(), session, id != null);
                row.put("node", design ? "design" : "analysis");
                row.put("appId", "sample");
                row.put("appName", "Demo");
                row.put("projectId", ExampleAccess.PROJECT);
                row.put("projectName", "订单示例");
                row.put("businessTitle", "订单导出");
                row.put("businessUrl", "./");
                if (input != null) row.put("inputArtifact", input);
                if (version != 0) {
                    row.put("artifactId", run.id());
                    row.put("version", version);
                }
                rows.add(row);
            }
        }
        return rows;
    }

    static Map<String, Object> project(Demo.Run run, String caseId, String sourceId, String sessionId, boolean detail) {
        var row = new LinkedHashMap<String, Object>();
        row.put("caseId", caseId);
        row.put("sourceId", sourceId);
        row.put("sessionId", sessionId);
        row.put("id", run.id());
        row.put("attemptId", run.attemptId());
        row.put("action", run.action());
        row.put("role", run.role());
        row.put("status", "running".equals(run.status()) && "queued".equals(run.stage()) ? "queued" : run.status());
        row.put("diagnostic", run.diagnostic());
        row.put("stage", run.stage());
        row.put("startedAt", run.startedAt());
        row.put("finishedAt", run.finishedAt());
        row.put("inputVersion", run.inputVersion());
        row.put("provider", run.provider());
        row.put("location", run.location());
        if (run.pid() > 0) row.put("pid", run.pid());
        if (run.usage() != null) row.put("usage", Map.of("inputTokens", run.usage().inputTokens(),
                "outputTokens", run.usage().outputTokens()));
        var pin = run.pin();
        row.put("agentId", pin == null || pin.agentId() == null || pin.agentId().isBlank() ? run.role() : pin.agentId());
        if (pin != null) {
            row.put("agentVersion", pin.agentVersion());
            if (pin.engineId() != null) {
                row.put("engineId", pin.engineId());
                row.put("engineVersion", pin.engineVersion());
            }
            if (pin.target() != null) pin.target().describe(row);
            row.put("environmentId", pin.environmentId());
            row.put("environmentVersion", pin.environmentVersion());
            row.put("model", pin.model());
            row.put("skills", pin.skills());
            row.put("mcpTools", pin.mcpTools());
            row.put("timeoutSeconds", pin.timeoutSeconds());
        }
        if (detail) {
            row.put("dispatch", run.dispatch());
            if (run.diagnostic() == null) {
                row.put("instruction", run.instruction());
                row.put("inputText", run.inputText());
            }
            row.put("output", run.output());
        }
        row.values().removeIf(value -> value == null || "".equals(value));
        return row;
    }

    Demo.Reply cancel(String caseId, String id) throws IOException {
        for (var source : sources()) {
            var demo = source.demo();
            // Hold the same monitor as change/request through the check and the durable cancellation fence.
            synchronized (demo) {
                var state = demo.snapshot();
                if (!state.caseId().equals(caseId) || state.runs().stream().noneMatch(r -> r.id().equals(id))) continue;
                var last = state.runs().getLast();
                if (!last.id().equals(id) || !"running".equals(last.status())) {
                    return new Demo.Reply(409, Map.of("error", "任务状态已变化，请刷新后重试"));
                }
                var reply = demo.request("POST", "/runs/" + id + "/cancel", "cancel", last.inputVersion(), caseId);
                if (reply.status() >= 400) return reply;
                return new Demo.Reply(202, Map.of("caseId", caseId, "id", id,
                        "status", demo.snapshot().runs().getLast().status()));
            }
        }
        return null;
    }
}
