const { test } = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const vm = require('node:vm');

function load(origin) {
    const requests = [];
    const window = {
        location: new URL(origin),
        localStorage: { getItem: () => null },
        fetch: async url => {
            requests.push(url);
            return { json: async () => ({ success: true }) };
        },
        // 不渲染提示
        document: { readyState: 'loading', addEventListener() {} }
    };
    window.window = window;
    const context = vm.createContext(window);
    vm.runInContext(readFileSync(require.resolve('../js/api.js'), 'utf8'), context);
    vm.runInContext(readFileSync(require.resolve('../js/lib/diaryApi.js'), 'utf8'), context);
    return { window, requests };
}

for (const origin of ['http://192.168.1.8:8080', 'https://preview.pages.dev',
    'https://instapix.icu.example.org', 'https://instapix.icu:8443', 'http://instapix.icu', 'file:///diary.html']) {
    test(origin + ' blocks API and streams without network access', async () => {
        const { window, requests } = load(origin);
        const res = await window.api('/diary', 'POST', { content: 'marker' });
        assert.deepEqual(requests, []);
        assert.equal(res.success, false);
        assert.match(res.msg, /未配置/);
        await assert.rejects(window.apiFetch('/upload', { method: 'POST' }));
        const events = [];
        await window.DiaryApi.badelineChatStream('test', [], {}, e => events.push(e.type));
        assert.deepEqual(events, ['error']);
        assert.deepEqual(requests, []);
    });
}

for (const [origin, target] of [
    ['http://localhost:8000', 'http://localhost:8888'],
    ['http://127.0.0.1:8000', 'http://localhost:8888'],
    ['https://instapix.icu', 'https://api.instapix.icu'],
    ['https://www.instapix.icu', 'https://api.instapix.icu']
]) {
    test(origin + ' routes ordinary and streaming requests to ' + target, async () => {
        const { window, requests } = load(origin);
        await window.api('/diary', 'POST', {});
        await window.apiFetch('/diary/companion/stream');
        assert.deepEqual(requests, [target + '/diary', target + '/diary/companion/stream']);
    });
}
