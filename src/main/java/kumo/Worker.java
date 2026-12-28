package kumo;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;

/** Offline order-export fixtures. A real agent must use a separate provider. */
public final class Worker {
    public static void main(String[] args) throws IOException {
        var in = new ObjectMapper().readValue(System.in, Attempt.class);
        if (!in.mcpTools().isEmpty() || in.skillText() != null && !in.skillText().isEmpty()
                || in.model() != null && !in.model().isEmpty()) {
            emit(in.event("failed", "error", "invalid_input"));
            return;
        }
        emit(in.event("progress", "stage", "started"));
        String result = in.action().equals("invoke") ? "离线回放 · 历史 " + in.history().size() + " 轮\n" + in.instruction()
                : args.length == 1 && args[0].equals("review") ? review(in) : respond(in);
        emit(in.event("result", "output", result));
    }

    private static void emit(byte[] event) throws IOException {
        System.out.write(event);
        System.out.write('\n');
        System.out.flush();
    }

    private static String review(Attempt in) {
        return switch (in.action()) {
            case "draft" -> "需求初稿\n" + in.instruction();
            case "ask" -> "本次追问「" + in.instruction() + "」已记录。当前为 v" + in.inputVersion()
                    + "，此前有 " + in.history().size() + " 条追问。离线模板不做业务判断。";
            case "revise" -> "修订稿 · 离线模板\n" + in.instruction();
            case "design" -> "交接清单 · v" + in.inputVersion() + "\n按以下批准范围核对权限、数据和边界。\n" + in.inputText();
            default -> throw new IllegalArgumentException();
        };
    }

    static String respond(Attempt in) {
        return switch (in.action()) {
            case "draft" -> {
                require(in.inputVersion() == 0 && !in.instruction().isBlank());
                yield "客服可按筛选条件导出本人有权查看的订单。\n导出字段：订单号、下单时间、状态、金额。";
            }
            case "ask" -> {
                require(in.inputVersion() == 1 && in.inputText() != null && !in.instruction().isBlank());
                yield "当前需求明确排除手机号。若要新增该字段，需要先变更授权范围。需求稿保持不变。";
            }
            case "revise" -> {
                require(in.inputVersion() == 1 && "去掉金额".equals(in.feedback())
                        && "每次最多 500 条".equals(in.instruction()));
                yield in.inputText().replace("、金额", "") + "\n每次最多导出 500 条。超出时提示缩小筛选范围。";
            }
            case "design" -> {
                require(in.inputVersion() == 2);
                yield "依据需求 v2 · 订单导出\n权限：在服务端取当前客服可见订单与筛选条件的交集。"
                        + "\n字段：仅返回订单号、下单时间、状态。"
                        + "\n边界：500 条允许导出，查询到第 501 条即停止并提示缩小筛选范围。";
            }
            default -> throw new IllegalArgumentException("Unknown fixture action");
        };
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid fixture input");
    }
}
