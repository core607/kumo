package kumo;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

/** A deployment binds an answer provider to a transport. Neither owns business state. */
record Execution(String location, String provider, Transport transport) {
    interface Transport {
        long send(Attempt request, Attempt.Events events) throws IOException, InterruptedException;
    }

    static final class CleanupPending extends IOException {}
    static final class Unavailable extends IOException {}
    static final class Deadline extends IOException {
        Deadline() { super("Worker timed out"); }
    }

    /** Only locally authored diagnostics may cross the attempt boundary. */
    record Diagnostic(String code, String stage, String message, boolean retryable) {
        static Diagnostic failure(String code) {
            return switch (code) {
                case "timeout" -> new Diagnostic(code, "execution", "执行超时，请核对时限后重试。", true);
                case "model_auth" -> new Diagnostic(code, "model", "模型鉴权失败，请检查模型凭证。", false);
                case "environment_unavailable" -> new Diagnostic(code, "startup", "执行环境不可用，请检查运行依赖。", false);
                case "invalid_input" -> new Diagnostic(code, "execution", "执行输入无效，请检查请求。", false);
                case "interrupted" -> new Diagnostic(code, "recovery", "运行中断，结果未确认。", false);
                default -> new Diagnostic("unknown", "execution", "执行失败，原因未知，请核对运行记录。", false);
            };
        }
    }

    /** Controller observations only. Worker request and event schemas stay independent of placement. */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    record Dispatch(String jobName, String jobUid, String jobCreatedAt, String podName, String podUid,
                    String podReadyAt, String startedAt, String workingAt) {}

    record Outcome(long pid, String status, String output, Attempt.Usage usage, Diagnostic diagnostic,
                   Dispatch dispatch) {
        Outcome(long pid, String status, String output, Attempt.Usage usage, Diagnostic diagnostic) {
            this(pid, status, output, usage, diagnostic, null);
        }
        Outcome withDispatch(Dispatch observed) {
            return observed == null ? this : new Outcome(pid, status, output, usage, diagnostic, observed);
        }
        Outcome(long pid, String status, Diagnostic diagnostic) {
            this(pid, status, diagnostic.message(), null, diagnostic);
        }
        static Outcome cancelled() {
            return new Outcome(0, "cancelled", new Diagnostic("cancelled", "execution", "运行已取消。", false));
        }
        static Outcome pending() {
            return new Outcome(0, "cleanup_pending", new Diagnostic("cleanup_pending", "cleanup",
                    "执行资源回收未确认，请核对后再处理。", false));
        }
        static Outcome recovered(String status, String location) {
            if ("cancelling".equals(status)) {
                // Only a reconciled Job can prove cleanup after the controller lost its process handles.
                return "kubernetes".equals(location) ? cancelled() : pending();
            }
            return new Outcome(0, "failed", Diagnostic.failure("interrupted"));
        }
    }

    static Execution offline() {
        return offline(false);
    }

    static Execution offline(boolean custom) {
        var command = List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), Worker.class.getName(), custom ? "review" : "order");
        return new Execution("local", "offline", new ProcessTransport(command, Duration.ofSeconds(15)));
    }

    Outcome run(Attempt request, Consumer<String> progress) {
        return run(request, progress, pid -> {});
    }

    Outcome run(Attempt request, Consumer<String> progress, LongConsumer started) {
        var events = new Attempt.Events(request, progress, started);
        return complete(request, events).withDispatch(events.dispatch());
    }

    private Outcome complete(Attempt request, Attempt.Events events) {
        long pid = 0;
        try {
            pid = transport.send(request, events);
            var last = events.terminal();
            return switch (last.get("type").asText()) {
                case "result" -> new Outcome(pid, "succeeded", last.get("output").textValue(), events.usage(), null);
                case "cancelled" -> Outcome.cancelled();
                default -> new Outcome(pid, "failed", Diagnostic.failure(last.path("error").asText()));
            };
        } catch (CleanupPending pending) {
            return Outcome.pending();
        } catch (Deadline expired) {
            return new Outcome(pid, "failed", Diagnostic.failure("timeout"));
        } catch (Unavailable unavailable) {
            return new Outcome(pid, "failed", Diagnostic.failure("environment_unavailable"));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Outcome.cancelled();
        } catch (IOException | RuntimeException failure) {
            return new Outcome(pid, "failed", Diagnostic.failure("unknown"));
        }
    }
}
