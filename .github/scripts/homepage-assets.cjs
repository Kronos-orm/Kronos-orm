// The README references generated files on a dedicated branch. Never write to main.
const branch = 'codex/homepage-assets';

function starAnimation(template, count) {
    if (!Number.isSafeInteger(count) || count < 0) throw new Error('Invalid repository star count');
    let svg = template;
    for (const [state, value] of [['before', count], ['after', count + 1]]) {
        const pattern = new RegExp('(<text class="star-count-' + state + '"[^>]*>)[0-9]+(</text>)', 'g');
        if (svg.match(pattern)?.length !== 1) throw new Error('Unexpected star counter layout');
        svg = svg.replace(pattern, (_, start, end) => start + value + end);
    }
    return svg;
}

// Read the exact main commit and its reusable KMP job. Never treat a skipped or
// missing check as a pass, or a later publication failure as a compiler failure.
async function mainGate(github, repo) {
    const { data: main } = await github.rest.repos.getBranch({ ...repo, branch: 'main' });
    const runs = await github.rest.actions.listWorkflowRuns({
        ...repo, workflow_id: 'publish.yml', branch: 'main', event: 'push', head_sha: main.commit.sha
    });
    const run = runs.data.workflow_runs[0];
    if (!run) return 'unknown';
    const jobs = await github.paginate(github.rest.actions.listJobsForWorkflowRun, {
        ...repo, run_id: run.id, filter: 'latest', per_page: 100
    });
    const gate = jobs.find(job => job.name === 'kmp-verification / KMP gate');
    if (gate) return gate.conclusion || 'pending';
    return run.status === 'completed' ? 'not run' : 'pending';
}

async function refresh({ github, context }) {
    const repo = context.repo;
    const { data } = await github.rest.repos.get(repo);
    const source = require('node:fs').readFileSync('assets/github-star-zoom.svg', 'utf8');
    const state = await mainGate(github, repo);
    const badge = { schemaVersion: 1, label: 'main KMP', message: state,
        color: ({ success: 'brightgreen', failure: 'red', pending: 'yellow' })[state] || 'lightgrey' };
    const files = {
        'github-star-zoom.svg': starAnimation(source, data.stargazers_count),
        'main-kmp.json': JSON.stringify(badge) + '\n'
    };
    const git = github.rest.git;
    const ref = 'heads/' + branch;
    const current = await git.getRef({ ...repo, ref }).catch(error => {
        if (error.status !== 404) throw error;
        return null;
    });
    const parents = current ? [current.data.object.sha] : [];
    // One tree update publishes both assets atomically. Unchanged counts and
    // status require no branch commit even when several watch events coalesce.
    const tree = await git.createTree({ ...repo, tree: Object.entries(files).map(([path, content]) =>
        ({ path, content, type: 'blob', mode: '100644' })) });
    if (current) {
        const old = await git.getCommit({ ...repo, commit_sha: parents[0] });
        if (old.data.tree.sha === tree.data.sha) return;
    }
    const commit = await git.createCommit({ ...repo, message: 'Refresh README repository metrics',
        tree: tree.data.sha, parents });
    if (current) await git.updateRef({ ...repo, ref, sha: commit.data.sha, force: false });
    else await git.createRef({ ...repo, ref: 'refs/' + ref, sha: commit.data.sha });
}
module.exports = { refresh, starAnimation, mainGate };
