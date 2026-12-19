// 与 WebMVCConfig / MemorialSceneWebSocketConfig 的来源白名单保持一致。
// 未配置的预览域名不携带凭据发请求，也不回落到页面自身的 origin。
function resolveApiBase(loc) {
    if (loc.origin === 'https://instapix.icu' || loc.origin === 'https://www.instapix.icu') {
        return 'https://api.instapix.icu';
    }
    if (loc.protocol === 'http:' && (loc.hostname === 'localhost' || loc.hostname === '127.0.0.1')) {
        return 'http://localhost:8888';
    }
    return '';
}

const BASE_URL = resolveApiBase(location);
const API_UNAVAILABLE = '当前站点未配置后端，网络功能已停用。请使用 localhost 或正式站点。';
if (!BASE_URL) {
    document.addEventListener('DOMContentLoaded', () => {
        const notice = document.createElement('div');
        notice.setAttribute('role', 'status');
        notice.style.cssText = 'position:fixed;top:0;inset-inline:0;z-index:2147483647;padding:6px;background:#30253f;color:white;text-align:center;font:14px/1.5 sans-serif;pointer-events:none';
        notice.textContent = API_UNAVAILABLE;
        document.body.appendChild(notice);
    });
}

// 普通请求、上传和 POST 流使用同一个出口。静态音视频资源仍由页面自己加载。
// 日记页包含延时分析和流式重试。捕获打开页面时的凭据，换号后禁止旧页借用新令牌。
let diarySessionToken;
function apiFetch(path, options) {
    if (diarySessionToken !== undefined && (!diarySessionToken ||
        diarySessionToken !== localStorage.getItem('token') ||
        options?.headers?.Authorization !== diarySessionToken)) {
        return Promise.reject(new Error('登录状态已改变'));
    }
    if (!BASE_URL) return Promise.reject(new Error(API_UNAVAILABLE));
    return fetch(BASE_URL + path, options);
}

function newClientMsgId() {
    try {
        if (window.crypto && typeof crypto.randomUUID === 'function') return crypto.randomUUID();
    } catch (e) { /* 老浏览器回落 */ }
    return 'c' + Date.now().toString(36) + Math.random().toString(36).slice(2, 10);
}

function api(path, method, body, timeoutMs) {
    if (!BASE_URL) return Promise.resolve({ success: false, msg: API_UNAVAILABLE });
    method = (method || 'GET').toUpperCase();
    // 聊天发送自动带客户端消息 ID：后端用它做弱网重试/双击幂等
    if (method === 'POST' && path.split('?')[0] === '/chat'
        && body && typeof body === 'object' && !Array.isArray(body)
        && body.content && !body.clientMsgId) {
        body = Object.assign({}, body, { clientMsgId: newClientMsgId() });
    }
    const options = {
        method: method,
        headers: { 'Content-Type': 'application/json' }
    };
    const token = localStorage.getItem('token');
    if (token) options.headers['Authorization'] = token;
    if (body) options.body = JSON.stringify(body);
    if (timeoutMs) options.signal = AbortSignal.timeout(timeoutMs);
    return apiFetch(path, options)
        .then(r => {
            // 即使网关返回 HTML，也要区分明确拒绝和断网，避免用离线身份回读。
            if (path === '/users/currentUser' && (r.status === 401 || r.status === 403)) {
                return { success: false, msg: '登录失效或没有权限', code: r.status };
            }
            return r.json();
        })
        .catch(() => ({ success: false, msg: '网络错误', networkError: true }));
}

function escHtml(str) {
    return String(str || '').replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;');
}

function formatDate(ts) {
    if (!ts) return '';
    const d = new Date(ts);
    return `${d.getFullYear()}-${String(d.getMonth()+1).padStart(2,'0')}-${String(d.getDate()).padStart(2,'0')}`;
}

function showToast(msg, type) {
    let el = document.getElementById('__toast');
    if (!el) {
        el = document.createElement('div');
        el.id = '__toast';
        el.className = 'toast';
        document.body.appendChild(el);
    }
    el.textContent = msg;
    el.className = `toast ${type || 'info'} show`;
    clearTimeout(el._timer);
    el._timer = setTimeout(() => el.classList.remove('show'), 2500);
}

// ===== berry wallet: 后端 ms_sys_user.berry 为权威值，localStorage 仅作同步缓存 =====
function berryBalance() {
    if (localStorage.getItem('berryBalance') === null) {
        // 首次访问（还没从后端同步过）：用旧本地口径兜底，syncBerryBalance 后会被后端值覆盖
        const init = Math.max(parseInt(localStorage.getItem('diarySaveCount') || '0'), 0);
        localStorage.setItem('berryBalance', String(init));
    }
    return parseInt(localStorage.getItem('berryBalance') || '0');
}
function emitBerriesChange(balance) {
    window.dispatchEvent(new CustomEvent('berries:change', { detail: { balance: balance } }));
}
/** 从后端拉取权威余额并刷新本地缓存（me/日记/商店等页面加载时调用） */
function syncBerryBalance() {
    if (!localStorage.getItem('token')) return Promise.resolve(null);
    return api('/users/berry', 'GET').then(res => {
        if (res.success && res.data && typeof res.data.berry === 'number') {
            localStorage.setItem('berryBalance', String(res.data.berry));
            emitBerriesChange(res.data.berry);
        }
        return res;
    });
}
/**
 * 领取草莓籽奖励：服务端按 6 小时冷却发放；同一批次编号重复提交是幂等的。
 * 返回 { ok, granted, alreadyGranted, anonymous }：
 *   ok             请求是否成功到达服务端（网络错误/5xx 为 false，调用方应保留状态下次重试）
 *   granted        本次是否真的 +1（冷却期内为 false）
 *   alreadyGranted 这一批此前已经发放过（响应丢失后重试）：调用方应按「已结算」收尾，不再重试
 *   anonymous      未登录，本地玩法照旧但没有奖励
 */
