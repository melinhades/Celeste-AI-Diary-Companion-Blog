// 日记本所有页共享一个草稿。键只由服务端确认的用户 ID 决定，
// 同名账号、残留的 __account 和无归属的 jbook-* 均不能用来认领草稿。
window.mountDiaryDraft = function (book, status, cancelEdit) {
    const token = localStorage.getItem('token');
    const inputs = [...book.querySelectorAll('input, textarea')];
    const title = book.querySelector('#titleInput');
    const body = book.querySelector('#contentInput');
    const extras = inputs.filter(el => el !== title && el !== body);
    let ownerId;
    let key, timer, lastStored = null, editId = null;
    let revision = 0, dirty = false, closed = false;
    let clearedAt = -1;
    let requestId = newClientMsgId();

    function report(message, error = false) {
        cancelEdit.hidden = !editId;
        if (status.textContent !== message) status.textContent = message;
        status.classList.toggle('error', error);
    }

    function current() {
        return !closed && !!token && localStorage.getItem('token') === token;
    }

    // 断网时只能使用同一登录凭据此前验证过的 ID，不复制或记录 token。
    async function resolveUser() {
        let fingerprint;
        if (window.crypto?.subtle) {
            const bytes = new TextEncoder().encode(token);
            fingerprint = btoa(String.fromCharCode(...new Uint8Array(await crypto.subtle.digest('SHA-256', bytes))));
        }
        if (!current()) return;
        const result = await api('/users/currentUser', 'GET', null, 5000);
        if (!current()) return;
        if (result.success && result.data?.id) {
            const id = String(result.data.id);
            if (fingerprint) {
                try { localStorage.setItem('diaryIdentity', JSON.stringify({ fingerprint, id })); }
                catch (_) { /* 写入失败仍可在本次已验证的会话内编辑 */ }
            }
            return id;
        }
        if (fingerprint && result.networkError) {
            const saved = JSON.parse(localStorage.getItem('diaryIdentity') || 'null');
            if (saved?.fingerprint === fingerprint) return saved.id;
        }
        localStorage.removeItem('diaryIdentity');
    }

    function populate(values) {
        for (const input of inputs) {
            input.value = values[input.dataset.tk] || '';
            input.__tfxRefresh?.();
        }
    }

    async function restore() {
        inputs.forEach(el => { el.readOnly = true; el.autocomplete = 'off'; });
        report('正在确认草稿归属…');
        try {
            const id = await resolveUser();
            if (!current()) return false;
            if (!id) {
                report('无法确认账号，请联网刷新或重新登录', true);
                return false;
            }
            ownerId = id;
            key = 'diaryDraft:v1:' + id;
            lastStored = localStorage.getItem(key);
            if (lastStored !== null) {
                const saved = JSON.parse(lastStored);
                populate(saved.fields);
                editId = saved.editId;
                requestId = saved.version || newClientMsgId();
                report(editId ? '已恢复本机编辑草稿' : '已恢复本机草稿');
            } else {
                report('');
            }
            inputs.forEach(el => { el.readOnly = false; });
            return true;
        } catch (_) {
            key = null;
            report('无法读取草稿，请检查浏览器存储后刷新', true);
            return false;
        }
    }

    // 同一账号的其他标签页写入过时保留其版本，不用当前旧页覆盖。
    function conflicts() {
        if (localStorage.getItem(key) === lastStored) return false;
        report('另一页已更改草稿，请复制当前内容后刷新', true);
        return true;
    }

    function persist(value) {
        try {
            if (conflicts()) return false;
            if (value === null) localStorage.removeItem(key);
            else localStorage.setItem(key, value);
            lastStored = value;
            dirty = false;
            return true;
        } catch (_) {
            report('本机保存失败，请复制内容备份', true);
            return false;
        }
    }

    function flush() {
        clearTimeout(timer);
        if (closed || !key || !dirty) return;
        const fields = Object.fromEntries(inputs.map(el => [el.dataset.tk, el.value]));
        const empty = !editId && !Object.values(fields).some(Boolean);
        const value = empty ? null : JSON.stringify({ fields, editId, version: requestId });
        if (persist(value)) report(empty ? '' : '草稿已存本机');
    }

    function changed() {
        if (!current() || !key) return;
        revision++;
        requestId = newClientMsgId();
        if (!editId && inputs.every(input => !input.value)) clearedAt = revision;
        dirty = true;
        clearTimeout(timer);
        report('正在保存草稿…');
        timer = setTimeout(flush, 250);
    }

    function checkSession() {
        if (closed || current()) return;
        // flush 只使用挂载时绑定的旧账号键，不能在这里重新解析归属。
        flush();
        closed = true;
        document.documentElement.hidden = true;
        populate({});
        location.replace(localStorage.getItem('token') ? 'index.html' : 'login.html');
    }

    function text() {
        if (!key || !current()) return '';
        return [body.value.trim(), extras.map(el => el.value.trim()).filter(Boolean).join('\n')]
            .filter(Boolean).join('\n\n');
    }

    function beginSave() {
        if (!current() || !key || title.readOnly) return;
        if (conflicts()) return;
        if (lastStored === null) dirty = true;
        flush();
        const payload = { requestId, title: title.value.trim() || '无题', content: text() };
        if (editId) payload.id = editId;
        // DiaryServiceImpl 对超长内容直接截断。不能将截断后的响应视作整份草稿已同步。
        if (payload.title.length > 255 || payload.content.length > 5000) {
            report('标题最多 255 字符，正文与手账合计最多 5000 字符', true);
            return;
        }
        report('同步中…');
        return { revision, payload };
    }

    function acknowledge(sent, id) {
        if (!current()) return;
        if (revision !== sent.revision) {
            // 继续写同一篇时，下次保存应更新刚创建的记录。
            if (clearedAt <= sent.revision) editId = sent.payload.id || id;
            dirty = true;
            flush();
            if (!dirty) report('已同步上一版，新改动已存本机');
            return;
        }
        if (!persist(null)) {
            // 本机状态冲突时不清屏，也不要让重试重复创建已入库的记录。
            editId = sent.payload.id || id;
            return;
        }
        editId = null;
        populate({});
        report('已同步');
    }

    function openEntry(entry) {
        if (!key || !current()) return false;
        if (dirty || lastStored !== null) {
            if (String(editId) !== String(entry.id)) showToast('请先保存当前草稿，再编辑其他日记', 'info');
            return false;
        }
        requestId = newClientMsgId();
        editId = entry.id;
        populate({ [title.dataset.tk]: entry.title, [body.dataset.tk]: entry.content });
        // 仅查看尚未动笔时，不持久化一份可能过期的副本。
        report('正在编辑已有日记');
        return true;
    }

    cancelEdit.addEventListener('click', () => {
        if (!current() || !editId || cancelEdit.disabled) return;
        if ((dirty || lastStored) && !confirm('放弃本机未同步的修改？已保存到书架的日记不会删除。')) return;
        if (!current() || !persist(null)) return;
        clearTimeout(timer);
        editId = null;
        populate({});
        report('');
    });

    inputs.forEach(input => input.addEventListener('input', changed));
    window.addEventListener('pagehide', flush);
    window.addEventListener('pageshow', checkSession);
    window.addEventListener('storage', checkSession);
    document.addEventListener('visibilitychange', () => {
        checkSession();
        if (document.hidden) flush();
    });
    function failed() {
        report(dirty ? '同步失败，本机尚未保存，请复制备份' : '同步失败，草稿已存本机，请重试', true);
    }

    return { ready: restore(), owner: () => current() && key ? ownerId : null, current, text, beginSave, acknowledge, openEntry, failed };
};
