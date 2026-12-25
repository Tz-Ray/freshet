// The same basin, partitioning and flood physics as the Java modules `hydro` and `engine`, condensed. The flows are the same
// but for their last bits, because a browser may round `Math.exp` or `**` in its own way. `test/basin.test.ts` compares them.

const MASK = (1n << 64n) - 1n;

class SplittableRandom {
    #seed;
    constructor(seed) {
        this.#seed = BigInt.asUintN(64, BigInt(seed));
    }
    #next() {
        this.#seed = (this.#seed + 0x9e3779b97f4a7c15n) & MASK;
        return this.#seed;
    }
    nextDouble() {
        let z = this.#next();
        z = ((z ^ (z >> 30n)) * 0xbf58476d1ce4e5b9n) & MASK;
        z = ((z ^ (z >> 27n)) * 0x94d049bb133111ebn) & MASK;
        return Number((z ^ (z >> 31n)) >> 11n) * 2 ** -53;
    }
    #nextInt32() {
        let z = this.#next();
        z = ((z ^ (z >> 33n)) * 0x62a9d9ed799705f5n) & MASK;
        z = ((z ^ (z >> 28n)) * 0xcb24d0a5c88c35b3n) & MASK;
        return Number(BigInt.asIntN(32, z >> 32n));
    }
    nextInt(bound) {
        let r = this.#nextInt32();
        if ((bound & (bound - 1)) === 0) return r & (bound - 1);
        for (let u = r >>> 1; ((u + bound - 1 - (r = u % bound)) | 0) < 0; u = this.#nextInt32() >>> 1);
        return r;
    }
}

export function generateBasin(seed, n) {
    const rnd = new SplittableRandom(seed);
    const down = new Int32Array(n);
    const tributaries = new Int32Array(n);
    const [x, y, heading, length] = [0, 0, 0, 0].map(() => new Float64Array(n));
    const open = [0];
    down[0] = -1;
    heading[0] = Math.PI / 4;
    length[0] = 2000;
    for (let i = 1; i < n; i++) {
        const recent = Math.min(open.length, 24);
        const slot = rnd.nextDouble() < 0.75 ? open.length - 1 - rnd.nextInt(recent) : rnd.nextInt(open.length);
        const d = open[slot];
        down[i] = d;
        if (++tributaries[d] === 2) {
            const last = open.pop();
            if (slot < open.length) open[slot] = last;
        }
        open.push(i);
        length[i] = 800 + 3200 * rnd.nextDouble();
        heading[i] = heading[d] + (rnd.nextDouble() - 0.5) * 1.2;
        const km = (length[i] + length[d]) / 2000;
        x[i] = x[d] + km * Math.cos(heading[i]);
        y[i] = y[d] + km * Math.sin(heading[i]);
    }
    const area = new Float64Array(n);
    const drained = new Float64Array(n);
    for (let i = n - 1; i >= 0; i--) {
        area[i] = 0.5 + 4.5 * rnd.nextDouble();
        drained[i] += area[i];
        if (i > 0) drained[down[i]] += drained[i];
    }
    const [curve, lag, roughness] = [0, 0, 0].map(() => new Float64Array(n));
    for (let i = 0; i < n; i++) {
        curve[i] = 60 + 30 * rnd.nextDouble();
        lag[i] = 0.4 + 0.5 * Math.sqrt(area[i]);
        roughness[i] = 0.03 + 0.03 * rnd.nextDouble();
    }
    return { n, down, x, y, length, area, drained, curve, lag, roughness };
}

/** Which partition each reach belongs to, and the partition each one drains into. */
export function partition(basin, wanted) {
    const { n, down } = basin;
    const target = Math.max(1, Math.ceil(n / wanted));
    const weight = new Int32Array(n);
    const partitionOf = new Int32Array(n).fill(-1);
    const roots = [];
    // Ids grow upstream, so counting down visits every reach after all those above it.
    for (let i = n - 1; i >= 0; i--) {
        weight[i]++;
        if (down[i] < 0 || weight[i] >= target) {
            partitionOf[i] = roots.length;
            roots.push(i);
        } else {
            weight[down[i]] += weight[i];
        }
    }
    for (let i = 0; i < n; i++) if (partitionOf[i] < 0) partitionOf[i] = partitionOf[down[i]];
    const downstream = roots.map((r) => (down[r] < 0 ? -1 : partitionOf[down[r]]));
    const upstream = roots.map(() => []);
    downstream.forEach((d, p) => d >= 0 && upstream[d].push(p));
    return { count: roots.length, partitionOf, downstream, upstream };
}

const TYPE_II = [
    [0, 0], [2, 0.022], [4, 0.048], [6, 0.08], [7, 0.098], [8, 0.12], [8.5, 0.133], [9, 0.147], [9.5, 0.163],
    [9.75, 0.172], [10, 0.181], [10.5, 0.204], [11, 0.235], [11.5, 0.283], [11.75, 0.357], [12, 0.663], [12.5, 0.735],
    [13, 0.772], [13.5, 0.799], [14, 0.82], [16, 0.88], [20, 0.952], [24, 1],
];

