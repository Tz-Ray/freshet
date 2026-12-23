/**
 * Finds room for every reach, so that rivers hardly ever cross.
 *
 * The coordinates of a synthetic basin overlap, which hides who computes what. This layout keeps only the shape of the
 * network. It starts from a drawing of the tree with next to no crossings, then lets reaches push each other apart inside
 * a rounded outline, refusing every move that would make one reach cross another nearby. Under one in a hundred slips
 * through in a generated basin, a few in a hundred in trees of other shapes.
 */
export interface Layout {
    readonly x: Float64Array;
    readonly y: Float64Array;
    /** Advances the layout and says whether it is finished. */
    step(iterations: number): boolean;
}

/** The part of a river the layout needs. Plain arrays, so that it can be sent to a worker. */
export interface Tree {
    readonly down: Int32Array;
    readonly order: Int32Array;
}

const REACH = 2.3; // how far reaches push each other, in reach lengths
const ROOM = 1.1; // area per reach
const SPAN = 1.3; // how far to look for reaches in the way
const FAN = Math.PI * 0.92; // angle the river spreads over to begin with
const ROUND = 2.6; // exponent of the outline: 2 is an ellipse, more is squarer

/** @param aspect width of the outline along the main direction of flow, divided by its height */
export function createLayout(tree: Tree, aspect: number, iterations = defaultIterations(tree.down.length)): Layout {
    const { down, order } = tree;
    const n = down.length;
    const firstUp = new Int32Array(n).fill(-1);
    const nextUp = new Int32Array(n).fill(-1);
    for (const i of order) {
        if (down[i] < 0) continue;
        nextUp[i] = firstUp[down[i]];
        firstUp[down[i]] = i;
    }

    // Water leaves at the origin, flowing towards positive x. The outline lies to the left of it: an egg with its narrow
    // end at the outlet.
    const halfHeight = Math.sqrt((n * ROOM) / (3.3 * aspect));
    const halfWidth = halfHeight * aspect;
    const centre = -halfWidth - 1.5;
    const tallness = (u: number) => halfHeight * (1.08 - 0.22 * Math.max(-1, Math.min(1, u)));
    const { x, y } = fan(tree);
    let left = 1e-9;
    let tall = 1e-9;
    for (let i = 0; i < n; i++) {
        left = Math.max(left, -x[i]);
        tall = Math.max(tall, Math.abs(y[i]));
    }
    for (let i = 0; i < n; i++) {
        x[i] *= (1.9 * halfWidth) / left;
        y[i] *= (0.95 * halfHeight) / tall;
    }

    const vx = new Float64Array(n);
    const vy = new Float64Array(n);
    const fx = new Float64Array(n);
    const fy = new Float64Array(n);
    const next = new Int32Array(n);
    let head = new Int32Array(0);
    let columns = 0;
    let rows = 0;
    let originX = 0;
    let originY = 0;

    function index(): void {
        let x1 = -Infinity;
        let y1 = -Infinity;
        originX = Infinity;
        originY = Infinity;
        for (let i = 0; i < n; i++) {
            if (x[i] < originX) originX = x[i];
            if (x[i] > x1) x1 = x[i];
            if (y[i] < originY) originY = y[i];
            if (y[i] > y1) y1 = y[i];
        }
        columns = Math.floor((x1 - originX) / REACH) + 1;
        rows = Math.floor((y1 - originY) / REACH) + 1;
        if (head.length < columns * rows) head = new Int32Array(columns * rows * 2);
        head.fill(-1);
        for (let i = 0; i < n; i++) {
            const cell = Math.floor((x[i] - originX) / REACH) + Math.floor((y[i] - originY) / REACH) * columns;
            next[i] = head[cell];
            head[cell] = i;
        }
    }

    function push(i: number, first: number): void {
        for (let j = first; j >= 0; j = next[j]) {
            const dx = x[i] - x[j];
            const dy = y[i] - y[j];
            const d2 = dx * dx + dy * dy + 1e-6;
            if (d2 >= REACH * REACH) continue;
            const d = Math.sqrt(d2);
            const near = 1 - d / REACH;
            const f = (0.5 * near * near) / d;
            fx[i] += f * dx;
            fy[i] += f * dy;
            fx[j] -= f * dx;
            fy[j] -= f * dy;
        }
    }

    function repel(): void {
        for (let row = 0; row < rows; row++) {
            for (let column = 0; column < columns; column++) {
                const cell = column + row * columns;
                for (let i = head[cell]; i >= 0; i = next[i]) {
                    push(i, next[i]);
                    if (column + 1 < columns) push(i, head[cell + 1]);
                    if (row + 1 < rows) {
                        if (column > 0) push(i, head[cell + columns - 1]);
                        push(i, head[cell + columns]);
                        if (column + 1 < columns) push(i, head[cell + columns + 1]);
                    }
                }
            }
        }
    }

    function pull(): void {
        for (let i = 0; i < n; i++) {
            const d = down[i];
            if (d < 0) continue;
            const dx = x[i] - x[d];
            const dy = y[i] - y[d];
            const length = Math.sqrt(dx * dx + dy * dy) + 1e-9;
            const f = (0.5 * (length - 1)) / length;
            fx[i] -= f * dx;
            fy[i] -= f * dy;
            fx[d] += f * dx;
            fy[d] += f * dy;
            const below = down[d];
            if (below >= 0) {
                // A little stiffness: rivers bend, they do not zigzag.
                fx[i] += 0.05 * (2 * x[d] - x[below] - x[i]);
                fy[i] += 0.05 * (2 * y[d] - y[below] - y[i]);
            }
            const u = (x[i] - centre) / halfWidth;
            const v = y[i] / tallness(u);
            const s = Math.pow(u * u, ROUND / 2) + Math.pow(v * v, ROUND / 2);
            if (s > 1) {
                const k = 0.3 * (1 - Math.pow(s, -1 / ROUND));
                fx[i] -= k * (x[i] - centre);
                fy[i] -= k * y[i];
            }
        }
    }

    /** Whether any reach that meets at `i` would cross another reach if `i` moved to (px, py). */
    function blocked(i: number, px: number, py: number): boolean {
        const d = down[i];
        let x0 = Math.min(px, x[d]);
        let x1 = Math.max(px, x[d]);
        let y0 = Math.min(py, y[d]);
        let y1 = Math.max(py, y[d]);
        for (let u = firstUp[i]; u >= 0; u = nextUp[u]) {
            if (x[u] < x0) x0 = x[u];
            else if (x[u] > x1) x1 = x[u];
            if (y[u] < y0) y0 = y[u];
            else if (y[u] > y1) y1 = y[u];
        }
        const c1 = Math.min(columns - 1, Math.floor((x1 + SPAN - originX) / REACH));
        const r1 = Math.min(rows - 1, Math.floor((y1 + SPAN - originY) / REACH));
        for (let r = Math.max(0, Math.floor((y0 - SPAN - originY) / REACH)); r <= r1; r++) {
            for (let c = Math.max(0, Math.floor((x0 - SPAN - originX) / REACH)); c <= c1; c++) {
                for (let j = head[c + r * columns]; j >= 0; j = next[j]) {
                    const e = down[j];
                    if (e < 0) continue;
                    const cx = x[j];
                    const dx = x[e];
                    if ((cx < x0 && dx < x0) || (cx > x1 && dx > x1)) continue;
                    const cy = y[j];
                    const dy = y[e];
                    if ((cy < y0 && dy < y0) || (cy > y1 && dy > y1) || j === i || e === i) continue;
                    if (j !== d && e !== d && crosses(px, py, x[d], y[d], cx, cy, dx, dy)) return true;
                    for (let u = firstUp[i]; u >= 0; u = nextUp[u]) {
                        if (j !== u && e !== u && crosses(px, py, x[u], y[u], cx, cy, dx, dy)) return true;
                    }
                }
            }
        }
        return false;
    }

    function move(limit: number): void {
        for (let i = 0; i < n; i++) {
            if (down[i] < 0) continue; // the outlet stays put
            vx[i] = (vx[i] + fx[i]) * 0.55;
            vy[i] = (vy[i] + fy[i]) * 0.55;
            const speed = Math.sqrt(vx[i] * vx[i] + vy[i] * vy[i]);
            const k = speed > limit ? limit / speed : 1;
            const px = x[i] + vx[i] * k;
            const py = y[i] + vy[i] * k;
            if (blocked(i, px, py)) {
                vx[i] *= -0.2;
                vy[i] *= -0.2;
            } else {
                x[i] = px;
                y[i] = py;
            }
        }
    }

    let done = 0;
    return {
        x,
        y,
        step(count) {
            for (let k = 0; k < count && done < iterations; k++, done++) {
                index();
                fx.fill(0);
                fy.fill(0);
                repel();
                pull();
                move(0.06 + 0.2 * (1 - done / iterations));
            }
            return done >= iterations;
        },
    };
}

