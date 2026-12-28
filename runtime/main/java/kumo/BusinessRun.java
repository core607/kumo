package kumo;

import java.util.LinkedHashMap;
import java.util.Map;

/** The business batch identifies the caller's submission. Each child is independently addressable. */
final class BusinessRun {
    static Map<String,Object> project(RunBook.Batch batch, RunBook.Step step, boolean detail) {
        var row = new LinkedHashMap<String,Object>();
        var request = batch.request();
        var pin = step.pin;
        row.put("caseId", batch.id());
        row.put("id", step.id);
        row.put("attemptId", step.attemptId);
        row.put("sessionId", step.session);
        row.put("appId", batch.app());
        row.put("appName", step.appName);
        row.put("projectId", request.projectId());
        row.put("sourceId", request.requirementId());
        row.put("requirementId", request.requirementId());
        row.put("businessTitle", step.title);
        row.put("revision", step.revision);
        row.put("node", step.node);
        row.put("projectName", step.projectName);
        row.put("nodeName", step.nodeName);
        if (pin.target() != null) pin.target().describe(row);
        row.put("action", request.intent());
        row.put("role", pin.agentId());
        row.put("agentId", pin.agentId());
        row.put("agentVersion", pin.agentVersion());
        row.put("environmentId", pin.environmentId());
        row.put("environmentVersion", pin.environmentVersion());
        row.put("timeoutSeconds", pin.timeoutSeconds());
        row.put("provider", step.provider);
        row.put("model", pin.model());
        row.put("skills", pin.skills());
        row.put("mcpTools", pin.mcpTools());
        row.put("location", step.location);
        row.put("createdAt", step.createdAt);
        row.put("startedAt", step.startedAt);
        row.put("finishedAt", step.finishedAt);
        row.put("status", step.state());
        row.put("stage", "queued".equals(step.state()) ? "queued" : step.stage);
        row.put("inputArtifact", step.inputArtifact);
        if (step.version > 0) {
            row.put("version", step.version);
            row.put("artifactId", step.artifactId());
        }
        var result = step.result;
        long pid = result != null && result.pid() > 0 ? result.pid() : step.pid;
        if (pid > 0) row.put("pid", pid);
        if (result != null) {
            if (detail) row.put("dispatch", result.dispatch());
            row.put("diagnostic", result.diagnostic());
            row.put("usage", result.usage());
            if (detail && "succeeded".equals(result.status())) {
                row.put("instruction", request.instruction());
                row.put("inputText", step.material);
                row.put("output", result.output());
            }
        }
        row.values().removeIf(value -> value == null || "".equals(value));
        return row;
    }
}
