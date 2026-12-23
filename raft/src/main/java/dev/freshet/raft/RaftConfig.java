package dev.freshet.raft;

/**
 * @param tickMillis how often a node looks at its clock
 * @param electionMinMillis shortest silence from the leader that makes a follower campaign
 * @param electionMaxMillis longest such silence; each wait is drawn between the two so that rivals rarely tie
 * @param heartbeatMillis how often a leader speaks when it has nothing to say
 * @param maxBatch most log entries in one message
 * @param snapshotEvery applied entries kept before the log is replaced by a snapshot
 */
public record RaftConfig(
        int tickMillis, int electionMinMillis, int electionMaxMillis, int heartbeatMillis, int maxBatch, int snapshotEvery) {
    public static final RaftConfig DEFAULT = new RaftConfig(20, 400, 800, 80, 128, 1000);

    public RaftConfig {
        if (tickMillis < 1 || heartbeatMillis < 1 || heartbeatMillis * 2 > electionMinMillis
                || electionMinMillis >= electionMaxMillis || maxBatch < 1 || snapshotEvery < 1) {
            throw new IllegalArgumentException("inconsistent timing or sizes");
        }
    }
}
