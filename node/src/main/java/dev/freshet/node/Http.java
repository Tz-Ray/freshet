package dev.freshet.node;

import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Sets up the JDK's small HTTP server so that slow or broken clients cannot take the node with them. */
final class Http {
    private static final int THREADS = 32;

    static {
        limit("sun.net.httpserver.maxReqTime", 10); // seconds to send a request
        limit("sun.net.httpserver.maxRspTime", 300); // seconds to work out and take the answer
    }

    private Http() {}

    private static void limit(String property, int seconds) {
        if (System.getProperty(property) == null) {
            System.setProperty(property, Integer.toString(seconds));
        }
    }

    static HttpServer serve(InetSocketAddress place, HttpHandler handler) throws IOException {
        // Platform threads. The server reads requests while holding a monitor, which on Java 21 would tie up the carrier of
        // a virtual thread, and two clients that stall would be enough to stop everything that runs on virtual threads.
        ThreadPoolExecutor threads = new ThreadPoolExecutor(THREADS, THREADS, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                r -> Thread.ofPlatform().daemon().name("http").unstarted(r));
        threads.allowCoreThreadTimeOut(true);
        HttpServer server = HttpServer.create(place, 0);
        server.setExecutor(threads);
        server.createContext("/", handler);
        server.start();
        return server;
    }
}
