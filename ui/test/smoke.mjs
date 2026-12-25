// Plays the story of the page in a headless Chromium: a run survives a killed worker and a killed leader, a second one
// gives the same fingerprint, a lost majority can be repaired from the page, a third run is cancelled with the keyboard,
// and a diverged run is announced.
//
//   npm run build && npm run smoke
//   npm run build:demo && npm run smoke:demo     the published page, whose cluster is made of threads of the browser
//
//   CHROME=/path/to/chrome     browser to use; otherwise one is looked for
//   SMOKE_URL=http://host/     test the page at this address, e.g. a real `freshet dev`, instead of the mock
import { spawn, spawnSync } from 'node:child_process';
import { globSync } from 'node:fs';
import { mkdtemp, rm } from 'node:fs/promises';
import { homedir, tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const TIMEOUT = 60_000;
const children = [];
const failures = [];

function findBrowser() {
    if (process.env.CHROME) return process.env.CHROME;
    const cached = globSync(join(homedir(), '.cache/ms-playwright/chromium*/*/{chrome,chrome-headless-shell}'));
    const installed = ['google-chrome', 'chromium', 'chromium-browser'].filter((name) => spawnSync(name, ['--version']).status === 0);
    const browser = [...installed, ...cached][0];
    if (!browser) throw new Error('no Chromium found; set CHROME');
    return browser;
}

/** Starts a program and resolves with the first match of `pattern` in what it prints. */
function start(command, args, pattern, env = {}) {
    const child = spawn(command, args, { env: { ...process.env, ...env }, stdio: ['ignore', 'pipe', 'pipe'] });
    children.push(child);
    return new Promise((resolve, reject) => {
        let output = '';
        const read = (chunk) => {
            output += chunk;
            const m = pattern.exec(output);
            if (m) resolve(m[1]);
        };
        child.stdout.on('data', read);
        child.stderr.on('data', read);
        child.on('error', reject);
        child.on('exit', (code) => reject(new Error(`${command} ended with ${code}: ${output}`)));
    });
}

async function connect(address) {
    const socket = new WebSocket(address);
    await new Promise((resolve, reject) => {
        socket.onopen = resolve;
        socket.onerror = () => reject(new Error('cannot talk to the browser'));
    });
    let last = 0;
    const waiting = new Map();
    const listeners = [];
    socket.onmessage = ({ data }) => {
        const m = JSON.parse(data);
        if (!m.id) return listeners.forEach((f) => f(m));
        const { resolve, reject } = waiting.get(m.id);
        waiting.delete(m.id);
        if (m.error) reject(new Error(m.error.message));
        else resolve(m.result);
    };
    const send = (sessionId) => (method, params = {}) =>
        new Promise((resolve, reject) => {
            waiting.set(++last, { resolve, reject });
            socket.send(JSON.stringify({ id: last, method, params, sessionId }));
        });
    return { send, listen: (f) => listeners.push(f) };
}

async function openPage(browser, url) {
    const { targetId } = await browser.send()('Target.createTarget', { url: 'about:blank' });
    const { sessionId } = await browser.send()('Target.attachToTarget', { targetId, flatten: true });
    const send = browser.send(sessionId);
    browser.listen(({ method, params, sessionId: from }) => {
        if (from !== sessionId) return;
        if (method === 'Runtime.exceptionThrown') failures.push(`exception: ${params.exceptionDetails.exception?.description ?? params.exceptionDetails.text}`);
        // Without a leader the API answers 503, which the browser logs.
        const { level, text, url: about = '' } = params?.entry ?? {};
        if (method === 'Log.entryAdded' && level === 'error' && !text.includes('503')) failures.push(`console: ${text} ${about}`);
    });
    for (const domain of ['Runtime', 'Log', 'Page']) await send(`${domain}.enable`);
    const evaluate = async (expression) => {
        const r = await send('Runtime.evaluate', { expression, awaitPromise: true, returnByValue: true });
        if (r.exceptionDetails) throw new Error(`${expression}: ${r.exceptionDetails.exception?.description}`);
        return r.result.value;
    };
    const until = async (what, expression) => {
        const deadline = Date.now() + TIMEOUT;
        for (;;) {
            const value = await evaluate(expression).catch(() => false); // the page may still be loading
            if (value) {
                console.log(`ok  ${what}`);
                return value;
            }
            if (Date.now() > deadline) throw new Error(`waited in vain: ${what}\n${await evaluate('document.body.innerText')}`);
            await new Promise((resolve) => setTimeout(resolve, 50));
        }
    };
    const press = async (key) => {
        const [code, text] = { Enter: [13, '\r'], Escape: [27], Tab: [9] }[key];
        await send('Input.dispatchKeyEvent', { type: text ? 'keyDown' : 'rawKeyDown', key, code: key, windowsVirtualKeyCode: code, text });
        await send('Input.dispatchKeyEvent', { type: 'keyUp', key, code: key, windowsVirtualKeyCode: code });
    };
    await send('Page.navigate', { url });
    return { send, evaluate, until, press };
}

const text = (id) => `(document.getElementById('${id}')?.innerText ?? '')`;
const button = (name) => `[...document.querySelectorAll('button')].find((b) => (b.ariaLabel ?? b.innerText) === '${name}')`;
const begin = (id, reaches = 600, more = {}) => `(() => {
    ${button('Start a run')}.click();
    const form = document.querySelector('#start form');
    for (const [name, value] of Object.entries(${JSON.stringify({ id, reaches, ...more })})) form.elements[name].value = value;
    form.requestSubmit();
})()`;
const killLeader = `(() => {
    const row = [...document.querySelectorAll('#machines li')].find((li) => li.innerText.includes('leader, term'));
    row.querySelector('button').click();
    return row.querySelector('.name').innerText;
})()`;
const COLOURS = `(() => {
    const c = document.getElementById('river');
    const { data } = c.getContext('2d').getImageData(0, 0, c.width, c.height);
    return new Set(new Uint32Array(data.buffer)).size;
})()`;

async function story(browser, url, mocked) {
    const page = await openPage(browser, url);
    const { evaluate, until, send, press } = page;
    const id = `smoke-${Date.now().toString(36)}`;
    await until('the cluster is listed with its leader', `/leader, term/.test(${text('machines')}) && !!${button('Kill worker-1')}`);
    await evaluate(begin(id));
    await until('the river is drawn', `location.hash === '#${id}' && ${COLOURS} > 20`);
    await until('worker-1 has work', `/worker-1\\s+partitions? \\d/.test(${text('machines')})`);
    await evaluate(`${button('Kill worker-1')}.click()`);
    await until('others take its partitions over', `/took over partitions? [\\d, to]+ from worker-1/.test(${text('log')})`);
    const first = await evaluate(killLeader);
    await until('another coordinator leads', `/leader, term/.test(${text('machines')}) && !!${button(`Restart ${first}`)}`);
    await until('the run completes', `/Complete/.test(${text('result')})`);
    const fingerprint = await evaluate(`document.querySelector('.fingerprint').innerText`);
    if (!/^([0-9a-f]{4} ){3}[0-9a-f]{4}$/.test(fingerprint)) failures.push(`fingerprint looks like ${fingerprint}`);

    await evaluate(`${button('Restart worker-1')}.click()`);
    await evaluate(`${button('Run it again')}.click()`);
    await until('a second run gives the same fingerprint', `location.hash !== '#${id}' && ${text('result')}.includes('Identical to ${id}')`);

    const reachField = `document.getElementById('reach-input')`;
    await evaluate(`${reachField}.value = 99999, ${reachField}.dispatchEvent(new Event('change'))`);
    await until('a reach that is not there is refused', `${reachField}.matches(':invalid')`);
    await evaluate(`document.getElementById('river').dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowUp' }))`);
    if (await evaluate(`${reachField}.matches(':invalid')`)) failures.push('the field of the reach still complains after another was chosen on the map');

    const label = `(document.getElementById('gauge').getAttribute('aria-label') ?? '')`;
    await until('the graph is described', `/Peak [\\d,.]+ m³\\/s/.test(${label})`);
    await evaluate(begin(`${id}-dry`, 200, { depthMm: 0 }));
    await until('a run without rain completes', `location.hash === '#${id}-dry' && /Complete/.test(${text('result')})`);
    if (!await evaluate(`${label}.includes('No flow')`)) failures.push(`without any flow the graph is described as: ${await evaluate(label)}`);

    const second = await evaluate(killLeader);
    await until('without a majority the page says so', `${text('link')}.includes('2 of 3 coordinators are down')`);
    await until('nobody answers for the runs', `fetch('/api/runs').then((r) => r.status === 503)`);
    await evaluate('sessionStorage.clear(), localStorage.clear()');
    await send('Page.reload');
    await until('a page opened now offers to restart them', `${text('link')}.includes('2 of 3') && !!${button(`Restart ${second}`)}`);
    await evaluate(`${button(`Restart ${second}`)}.click()`);
    await until('the cluster recovers', `/leader, term/.test(${text('machines')}) && ${text('link')} === ''`);
    await evaluate(`${button(`Restart ${first}`)}.click()`);

    const third = `${id}-cancelled`;
    const focused = (name) => `document.activeElement === ${button(name)}`;
    await evaluate(begin(third, 4000));
    await until('a third run reaches the outlet', `/Running, [1-9]/.test(${text('result')}) && !!document.querySelector('#gauge .flow')`);
    await evaluate(`${button('Cancel this run')}.focus()`);
    await press('Enter');
    await until('cancelling asks first, with the focus on the harmless answer',
        `${text('cancel')}.includes('Cancel ${third}?') && ${focused('Keep it running')}`);
    await press('Escape');
    await until('Escape goes back', focused('Cancel this run'));
    await press('Enter');
    await press('Tab');
    await until('the other answer is one Tab further', focused(`Cancel ${third}`));
    if (!await evaluate(`/Running/.test(${text('result')})`)) failures.push('the run ended before it was cancelled');
    await press('Enter');
    await until('the run is cancelled and the focus moves to what came of it',
        `/^Cancelled at \\d+%/.test(${text('result')}) && document.activeElement.id === 'result' && document.getElementById('cancel').hidden`);
    await until('the log and the list of runs say so',
        `${text('log')}.includes('The run was cancelled.') && ${text('run-select')}.includes('${third}, cancelled')`);
    await until('what was saved is still drawn', `${COLOURS} > 20 && !!document.querySelector('#gauge .flow')`);
    if (await evaluate(`!!document.querySelector('.fingerprint') || !document.getElementById('alarm').hidden`)) {
        failures.push('a cancelled run looks like a result or like an error');
    }

    if (mocked) {
        await evaluate(begin('diverge'));
        await until('a diverged run is announced', `/DIVERGED/.test(${text('alarm')})`);
    }

    await send('Emulation.setDeviceMetricsOverride', { width: 360, height: 740, deviceScaleFactor: 2, mobile: true });
    await until('nothing sticks out at phone width', 'innerWidth === 360 && document.documentElement.scrollWidth <= 360');

    const odd = await openPage(browser, `${url}#%`);
    await odd.until('an address with a broken name still shows the cluster', `/leader, term/.test(${text('machines')}) && !!location.hash.slice(2)`);

    const calm = await openPage(browser, 'about:blank');
    await calm.send('Emulation.setEmulatedMedia', { features: [{ name: 'prefers-reduced-motion', value: 'reduce' }] });
    await calm.send('Page.navigate', { url: `${url}#${id}` });
    await calm.until('nothing plays by itself under reduced motion', `document.getElementById('play')?.innerText === 'Play' && !${button('Play')}.disabled`);
}

/** The published page. The mock only hands out its files. */
async function demoStory(browser, url) {
    const { evaluate, until, send } = await openPage(browser, url);
    await until('a run has begun by itself', `/Running/.test(${text('result')}) && ${COLOURS} > 20`);
    await until('worker-1 has work', `/worker-1\\s+partitions? \\d/.test(${text('machines')}) && !!${button('Kill worker-1')}`);
    await evaluate(`${button('Kill worker-1')}.click()`);
    await until('others take its partitions over', `/took over partitions? [\\d, to]+ from worker-1/.test(${text('log')})`);
    const first = await evaluate(killLeader);
    await until('another coordinator leads', `/leader, term/.test(${text('machines')}) && !!${button(`Restart ${first}`)}`);
    await evaluate(`${button('Restart worker-1')}.click()`);
    await until('one thread alone gets the same digits', `/Complete/.test(${text('result')}) && ${text('result')}.includes('got the same digits')`);
    if (!await evaluate(`${text('result')}.includes('The Java program prints other digits')`)) failures.push('the page does not say that its digits are not those of the Java program');
    if (!await evaluate(`/Partitions changed machines|One partition changed/.test(${text('result')})`)) failures.push('no partition moved');
    await evaluate(`${button('Run it again')}.click()`);
    await until('a second run gives the same fingerprint', `${text('result')}.includes('Identical to demo')`);
    const second = await evaluate(killLeader);
    await until('without a majority the page says so', `${text('link')}.includes('2 of 3 coordinators are down')`);
    await evaluate(`${button(`Restart ${second}`)}.click()`);
    await until('the cluster recovers', `/leader, term/.test(${text('machines')}) && ${text('link')} === ''`);
    await evaluate(begin('too-many', 20_000, { partitions: 10_000 }));
    await until('a run with more partitions than the page can hold is refused', `${text('start')}.includes('partitions must be between 1 and 200')`);
    await evaluate(`${button('Cancel')}.click()`);
    await send('Emulation.setDeviceMetricsOverride', { width: 360, height: 740, deviceScaleFactor: 2, mobile: true });
    await until('nothing sticks out at phone width', 'innerWidth === 360 && document.documentElement.scrollWidth <= 360');
}

const profile = await mkdtemp(join(tmpdir(), 'freshet-smoke-'));
try {
    const given = process.env.SMOKE_URL;
    const demo = process.argv[2] === 'demo';
    const mock = fileURLToPath(new URL('../mock/server.mjs', import.meta.url));
    const url = given ?? `${await start(process.execPath, [mock], /(http:\S+)/, { PORT: '0', MOCK_DEMO: '0', MOCK_RATE: '12000', ...(demo && { MOCK_PAGE: '../dist-demo/' }) })}/`;
    const flags = ['--headless', '--no-sandbox', '--remote-debugging-port=0', `--user-data-dir=${profile}`, '--window-size=1280,800', 'about:blank'];
    const browser = await connect(await start(findBrowser(), flags, /DevTools listening on (\S+)/));
    await (demo ? demoStory(browser, url) : story(browser, url, !given));
} catch (e) {
    failures.push(e.message);
}
// The browser first: a page whose server is gone would complain about it.
for (const child of children.reverse()) {
    child.removeAllListeners('exit');
    if (child.exitCode === null) await new Promise((resolve) => child.on('exit', resolve).kill());
}
await rm(profile, { recursive: true, force: true, maxRetries: 5 });
for (const f of failures) console.error(`FAILED  ${f}`);
process.exit(failures.length ? 1 : 0);
