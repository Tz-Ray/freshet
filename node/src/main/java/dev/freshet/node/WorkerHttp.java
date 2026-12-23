package dev.freshet.node;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.freshet.engine.Worker;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/** What a worker serves: its metrics and its health. */
final class WorkerHttp {
    private WorkerHttp() {}

    static HttpServer start(int port, Metrics metrics, NodeHost<Worker> host) throws IOException {
        return Http.serve(new InetSocketAddress(port), x -> {
            switch (x.getRequestURI().getPath()) {
                case "/metrics" -> reply(x, 200, metrics.scrape());
                case "/healthz" -> reply(x, planned(host) == null ? 503 : 200, "");
                case "/readyz" -> reply(x, Boolean.TRUE.equals(planned(host)) ? 200 : 503, "");
                default -> reply(x, 404, "");
            }
        });
    }

    /** Whether the worker has a plan, or null if its thread does not answer. */
    private static Boolean planned(NodeHost<Worker> host) {
        try {
            return host.<Boolean>ask((w, answer) -> answer.complete(w.hasPlan())).get(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private static void reply(HttpExchange x, int status, String text) throws IOException {
        try (x) {
            byte[] body = text.getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().set("Content-Type", "text/plain; version=0.0.4; charset=utf-8");
            x.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
            x.getResponseBody().write(body);
        }
    }
}
