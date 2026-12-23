const { test } = require('node:test');
const assert = require('node:assert/strict');
const { starAnimation, mainGate } = require('./homepage-assets.cjs');

test('counts follow increases, decreases and digit boundaries without changing the animation', () => {
    const template = require('node:fs').readFileSync('assets/github-star-zoom.svg', 'utf8');
    for (const count of [0, 9, 99, 9999, 47, 46]) {
        const next = starAnimation(template, count);
        assert.ok(next.includes('>' + count + '</text>'));
        assert.ok(next.includes('>' + (count + 1) + '</text>'));
        assert.equal(starAnimation(next, 45), starAnimation(template, 45));
    }
    assert.throws(() => starAnimation('', 100));
    assert.throws(() => starAnimation(template, -1));
});

test('only the main publication KMP job determines the KMP badge', async () => {
    const run = { id: 42, status: 'completed', conclusion: 'failure' };
    const jobs = [{ name: 'another gate', conclusion: 'success' }];
    const github = {
        rest: {
            repos: { getBranch: async () => ({ data: { commit: { sha: 'main-tip' } } }) },
            actions: {
                listWorkflowRuns: async ({ head_sha }) => {
                    assert.equal(head_sha, 'main-tip');
                    return { data: { workflow_runs: [run] } };
                }
            }
        },
        paginate: async (_, { run_id }) => { assert.equal(run_id, run.id); return jobs; }
    };
    assert.equal(await mainGate(github, {}), 'not run');
    const gate = { name: 'kmp-verification / KMP gate' };
    jobs.push(gate);
    assert.equal(await mainGate(github, {}), 'pending');
    for (const status of ['failure', 'cancelled', 'skipped', 'success']) {
        gate.conclusion = status;
        assert.equal(await mainGate(github, {}), status);
    }
});
