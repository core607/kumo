package kumo;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/** One invocation of the offline fixture. Only the input record crosses stdin. */
public final class Worker {
    private static final ObjectMapper JSON = new ObjectMapper();

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    record Input(String action, int version, String text, String instruction, String feedback) {}
    record Result(String output, String inputText) {}
    record Execution(long pid, Result result) {}

    public static void main(String[] args) throws IOException {
        var input = JSON.readValue(System.in, Input.class);
        JSON.writeValue(System.out, respond(input));
    }

    static Result respond(Input in) {
        return switch (in.action()) {
            case "draft" -> {
                require(in.version() == 0 && in.instruction() != null);
                yield new Result("客服可按筛选条件导出本人有权查看的订单。\n导出字段：订单号、下单时间、状态、金额。", "");
            }
            case "ask" -> {
                require(in.version() == 1 && in.text() != null && in.instruction() != null);
                yield new Result("当前需求明确排除手机号。若要新增该字段，需要先变更授权范围。需求稿保持不变。", "");
            }
            case "revise" -> {
                require(in.version() == 1 && "去掉金额".equals(in.feedback())
                        && "每次最多 500 条".equals(in.instruction()));
                yield new Result(in.text().replace("、金额", "") + "\n每次最多导出 500 条。超出时提示缩小筛选范围。", "");
            }
            case "design" -> {
                require(in.version() == 2 && in.text() != null && !in.text().isBlank()
                        && in.instruction() == null && in.feedback() == null);
                yield new Result("依据需求 v2 · 订单导出\n权限：在服务端取当前客服可见订单与筛选条件的交集。"
                        + "\n字段：仅返回订单号、下单时间、状态。"
                        + "\n边界：500 条允许导出，查询到第 501 条即停止并提示缩小筛选范围。", in.text());
            }
            default -> throw new IllegalArgumentException("Unknown fixture action");
        };
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid fixture input");
    }

    static Execution execute(Input input) throws IOException, InterruptedException {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var child = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), Worker.class.getName())
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try (var stdout = child.getInputStream()) {
            JSON.writeValue(child.getOutputStream(), input);
            // All fixture replies are smaller than a pipe buffer. A timeout produces no result.
            if (!child.waitFor(15, TimeUnit.SECONDS) || child.exitValue() != 0) {
                return new Execution(child.pid(), null);
            }
            var result = JSON.readValue(stdout, Result.class);
            if (result.output() == null || result.output().isBlank()
                    || ("design".equals(input.action()) && !input.text().equals(result.inputText()))) {
                return new Execution(child.pid(), null);
            }
            return new Execution(child.pid(), result);
        } finally {
            if (child.isAlive()) child.destroyForcibly().waitFor();
        }
    }
}
