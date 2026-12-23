package dev.freshet.node;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One outgoing connection per peer, opened when first needed and reopened when it breaks. Each frame is a length and that
 * many bytes; the first frame of a connection names the sender. The only thing that ever comes back is one byte for every
 * piece received. Without it, a connection to a machine that vanished would look healthy for a quarter of an hour.
 *
 * <p>Every connection has threads of its own, and they are platform threads. Virtual ones would share a few carriers with
 * everything else in the process, and whatever blocked those would silence this node.
 *
 * <p>There is no authentication or encryption. The port belongs on a private network.
 */
final class TcpTransport implements Transport {
    private static final Logger LOG = System.getLogger(TcpTransport.class.getName());
    private static final int MAGIC = 0x46525332; // FRS2
    private static final int MAX_FRAME = 256 << 20;
    private static final int PIECE = 1 << 20;
    private static final int QUEUE = 4096;
    private static final int CONNECT_MILLIS = 1000;
    private static final int SILENCE_MILLIS = 5000;
    private static final int GIVE_UP_MILLIS = 60_000;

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
        knownAddresses.values().forEach(TcpTransport::parse);
        addresses.putAll(knownAddresses);
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(port));
    }

    /** Checks the form of {@code host:port}. The name is looked up again for every connection, because it may move. */
    static InetSocketAddress parse(String address) {
        int colon = address.lastIndexOf(':');
        try {
            if (colon > 0) {
                return InetSocketAddress.createUnresolved(address.substring(0, colon), Integer.parseInt(address.substring(colon + 1)));
            }
        } catch (IllegalArgumentException e) {
            // reported below
        }
        throw new IllegalArgumentException("not an address like host:port: " + address);
    }

    int port() {
        return server.getLocalPort();
    }

    private static Thread thread(String name, Runnable work) {
        return Thread.ofPlatform().daemon().name(name).start(work);
    }

    @Override
    public void listen(Receiver r) {
        receiver = r;
        thread(id + "-accept", () -> {
            while (!closed) {
                try {
                    Socket s = server.accept();
                    incoming.add(s);
                    thread(id + "-in", () -> read(s));
                } catch (IOException e) {
                    if (!closed) {
                        LOG.log(Level.WARNING, "{0}: accept failed: {1}", id, e.getMessage());
                        pause(500); // out of file descriptors, most likely; asking again at once would not help
                    }
                }
            }
        });
    }

    /** Returns false if interrupted. */
    private static boolean pause(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void read(Socket socket) {
        try (socket; DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 1 << 16))) {
            socket.setKeepAlive(true);
            socket.setTcpNoDelay(true);
            OutputStream out = socket.getOutputStream();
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
                byte[] payload = new byte[length];
                int at = 0;
                do {
                    int piece = Math.min(PIECE, length - at);
                    in.readFully(payload, at, piece);
                    at += piece;
                    out.write(0);
                } while (at < length);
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
        String before = addresses.get(node);
        if (address.equals(before)) {
            return;
        }
        try {
            parse(address);
        } catch (IllegalArgumentException e) {
            LOG.log(Level.WARNING, "{0}: {1} says it can be reached at \"{2}\", which is no address", id, node, address);
            return;
        }
        addresses.put(node, address);
        Link link = links.get(node);
        if (before != null && link != null) {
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
        /** When the oldest unanswered piece was sent, in nanoseconds, or 0. */
        private volatile long waitingSince;

        Link(String peer) {
            this.peer = peer;
            writer = thread(id + "-to-" + peer, this::run);
        }

        private void run() {
            int backoff = 50;
            long lastSuccess = System.nanoTime();
            while (!closed) {
                String address = addresses.get(peer);
                if (address != null) {
                    boolean connected = false;
                    try (Socket s = new Socket()) {
                        InetSocketAddress place = parse(address);
                        s.connect(new InetSocketAddress(place.getHostString(), place.getPort()), CONNECT_MILLIS);
                        connected = true;
                        s.setTcpNoDelay(true);
                        s.setSoTimeout(SILENCE_MILLIS / 5);
                        waitingSince = 0;
                        socket = s;
                        InputStream answers = s.getInputStream();
                        thread(id + "-from-" + peer, () -> listen(s, answers));
                        backoff = 50;
                        write(s);
                    } catch (IOException e) {
                        LOG.log(Level.DEBUG, "{0}: lost {1} at {2}: {3}", id, peer, address, e.getMessage());
                    } catch (InterruptedException e) {
                        return;
                    }
                    if (connected) {
                        lastSuccess = System.nanoTime();
                    }
                }
                queue.clear(); // Whatever waited out the outage is stale. Everything that matters is asked for again.
                if (System.nanoTime() - lastSuccess > GIVE_UP_MILLIS * 1_000_000L) {
                    links.remove(peer, this); // Workers come and go under ever new names. If this one returns, so will the link.
                    return;
                }
                if (!pause(backoff)) {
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
                if (waitingSince == 0) {
                    waitingSince = System.nanoTime() | 1;
                }
                out.writeInt(payload.length);
                out.write(payload);
            }
        }

        /** Closes the connection once something sent has gone unanswered for too long. That also frees a stuck writer. */
        private void listen(Socket s, InputStream answers) {
            byte[] buffer = new byte[4096];
            try {
                while (true) {
                    try {
                        if (answers.read(buffer) < 0) {
                            break;
                        }
                        waitingSince = 0;
                    } catch (SocketTimeoutException e) {
                        long since = waitingSince;
                        if (since != 0 && System.nanoTime() - since > SILENCE_MILLIS * 1_000_000L) {
                            LOG.log(Level.INFO, "{0}: {1} has stopped answering", id, peer);
                            break;
                        }
                    }
                }
            } catch (IOException e) {
                // closed
            }
            quietly(s);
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
