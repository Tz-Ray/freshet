package dev.freshet.node;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Connects nodes that live in the same process. */
final class LocalNetwork {
    private final Map<String, Transport.Receiver> receivers = new ConcurrentHashMap<>();
    private final Metrics metrics;

    LocalNetwork(Metrics metrics) {
        this.metrics = metrics;
    }

    Transport connect(String id) {
        return new Transport() {
            private volatile Receiver own;

            @Override
            public void listen(Receiver receiver) {
                own = receiver;
                receivers.put(id, receiver);
            }

            @Override
            public void send(String to, byte[] payload) {
                Receiver r = receivers.get(to);
                if (r == null) {
                    metrics.dropped();
                } else {
                    metrics.sent();
                    metrics.received();
                    r.receive(id, payload);
                }
            }

            @Override
            public void close() {
                if (own != null) {
                    receivers.remove(id, own);
                }
            }
        };
    }
}
