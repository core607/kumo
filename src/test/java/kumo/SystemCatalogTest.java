package kumo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static java.nio.charset.StandardCharsets.UTF_8;
import static kumo.Access.*;
import static org.junit.jupiter.api.Assertions.*;

class SystemCatalogTest {
    @TempDir Path data;
    private final HttpServer server;
    private final String origin;
    private final AtomicInteger directories = new AtomicInteger();
    private final AtomicBoolean forwarded = new AtomicBoolean();
    private volatile String uri, detail = """
            {"projectId":"p","requirementId":"R1","nodes":["review","write","other"],"title":"预订","content":"确认库存"}
            """;
    private final List<App> legacy = List.of(
            new App("sample", "", true, 2, List.of(new Route("shopdemo", "design", "designer", "analysis", false)), null),
            new App("docs", "KUMO_CLIENT_DOCS", true, 2, List.of(new Route("old", "draft", "author", null, true)), null));
    private SystemCatalog catalog;
    private String id, authorization;
    private final Map<String,String> mock = Map.of("KUMO_MOCK","1");

    SystemCatalogTest() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        origin = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/", exchange -> {
            try (exchange) {
                if (exchange.getRequestHeaders().containsKey("Authorization")) forwarded.set(true);
                uri = exchange.getRequestURI().toString();
                if (uri.equals("/redirect")) {
                    exchange.getResponseHeaders().set("Location", origin + "/projects");
                    exchange.sendResponseHeaders(302, -1);
                    return;
                }
                String body = detail;
                if (uri.equals("/projects")) {
                    directories.incrementAndGet();
                    body = """
                            {"projects":[
                              {"projectId":"p","projectName":"商城","nodes":[{"id":"review","name":"审核"},{"id":"write","name":"编写"}]},
                              {"projectId":"q","projectName":"客服","nodes":[{"id":"review","name":"复查"}]}
                            ]}
                            """;
                }
                var bytes = body.getBytes(UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
    }

    @BeforeEach void start() throws Exception {
        server.start();
        restart();
    }
    @AfterEach void stop() { server.stop(0); }
    private void restart() throws Exception {
        catalog = new SystemCatalog(data, new CredentialStore(data, Map.of()), mock);
    }

    private JsonNode call(String path, JsonNode payload) throws Exception {
        return JSON.valueToTree(catalog.handle(path, payload, legacy, 5, (agent, env) -> {
            if (!agent.equals("writer") || !env.equals("pool")) throw new Registry.Conflict("未授权");
        }));
    }

    private ObjectNode system(String url) {
        return JSON.createObjectNode().put("action","save").put("id","").put("version",0).put("enabled",true)
                .put("code","sales").put("name","订单").put("description","售后")
                .put("directoryUrl",origin + "/projects").put("detailUrl",url);
    }

    private void create(String url) throws Exception {
        var result = call("/systems", system(url));
        id = result.path("system").path("id").asText();
        authorization = "Bearer " + result.path("apiKey").asText();
        assertFalse(id.isBlank());
        assertNotEquals("sales", id);
        assertNotNull(catalog.authorize(authorization));
    }

    private ObjectNode action(String action, int version) {
        return JSON.createObjectNode().put("id",id).put("version",version).put("action",action);
    }

    private ObjectNode binding(String project, String node, int version) {
        return JSON.createObjectNode().put("appId",id).put("projectId",project).put("node",node)
                .put("version",version).put("action","create").put("agentId","writer").put("environmentId","pool");
    }

    private JsonNode directory(String app) throws Exception {
        return call("/systems/directory", JSON.createObjectNode().put("appId", app));
    }

    @Test void generatedKeyIsReturnedOnceAndRotationRevocationAndEditsAreDurable() throws Exception {
        create("");
        assertThrows(Registry.Conflict.class, () -> call("/systems", system("").put("code", "SAMPLE")));
        assertThrows(Registry.Conflict.class, () -> call("/systems", system("").put("code", "SALES")));
        String credential = authorization.substring(7);
        assertFalse(Files.readString(data.resolve("systems.json")).contains(credential));
        var list = call("/systems", null);
        assertFalse(list.toString().contains(credential));
        assertFalse(list.toString().contains("KUMO_CLIENT"));
        assertFalse(list.toString().contains("apiKey"));
        restart();
        var original = catalog.authorize(authorization);
        String first = SystemCatalog.generation(original);
        var edited = call("/systems", system("").put("name","售后").put("id",id).put("version",1));
        assertFalse(edited.has("apiKey"));
        assertEquals("售后", catalog.names().get(id));
        assertEquals(first, SystemCatalog.generation(catalog.authorize(authorization)));
        assertThrows(Registry.Conflict.class, () -> call("/systems", action("rotate",1)));
        String replacement = "Bearer " + call("/systems", action("rotate",2)).path("apiKey").asText();
        assertNull(catalog.authorize(authorization));
        assertNotEquals(first, SystemCatalog.generation(catalog.authorize(replacement)));
        call("/systems", action("disable",3));
        assertNull(catalog.authorize(replacement));
        call("/systems", action("enable",4));
        assertNotNull(catalog.authorize(replacement));
        call("/systems", action("revoke",5));
        restart();
        assertNull(catalog.authorize(replacement));
        assertFalse(catalog.applications().getFirst().enabled());
    }

    @Test void readOnlyViewsIncludeNativeAndLegacyBindingsWithoutGrantingExternalCredentials() throws Exception {
        create(origin + "/details");
        var bindings = call("/bindings",null);
        assertFalse(bindings.toString().contains("directoryUrl"));
        assertFalse(bindings.toString().contains("KUMO_CLIENT"));
        assertEquals(3, bindings.path("systems").size());
        assertEquals(5, bindings.at("/systems/0/version").intValue());
        assertEquals("default", bindings.at("/bindings/0/environmentId").textValue());
        assertEquals(1, directory("sample").path("projects").size());
        assertEquals("draft", directory("docs").at("/projects/0/nodes/0/id").asText());
        assertTrue(catalog.applications().stream().noneMatch(a -> a.id().equals("sample")));
        assertEquals(0, directories.get());
    }

    @Test void aSingleDirectoryReadPinsNamesAndGuardsDuplicateProjectsAndEnvironmentSelection() throws Exception {
        create(origin + "/details");
        var projects = directory(id);
        assertEquals("审核", projects.at("/projects/0/nodes/0/name").asText());
        call("/bindings",binding("p","review",1));
        assertThrows(Registry.Conflict.class, () -> call("/bindings",binding("p","review",2)));
        assertThrows(Registry.Conflict.class, () -> call("/bindings",binding("q","write",2)));
        assertThrows(Registry.Conflict.class, () -> call("/bindings",binding("q","review",2).put("environmentId","unavailable")));
        call("/bindings",binding("q","review",2));
        call("/bindings",binding("p","review",3).put("action","edit"));
        assertEquals(1, directories.get());
        restart();
        assertEquals("客服",catalog.binding(id,"q","review").projectName());
        assertEquals("审核",catalog.binding(id,"p","review").nodeName());
        assertEquals("pool",catalog.authorize(authorization).routes().getFirst().environmentId());
        call("/bindings",binding("q","review",4).put("action","delete"));
        assertNull(catalog.binding(id,"q","review"));
        assertNotNull(catalog.binding(id,"p","review"));
        assertFalse(forwarded.get());
    }

    @Test void nodeSelectionCannotOverrideUpstreamStateOrExposeOtherNodes() throws Exception {
        create(origin + "/records");
        directory(id);
        call("/bindings",binding("p","review",1));
        call("/bindings",binding("p","write",2));
        App app = catalog.authorize(authorization);
        detail = detail.replace("[\"review\",\"write\",\"other\"]", "[\"review\"]");
        var conflict = assertThrows(Denied.class, () ->
                catalog.resolve(app, new Request("p","R1","write","",false,null,null)));
        assertEquals(409, conflict.status);
        assertEquals("指定节点「编写」不在当前业务的可执行节点中。", conflict.getMessage());
        var forbidden = assertThrows(Denied.class, () ->
                catalog.resolve(app, new Request("p","R1","other","",false,null,null)));
        assertEquals(403, forbidden.status);
        assertEquals("review", catalog.resolve(app, new Request("p","R1",null,"",false,null,null)).getFirst().node());
    }

    @Test void detailRespectsTheAuthorizedSubjectAndChoosesOnlyGrantedTargets() throws Exception {
        create(origin + "/records/{projectId}/entry");
        directory(id);
        call("/bindings",binding("p","review",1));
        call("/bindings",binding("p","write",2));
        App app = catalog.authorize(authorization);
        var request = new Request("p","R1",null,"",false,null,null);
        var targets = catalog.resolve(app,request);
        assertEquals("/records/p/entry?requirementId=R1",uri);
        assertEquals(List.of("review","write"), targets.stream().map(Target::node).toList());
        assertEquals("确认库存",targets.getFirst().material());
        assertEquals("",targets.getFirst().revision());
        assertEquals(1,catalog.resolve(app,new Request("p","R1","write","",false,null,null)).size());
        assertThrows(Denied.class, () -> catalog.resolve(app,new Request("p","R1","other","",false,null,null)));
        assertThrows(Denied.class, () -> catalog.resolve(app,new Request("q","R1",null,"",false,null,null)));
        var preview = call("/systems/test",JSON.createObjectNode().put("kind","detail").put("url",origin + "/records")
                .put("projectId","p").put("requirementId","R1"));
        assertEquals("/records?projectId=p&requirementId=R1",uri);
        assertFalse(preview.toString().contains("确认库存"));
        assertFalse(forwarded.get());
        detail = detail.replace("确认库存","A7").replace("content","artifactId");
        assertEquals("A7",catalog.resolve(app,request).getFirst().artifactId());
        assertThrows(Denied.class, () -> catalog.resolve(app,new Request("p","R1",null,"",false,null,"A8")));
        detail = detail.replace("\"p\"","\"q\"");
        assertThrows(Denied.class, () -> catalog.resolve(app,request));
    }

    @Test void withoutDetailAnExplicitNodeIsRequiredAndLateAuthorizationCannotCrossAReconfiguration() throws Exception {
        create("");
        directory(id);
        call("/bindings",binding("p","review",1));
        App app = catalog.authorize(authorization);
        assertThrows(Denied.class, () -> catalog.resolve(app,new Request("p","R1",null,"",false,null,null)));
        var request = new Request("p","R1","review","",false,null,null);
        assertEquals("R1",catalog.resolve(app,request).getFirst().title());
        call("/systems",action("revoke",2));
        assertThrows(Denied.class, () -> catalog.resolve(app,request));
    }

    @Test void onlyExplicitHttpOriginsAreAllowedAndRedirectsAreNotFollowed() {
        assertThrows(Denied.class, () -> new BusinessDirectory(Map.of()).validate(origin + "/projects",""));
        var business = new BusinessDirectory(Map.of("KUMO_SYSTEM_HTTP_ORIGINS",origin));
        assertEquals(2,business.projects(origin + "/projects").size());
        assertThrows(Denied.class, () -> business.projects(origin + "/redirect"));
        assertThrows(Denied.class, () -> business.validate("https://name@service.invalid/projects",""));
        assertThrows(Denied.class, () -> business.validate("","https://{projectId}.example.org/detail"));
        assertThrows(Denied.class, () -> business.validate("","https://api.example.org/../{projectId}"));
        assertEquals(1,directories.get());
    }
}
