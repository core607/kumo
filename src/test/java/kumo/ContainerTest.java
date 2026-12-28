package kumo;

import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class ContainerTest {
    @Test
    void privateAccessRequiresAnExplicitHttpsSiteAndPassword() {
        String url = "KUMO_PUBLIC_URL", key = "KUMO_ACCESS_PASSWORD";
        assertNull(IngressAccess.from(Map.of()));
        assertThrows(IllegalArgumentException.class, () -> IngressAccess.from(Map.of(key, "fixture")));
        assertThrows(IllegalArgumentException.class, () -> IngressAccess.from(Map.of(url, "https://review.test")));
        for (String password : List.of("", "  ", "pass\n")) {
            assertThrows(IllegalArgumentException.class, () ->
                    IngressAccess.from(Map.of(url, "https://review.test", key, password)));
        }
        for (String bad : List.of("http://demo.test", "https://demo.test?a", "https://user@demo.test",
                "https://demo.test#fragment", "https://demo.test/../", "https://demo.test/a%2fb", "/kumo")) {
            assertThrows(IllegalArgumentException.class, () -> IngressAccess.from(Map.of(url, bad, key, "fixture")));
        }
        assertEquals("https://demo.test/", IngressAccess.from(Map.of(url, "https://demo.test", key, "fixture")).address());
    }

    @Test
    void settingsAreAllOrNothing() {
        assertEquals("python-probe", Main.provider("auto", Map.of()));
        assertEquals("codebuddy", Main.provider("auto", Map.of("KUMO_MODEL_ID","fixture",
                "KUMO_MODEL_URL","https://example.invalid", "KUMO_MODEL_KEY","fixture")));
        for (String key : new String[]{"KUMO_MODEL_ID","KUMO_MODEL_URL","KUMO_MODEL_KEY"}) {
            assertThrows(IllegalArgumentException.class, () -> Main.provider("auto", Map.of(key, "fixture")));
        }
    }

    @Test
    void onlyContainerForwardsMayChangeTheLocalPort() {
        assertTrue(Main.validHost(null, "localhost:8080"));
        assertTrue(Main.validHost(null, "127.0.0.1:9999"));
        for (String other : new String[]{"localhost.local:8787","127.0.0.1.example:8787","bad.invalid",
                "127.0.0.1:8080@bad.invalid","[::]","0.0.0.0:1234","localhost:123456"}) {
            assertFalse(Main.validHost(null, other));
        }
        assertFalse(Main.validHost(null,null));
        assertFalse(Main.validHost("127.0.0.1:8787","localhost:8787"));
        assertFalse(Main.validHost("127.0.0.1:8787","127.0.0.1:9000"));
    }
}