export function defaultIterations(size: number): number {
    return Math.round(Math.max(60, Math.min(240, 1_500_000 / size)));
}

export function crosses(
    ax: number, ay: number, bx: number, by: number, cx: number, cy: number, dx: number, dy: number,
): boolean {
    const c = (bx - ax) * (cy - ay) - (by - ay) * (cx - ax);
    const d = (bx - ax) * (dy - ay) - (by - ay) * (dx - ax);
    if (c * d > 0) return false;
    const a = (dx - cx) * (ay - cy) - (dy - cy) * (ax - cx);
    const b = (dx - cx) * (by - cy) - (dy - cy) * (bx - cx);
    return a * b <= 0;
}

/**
 * The starting point: a tidy tree, each subtree as close to its neighbour as it fits, bent into a fan. Reaches equally far
 * from the outlet stand on one ring, in an order that keeps subtrees apart, so hardly anything crosses.
 */
function fan({ down, order }: Tree): { x: Float64Array; y: Float64Array } {
    const n = down.length;
    const size = new Int32Array(n).fill(1);
    const above: number[][] = Array.from({ length: n }, () => []);
    for (let k = n - 1; k >= 0; k--) {
        const i = order[k];
        if (down[i] >= 0) {
            size[down[i]] += size[i];
            above[down[i]]!.push(i);
        }
    }
    const roots = Array.from(order).filter((i) => down[i] < 0);
    const offset = new Float64Array(n);
    // For each subtree, how far it extends left and right at each distance. Stored farthest first, so that adding the
    // subtree's own root is a push.
    const lefts = new Map<number, number[]>();
    const rights = new Map<number, number[]>();
    const place = (group: number[]): [number[], number[]] => {
        let left = lefts.get(group[0]!)!;
        let right = rights.get(group[0]!)!;
        const at = [0];
        for (const u of group.slice(1)) {
            const l = lefts.get(u)!;
            const r = rights.get(u)!;
            let shift = 0;
            for (let t = 1; t <= Math.min(right.length, l.length); t++) {
                shift = Math.max(shift, right[right.length - t]! - l[l.length - t]! + 1);
            }
            at.push(shift);
            if (left.length >= l.length) {
                for (let t = 1; t <= r.length; t++) right[right.length - t] = r[r.length - t]! + shift;
            } else {
                for (let t = 0; t < l.length; t++) {
                    l[t]! += shift;
                    r[t]! += shift;
                }
                for (let t = 1; t <= left.length; t++) l[l.length - t] = left[left.length - t]!;
                left = l;
                right = r;
            }
        }
        const middle = at[at.length - 1]! / 2;
        group.forEach((u, k) => {
            offset[u] = at[k]! - middle;
            lefts.delete(u);
            rights.delete(u);
        });
        for (let t = 0; t < left.length; t++) {
            left[t]! -= middle;
            right[t]! -= middle;
        }
        return [left, right];
    };
    for (let k = n - 1; k >= 0; k--) {
        const i = order[k];
        const group = above[i]!.sort((a, b) => size[b] - size[a] || a - b);
        if (k % 2) group.reverse(); // so that the larger tributary does not always join from the same side
        const [left, right] = group.length ? place(group) : [[], []];
        left.push(0);
        right.push(0);
        lefts.set(i, left);
        rights.set(i, right);
    }
    if (roots.length > 1) place(roots);

    const across = new Float64Array(n);
    const far = new Int32Array(n);
    let low = 0;
    let high = 0;
    for (const i of order) {
        across[i] = offset[i] + (down[i] < 0 ? 0 : across[down[i]]);
        far[i] = down[i] < 0 ? 0 : far[down[i]] + 1;
        low = Math.min(low, across[i]);
        high = Math.max(high, across[i]);
    }
    // Rings are spaced so that every reach gets the same area, however many share its ring.
    const inside = new Float64Array(far[order[n - 1]] + 1);
    for (let i = 0; i < n; i++) inside[far[i]]++;
    for (let d = 1; d < inside.length; d++) inside[d] += inside[d - 1];
    const x = new Float64Array(n);
    const y = new Float64Array(n);
    for (let i = 0; i < n; i++) {
        if (roots.length === 1 && down[i] < 0) continue; // a single outlet is the hub of the fan
        const angle = ((across[i] - (low + high) / 2) / Math.max(1, high - low)) * FAN;
        const radius = Math.sqrt((2 * ROOM * inside[far[i]]) / FAN);
        x[i] = -radius * Math.cos(angle);
        y[i] = radius * Math.sin(angle);
    }
    return { x, y };
}
