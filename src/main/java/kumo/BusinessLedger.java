package kumo;

import java.io.IOException;
import java.util.*;
import static kumo.Access.*;

interface BusinessLedger {
    String submit(App app, String key, Request request, Directory directory) throws IOException;
    List<RunBook.View> read(App app, String id) throws IOException;
    List<Map<String,Object>> summaries() throws IOException;
    Map<String,Object> detail(String batch, String id) throws IOException;
    Map<String,Object> cancel(String batch, String id) throws IOException;
    void revoke(Directory directory) throws IOException;
    void shutdown();
}