function claimSeedBerry(batchId) {
    if (!localStorage.getItem('token')) return Promise.resolve({ ok: true, granted: false, alreadyGranted: false, anonymous: true });
    return api('/users/berry/seed-claim', 'POST', { batchId: batchId || '' }, 8000).then(res => {
        if (res && res.data && typeof res.data.berry === 'number') {
            localStorage.setItem('berryBalance', String(res.data.berry));
            emitBerriesChange(res.data.berry);
        }
        return {
            ok: !!(res && res.success),
            granted: !!(res && res.success && res.data && res.data.granted),
            alreadyGranted: !!(res && res.success && res.data && res.data.alreadyGranted),
            anonymous: false
        };
    }).catch(e => {
        console.warn('claimSeedBerry failed:', e);
        return { ok: false, granted: false, alreadyGranted: false, anonymous: false };
    });
}
window.claimSeedBerry = claimSeedBerry;

// ===== 用户级本地状态隔离 =====
// 这些 key 是「某个账号的」数据，存在全局 localStorage 里，换账号不清理就会出现
// 「登录 test 却看到上个账号的明信片署名 / 已点亮的心门」这类串号。
const USER_SCOPED_KEYS = [
    'badelineChatLog', 'badelineDiaryStandInV1', 'berryBalance', 'berryOwned',
    'crystalHeart', 'dailyPostcardCache', 'diaryChatSessionId', 'diaryFarewell',
    'diaryLastSaveDate', 'diarySaveCount', 'diarySnapshots', 'diaryStreak',
    'heartCrystalDay', 'heartDoorHearts', 'heartDoorLit', 'heartDoorSplit',
    'lastEmotion', 'madeline_emotion', 'mirrorBroken', 'dreamDash',
    'pmLastVisit', 'postcardDate',
    // 草莓籽：籽的位置/收集进度属于「这台设备上的这个账号」，换号必须清掉，
    // 否则新账号会继承上一个人的已收集进度。同账号登录不会触发清理（bindAccount 只在切号时清）。
    'seedState_v2'
];
/** 纯展示/缓存类：登出即作废，避免下一个账号看到上一个人的明信片 */
const SESSION_DISPLAY_KEYS = ['diaryIdentity', 'dailyPostcardCache', 'postcardDate', 'pmLastVisit',
                              'lastEmotion', 'madeline_emotion'];

function clearUserScopedStorage() {
    USER_SCOPED_KEYS.forEach(k => localStorage.removeItem(k));
}

/**
 * 登录成功后绑定账号指纹。账号变化时清掉上一个账号的全部本地状态。
 * 无 __account（老数据）时用昵称差异兜底判断，覆盖「历史残留 + 直接换号登录」。
 */
function bindAccount(account, nickname) {
    const prevAccount = localStorage.getItem('__account');
    const prevNick = localStorage.getItem('nickname');
    const switched = prevAccount
        ? prevAccount !== account
        : !!(prevNick && nickname && prevNick !== nickname);
    if (switched) clearUserScopedStorage();
    localStorage.setItem('__account', account || '');
}

/** 登出：只作废展示缓存，保留本地游戏进度，同账号回来仍可续上 */
function clearSessionDisplayStorage() {
    SESSION_DISPLAY_KEYS.forEach(k => localStorage.removeItem(k));
    // 明信片改成按账号分键存（dailyPostcardCache::<account>），上面那条全局键已经删不到东西了，
    // 这里把整族一起清掉，保证登出后这台设备上不残留任何人当天的明信片正文
    try {
        const stale = [];
        for (let i = 0; i < localStorage.length; i++) {
            const k = localStorage.key(i);
            if (k && k.indexOf('dailyPostcardCache::') === 0) stale.push(k);
        }
        stale.forEach(k => localStorage.removeItem(k));
    } catch (e) { /* 隐私模式：静默降级 */ }
}

/**
 * 一次性迁移历史串号数据：老版本没有 __account，且登出只清 token/nickname，
 * 所以本地可能留着上一个账号的明信片署名、心门进度等。升级后首次加载直接清空并按当前账号重建。
 * 之后 __account 存在即跳过；currentUser 失败（网络错误/token 无效）时不动数据，避免误删。
 */
(function reconcileAccountOnce() {
    if (localStorage.getItem('__account')) return;
    const token = localStorage.getItem('token');
    if (!token) return;
    api('/users/currentUser', 'GET', null, 5000).then(res => {
        if (localStorage.getItem('token') !== token || !res?.success || !res.data?.account) return;
        clearUserScopedStorage();
        localStorage.setItem('__account', res.data.account || '');
        if (diarySessionToken === undefined) location.reload();
    }).catch(() => {});
})();
