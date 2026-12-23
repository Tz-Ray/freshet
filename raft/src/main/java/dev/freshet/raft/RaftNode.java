package dev.freshet.raft;

import dev.freshet.runtime.Env;
import dev.freshet.runtime.Journal;
import dev.freshet.runtime.Program;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * One member of a Raft group (Ongaro and Ousterhout, 2014), with three additions from Ongaro's thesis: trial votes, so a
 * node that was cut off cannot depose a healthy leader; leaders that step down when they lose touch with the majority;
 * and reads that skip the log yet never return stale data.
 *
 * <p>Every input goes through the same three steps: change memory, make it durable, and only then speak. That ordering is
 * enforced in {@link #finish()}, once, instead of at every place that sends something.
 */
public final class RaftNode implements Program {
    /** How a proposal ended. */
    public enum Outcome {
        /** Committed and applied here. */
        APPLIED,
        /** Not accepted, and never will be. */
        REFUSED,
        /** This node stopped leading before it knew. The command may or may not take effect. */
        UNKNOWN
    }

    @FunctionalInterface
    public interface Reply {
        void done(Outcome outcome, byte[] result);
    }

    /** Observes role changes. */
    public interface Listener {
        Listener NONE = (term, leading) -> {};

        void leading(long term, boolean leading);
    }

    private enum Role { FOLLOWER, TRIAL, CANDIDATE, LEADER }

    private static final class Peer {
        long next;
        long match;
        long heardAt;
        long round;
        long snapshotSentAt = Long.MIN_VALUE / 2;
    }

    private record Pending(long term, Reply reply) {}

    private record Read(long round, long index, Consumer<Boolean> reply) {}

    private record Outgoing(String to, Message message) {}

    private final String id;
    private final List<String> peers;
    private final int majority;
    private final Env env;
    private final RaftLog log;
    private final StateMachine machine;
    private final RaftConfig config;
    private final Listener listener;

    private Role role = Role.FOLLOWER;
    private String leader = "";
    private long leaderHeardAt = Long.MIN_VALUE / 2;
    private long electionAt;
    private Set<String> votes = new HashSet<>();
    private long commit;
    private long applied;

    // Meaningful only while leading.
    private final Map<String, Peer> followers = new TreeMap<>();
    private final TreeMap<Long, Pending> pending = new TreeMap<>();
    private final List<Read> reads = new ArrayList<>();
    private long openedAt;
    private long round;
    private long broadcastAt;
    private boolean wantBroadcast;
    private boolean finishScheduled;

    private final List<Outgoing> outbox = new ArrayList<>();

    /** @param members every member's id, this node's included */
    public RaftNode(String id, List<String> members, Env env, Journal journal, StateMachine machine, RaftConfig config, Listener listener) {
        if (!members.contains(id) || new HashSet<>(members).size() != members.size()) {
            throw new IllegalArgumentException(id + " must appear once in " + members);
        }
        this.id = id;
        this.peers = members.stream().filter(m -> !m.equals(id)).toList();
        this.majority = members.size() / 2 + 1;
        this.env = env;
        this.log = new RaftLog(journal);
        this.machine = machine;
        this.config = config;
        this.listener = listener;
        if (log.snapshotIndex() > 0) {
            machine.restore(log.snapshot());
        }
        commit = applied = log.snapshotIndex();
        postponeElection();
        env.schedule(config.tickMillis(), this::tick);
    }

    // --- What the rest of the node may ask.

    public boolean isLeader() {
        return role == Role.LEADER;
    }

    /** Leading, and certain to have applied everything earlier leaders committed. */
    public boolean isReady() {
        return role == Role.LEADER && applied >= openedAt;
    }

    /** The current leader as far as this node knows, or an empty string. */
    public String leader() {
        return leader;
    }

    public long term() {
        return log.term();
    }

    public long applied() {
        return applied;
    }

    /** Asks the group to run a command. The reply comes later, on this node's thread. */
    public void propose(byte[] command, Reply reply) {
        if (command.length == 0) {
            throw new IllegalArgumentException("empty command");
        }
        if (role != Role.LEADER) {
            env.schedule(0, () -> reply.done(Outcome.REFUSED, null));
            return;
        }
        log.append(new Entry(log.term(), command));
        pending.put(log.lastIndex(), new Pending(log.term(), reply));
        broadcastSoon();
    }

    /**
     * Calls back with true once the state machine reflects everything committed before this call, or with false if this
     * node cannot tell. It asks the majority whether they still follow this leader, instead of writing to the log.
     */
    public void read(Consumer<Boolean> reply) {
        if (role != Role.LEADER) {
            env.schedule(0, () -> reply.accept(false));
            return;
        }
        reads.add(new Read(round + 1, Math.max(commit, openedAt), reply));
        broadcastSoon();
    }

    /** Whatever else is asked for before this node's thread moves on shares one sync and one round of messages. */
    private void broadcastSoon() {
        wantBroadcast = true;
        if (!finishScheduled) {
            finishScheduled = true;
            env.schedule(0, () -> {
                finishScheduled = false;
                finish();
            });
        }
    }

    @Override
    public void close() {
        log.close();
    }

    // --- Inputs.

    private void tick() {
        env.schedule(config.tickMillis(), this::tick);
        long now = env.now();
        if (role == Role.LEADER) {
            long inTouch = 1 + followers.values().stream().filter(p -> now - p.heardAt < config.electionMaxMillis()).count();
            if (inTouch < majority) {
                follow(log.term(), "");
            } else if (now - broadcastAt >= config.heartbeatMillis()) {
                wantBroadcast = true;
            }
        } else if (now >= electionAt) {
            campaign(true);
        }
        finish();
    }

    @Override
    public void onMessage(String from, byte[] payload) {
        if (!peers.contains(from)) {
            return;
        }
        Message message = Message.decode(payload);
        switch (message) {
            case Message.VoteRequest m -> onVoteRequest(from, m);
            case Message.VoteReply m -> onVoteReply(from, m);
            case Message.Append m -> onAppend(from, m);
            case Message.AppendReply m -> onAppendReply(from, m);
            case Message.Snapshot m -> onSnapshot(from, m);
        }
        finish();
    }

    /** Makes what changed durable, then acts on it: commit, apply, answer, and send. */
    private void finish() {
        log.flush();
        if (role == Role.LEADER) {
            advanceCommit();
        }
        applyCommitted();
        if (role == Role.LEADER) {
            answerReads();
            if (wantBroadcast) {
                broadcast();
            }
        }
        wantBroadcast = false;
        for (Outgoing o : outbox) {
            env.send(o.to, o.message.encode());
        }
        outbox.clear();
    }

    // --- Elections.

    private void postponeElection() {
        electionAt = env.now() + env.random().nextInt(config.electionMinMillis(), config.electionMaxMillis());
    }

    private void campaign(boolean trial) {
        leader = "";
        role = trial ? Role.TRIAL : Role.CANDIDATE;
        if (!trial) {
            log.vote(log.term() + 1, id);
        }
        votes = new HashSet<>(Set.of(id));
        postponeElection();
        if (votes.size() >= majority) {
            won(trial);
            return;
        }
        long term = trial ? log.term() + 1 : log.term();
        for (String p : peers) {
            outbox.add(new Outgoing(p, new Message.VoteRequest(term, log.lastIndex(), log.lastTerm(), trial)));
        }
    }

    private void won(boolean trial) {
        if (trial) {
            campaign(false);
        } else {
            lead();
        }
    }

    private void onVoteRequest(String from, Message.VoteRequest m) {
        boolean upToDate = m.lastTerm() > log.lastTerm() || m.lastTerm() == log.lastTerm() && m.lastIndex() >= log.lastIndex();
        if (m.trial()) {
            boolean content = role == Role.LEADER || !leader.isEmpty() && env.now() - leaderHeardAt < config.electionMinMillis();
            boolean granted = m.term() > log.term() && upToDate && !content;
            outbox.add(new Outgoing(from, new Message.VoteReply(granted ? m.term() : log.term(), granted, true)));
            return;
        }
        if (m.term() > log.term()) {
            follow(m.term(), "");
        }
        boolean granted = m.term() == log.term() && upToDate && (log.votedFor().isEmpty() || log.votedFor().equals(from));
        if (granted) {
            if (log.votedFor().isEmpty()) {
                log.vote(log.term(), from);
            }
            postponeElection();
        }
        outbox.add(new Outgoing(from, new Message.VoteReply(log.term(), granted, false)));
    }

    private void onVoteReply(String from, Message.VoteReply m) {
        if (!m.granted() || !m.trial()) {
            if (m.term() > log.term()) {
                follow(m.term(), "");
                return;
            }
        }
        boolean counts = m.granted()
                && (m.trial() ? role == Role.TRIAL && m.term() == log.term() + 1 : role == Role.CANDIDATE && m.term() == log.term());
        if (counts && votes.add(from) && votes.size() >= majority) {
            won(m.trial());
        }
    }

    private void lead() {
        role = Role.LEADER;
        leader = id;
        followers.clear();
        for (String p : peers) {
            Peer peer = new Peer();
            peer.next = log.lastIndex() + 1;
            peer.heardAt = env.now();
            followers.put(p, peer);
        }
        // Entries of earlier terms only count as committed once an entry of this term is (the paper's section 5.4.2).
        log.append(new Entry(log.term(), Entry.MARKER));
        openedAt = log.lastIndex();
        wantBroadcast = true;
        listener.leading(log.term(), true);
    }

    private void follow(long term, String newLeader) {
        if (term > log.term()) {
            log.vote(term, "");
        }
        boolean led = role == Role.LEADER;
        role = Role.FOLLOWER;
        leader = newLeader;
        if (led) {
            List<Pending> orphans = List.copyOf(pending.values());
            List<Read> unread = List.copyOf(reads);
            pending.clear();
            reads.clear();
            postponeElection();
            listener.leading(log.term(), false);
            env.schedule(0, () -> {
                orphans.forEach(p -> p.reply.done(Outcome.UNKNOWN, null));
                unread.forEach(r -> r.reply.accept(false));
            });
        }
    }

    // --- Replication, the leader's side.

    private void broadcast() {
        round++;
        broadcastAt = env.now();
        for (Map.Entry<String, Peer> f : followers.entrySet()) {
            sendTo(f.getKey(), f.getValue());
        }
    }

    private void sendTo(String to, Peer peer) {
        long prev = peer.next - 1;
        if (prev < log.snapshotIndex()) {
            if (env.now() - peer.snapshotSentAt >= config.electionMinMillis()) {
                peer.snapshotSentAt = env.now();
                outbox.add(new Outgoing(to, new Message.Snapshot(log.term(), log.snapshotIndex(), log.snapshotTerm(), log.snapshot(), round)));
                return;
            }
            prev = log.lastIndex(); // The snapshot is on its way; until then this is only a sign of life.
        }
        List<Entry> entries = log.from(prev + 1, config.maxBatch());
        outbox.add(new Outgoing(to, new Message.Append(log.term(), prev, log.termAt(prev), entries, commit, round)));
    }

    private void onAppendReply(String from, Message.AppendReply m) {
        if (m.term() > log.term()) {
            follow(m.term(), "");
            return;
        }
        if (role != Role.LEADER || m.term() != log.term()) {
            return;
        }
        Peer peer = followers.get(from);
        peer.heardAt = env.now();
        peer.round = Math.max(peer.round, m.round());
        if (m.success()) {
            peer.match = Math.max(peer.match, m.index());
            boolean moved = peer.match >= peer.next;
            peer.next = Math.max(peer.next, peer.match + 1);
            if (moved && peer.next <= log.lastIndex()) {
                sendTo(from, peer);
            }
        } else {
            long retry = Math.max(peer.match + 1, Math.min(peer.next, m.index()));
            boolean moved = retry < peer.next;
            peer.next = retry;
            if (moved) {
                sendTo(from, peer);
            }
        }
    }

    private void advanceCommit() {
        long[] match = new long[peers.size() + 1];
        int i = 0;
        for (Peer p : followers.values()) {
            match[i++] = p.match;
        }
        match[i] = log.lastIndex(); // flush() has just run, so this node holds all of its own log durably
        Arrays.sort(match);
        long agreed = match[match.length - majority];
        if (agreed > commit && log.termAt(agreed) == log.term()) {
            commit = agreed;
            wantBroadcast = true;
        }
    }

    private void answerReads() {
        for (Iterator<Read> it = reads.iterator(); it.hasNext();) {
            Read r = it.next();
            long confirmed = 1 + followers.values().stream().filter(p -> p.round >= r.round).count();
            if (confirmed >= majority && applied >= r.index) {
                it.remove();
                env.schedule(0, () -> r.reply.accept(true));
            }
        }
    }

    // --- Replication, the follower's side.

    /** Returns false if the sender's term is over. */
    private boolean heardFromLeader(String from, long term) {
        if (term < log.term()) {
            outbox.add(new Outgoing(from, new Message.AppendReply(log.term(), false, 0, 0)));
            return false;
        }
        follow(term, from);
        leaderHeardAt = env.now();
        postponeElection();
        return true;
    }

    private void onAppend(String from, Message.Append m) {
        if (!heardFromLeader(from, m.term())) {
            return;
        }
        long prev = m.prevIndex();
        List<Entry> entries = m.entries();
        if (prev < log.snapshotIndex()) {
            // The snapshot covers only committed entries, so whatever the message says about them must agree.
            int covered = (int) Math.min(entries.size(), log.snapshotIndex() - prev);
            prev += covered;
            entries = entries.subList(covered, entries.size());
        }
        if (prev > log.lastIndex()) {
            reject(from, m, log.lastIndex() + 1);
            return;
        }
        if (prev >= log.snapshotIndex()) {
            if (covers(m, prev) && log.termAt(prev) != m.prevTerm()) {
                long conflict = prev;
                while (conflict > log.snapshotIndex() + 1 && log.termAt(conflict - 1) == log.termAt(prev)) {
                    conflict--;
                }
                reject(from, m, conflict);
                return;
            }
            long index = prev;
            for (Entry e : entries) {
                index++;
                if (index <= log.lastIndex()) {
                    if (log.termAt(index) == e.term()) {
                        continue;
                    }
                    if (index <= commit) {
                        throw new IllegalStateException("leader " + from + " contradicts committed entry " + index);
                    }
                    log.cutFrom(index);
                }
                log.append(e);
            }
        }
        long match = prev + entries.size();
        commit = Math.max(commit, Math.min(m.commit(), match));
        outbox.add(new Outgoing(from, new Message.AppendReply(log.term(), true, match, m.round())));
    }

    /** Whether {@code prevTerm} still describes {@code prev}, that is, nothing was skipped under the snapshot. */
    private static boolean covers(Message.Append m, long prev) {
        return prev == m.prevIndex();
    }

    private void reject(String to, Message.Append m, long retryFrom) {
        outbox.add(new Outgoing(to, new Message.AppendReply(log.term(), false, retryFrom, m.round())));
    }

    private void onSnapshot(String from, Message.Snapshot m) {
        if (!heardFromLeader(from, m.term())) {
            return;
        }
        if (m.index() > commit) {
            log.compact(m.index(), m.indexTerm(), m.state());
            machine.restore(m.state());
            commit = applied = m.index();
        }
        outbox.add(new Outgoing(from, new Message.AppendReply(log.term(), true, m.index(), m.round())));
    }

    // --- The state machine.

    private byte[] run(Entry e) {
        try {
            return machine.apply(applied, e.command());
        } catch (RuntimeException failure) {
            // Skipping a committed command would make this node silently different from the others.
            throw new IllegalStateException("cannot apply committed entry " + applied, failure);
        }
    }

    private void applyCommitted() {
        while (applied < commit) {
            applied++;
            Entry e = log.entry(applied);
            byte[] result = e.isMarker() ? null : run(e);
            Pending p = pending.remove(applied);
            if (p != null) {
                Outcome outcome = p.term == e.term() ? Outcome.APPLIED : Outcome.UNKNOWN;
                env.schedule(0, () -> p.reply.done(outcome, result));
            }
        }
        if (applied - log.snapshotIndex() >= config.snapshotEvery()) {
            log.compact(applied, log.termAt(applied), machine.snapshot());
        }
    }
}
