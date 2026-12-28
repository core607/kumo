package kumo;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** One process per attempt. The operator owns the launch configuration. */
final class ProcessTransport implements Execution.Transport {
    private static final int LINE_LIMIT = 1 << 20;
    private final List<String> command;
    private final Duration timeout;
    private final Path directory;
    private final Map<String, String> environment;

    ProcessTransport(List<String> command, Duration timeout) {
        this(command, timeout, null, null);
    }

    ProcessTransport(List<String> command, Duration timeout, Path directory, Map<String, String> environment) {
        this.command = List.copyOf(command);
        this.timeout = timeout;
        this.directory = directory;
        this.environment = environment == null ? null : Map.copyOf(environment);
    }

    static void removeServerCredentials(ProcessBuilder builder) {
        builder.environment().keySet().removeIf(key -> {
            String name = key.toUpperCase(java.util.Locale.ROOT);
            return name.equals("KUMO_ADMIN_PASSWORD") || name.equals("KUMO_CREDENTIAL_KEY")
                    || name.startsWith("KUMO_MYSQL_") || name.startsWith("KUMO_JDBC_")
                    || name.startsWith("KUMO_MODEL_") || name.startsWith("KUMO_MCP_")
                    || name.equals("KUMO_ACCESS_PASSWORD") || name.startsWith("KUMO_CLIENT_")
                    || name.startsWith("KUMO_ORIGIN_") || name.startsWith("KUMO_UPSTREAM_");
        });
    }

    @Override
    public long send(Attempt input, Attempt.Events events) throws IOException, InterruptedException {
        return send(input, events, input.encode());
    }

    long send(Attempt input, Attempt.Events events, byte[] payload) throws IOException, InterruptedException {
        if (payload.length >= LINE_LIMIT) throw new IOException("Attempt exceeds transport limit");
        var builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
        if (directory != null) builder.directory(directory.toFile());
        if (environment != null) {
            builder.environment().clear();
            builder.environment().putAll(environment);
        }
        else removeServerCredentials(builder);
        if (Thread.interrupted()) throw new InterruptedException();
        long budget = input.timeoutSeconds() > 0
                ? Math.min(timeout.toNanos(), TimeUnit.SECONDS.toNanos(input.timeoutSeconds())) : timeout.toNanos();
        long deadline = System.nanoTime() + budget;
        Process child;
        try { child = builder.start(); }
        catch (IOException failed) { throw new Execution.Unavailable(); }
        var descendants = new HashSet<ProcessHandle>();
        var write = new FutureTask<Void>(() -> {
            try (var out = child.getOutputStream()) {
                out.write(payload);
                out.write('\n');
            }
            return null;
        });
        var read = new FutureTask<Void>(() -> {
            consume(child, events);
            return null;
        });
        try {
            events.started(child.pid());
            if (Thread.interrupted()) throw new InterruptedException();
            Thread.ofPlatform().daemon().start(read);
            Thread.ofPlatform().daemon().start(write);
            while (child.isAlive()) {
                child.descendants().forEach(descendants::add);
                if (write.isDone()) write.get();
                if (read.isDone()) read.get();
                long left = deadline - System.nanoTime();
                if (left <= 0) throw new TimeoutException();
                child.waitFor(Math.min(left, TimeUnit.MILLISECONDS.toNanos(50)), TimeUnit.NANOSECONDS);
            }
            write.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            read.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            if (deadline - System.nanoTime() <= 0) throw new Execution.Deadline();
            if (child.exitValue() != 0) throw new IOException("Worker exited unsuccessfully");
            return child.pid();
        } catch (ExecutionException failure) {
            // Parsing failures can contain excerpts from the worker's output.
            throw new IOException("Worker stream failed");
        } catch (TimeoutException timeout) {
            throw new Execution.Deadline();
        } finally {
            write.cancel(true);
            read.cancel(true);
            try { stop(child.toHandle(), descendants); }
            catch (RuntimeException unconfirmed) { throw new Execution.CleanupPending(); }
        }
    }

    private static void consume(Process child, Attempt.Events events) throws IOException {
        try (var in = new BufferedInputStream(child.getInputStream())) {
            var line = new ByteArrayOutputStream();
            int total = 0;
            for (int b; (b = in.read()) != -1;) {
                if (++total > 4 * LINE_LIMIT) throw new IOException("Output limit exceeded");
                if (b == '\n') {
                    byte[] bytes = line.toByteArray();
                    // Strip only the optional CR in a Windows line ending.
                    if (bytes.length > 0 && bytes[bytes.length - 1] == '\r') {
                        bytes = Arrays.copyOf(bytes, bytes.length - 1);
                    }
                    events.accept(bytes);
                    line.reset();
                } else {
                    if (line.size() == LINE_LIMIT) throw new IOException("Event too large");
                    line.write(b);
                }
            }
            if (line.size() != 0) throw new IOException("Unterminated event");
        }
    }

    private static void stop(ProcessHandle root, Set<ProcessHandle> children) throws Execution.CleanupPending {
        if (root.isAlive()) {
            root.descendants().forEach(children::add);
            root.destroy();
            // Give the worker a chance to disconnect the SDK before escalating.
            await(root.onExit(), 300);
            if (root.isAlive()) {
                root.descendants().forEach(children::add);
                children.add(root);
            }
        }
        children.removeIf(handle -> !handle.isAlive());
        if (children.isEmpty()) return;
        children.forEach(ProcessHandle::destroyForcibly);
        await(CompletableFuture.allOf(children.stream().map(ProcessHandle::onExit)
                .toArray(CompletableFuture[]::new)), 1500);
        if (children.stream().anyMatch(ProcessHandle::isAlive)) throw new Execution.CleanupPending();
    }

    private static void await(CompletableFuture<?> exit, long millis) {
        try {
            exit.get(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException again) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException ignored) {
            // Reaping is bounded separately from the attempt deadline.
        }
    }
}
