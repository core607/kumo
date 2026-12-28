package kumo;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static kumo.Access.JSON;
import static org.junit.jupiter.api.Assertions.*;

class DispatchTest {
    private static final Attempt REQUEST = new Attempt(1, "run", "attempt", "analyst", "draft", 0,
            "private instruction", null, null, List.of());

    @Test void observesOnlyValidatedStagesAndKeepsTheFirstTimestamp() throws Exception {
        var events = new Attempt.Events(REQUEST);
        assertNull(events.dispatch());
        assertThrows(IOException.class, () -> events.accept(REQUEST.event("progress", "stage", "private value")));
        assertNull(events.dispatch());
        events.accept(REQUEST.event("progress", "stage", "started"));
        var first = events.dispatch();
        Instant.parse(first.startedAt());
        assertNull(first.workingAt());
        events.accept(REQUEST.event("progress", "stage", "started"));
        assertEquals(first, events.dispatch());
        events.accept(REQUEST.event("result", "output", "private output"));
        assertThrows(IOException.class, () -> events.accept(REQUEST.event("progress", "stage", "working")));
        assertEquals(Map.of("startedAt", first.startedAt()), JSON.convertValue(events.dispatch(), Map.class));
    }

    @Test void sqlResultReadsAsBusinessOrEmbeddedAndFileSnapshotsPreserveOnlyObservedData() throws Exception {
        var execution = new Execution("local", "fixture", (input, events) -> {
            events.accept(input.event("progress", "stage", "working"));
            events.accept(input.event("result", "output", "private output"));
            return 7;
        });
        var outcome = execution.run(REQUEST, ignored -> {});
        var dispatch = outcome.dispatch();
        Instant.parse(dispatch.workingAt());
        assertEquals(Map.of("workingAt", dispatch.workingAt()), JSON.convertValue(dispatch, Map.class));

        var sql = JSON.writeValueAsBytes(RunBook.Result.from(outcome));
        var embedded = JSON.readValue(sql, Execution.Outcome.class);
        assertEquals(outcome, embedded);
        var run = new Demo.Run("run", "attempt", "local", "fixture", "working", "draft", "analyst",
                "running", 0, "private instruction", 0, "", "", "", "", null, null, null);
        var saved = JSON.writeValueAsBytes(run.finish(embedded, Instant.now().toString()));
        var restored = JSON.readValue(saved, Demo.Run.class);
        assertEquals(dispatch, RunIndex.project(restored, "case", "source", "s", true).get("dispatch"));
        assertFalse(RunIndex.project(restored, "case", "source", "s", false).containsKey("dispatch"));

        var step = new RunBook.Step();
        step.node = "analysis";
        step.pin = new RunBook.Pin("analyst", 1, "default", 1, 5, "", "private prompt");
        step.result = JSON.readValue(sql, RunBook.Result.class);
        var batch = new RunBook.Batch(1, "case", "app", "key",
                new Access.Request("p", "r", "analysis", "text", false, null, null), List.of(step));
        var app = new Access.App("app", "", true, 1, List.of(new Access.Route("p", "analysis", "analyst", null, false)), null);
        assertEquals(dispatch, BusinessRun.project(batch, step, true).get("dispatch"));
        assertFalse(BusinessRun.project(batch, step, false).containsKey("dispatch"));
        var client = JSON.valueToTree(RunBook.project(app, batch)).get(0).get("result");
        assertFalse(client.has("dispatch"));
        assertEquals("private output", client.get("output").asText());
        assertNull(JSON.treeToValue(client, RunBook.Result.class).dispatch());
        assertNull(JSON.treeToValue(client, Execution.Outcome.class).dispatch());
    }
}
