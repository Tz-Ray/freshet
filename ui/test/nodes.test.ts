import assert from 'node:assert/strict';
import { test } from 'node:test';
import type { Cluster } from '../src/api.ts';
import { isRunning, killableWorkers, noMajority, nodesOf, withRunning } from '../src/nodes.ts';

const cluster: Cluster = {
    self: 'c1', leader: 'c1', term: 3, coordinators: ['c1', 'c2', 'c3'], workers: [{ id: 'w1', partitions: 2 }],
    killable: ['c1', 'c2', 'c3', 'w10', 'w1', 'w2'].map((id) => ({ id, running: id !== 'w2' })),
};

test('lists every worker that can be killed, dead ones too', () => {
    const nodes = nodesOf(cluster);
    assert.deepEqual(killableWorkers(nodes), ['w1', 'w2', 'w10']);
    assert.equal(isRunning(nodes, 'w1'), true);
    assert.equal(isRunning(nodes, 'w2'), false);
    assert.equal(isRunning(nodes, 'w3'), undefined);
});

test('claims to know nothing, and offers nothing, where nodes cannot be killed', () => {
    const { killable: _, ...real } = cluster;
    const nodes = nodesOf(real);
    assert.deepEqual(killableWorkers(nodes), []);
    assert.equal(isRunning(nodes, 'c1'), undefined);
    assert.equal(noMajority(nodes), '');
});

test('says when too few coordinators are left to choose a leader', () => {
    let nodes = nodesOf(cluster);
    assert.equal(noMajority(nodes), '');
    nodes = withRunning(nodes, 'c1', false);
    assert.equal(noMajority(nodes), '', 'two of three can still choose one');
    nodes = withRunning(nodes, 'c3', false);
    assert.match(noMajority(nodes), /^2 of 3 coordinators are down\..* restart one\.$/);
    assert.match(noMajority(withRunning(nodes, 'c2', false)), /^3 of 3 coordinators are down\..* restart at least 2\.$/);
    nodes = withRunning(nodes, 'c1', true);
    assert.equal(noMajority(nodes), '');
    assert.equal(cluster.killable![0]!.running, true, 'the answer itself is left alone');
});

test('workers do not count towards the majority', () => {
    let nodes = nodesOf(cluster);
    for (const id of ['w1', 'w10']) nodes = withRunning(nodes, id, false);
    assert.equal(noMajority(nodes), '');
});
