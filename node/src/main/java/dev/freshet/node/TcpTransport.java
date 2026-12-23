package dev.freshet.node;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One outgoing connection per peer, opened when first needed and reopened when it breaks. Each frame is a length and that
 * many bytes; the first frame of a connection names the sender.
 *
 * <p>There is no authentication or encryption. The port belongs on a private network.
 */
final class TcpTransport implements Transport {
    private static final Logger LOG = System.getLogger(TcpTransport.class.getName());
    private static final int MAGIC = 0x46525348; // FRSH
    private static final int MAX_FRAME = 256 << 20;
    private static final int QUEUE = 4096;
    private static final int CONNECT_MILLIS = 1000;

    private final String id;
    private final ServerSocket server;
    private final Metrics metrics;
    private final Map<String, String> addresses = new ConcurrentHashMap<>();
    private final Map<String, Link> links = new ConcurrentHashMap<>();
    private final Set<Socket> incoming = ConcurrentHashMap.newKeySet();
    private volatile Receiver receiver;
    private volatile boolean closed;

    TcpTransport(String id, int port, Map<String, String> knownAddresses, Metrics metrics) throws IOException {
        this.id = id;
        this.metrics = metrics;
        addresses.putAll(knownAddresses);
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(port));
    }

    int port() {
        return server.getLocalPort();
    }

    @Override
    public void listen(Receiver r) {
        receiver = r;
        Thread.ofVirtual().name(id + "-accept").start(() -> {
            while (!closed) {
                try {
                    Socket s = server.accept();
                    incoming.add(s);
                    Thread.ofVirtual().name(id + "-in").start(() -> read(s));
                } catch (IOException e) {
                    if (!closed) {
                        LOG.log(Level.WARNING, "{0}: accept failed: {1}", id, e.getMessage());
                    }
                }
            }
        });
    }

    private void read(Socket socket) {
        try (socket; DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 1 << 16))) {
            if (in.readInt() != MAGIC) {
                return;
            }
            String from = in.readUTF();
            while (!closed) {
                int length = in.readInt();
                if (length < 0 || length > MAX_FRAME) {
                    LOG.log(Level.WARNING, "{0}: {1} announced a frame of {2} bytes; closing", id, from, length);
                    return;
                }
                byte[] payload = in.readNBytes(length);
                if (payload.length < length) {
                    return;
                }
                metrics.received();
                receiver.receive(from, payload);
            }
        } catch (IOException e) {
            // The peer went away. It will connect again if it is alive.
        } finally {
            incoming.remove(socket);
        }
    }

    @Override
    public void send(String to, byte[] payload) {
        if (closed || to.isEmpty()) {
            return;
        }
        if (to.equals(id)) {
            receiver.receive(id, payload);
            return;
        }
        if (links.computeIfAbsent(to, Link::new).queue.offer(payload)) {
            metrics.sent();
        } else {
            metrics.dropped();
        }
    }

    @Override
    public void learnAddress(String node, String address) {
        String before = addresses.put(node, address);
        Link link = links.get(node);
        if (before != null && !before.equals(address) && link != null) {
            link.disconnect();
        }
    }

    @Override
    public void close() {
        closed = true;
        try {
            server.close();
        } catch (IOException e) {
            LOG.log(Level.DEBUG, "closing", e);
        }
        incoming.forEach(TcpTransport::quietly);
        links.values().forEach(Link::close);
    }

    private static void quietly(Socket s) {
        try {
            s.close();
        } catch (IOException e) {
            LOG.log(Level.DEBUG, "closing", e);
        }
    }

    private final class Link {
        final BlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(QUEUE);
        private final String peer;
        private final Thread writer;
        private volatile Socket socket;

        Link(String peer) {
            this.peer = peer;
            writer = Thread.ofVirtual().name(id + "-to-" + peer).start(this::run);
        }

        private void run() {
            int backoff = 50;
            while (!closed) {
                String address = addresses.get(peer);
                if (address != null) {
                    try (Socket s = new Socket()) {
                        int colon = address.lastIndexOf(':');
                        s.connect(new InetSocketAddress(address.substring(0, colon), Integer.parseInt(address.substring(colon + 1))), CONNECT_MILLIS);
                        s.setTcpNoDelay(true);
                        socket = s;
                        backoff = 50;
                        write(s);
                    } catch (IOException e) {
                        LOG.log(Level.DEBUG, "{0}: lost {1} at {2}: {3}", id, peer, address, e.getMessage());
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                queue.clear(); // Whatever waited out the outage is stale. Everything that matters is asked for again.
                try {
                    Thread.sleep(backoff);
                } catch (InterruptedException e) {
                    return;
                }
                backoff = Math.min(backoff * 2, 1000);
            }
        }

        private void write(Socket s) throws IOException, InterruptedException {
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 1 << 16));
            out.writeInt(MAGIC);
            out.writeUTF(id);
            while (!closed) {
                byte[] payload = queue.poll();
                if (payload == null) {
                    out.flush();
                    payload = queue.take();
                }
                out.writeInt(payload.length);
                out.write(payload);
            }
        }

        void disconnect() {
            Socket s = socket;
            if (s != null) {
                quietly(s);
            }
        }

        void close() {
            writer.interrupt();
            disconnect();
        }
    }
}
