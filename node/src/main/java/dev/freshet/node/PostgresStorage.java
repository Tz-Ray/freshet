package dev.freshet.node;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.freshet.engine.Checkpoint;
import dev.freshet.engine.RunStore;
import dev.freshet.engine.Scenario;
import dev.freshet.runtime.Env;
import java.io.IOException;
import java.io.InputStream;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.nio.charset.StandardCharsets;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import org.postgresql.PGConnection;

/** Checkpoints and results in PostgreSQL. */
final class PostgresStorage implements Storage {
    private static final Logger LOG = System.getLogger(PostgresStorage.class.getName());
    private static final int CONNECTIONS = Scenario.SAVED_AT_ONCE;
    /** Any constant will do; it only has to be the same on every node. */
    private static final long SCHEMA_LOCK = 0x6672657368657401L;

    /**
     * A node can freeze or vanish in the middle of a transaction, and the partition's next owner then waits for its locks.
     * So the server ends such a session on its own, before anyone gives up waiting for it.
     */
    private static final String SESSION = "set idle_in_transaction_session_timeout = '8s'; set lock_timeout = '15s'; set statement_timeout = '20s'; "
            + "set tcp_keepalives_idle = 10; set tcp_keepalives_interval = 5; set tcp_keepalives_count = 3";

    private final HikariDataSource pool;
    private final ExecutorService threads = Executors.newFixedThreadPool(CONNECTIONS, r -> {
        Thread t = new Thread(r, "storage");
        t.setDaemon(true);
        return t;
    });

    PostgresStorage(String url, String user, String password) {
        HikariConfig c = new HikariConfig();
        c.setJdbcUrl(url);
        c.setUsername(user);
        c.setPassword(password);
        c.setMaximumPoolSize(CONNECTIONS);
        c.setConnectionTimeout(5_000);
        c.setInitializationFailTimeout(60_000); // the database may still be starting
        c.setConnectionInitSql(SESSION);
        c.addDataSourceProperty("socketTimeout", "30");
        pool = new HikariDataSource(c);
        createSchema();
    }

    private void createSchema() {
        try (InputStream in = PostgresStorage.class.getResourceAsStream("/schema.sql"); Connection db = pool.getConnection()) {
            db.setAutoCommit(false);
            try (Statement s = db.createStatement()) {
                // Nodes start together, and "create if not exists" is not safe against itself.
                s.execute("select pg_advisory_xact_lock(" + SCHEMA_LOCK + ")");
                s.execute(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
            db.commit();
        } catch (SQLException | IOException e) {
            throw new IllegalStateException("cannot create the database schema", e);
        }
    }

    @Override
    public void close() {
        threads.shutdownNow();
        pool.close();
    }

    @Override
    public RunStore forNode(Env env) {
        return new RunStore() {
            @Override
            public void latest(String run, int partition, Consumer<Loaded> done) {
                threads.execute(() -> {
                    Loaded answer;
                    try {
                        answer = new Loaded(find(run, partition));
                    } catch (SQLException | RuntimeException e) {
                        LOG.log(Level.WARNING, "loading {0}/{1} failed: {2}", run, partition, e.getMessage());
                        answer = new Loaded(null);
                    }
                    Loaded result = answer;
                    env.schedule(0, () -> done.accept(result));
                });
            }

            @Override
            public void save(Checkpoint c, Consumer<Saved> done) {
                threads.execute(() -> {
                    Saved answer;
                    try {
                        answer = put(c);
                    } catch (SQLException | RuntimeException e) {
                        LOG.log(Level.WARNING, "saving {0}/{1} failed: {2}", c.run(), c.partition(), e.getMessage());
                        answer = Saved.FAILED;
                    }
                    Saved result = answer;
                    env.schedule(0, () -> done.accept(result));
                });
            }
        };
    }

    /** For tests that need a session set up like a node's. */
    Connection connect() throws SQLException {
        return pool.getConnection();
    }

    Optional<Checkpoint> find(String run, int partition) throws SQLException {
        String sql = "select step, state, carry_from, carry from checkpoint where run = ? and partition = ? and state is not null order by step desc limit 1";
        try (Connection db = pool.getConnection(); PreparedStatement s = db.prepareStatement(sql)) {
            s.setString(1, run);
            s.setInt(2, partition);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next()) {
                    return Optional.empty();
                }
                return Optional.of(new Checkpoint(run, partition, r.getInt(1), r.getBytes(2), r.getInt(3), doubles(r.getArray(4)), List.of(), List.of()));
            }
        }
    }

    RunStore.Saved put(Checkpoint c) throws SQLException {
        try (Connection db = pool.getConnection()) {
            db.setAutoCommit(false);
            try {
                RunStore.Saved result = put(db, c);
                db.commit();
                return result;
            } catch (SQLException e) {
                db.rollback();
                throw e;
            }
        }
    }