function typeII(hour) {
    if (hour <= 0) return 0;
    for (let i = 1; i < TYPE_II.length; i++) {
        const [h, f] = TYPE_II[i];
        if (hour <= h) {
            const [h0, f0] = TYPE_II[i - 1];
            return f0 + ((f - f0) * (hour - h0)) / (h - h0);
        }
    }
    return 1;
}

function unitHydrograph(lag, step) {
    const peak = step / 2 + lag;
    const base = 2.67 * peak;
    const upTo = (t) => (t <= peak ? (t * t) / (peak * base) : 1 - (base - t) ** 2 / ((base - peak) * base));
    const w = Array.from({ length: Math.ceil(base / step) }, (_, i) => upTo(Math.min((i + 1) * step, base)) - upTo(i * step));
    const sum = w.reduce((a, b) => a + b, 0);
    return w.map((v) => v / sum);
}

export function routing(basin, i, dt) {
    const width = 2.5 * basin.drained[i] ** 0.45;
    const slope = Math.max(2e-4, 0.02 * basin.drained[i] ** -0.4);
    const unit = (0.3 * basin.drained[i]) / width;
    const depth = ((basin.roughness[i] * unit) / Math.sqrt(slope)) ** 0.6;
    const speed = ((5 / 3) * unit) / depth;
    const sections = Math.max(1, Math.round(basin.length[i] / (speed * dt)));
    const dx = basin.length[i] / sections;
    // As in Muskingum.java: the travel time k stays what it is, and x is kept where no coefficient is negative.
    const k = dx / speed;
    const half = dt / (2 * k);
    const x = Math.max(-half, Math.min(0.5 * (1 - unit / (slope * speed * dx)), half, 1 - half));
    const d = 2 * k * (1 - x) + dt;
    const [c1, c2, c3] = [dt - 2 * k * x, dt + 2 * k * x, 2 * k * (1 - x) - dt].map((c) => Math.max(0, c / d));
    return { sections, c1, c2, c3 };
}

/**
 * What runs off the land beside reach `i` into it, at every step, written over `inflow`. Gives a function that works out the next
 * `count` steps of rain and says whether that was all. With short steps it takes seconds, which not everybody can be silent for.
 */
export function runoff(basin, i, storm, dt, inflow) {
    const steps = inflow.length;
    const heading = (storm.headingDeg * Math.PI) / 180;
    const dx = basin.x[i] - storm.centreX;
    const dy = basin.y[i] - storm.centreY;
    const along = dx * Math.cos(heading) + dy * Math.sin(heading);
    const across = -dx * Math.sin(heading) + dy * Math.cos(heading);
    const rainHere = storm.depthMm * Math.exp(-0.5 * (across / storm.radiusKm) ** 2);
    const delay = storm.speedKmh === 0 ? 0 : Math.max(0, along / storm.speedKmh);
    const retention = 25400 / basin.curve[i] - 254;
    const uh = unitHydrograph(basin.lag[i], dt / 3600);
    inflow.fill(0);
    let excess = 0;
    let s = 0;
    return (count) => {
        for (const end = Math.min(steps, s + count); s < end; s++) {
            const rain = rainHere * typeII(((s + 1) * dt) / 3600 - delay) - 0.2 * retention;
            const now = rain <= 0 ? 0 : (rain * rain) / (rain + retention);
            const flow = ((now - excess) * basin.area[i] * 1000) / dt;
            excess = now;
            if (flow > 0) for (let k = 0; k < uh.length && s + k < steps; k++) inflow[s + k] += flow * uh[k];
        }
        return s === steps;
    };
}

/** The reaches that flow into each reach. Everybody adds them up in this order, because the last bit depends on it. */
export function tributaries(basin) {
    const above = Array.from({ length: basin.n }, () => []);
    for (let i = basin.n - 1; i > 0; i--) above[basin.down[i]].push(i);
    return above;
}

/** Every reach's flow at every step, as one row of `steps` values per reach. */
export function simulate(basin, storm, steps, dt) {
    const { n } = basin;
    const above = tributaries(basin);
    const flows = new Float64Array(n * steps);
    const inflow = new Float64Array(steps);
    for (let i = n - 1; i >= 0; i--) {
        runoff(basin, i, storm, dt, inflow)(steps);
        for (const u of above[i]) for (let s = 0; s < steps; s++) inflow[s] += flows[u * steps + s];
        const { sections, c1, c2, c3 } = routing(basin, i, dt);
        for (let j = 0; j < sections; j++) {
            let in1 = 0;
            let out = 0;
            for (let s = 0; s < steps; s++) {
                const in2 = inflow[s];
                out = c1 * in2 + c2 * in1 + c3 * out;
                in1 = in2;
                inflow[s] = out;
            }
        }
        flows.set(inflow, i * steps);
    }
    return flows;
}
