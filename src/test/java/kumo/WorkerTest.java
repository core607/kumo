package kumo;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class WorkerTest {
    @Test
    void designUsesOnlyTheApprovedText() throws Exception {
        var in = new Worker.Input("design", 2, "approved", null, null);
        var mapper = new ObjectMapper();
        assertEquals(mapper.readTree("{\"action\":\"design\",\"version\":2,\"text\":\"approved\"}"),
                mapper.valueToTree(in));
        assertEquals("approved", Worker.respond(in).inputText());
        assertThrows(IllegalArgumentException.class, () -> Worker.respond(
                new Worker.Input("design", 2, "approved", "question", null)));
        assertThrows(IllegalArgumentException.class, () -> Worker.respond(
                new Worker.Input("design", 1, "stale", null, null)));
    }

    @Test
    void revisionUsesFeedbackAndOriginalDraft() {
        var in = new Worker.Input("revise", 1, "订单号、金额。", "每次最多 500 条", "去掉金额");
        String output = Worker.respond(in).output();
        assertTrue(output.contains("订单号"));
        assertFalse(output.contains("金额"));
        assertTrue(output.contains("500"));
    }
}
