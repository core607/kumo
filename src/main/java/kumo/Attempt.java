package kumo;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

/** Versioned business input. Never serialize a case snapshot into a worker. */
@JsonInclude(JsonInclude.Include.NON_NULL)
record Attempt(int protocol, String runId, String attemptId, String role, String action,
               int inputVersion, String instruction, String inputText, String feedback,
               @JsonInclude(JsonInclude.Include.NON_EMPTY) List<Turn> history,
               @JsonInclude(JsonInclude.Include.NON_EMPTY) String guidance,
               @com.fasterxml.jackson.annotation.JsonIgnore int timeoutSeconds) {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    record Turn(String instruction, String output) {}
    record Usage(int inputTokens, int outputTokens) {}

    Attempt {
        history = history == null ? List.of() : List.copyOf(history);
        if (protocol != 1 || runId == null || runId.isBlank() || attemptId == null
                || attemptId.isBlank() || inputVersion < 0 || instruction == null) {
            throw new IllegalArgumentException("Invalid attempt");
        }
        if (guidance != null && guidance.length() > 2000) throw new IllegalArgumentException("Invalid guidance");
        if ("invoke".equals(action)) {
            if (role == null || !role.matches("[a-z][a-z0-9_-]{0,39}") || inputVersion != 0
                    || inputText != null || feedback != null || instruction.isBlank()) throw new IllegalArgumentException();
        } else throw new IllegalArgumentException();
    }

    byte[] encode() throws IOException {
        return JSON.writeValueAsBytes(this);
    }

    byte[] event(String type, String field, String value) throws IOException {
        var node = JSON.createObjectNode().put("protocol", protocol).put("runId", runId)
                .put("attemptId", attemptId).put("inputVersion", inputVersion).put("type", type);
        if (field != null) node.put(field, value);
        return JSON.writeValueAsBytes(node);
    }

    /** A result is provisional until the transport drains and exits successfully. */
    static final class Events {
        private static final Set<String> ERRORS = Set.of("invalid_input", "execution_failed", "sdk_error", "timeout");
        private final Attempt request;
        private final Consumer<String> progress;
        private final LongConsumer started;
        private JsonNode terminal;
        private Usage usage;

        Events(Attempt request) {
            this(request, stage -> {}, pid -> {});
        }

        Events(Attempt request, Consumer<String> progress, LongConsumer started) {
            this.request = request;
            this.progress = progress;
            this.started = started;
        }

        void started(long pid) {
            started.accept(pid);
        }

        void accept(byte[] line) throws IOException {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(line)).toString();
            require(terminal == null && !text.contains("\n") && !text.contains("\r"));
            var node = JSON.readTree(text);
            require(node != null && node.isObject() && node.path("protocol").isInt()
                    && node.path("protocol").intValue() == request.protocol()
                    && request.runId().equals(node.path("runId").textValue())
                    && request.attemptId().equals(node.path("attemptId").textValue())
                    && node.path("inputVersion").isInt()
                    && node.path("inputVersion").intValue() == request.inputVersion());
            String kind = node.path("type").asText("");
            boolean hasUsage = kind.equals("result") && node.has("usage");
            require(node.size() == (kind.equals("cancelled") ? 5 : hasUsage ? 7 : 6));
            switch (kind) {
                case "progress" -> {
                    String stage = node.path("stage").asText("");
                    require(stage.equals("started") || stage.equals("working"));
                    progress.accept(stage);
                    return;
                }
                case "result" -> {
                    String output = node.path("output").textValue();
                    require(output != null && !output.isBlank() && StandardCharsets.UTF_8.newEncoder().canEncode(output));
                    if (hasUsage) {
                        var counts = node.get("usage");
                        var input = counts.path("inputTokens");
                        var generated = counts.path("outputTokens");
                        require(counts.isObject() && counts.size() == 2 && input.isInt() && input.intValue() >= 0
                                && generated.isInt() && generated.intValue() >= 0);
                        usage = new Usage(input.intValue(), generated.intValue());
                    }
                }
                case "failed" -> require(ERRORS.contains(node.path("error").asText("")));
                case "cancelled" -> {}
                default -> throw new IOException("Unknown event");
            }
            terminal = node;
        }

        JsonNode terminal() throws IOException {
            require(terminal != null);
            return terminal;
        }

        Usage usage() {
            return usage;
        }

        private static void require(boolean valid) throws IOException {
            if (!valid) throw new IOException("Invalid worker event stream");
        }
    }
}
