package dev.freshet.node;

import dev.freshet.runtime.Env;
import dev.freshet.runtime.Program;
import dev.freshet.runtime.WireReader;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.random.RandomGenerator;

/**
 * Runs one {@link Program} for real: a single thread for its logic, a clock, and a transport.
 *
 * <p>An unexpected exception ends the node. Its memory may be half changed, and a restart from durable state is something
 * the protocol handles, while carrying on is not.
 */
final class NodeHost<P extends Program> implements Env {
    private static final Logger LOG = System.getLogger(NodeHost.class.getName());

    private final String id;
    private final Transport transport;
    private final Runnable onFailure;
    private final RandomGenerator random = RandomGenerator.of("L64X128MixRandom");
    private final ScheduledThreadPoolExecutor loop;
    private final ExecutorService helper;
    private P program;
    private volatile Thread thread;
    private volatile boolean stopped;

    NodeHost(String id, Transport transport, Runnable onFailure) {
        this.id = id;
        this.transport = transport;
        this.onFailure = onFailure;
        loop = new ScheduledThreadPoolExecutor(1, r -> thread = new Thread(r, id));
        // Platform threads: this is computation, and virtual ones would hold shared carriers for as long as it runs.
        helper = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, id + "-helper");
            t.setDaemon(true);
            return t;
        });
        loop.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        loop.setRemoveOnCancelPolicy(true);
    }

    /** Builds the program on the node's own thread and starts listening. If that fails, nothing is left running. */
    void start(Function<Env, P> factory) {
        try {
            CompletableFuture.runAsync(() -> program = factory.apply(this), loop).join();
        } catch (CompletionException e) {
            stop();
            throw e.getCause() instanceof RuntimeException cause ? cause : e;
        }
        transport.listen(this::receive);
    }

    private void receive(String from, byte[] payload) {
        post(() -> {
            try {
                program.onMessage(from, payload);
            } catch (WireReader.MalformedException e) {
                LOG.log(Level.WARNING, "{0}: ignored a malformed message from {1}: {2}", id, from, e.getMessage());
            }
        }, 0);
    }

    private void post(Runnable task, long delayMillis) {
        try {
            loop.schedule(() -> {
                if (stopped) {
                    return;
                }
                try {
                    task.run();
                } catch (Throwable t) {
                    fail(t);
                }
            }, delayMillis, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            // The node has stopped. Whatever this was, it no longer matters.
        }
    }

    private void fail(Throwable t) {
        if (!stopped) {
            LOG.log(Level.ERROR, id + " failed and stops", t);
            stop();
            onFailure.run();
        }
    }

    /** Asks the program something on its own thread. */
    <T> CompletableFuture<T> ask(java.util.function.BiConsumer<P, CompletableFuture<T>> question) {
        CompletableFuture<T> answer = new CompletableFuture<>();
        if (stopped) {
            answer.completeExceptionally(new IllegalStateException(id + " has stopped"));
        } else {
            post(() -> question.accept(program, answer), 0);
        }
        return answer;
    }

    boolean isStopped() {
        return stopped;
    }

    /** Stops at once, as a crash would. */
    synchronized void stop() {
        if (stopped) {
            return;
        }
        stopped = true;
        loop.shutdownNow();
        helper.shutdownNow();
        transport.close();
        if (thread != Thread.currentThread()) {
            try {
                // Whoever starts the node's next life must not overlap with this one on the same files.
                loop.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (program != null) {
            program.close();
        }
    }

    @Override
    public long now() {
        return System.nanoTime() / 1_000_000;
    }

    @Override
    public void send(String to, byte[] payload) {
        transport.send(to, payload);
    }

    @Override
    public void schedule(long delayMillis, Runnable task) {
        post(task, delayMillis);
    }

    @Override
    public RandomGenerator random() {
        return random;
    }

    @Override
    public <T> void offload(Supplier<T> work, Consumer<T> done) {
        try {
            helper.execute(() -> {
                try {
                    T result = work.get();
                    post(() -> done.accept(result), 0);
                } catch (Throwable t) {
                    // Without its result the node would wait for ever, and look healthy while it does.
                    fail(t);
                }
            });
        } catch (RejectedExecutionException e) {
            // The node has stopped.
        }
    }

    @Override
    public void learnAddress(String node, String address) {
        transport.learnAddress(node, address);
    }
}