    private static RunStore.Saved put(Connection db, Checkpoint c) throws SQLException {
        byte[] digest = c.digest();
        String insert = "insert into checkpoint (run, partition, step, digest, state, carry_from, carry) values (?, ?, ?, ?, ?, ?, ?) on conflict do nothing";
        try (PreparedStatement s = db.prepareStatement(insert)) {
            s.setString(1, c.run());
            s.setInt(2, c.partition());
            s.setInt(3, c.step());
            s.setBytes(4, digest);
            s.setBytes(5, c.state());
            s.setInt(6, c.carryFrom());
            s.setArray(7, array(db, c.carry()));
            if (s.executeUpdate() == 0) {
                return matches(db, c, digest) ? RunStore.Saved.OK : RunStore.Saved.DIVERGED;
            }
        }
        try (PreparedStatement s = db.prepareStatement("insert into gauge_flow (run, reach, first_step, flows) values (?, ?, ?, ?)")) {
            for (Checkpoint.Gauge g : c.gauges()) {
                s.setString(1, c.run());
                s.setInt(2, g.reach());
                s.setInt(3, g.firstStep());
                s.setArray(4, array(db, g.flows()));
                s.addBatch();
            }
            s.executeBatch();
        }
        String summary = "insert into reach_summary (run, reach, peak_flow, peak_step, flow_sum, fingerprint) values (?, ?, ?, ?, ?, ?)";
        try (PreparedStatement s = db.prepareStatement(summary)) {
            for (Checkpoint.Summary r : c.summaries()) {
                s.setString(1, c.run());
                s.setInt(2, r.reach());
                s.setDouble(3, r.peakFlow());
                s.setInt(4, r.peakStep());
                s.setDouble(5, r.flowSum());
                s.setLong(6, r.fingerprint());
                s.addBatch();
            }
            s.executeBatch();
        }
        // Only the newest state is ever loaded. The digests stay, to recognise a node that computes something else.
        String prune = "update checkpoint set state = null, carry = null where run = ? and partition = ? and step < ? and state is not null";
        try (PreparedStatement s = db.prepareStatement(prune)) {
            s.setString(1, c.run());
            s.setInt(2, c.partition());
            s.setInt(3, c.step());
            s.executeUpdate();
        }
        return RunStore.Saved.OK;
    }

    private static boolean matches(Connection db, Checkpoint c, byte[] digest) throws SQLException {
        try (PreparedStatement s = db.prepareStatement("select digest from checkpoint where run = ? and partition = ? and step = ?")) {
            s.setString(1, c.run());
            s.setInt(2, c.partition());
            s.setInt(3, c.step());
            try (ResultSet r = s.executeQuery()) {
                return r.next() && Arrays.equals(digest, r.getBytes(1));
            }
        }
    }

    private static Array array(Connection db, double[] values) throws SQLException {
        return db.unwrap(PGConnection.class).createArrayOf("float8", values);
    }

    private static double[] doubles(Array array) throws SQLException {
        Double[] boxed = (Double[]) array.getArray();
        double[] out = new double[boxed.length];
        for (int i = 0; i < out.length; i++) {
            out[i] = boxed[i];
        }
        return out;
    }

    private interface Fill {
        void set(PreparedStatement s) throws SQLException;
    }

    private interface Row {
        void read(ResultSet r) throws SQLException;
    }

    private void query(String sql, Fill fill, Row row) {
        try (Connection db = pool.getConnection(); PreparedStatement s = db.prepareStatement(sql)) {
            fill.set(s);
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    row.read(r);
                }
            }
        } catch (SQLException e) {
            throw new Unavailable(e);
        }
    }

    @Override
    public Map<Integer, Integer> savedSteps(String run) {
        Map<Integer, Integer> out = new TreeMap<>();
        query("select partition, max(step) from checkpoint where run = ? group by partition", s -> s.setString(1, run),
                r -> out.put(r.getInt(1), r.getInt(2)));
        return out;
    }

    @Override
    public double[] series(String run, int reach) {
        List<double[]> chunks = new ArrayList<>();
        query("select flows from gauge_flow where run = ? and reach = ? order by first_step", s -> {
            s.setString(1, run);
            s.setInt(2, reach);
        }, r -> chunks.add(doubles(r.getArray(1))));
        return chunks.stream().flatMapToDouble(Arrays::stream).toArray();
    }

    @Override
    public Map<Integer, double[]> frames(String run, int from, int to, int stride) {
        int count = (to - from + stride - 1) / stride;
        Map<Integer, double[]> out = new TreeMap<>();
        if (count == 0) {
            return out; // inside a chunk, the division below would round to one frame
        }
        // Picks the wanted elements by position instead of unnesting them all. The inner select unpacks each array once.
        String sql = """
                select g.reach, k as frame, a.flows[? + k * ? - g.first_step + 1]
                from gauge_flow g
                cross join lateral (select g.flows || '{}'::float8[] as flows offset 0) a
                cross join lateral generate_series(
                    greatest(0, (g.first_step - ? + ? - 1) / ?),
                    (least(g.first_step + cardinality(a.flows), ?) - 1 - ?) / ?) as k
                where g.run = ? and g.first_step < ? and g.first_step + cardinality(a.flows) > ?
                """;
        query(sql, s -> {
            s.setInt(1, from);
            s.setInt(2, stride);
            s.setInt(3, from);
            s.setInt(4, stride);
            s.setInt(5, stride);
            s.setInt(6, to);
            s.setInt(7, from);
            s.setInt(8, stride);
            s.setString(9, run);
            s.setInt(10, to);
            s.setInt(11, from);
        }, r -> out.computeIfAbsent(r.getInt(1), k -> {
            double[] row = new double[count];
            Arrays.fill(row, Double.NaN);
            return row;
        })[r.getInt(2)] = r.getDouble(3));
        return out;
    }

    @Override
    public List<Peak> peaks(String run, int limit) {
        List<Peak> out = new ArrayList<>();
        query("select reach, peak_flow, peak_step, flow_sum from reach_summary where run = ? order by peak_flow desc, reach limit ?", s -> {
            s.setString(1, run);
            s.setInt(2, limit);
        }, r -> out.add(new Peak(r.getInt(1), r.getDouble(2), r.getInt(3), r.getDouble(4))));
        return out;
    }
}
