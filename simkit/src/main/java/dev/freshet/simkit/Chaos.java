package dev.freshet.simkit;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.SplittableRandom;

/** Breaks things at random for a while, then repairs everything. */
public final class Chaos {
    private final SimWorld world;
    private final List<String> victims;
    private final long endsAt;
    private int partitions;
    private int pauses;

    /** @param victims nodes that may be killed, frozen or cut off */
    public Chaos(SimWorld world, List<String> victims, long durationMillis) {
        this.world = world;
        this.victims = List.copyOf(victims);
        this.endsAt = world.time() + durationMillis;
        world.network(SimWorld.Network.ROUGH);
        world.diskCrashes(world.random().nextInt(3) == 0 ? 0 : world.random().nextDouble(0.03));
        world.at(durationMillis, this::heal);
        next();
    }

    private void next() {
        SplittableRandom rnd = world.random();
        world.at(rnd.nextInt(50, 900), () -> {
            if (world.time() < endsAt) {
                strike(rnd);
                next();
            }
        });
    }

    private void strike(SplittableRandom rnd) {
        String victim = victims.get(rnd.nextInt(victims.size()));
        switch (rnd.nextInt(6)) {
            case 0, 1 -> {
                world.crash(victim);
                world.at(rnd.nextInt(10, 3000), () -> world.restart(victim));
            }
            case 2 -> { // several at once: neighbours failing together is the hard case
                for (String v : victims) {
                    if (rnd.nextInt(3) == 0) {
                        world.crash(v);
                        world.at(rnd.nextInt(10, 2000), () -> world.restart(v));
                    }
                }
            }
            case 3 -> {
                Set<String> cut = new HashSet<>();
                for (String v : victims) {
                    if (rnd.nextBoolean()) {
                        cut.add(v);
                    }
                }
                partitions++;
                world.isolate(cut, rnd.nextInt(3) == 0);
            }
            case 4 -> world.isolate(Set.of());
            default -> {
                pauses++;
                world.pause(victim, rnd.nextInt(100, 4000));
            }
        }
    }

    private void heal() {
        world.isolate(Set.of());
        world.network(SimWorld.Network.CALM);
        world.diskCrashes(0);
        for (String v : victims) {
            world.pause(v, 0);
            world.restart(v);
        }
    }

    public int partitions() {
        return partitions;
    }

    public int pauses() {
        return pauses;
    }
}
