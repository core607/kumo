package kumo;

import java.io.IOException;
import java.util.*;

/** The probe reports only versions. No provider request, task input or process diagnostics are exposed. */
final class EnvironmentCheck {
    record Check(String name, String status, String message) {}
    record Report(boolean success, String stage, String message, boolean cleanupConfirmed, List<Check> checks) {}
    private final Map<String, Check> results = new LinkedHashMap<>();
    private String stage;

    EnvironmentCheck(boolean job) {
        if (job) {
            step("permissions", "命名空间与权限");
            step("scheduling", "Job 调度");
        }
        step("startup", job ? "Pod 启动" : "本机进程启动");
        step("python", "Python");
        step("exchange", "通信回传");
        step("cleanup", "资源清理");
        stage = job ? "permissions" : "startup";
    }

    private void step(String key, String label) { results.put(key, new Check(label, "skipped", "未执行")); }
    private void record(String key, boolean ok, String message) {
        results.put(key, new Check(results.get(key).name, ok ? "passed" : "failed", message));
    }

    void stage(String next) {
        if (!stage.equals(next)) record(stage, true, "通过");
        stage = next;
    }

    Report run(Execution execution, String id) {
        var probe = new Attempt(1, id, id, "probe", "invoke", 0, "check", null, null, List.of());
        var result = execution.run(probe, ignored -> {}, pid -> stage("exchange"));
        boolean confirmed = !result.status().equals("cleanup_pending");
        if (result.status().equals("succeeded")) {
            stage("exchange");
            try {
                var versions = Access.JSON.readTree(result.output());
                String version = versions.path("python").asText();
                boolean valid = version.matches("[0-9]{1,6}\\.[0-9]{1,6}\\.[0-9]{1,6}");
                record("python", valid, valid ? version : "未安装或版本检查失败");
                record("exchange", true, "已收到探针回传");
            } catch (IOException invalid) { record("exchange", false, "探针回传格式错误"); }
        } else record(stage, false, result.diagnostic().message());
        record("cleanup", confirmed, confirmed ? "已确认无占用" : "未确认回收，仍占用额度");
        return report(confirmed);
    }

    Report failure() {
        record(stage, false, "无法加载执行配置，请检查集群、镜像或本机 Worker");
        return report(true);
    }

    private Report report(boolean confirmed) {
        var checks = List.copyOf(results.values());
        for (var check : checks) if (check.status.equals("failed"))
            return new Report(false, check.name, check.message, confirmed, checks);
        return new Report(true, "完成", "环境自检通过", confirmed, checks);
    }
}
