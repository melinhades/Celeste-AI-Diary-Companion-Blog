(function() {
    diarySessionToken = localStorage.getItem('token');
    if (!diarySessionToken || diarySessionToken === 'dev-bypass') {
        location.replace('login.html');
        return;
    }
    // ===== Celeste 日记本（红书封面 + 单页内页） =====
    const BOOK_PAGES = [
        { src: 'Atlases/Journal/cover.png', cover: true, fields: [] },
        { src: 'Atlases/Journal/page.png', fields: [
                { kind: 'line', id: 'titleInput', x: .12, y: .13, w: .76, h: .058, ph: '想去爬的那座山…' },
                { kind: 'area', id: 'contentInput', x: .12, y: .225, w: .76, h: .56, ph: '从小步开始。今天发生了什么…' } ] },
        { src: 'Atlases/Journal/page.png', fields: [
                { kind: 'area', x: .12, y: .13, w: .76, h: .26, ph: '把大目标拆成能做到的小步…' },
                { kind: 'area', x: .12, y: .44, w: .76, h: .18, ph: '想起来会笑的回忆…' } ] },
        { src: 'Atlases/Journal/page.png', fields: [
                { kind: 'area', x: .12, y: .13, w: .76, h: .26, ph: '想对自己慢慢说的话…' },
                { kind: 'area', x: .12, y: .44, w: .76, h: .18, ph: '想谢的人、想谢的小事、想谢的自己…' },
                { kind: 'area', x: .12, y: .67, w: .76, h: .18, ph: '弄丢了，但没忘记…' } ] }
    ];
    const bookEl = document.getElementById('journalBook');
    const dotsBox = document.getElementById('bookDots');
    const pageEls = [];
    const pageNames = ['封面', '日记', '目标与回忆', '给自己的话'];
    const writingBar = document.getElementById('writingBar');
    const lastField = new Map();
    const desktop = matchMedia('(min-width: 900px)');
    let bookCur = 0, bookBusy = false;

    BOOK_PAGES.forEach((p, pi) => {
        const el = document.createElement('div');
        el.className = 'book-page';
        if (p.cover) { el.id = 'bookCover'; el.classList.add('book-cover'); }
        const img = document.createElement('img');
        img.src = p.src;
        img.alt = '日记本第 ' + (pi + 1) + ' 页';
        el.appendChild(img);
        p.fields.forEach((f, fi) => {
            const key = 'jbook-' + pi + '-' + fi;
            const pos = node => {
                node.style.left = (f.x * 100) + '%';
                node.style.top = (f.y * 100) + '%';
                node.style.width = (f.w * 100) + '%';
                node.style.height = ((f.h || .04) * 100) + '%';
            };
            const node = document.createElement(f.kind === 'area' ? 'textarea' : 'input');
            pos(node);
            if (f.ph) node.placeholder = f.ph;
            if (f.id) node.id = f.id;
            node.dataset.tk = key;
            el.appendChild(node);
        });
        if (pi > 0) el.style.display = 'none';
        bookEl.appendChild(el);
        pageEls.push(el);
        const d = document.createElement('span');
        d.tabIndex = 0;
        d.setAttribute('role', 'button');
        d.setAttribute('aria-label', pageNames[pi]);
        d.title = pageNames[pi];
        d.addEventListener('click', () => bookGoto(pi));
        dotsBox.appendChild(d);
    });
    dotsBox.children[0].classList.add('on');
    dotsBox.children[0].setAttribute('aria-current', 'page');
    const cancelEdit = document.getElementById('cancelDiaryEdit');
    const draft = mountDiaryDraft(bookEl, document.getElementById('draftStatus'), cancelEdit);
    const preference = document.getElementById('companionPreference');
    const preferenceStatus = document.getElementById('preferenceStatus');
    const preferenceKey = () => 'diaryPreference:v1:' + draft.owner();
    const localDay = () => new Date().toDateString();

    const pauseButtons = document.querySelectorAll('.pause-companion');
    const pauseKey = () => 'diaryPaused:v1:' + draft.owner();
    let paused = false;
    let pauseEpoch = 0;
    let once = null;
    let activeAutoReply = null;

    function canAnalyze(epoch = pauseEpoch) {
        return epoch === pauseEpoch && !paused && !!draft.owner();
    }

    function syncPause() {
        const owner = draft.owner();
        let next = !owner;
        try {
            if (owner) next = localStorage.getItem(pauseKey()) === '1';
        } catch {
            next = true;
        }
        for (const button of pauseButtons) {
            button.disabled = !owner;
            button.setAttribute('aria-pressed', String(next));
            button.textContent = next ? '恢复陪写' : '暂停陪写';
            button.title = next ? '恢复后，继续输入会再次发送当前草稿' : '暂停本机自动回复和保存时的新分析，仍可主动聊天';
        }
        document.getElementById('writingHint').textContent = next ? '已暂停 · 保存不触发新分析' : 'Alt + ← → 翻页';
        if (next === paused) return;
        paused = next;
        pauseEpoch++;
        if (paused) {
            clearTimeout(aiJudgeTimer);
            clearTimeout(companionState.pauseTimer);
            clearTimeout(companionState.silentRetryTimer);
            clearTimeout(pauseTimer);
            companionState.pendingPreRunRestart = false;
            companionState.pendingCatchup = false;
            companionState.lastKeyTs = 0;
            companionState.keyEvents = [];
            companionState.keyIntervals = [];
            activeAutoReply?.abort();
            window.hideGameDialog?.();
            proactiveEventSource?.close();
            proactiveEventSource = null;
        } else {
            companionState.preRunTriggered = false;
            subscribeProactiveStream();
        }
    }
    for (const button of pauseButtons) {
        button.onclick = () => {
            if (!draft.owner()) return;
            try {
                if (paused) localStorage.removeItem(pauseKey());
                else localStorage.setItem(pauseKey(), '1');
            } catch {
                showToast('未能更改陪写状态，请检查浏览器存储', 'error');
                return;
            }
            syncPause();
            showToast(paused ? '已暂停自动陪写，仍可主动聊天' : '已恢复陪写，继续输入会发送当前草稿', 'success');
        };
    }

    function readPreference() {
        if (!draft.owner()) return {};
        try {
            return JSON.parse(localStorage.getItem(preferenceKey())) || {};
        } catch {
            return {};
        }
    }

    function refreshPreference() {
        const saved = readPreference();
        const { value, style, temporary: today } = CompanionPreference.resolve(saved, localDay());
        preference.value = once ? 'listen_once' : value;
        preference.disabled = !draft.owner();
        preferenceStatus.textContent = today ? (saved.listen ? '明天恢复倾听' : '明天恢复默认') : '';
        if (once) preferenceStatus.textContent = '仅下一条回复 · 本页有效';
        return once ? 'listen' : style;
    }

    function savePreference(value) {
        if (!draft.owner()) return;
        try {
            once = value === 'listen_once' ? {} : null;
            if (once) return refreshPreference();
            if (value === 'default') localStorage.removeItem(preferenceKey());
            else {
                const saved = CompanionPreference.choose(readPreference(), value, localDay());
                localStorage.setItem(preferenceKey(), JSON.stringify(saved));
            }
            refreshPreference();
        } catch {
            refreshPreference();
            preferenceStatus.textContent = '偏好未保存，请检查本机存储';
        }
    }
    preference.onchange = () => savePreference(preference.value);
    draft.ready.then(() => {
        refreshPreference();
        syncPause();
        if (canAnalyze()) subscribeProactiveStream();
    });
    window.addEventListener('storage', e => {
        if (e.key === pauseKey() || e.key === 'token' || !e.key) syncPause();
        if (e.key === preferenceKey() || e.key === 'token' || !e.key) refreshPreference();
    });
    window.addEventListener('focus', () => { refreshPreference(); if (draft.owner()) syncPause(); });
    preference.addEventListener('pointerdown', refreshPreference);
    let detectionSnapshot = null;
    window.readCurrentDiaryText = () => canAnalyze() ? (detectionSnapshot || draft.text()) : '';
    // ===== 日记图案：每写一篇日记多一个，7 个 Celeste 图标按固定顺序 =====
    const JOURNAL_STAMPS = ['farewell', 'flag', 'goldberry', 'goldheart', 'heart', 'cassettes', 'assist'];
    // 署名是「当前登录用户」的身份，不是每日文案的一部分。
    // 以前它跟着 dailyPostcardCache::<account> 一起按天缓存，改了昵称当天不生效；
    // 接口 403 / 冷启动超时时，整条兜底链还会一路掉到 Traveler，看着就像没写名字。
    // 统一以 localStorage.nickname 为准；缺了就单独向 /users/currentUser 要一次并回写。
    function postcardDisplayName(fallback) {
        return (localStorage.getItem('nickname') || '').trim()
            || (fallback || '').trim() || 'Traveler';
    }
    (function warmPostcardName() {
        if ((localStorage.getItem('nickname') || '').trim()) return;
        api('/users/currentUser', 'GET', null, 4000).then(function (res) {
            const d = res && res.success ? res.data : null;
            const n = d && (d.nickname || d.account);
            if (!n || !draft.current()) return;
            const v = String(n).trim();
            localStorage.setItem('nickname', v);
            const cover = document.querySelector('.cover-pc-to .name');
            if (cover) cover.textContent = v;
            const pop = document.getElementById('postcardName');
            if (pop) pop.textContent = v;
        }).catch(function () {});
    })();

    let renderCoverStamps = function () {};
    // 封面明信片的刷新入口：弹窗拿到数据后再调一次，保证两处永远是同一份文案
    let applyCoverPostcard = function () {};
    // 只重量字号不换文案：书宽由 fitBook() 在图片加载后才定下来，定宽度前量出来的字号是错的
    let refitCoverPostcard = function () {};
    const coverEl = document.getElementById('bookCover');
    if (coverEl) {
        // 日期写在 cover 上（Renogare，每天刷新）
        const dateEl = document.createElement('div');
        dateEl.className = 'cover-date';
        const d = new Date();
        const MONTHS = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];
        dateEl.textContent = MONTHS[d.getMonth()] + ' ' + d.getDate() + ', ' + d.getFullYear();
        coverEl.appendChild(dateEl);

        // 贴一张当天明信片：用户名位置照搬每日明信片（#postcard-to）
        const pcEl = document.createElement('div');
        pcEl.className = 'cover-postcard';
        const pcImg = document.createElement('img');
        pcImg.src = 'celeste-gui/postcard.webp';
        pcImg.alt = 'postcard';
        pcEl.appendChild(pcImg);

        const pcTo = document.createElement('div');
        pcTo.className = 'cover-pc-to';
        const pcName = document.createElement('span');
        pcName.className = 'name';
        pcName.textContent = postcardDisplayName('');
        pcTo.appendChild(pcName);
        pcEl.appendChild(pcTo);

        const pcMsg = document.createElement('div');
        pcMsg.className = 'cover-pc-msg';
        // 原来只放一个「…」：生成要等一次 LLM（线上跨境 5~15 秒），这段时间封面等于空着
        pcMsg.textContent = '正在写今天的明信片…';
        pcEl.appendChild(pcMsg);
        coverEl.appendChild(pcEl);

        // 封面和弹窗读的是同一个 getDailyPostcard()，文案天然一致；差别只在字号——
        // 封面卡片宽度只有弹窗的三分之一，70 词直接按 3.4cqw 铺进去会溢出 bottom:15%，
        // 被 .cover-pc-msg 的 overflow:hidden 从中间切断，看起来就像「字没出来」。
        // 所以拿到文案后再按容器量一次，缩到整段装得下为止。
        let coverPostcardText = '';
        const paintCoverPostcard = function (pc) {
            if (!pc) return;
            // 名字兜底链：后端署名 → 本地昵称 → Traveler。
            // 少这一层的话，userName 一旦是空串就会把建卡时写好的名字覆盖成空白，
            // 明信片上只剩印着的 "To:"（历史缓存里出现过这个形态）
            pcName.textContent = postcardDisplayName(pc.userName);
            coverPostcardText = pc.message || '';
            pcMsg.style.fontSize = '';
            // fitPostcardFont 是「量一次再清空」的测量函数（弹窗那边量完要自己逐字打出来），
            // 所以量完必须把正文补回去，否则封面就被清成空白了
            fitPostcardFont(pcMsg, coverPostcardText);
            pcMsg.textContent = coverPostcardText;
        };
        applyCoverPostcard = paintCoverPostcard;
        refitCoverPostcard = function () {
            if (!coverPostcardText) return;
            pcMsg.style.fontSize = '';
            fitPostcardFont(pcMsg, coverPostcardText);
            pcMsg.textContent = coverPostcardText;
        };

        getDailyPostcard().then(paintCoverPostcard).catch(() => {
            // 之前没有 catch：请求一旦 reject，封面就永远停在「…」
            paintCoverPostcard({
                userName: localStorage.getItem('nickname') || 'Traveler',
                message: 'A brand new day. Be gentle with yourself.'
            });
        });

        // 窗口缩放后 cqw 会变，但 fitPostcardFont 写进去的是 px，不会自己跟着变，重新量一遍
        let coverFitTimer = null;
        window.addEventListener('resize', () => {
            clearTimeout(coverFitTimer);
            coverFitTimer = setTimeout(refitCoverPostcard, 150);
        });
        // 图案：已得数量 = diarySaveCount（最多 8 个），按 STAMP_LAYOUT 固定位置贴
        const STAMP_LAYOUT = [
            { size: 796, bottom: 49, left: 11, rot: -3 },
            { size: 564, bottom: 74, left: 22, rot: -3 },
            { size: 868, bottom: 26, left: 70, rot: 27 },
            { size: 862, bottom: 22, left: 1, rot: 32 },
            { size: 677, bottom: 69, left: 52, rot: 0 },
            { size: 493, bottom: 18, left: 55, rot: -5 },
            { size: 1000, bottom: 73, left: 21, rot: 0 }
        ];
        const stampsBox = document.createElement('div');
        stampsBox.className = 'cover-stamps';
        stampsBox.style.cssText = 'position:absolute;left:0;bottom:0;width:100%;height:100%;transform:none;display:block;pointer-events:none;z-index:3;';
        coverEl.appendChild(stampsBox);
        renderCoverStamps = function () {
            const n = Math.min(parseInt(localStorage.getItem('diarySaveCount') || '0'), JOURNAL_STAMPS.length);
            stampsBox.innerHTML = '';
            for (let i = 0; i < n; i++) {
                const c = STAMP_LAYOUT[i];
                if (!c) continue;
                const im = document.createElement('img');
                im.src = 'celeste-journal/' + JOURNAL_STAMPS[i] + '.png';
                im.alt = JOURNAL_STAMPS[i];
                im.style.cssText = 'position:absolute;left:' + c.left + '%;bottom:' + c.bottom + '%;width:' + c.size + 'px;height:auto;display:block;transform:translateX(-50%) rotate(' + c.rot + 'deg);filter:drop-shadow(0 2px 3px rgba(60,15,5,.45));';
                stampsBox.appendChild(im);
            }
        };
        renderCoverStamps();
        coverEl.addEventListener('click', () => {
            if (bookCur === 0) { bookGoto(1); }
        });
    }
    // 底部圆点旁的白色"下一页"箭头（游戏同款）
    const dotNext = document.createElement('button');
    dotNext.className = 'dot-next';
    dotNext.title = '下一页';
    const dotNextImg = document.createElement('img');
    dotNextImg.src = 'Atlases/Journal/poemArrow.png';
    dotNextImg.alt = '下一页';
    dotNext.appendChild(dotNextImg);
    dotNext.addEventListener('click', () => bookGoto((bookCur + 1) % pageEls.length));
    dotsBox.appendChild(dotNext);
    // ===== 书本尺寸：高度占满屏幕大半，紧挨左侧 =====
    const fitImg = pageEls[0] && pageEls[0].querySelector('img');
    function fitBook() {
        if (!fitImg || !fitImg.naturalWidth) return;
        const h = (window.innerHeight - 60) * 0.88;
        const w = Math.min(window.innerWidth * 0.86, h * fitImg.naturalWidth / fitImg.naturalHeight);
        bookEl.style.width = w + 'px';
        // 书宽变了，封面明信片跟着变宽——之前按旧宽度算出来的 px 字号要重算
        refitCoverPostcard();
    }
    if (fitImg) {
        if (fitImg.complete) fitBook();
        else fitImg.addEventListener('load', fitBook);
        window.addEventListener('resize', fitBook);
    }
    // OuiJournal 的翻页量每秒走 8 个单位，正背面分别做三次缓入缓出。
    const TURN_MS = 250;
    const cubeInOut = x => x < .5 ? 4 * x ** 3 : 1 - 4 * (1 - x) ** 3;
    function reverseSheet() {
        const sheet = document.createElement('img');
        sheet.className = 'book-reverse';
        sheet.alt = '';
        sheet.hidden = true;
        bookEl.appendChild(sheet);
        return sheet;
    }
    const restingBack = reverseSheet();
    const movingBack = reverseSheet();

    function focusField(idx) {
        const field = lastField.get(idx) || pageEls[idx].querySelector('textarea,input') || dotsBox.children[idx];
        field.focus({preventScroll: true});
    }
    bookEl.addEventListener('focusin', e => {
        if (e.target.matches('input,textarea')) lastField.set(bookCur, e.target);
    });
    dotsBox.addEventListener('keydown', e => {
        if (e.isComposing || e.ctrlKey || e.metaKey || e.altKey || e.shiftKey) return;
        if (e.target.matches('span') && ['Enter', ' '].includes(e.key)) {
            e.preventDefault();
            e.target.click();
        } else if (['ArrowLeft', 'ArrowRight'].includes(e.key)) {
            e.preventDefault();
            const start = e.target.matches('span') ? [...dotsBox.children].indexOf(e.target) : bookCur;
            const idx = start + (e.key === 'ArrowLeft' ? -1 : 1);
            if (!bookBusy && pageEls[idx]) {
                dotsBox.children[idx].focus({preventScroll: true});
                bookGoto(idx);
            }
        }
    });
    bookEl.addEventListener('keydown', e => {
        if (!desktop.matches || !e.altKey || e.isComposing || e.ctrlKey || e.metaKey || e.shiftKey ||
            !['ArrowLeft', 'ArrowRight'].includes(e.key)) return;
        e.preventDefault();
        bookGoto(bookCur + (e.key === 'ArrowLeft' ? -1 : 1), true);
    });

    function bookGoto(idx, restoreFocus = false) {
        if (bookBusy || idx === bookCur || idx < 0 || idx >= pageEls.length) return;
        bookBusy = true;
        const from = bookCur;
        const forward = idx > from;
        const faceIndex = Math.min(from, idx);
        const face = pageEls[faceIndex];
        const base = pageEls[Math.max(from, idx)];
        bookCur = idx;
        jpPlay(forward ? 'forward' : 'back');
        dotsBox.children[from].removeAttribute('aria-current');
        dotsBox.children[from].classList.remove('on');
        dotsBox.children[idx].setAttribute('aria-current', 'page');
        dotsBox.children[idx].classList.add('on');
        writingBar.hidden = !idx;
        document.getElementById('writingPage').textContent = pageNames[idx] + '  ·  ' + idx + ' / ' + (pageEls.length - 1);

        // 底页始终撑住书高。只缩放真实纸面，不复制输入框或文字镜像。
        restingBack.hidden = faceIndex === 0;
        if (faceIndex) restingBack.src = BOOK_PAGES[faceIndex - 1].src;
        movingBack.src = BOOK_PAGES[faceIndex].src;
        face.classList.add('turning-face');
        face.inert = base.inert = true;
        base.style.display = face.style.display = '';
        function finish() {
            pageEls[from].style.display = 'none';
            face.style.transform = '';
            face.classList.remove('turning-face');
            face.inert = base.inert = false;
            movingBack.hidden = true;
            restingBack.hidden = idx === 0;
            if (idx) restingBack.src = BOOK_PAGES[idx - 1].src;
            pageEls[idx].querySelectorAll('textarea,input').forEach(n => n.__tfxRefresh?.());
            bookBusy = false;
            if (restoreFocus && document.activeElement === document.body) focusField(idx);
        }
        if (window.matchMedia('(prefers-reduced-motion: reduce)').matches) {
            finish();
            return;
        }
        function draw(progress) {
            const scale = (forward ? 1 : -1) * (1 - 2 * progress);
            face.style.transform = 'scaleX(' + cubeInOut(Math.max(0, scale)) + ')';
            movingBack.hidden = scale >= 0;
            movingBack.style.transform = 'scaleX(' + -cubeInOut(Math.max(0, -scale)) + ')';
        }
        draw(0);
        let start;
        function tick(now) {
            if (start === undefined) start = now;
            const progress = (now - start) / TURN_MS;
            if (progress >= 1) return finish();
            draw(progress);
            requestAnimationFrame(tick);
        }
        requestAnimationFrame(tick);
    }

    // 侧面箭头已移除，翻页只靠底部圆点 + 底部白箭头
    const bookPrevBtn = document.getElementById('bookPrev');
    const bookNextBtn = document.getElementById('bookNext');
    if (bookPrevBtn) bookPrevBtn.addEventListener('click', () => bookGoto((bookCur - 1 + pageEls.length) % pageEls.length));
    if (bookNextBtn) bookNextBtn.addEventListener('click', () => bookGoto((bookCur + 1) % pageEls.length));
    const avatarMap = {
        '默认': 'celeste-portraits/madeline/normal00.png',
        '不安': 'celeste-portraits/madeline/panic00.png',
        '惊讶': 'celeste-portraits/madeline/surprised00.png',
        '怨恨': 'celeste-portraits/madeline/angry00.png',
        '不开心': 'celeste-portraits/madeline/sad00.png',
        '可爱': 'celeste-portraits/madeline/peaceful00.png',
        '无语': 'celeste-portraits/madeline/deadpan00.png'
    };
    const PORTRAIT_FRAMES = { normal: 7, panic: 5, surprised: 7, angry: 7, sad: 7, peaceful: 4, deadpan: 9 };
    // 情绪口径统一收口到共享层 js/lib/emotion-map.js：
    // 英文键 / 中文别名 → 玛德琳七键 → 页面沿用的中文标签；共享层缺席时原样返回（等价未接入）
    function moodLabel(raw) {
        return window.EmotionMap ? EmotionMap.labelFor('madeline', raw) : raw;
    }
    // 立绘帧循环统一交给 MadelineMood 工具类（句内情绪切换时要随时换帧序）
    function startPortraitAnim(emotion) {
        emotion = moodLabel(emotion);
        if (window.MadelineMood) MadelineMood.startPortrait(gameDialogPortraitImg, emotion);
        else gameDialogPortraitImg.src = avatarMap[emotion] || avatarMap['默认'];
    }
    function stopPortraitAnim() { if (window.MadelineMood) MadelineMood.stopPortrait(); }
    const emotionBgMap = {
        '默认': 'celeste-areas/bg_default.webp',
        '平静': 'celeste-areas/bg_calm.webp',
        '开心': 'celeste-areas/bg_happy.webp',
        '悲伤': 'celeste-areas/bg_sad.webp',
        '愤怒': 'celeste-areas/bg_angry.webp',
        '惊讶': 'celeste-areas/bg_surprised.webp',
        '孤独': 'celeste-areas/bg_lonely.webp',
        '满足': 'celeste-areas/bg_content.webp',
        '希望': 'celeste-areas/bg_hopeful.webp'
    };
    // ===== v2 情绪 → 场景主题映射 =====
    const emotionSceneMap = {
        '默认': '默认',
        '不安': '孤独',
        '惊讶': '惊讶',
        '怨恨': '愤怒',
        '不开心': '悲伤',
        '可爱': '开心',
        '无语': '平静'
    };
    // 暖色场景：原图已经够暖，不叠场景图
    const warmScenes = ['默认', '开心', '满足', '希望'];
    const sceneClassMap = {
        '默认': 'default',
        '平静': 'calm',
        '开心': 'happy',
        '悲伤': 'sad',
        '愤怒': 'angry',
        '惊讶': 'surprised',
        '孤独': 'lonely',
        '满足': 'content',
        '希望': 'hopeful'
    };

    function updateThemeByEmotion(emotion) {
        emotion = moodLabel(emotion);
        const scene = emotionSceneMap[emotion] || emotion || '默认';
        const classes = document.body.classList;
        for (const name of [...classes]) {
            if (name.startsWith('emotion-')) classes.remove(name);
        }
        classes.add('emotion-' + (sceneClassMap[scene] || 'default'));
        setAvatar(emotion);
        if (warmScenes.includes(scene)) {
            emotionBg.classList.remove('show');
            return;
        }
        const bgSrc = emotionBgMap[scene] || emotionBgMap['默认'];
        emotionBg.style.backgroundImage = `url('${bgSrc}')`;
        emotionBg.classList.add('show');
    }
    // ===== DOM 引用 =====
    const wrapper = document.getElementById('madeline-wrapper');
    const floatButton = document.getElementById('madeline-float-button');
    const chatDialog = document.getElementById('madeline-chat-dialog');
    const chatMessages = document.getElementById('chatMessages');
    const chatInput = document.getElementById('chatInput');
    const chatSendBtn = document.getElementById('chatSendBtn');
    const closeChatBtn = document.getElementById('closeChatBtn');
    const quickInputBox = document.getElementById('quickInputBox');
    const quickInput = document.getElementById('quickInput');
    const emotionBg = document.getElementById('emotion-bg');
    const titleInput = document.getElementById('titleInput');
    const contentInput = document.getElementById('contentInput');
    const saveBtn = document.getElementById('saveBtn');
    const floatAvatar = document.getElementById('floatAvatar');
    const chatAvatar = document.getElementById('chatAvatar');

    let currentEmotion = '默认';
    let chatOpen = false;
    let isTyping = false;
    let companionTimer = null;
    // 聊天历史（与 Badeline 同一套规则：只存最近 20 条，恢复最近 6 条）
    const CHAT_LOG_KEY = 'madelineChatLog';
    const CHAT_LOG_MAX = 20;
    const CHAT_LOG_RESTORE = 6;
    let chatLog = [];
    let chatLogLoaded = false;
    let chatPlaceholder = null;

    // 窄屏 + 虚拟键盘：把卡片限制在可视区域内，键盘弹出时整体上移
    function syncChatViewport() {
        const vv = window.visualViewport;
        const h = vv ? vv.height : window.innerHeight;
        const top = vv ? vv.offsetTop : 0;
        const gap = Math.max(0, window.innerHeight - h - top);
        const lift = gap > 120 ? gap : 0; // 过滤浏览器地址栏高度，只对键盘生效
        document.documentElement.style.setProperty('--chat-vh', h + 'px');
        document.documentElement.style.setProperty('--chat-bottom', (8 + lift) + 'px');
        if (chatOpen) requestAnimationFrame(() => { chatMessages.scrollTop = chatMessages.scrollHeight; });
    }
    if (window.visualViewport) {
        window.visualViewport.addEventListener('resize', syncChatViewport);
        window.visualViewport.addEventListener('scroll', syncChatViewport);
    }
    window.addEventListener('resize', syncChatViewport);
    syncChatViewport();

    function setAvatar(emotion) {
        emotion = moodLabel(emotion);
        const src = avatarMap[emotion] || avatarMap['默认'];
        floatAvatar.src = src;
        chatAvatar.src = src;
        currentEmotion = emotion;
        localStorage.setItem('lastEmotion', emotion);
    }

    // 退出页面时把当前情绪写入共享存储（与 roundtable 共用，sing 页按 ts 取最新）
    window.addEventListener('pagehide', () => {
        if (!draft.current()) return;
        try {
            localStorage.setItem('madeline_emotion', JSON.stringify({
                emotion: currentEmotion || '默认', source: 'diary', ts: Date.now()
            }));
        } catch (e) {}
    });

    function newMadelineRow(emotion) {
        emotion = moodLabel(emotion);
        const row = document.createElement('div');
        row.style.display = 'flex';
        row.style.alignItems = 'flex-start';
        row.className = 'msg-row madeline-row';
        const avWrap = document.createElement('div');
        avWrap.className = 'msg-avatar-wrap';
        const avImg = document.createElement('img');
        avImg.src = avatarMap[emotion] || avatarMap['默认'];
        avWrap.appendChild(avImg);
        const bubble = document.createElement('div');
        bubble.className = 'msg-bubble';
        row.appendChild(avWrap);
        row.appendChild(bubble);
        chatMessages.appendChild(row);
        chatMessages.scrollTop = chatMessages.scrollHeight;
        return { bubble, avImg };
    }
    // 头部头像动画：历史记录框顶部「Madeline」一栏的头像帧循环，情绪随 currentEmotion 变化
    let headerAvatarAnimTimer = null;
    let headerAvatarEmo = null;
    let headerAvatarFi = 0;
    function startHeaderAvatarAnim() {
        if (headerAvatarAnimTimer) return;
        headerAvatarAnimTimer = setInterval(() => {
            if (!chatOpen) return;
            const emo = currentEmotion || '默认';
            const src = avatarMap[emo] || avatarMap['默认'];
            const stem = src.split('/').pop().replace(/00\.png$/, '');
            const n = PORTRAIT_FRAMES[stem] || 1;
            if (emo !== headerAvatarEmo) { headerAvatarEmo = emo; headerAvatarFi = 0; }
            if (n <= 1) { chatAvatar.src = src; return; }
            chatAvatar.src = 'Atlases/Portraits/madeline/' + stem + String(headerAvatarFi).padStart(2, '0') + '.png';
            headerAvatarFi = (headerAvatarFi + 1) % n;
        }, 120);
    }
    startHeaderAvatarAnim();
    const gameDialog = document.getElementById('gameDialog');
    const gameDialogPortraitImg = document.getElementById('gameDialogPortraitImg');
    const gameDialogText = document.getElementById('gameDialogText');
    let gameDialogHideTimer = null;
    // 说话“世代号”：用户点关闭时 +1，正在逐字打字的循环据此立即中止，
    // 避免“对话框已经关掉、她却在背后继续隐形说话”；她下次再说话时对话框会重新弹出
    let gameDialogToken = 0;
    // 文本框弹出/收起音效（Celeste 官方 madeline 文本框 in / out）
    const GAME_DIALOG_SFX = {};
    function playGameDialogSfx(which) {
        try {
            const name = 'textbox/ui_game_textbox_madeline_' + which + '.wav';
            if (!GAME_DIALOG_SFX[name]) GAME_DIALOG_SFX[name] = new Audio('celeste-sounds/' + name);
            const a = GAME_DIALOG_SFX[name];
            a.currentTime = 0;
            a.volume = 0.55;
            a.play().catch(() => {});
        } catch (e) { /* 无声降级 */ }
    }

    function openGameDialog(emotion) {
        if (!gameDialog.classList.contains('show')) playGameDialogSfx('in');
        startPortraitAnim(emotion);
        const pmCenter = pmState.x + pm.offsetWidth / 2;
        const onRight = pmCenter > window.innerWidth / 2;

        gameDialogPortraitImg.parentElement.style.transform = onRight ? 'scaleX(-1)' : '';
        // 只在“真正从隐藏→显示”那一刻播放弹出音，避免连续说话时重复响

        gameDialog.classList.add('show');
    }
    // 统一收口：真正从“显示→隐藏”时才播放收起音效
    function closeGameDialog() {
        clearTimeout(gameDialogHideTimer);
        stopPortraitAnim();
        if (gameDialog.classList.contains('show')) playGameDialogSfx('out');
        gameDialog.classList.remove('show');
    }
    function scheduleGameDialogHide() {
        clearTimeout(gameDialogHideTimer);
        gameDialogHideTimer = setTimeout(() => { closeGameDialog(); }, 6000);
    }
    gameDialog.addEventListener('click', () => {
        // 强行关闭：作废当前这段说话（打字循环会立刻停下），下次她再说话时对话框会重新弹出
        gameDialogToken++;
        closeGameDialog();
    });
    let msgQueue = Promise.resolve();
    // Badeline 替班：面板挂载前产生的主动冒泡先排队，挂载后按顺序补说
    const pmPendingSays = [];
    function addMadelineMessage(text, emotion, forceGameDialog, automatic = false) {
        const epoch = pauseEpoch;
        if (automatic && !canAnalyze()) return Promise.resolve();
        // 替班期间她的主动冒泡一律走自己的对话框（名字 / 立绘 / 音色都是她的），不再借 Madeline 的气泡
        if (PM_BADELINE_STANDIN && !forceGameDialog) {
            const bp = window.__diaryBadelinePanel;
            if (bp) bp.say(text, emotion);
            else pmPendingSays.push({ text: text, emotion: emotion });
            return Promise.resolve();
        }
        msgQueue = msgQueue.then(() => {
            if (!automatic || canAnalyze(epoch)) return doAddMadelineMessage(text, emotion, forceGameDialog);
        }).catch(e => console.warn('说话失败:', e));
        return msgQueue; // 返回队列 Promise，便于调用方 await「说完」后再做后续（如淡入金羽毛）
    }
    window.addMadelineMessage = addMadelineMessage;
    // 供金羽毛过渡工具调用：立即收起日记页 Madeline 对话框（说完建议、停顿后再淡入游戏）
    window.hideGameDialog = function() {
        gameDialogToken++;
        closeGameDialog();
    };

    /**
     * 流式说话控制器：AI 的 delta 一到就 append 进缓冲，打字机循环持续消费，
     * 不等句号/逗号就开始逐字显示，实现真正的实时感。
     * 返回 { append(text), finish(), done }；append 可在打字过程中随时追加。
     */
    function startStreamingMadeline(emotion, onRow) {
        emotion = moodLabel(emotion);
        // Badeline 替班：不占用 Madeline 的对话框与历史，收完流后整段交给她自己的对话框
        if (PM_BADELINE_STANDIN) {
            let buf = '', cancelled = false, resolveDone;
            const done = new Promise(function (r) { resolveDone = r; });
            function flushSay() {
                if (cancelled) return;
                const txt = buf.trim();
                if (!txt) return;
                const p = window.__diaryBadelinePanel;
                if (p) p.say(txt, emotion);
                else addMadelineMessage(txt, emotion);
            }
            return {
                append: function (t) { if (!cancelled) buf += t; },
                queueMoods: function () {},
                finish: function () { flushSay(); resolveDone(); },
                cancel: function () { cancelled = true; resolveDone(); },
                done: done
            };
        }
        let pending = '';      // 待打字的字符缓冲（已剥离情绪标记的纯文本）
        let finished = false;  // 流是否已结束（不再有新 delta）
        let typedCount = 0;    // 已打出的字符数
        let resolveDone;
        const done = new Promise(r => resolveDone = r);
        // AI 内联情绪切换队列：{pos: 纯文本字符位置, emo: 情绪}，打字打到位置才变脸
        let moodQueue = [];
        let rowAvatar = null;
        let useGameDialog = false, myToken = -1;

        // 真正执行一次情绪切换：立绘帧 + 气泡头像 + 像素小人 + 后续音色
        function applyMood(emo) {
            emo = moodLabel(emo);
            emo = window.MadelineMood ? MadelineMood.normalize(emo) : (emo || '默认');
            if (useGameDialog && myToken === gameDialogToken) startPortraitAnim(emo);
            if (rowAvatar && window.MadelineMood) rowAvatar.src = MadelineMood.avatarSrc(emo);
            pmReactToEmotion(emo);
            return { voice: emo, locked: emo !== '默认' };
        }

        msgQueue = msgQueue.then(async () => {
            await waitUserPause(6000);
            myToken = gameDialogToken;
            useGameDialog = !chatOpen;
            const gameDialogEl = document.getElementById('gameDialog');
            if (useGameDialog) {
                clearTimeout(gameDialogHideTimer);
                openGameDialog(emotion);
            }
            // 长文本分段：与整段回退共用 MadelineCore.speechShouldBreak（句末 45 / 分句 60 / 硬上限 72）
            // segStart 是判定切点的「逻辑起点」（旧口径：上一刀之后，含段间空白），
            // displayStart 是当前气泡真正显示的起点；两者分开才能做到「切点不变、边界空白归前一段」。
            let segStart = 0;
            let displayStart = 0;
            let pendingBreak = false;   // 已到切点：后续空白并进上一段段尾，等第一个非空白字才开新段
            let breakCut = 0;           // 挂起切点的位置，也是下一段的逻辑起点
            let firstCharSeen = false;  // 例外：整段回复的第一块不留前导空白
            let histBubble = null, avImg = null;
            let pendingNewRowEmo = null; // 待开新气泡的情绪：等下一位字符真正到来才建行，避免流尾出现永远空着的气泡
            let rowActive = true;        // 当前是否已有气泡行承接本段；溢出后空白留给下一段，先冻结上一行
            const newRow = (emo) => {
                const r = newMadelineRow(emo);
                onRow?.(r.bubble.parentElement);
                histBubble = r.bubble; avImg = r.avImg; rowAvatar = r.avImg;
                if (window.TextFx) { TextFx.set(histBubble, ''); histBubble.classList.add('tfx-typing'); }
                else histBubble.textContent = '';
                chatMessages.scrollTop = chatMessages.scrollHeight;
            };
            // 下一段真正开写时才建行，并把游戏对话框同步清空
            const openSegRow = () => {
                newRow(pendingNewRowEmo || emotion || '默认');
                pendingNewRowEmo = null;
                if (useGameDialog && myToken === gameDialogToken) {
                    if (window.TextFx) { TextFx.set(gameDialogText, ''); gameDialogEl.classList.add('tfx-typing'); }
                    else gameDialogText.textContent = '';
                }
                return true;
            };
            clearChatPlaceholder();
            newRow(emotion);
            if (useGameDialog) {
                if (window.TextFx) { TextFx.set(gameDialogText, ''); gameDialogEl.classList.add('tfx-typing'); }
                else gameDialogText.textContent = '';
            }

            let speakCount = 0, sentenceBuf = '';
            // 首行情绪即第一个显式段落；显式非默认情绪期间，本地语义推断让位
            let segmentLocked = !!(emotion && emotion !== '默认');
            let voiceEmotion = segmentLocked ? emotion : '默认';

            // 打字机主循环：流未结束 或 缓冲还有字没打完 就继续
            while (!finished || typedCount < pending.length) {
                if (useGameDialog && myToken !== gameDialogToken) break; // 用户关了对话框：立即停
                if (typedCount < pending.length) {
                    const ch = pending[typedCount];
                    typedCount++;
                    // 到点的 AI 情绪切换：表情/头像/像素小人立刻换，音色后续按新情绪走
                    while (moodQueue.length && moodQueue[0].pos <= typedCount) {
                        const sw = moodQueue.shift();
                        const r = applyMood(sw.emo);
                        voiceEmotion = r.voice; segmentLocked = r.locked;
                        sentenceBuf = ''; // 新段落重新攒句，避免跨情绪误判
                    }
                    // 例外：整段回复的第一块不留前导空白（跳过开头空白，不计入首段）
                    if (!firstCharSeen) {
                        if (/\s/.test(ch)) {
                            chatMessages.scrollTop = chatMessages.scrollHeight;
                            await sleep(45 + Math.random() * 20);
                            continue;
                        }
                        firstCharSeen = true;
                        displayStart = typedCount - 1;
                        segStart = typedCount - 1;
                    }
                    // pending-break：边界空白默认并进上一段段尾；但硬上限优先——
                    // 并入后上一段超过 72 码点就不并，这段空白留在下一段段首。
                    if (pendingBreak) {
                        if (/\s/.test(ch)) {
                            const curShown = pending.slice(displayStart, typedCount);
                            const segLen = (window.MadelineCore && MadelineCore.speechLength)
                                ? MadelineCore.speechLength(curShown) : curShown.length;
                            const limit = (window.MadelineCore && MadelineCore.SEG_HARD_MAX)
                                ? MadelineCore.SEG_HARD_MAX : 72;
                            if (segLen > limit) {
                                // 溢出：上一段冻结在切点（不含这段空白），空白留给下一段段首
                                if (rowActive) {
                                    const prev = pending.slice(displayStart, typedCount - 1);
                                    const prevMarked = window.TextFx ? TextFx.autoMark(prev) : prev;
                                    if (window.TextFx) { TextFx.set(histBubble, prevMarked); histBubble.classList.remove('tfx-typing'); }
                                    else histBubble.textContent = prev;
                                    rowActive = false;
                                }
                                displayStart = typedCount - 1;
                                segStart = breakCut;
                                pendingBreak = false;
                            }
                        } else {
                            rowActive = openSegRow();
                            displayStart = typedCount - 1;
                            segStart = breakCut;   // 下一段的长度仍从切点之后算，和整段切分一致
                            pendingBreak = false;
                        }
                    }
                    // 溢出后下一段从空白开始：等第一个非空白字再建行，避免流尾出现空气泡
                    if (!rowActive && !/\s/.test(ch)) rowActive = openSegRow();
                    if (rowActive) {
                        const shown = pending.slice(displayStart, typedCount); // 只打当前分段
                        const marked = window.TextFx ? TextFx.autoMark(shown) : shown;
                        if (window.TextFx) TextFx.set(histBubble, marked);
                        else histBubble.textContent = shown;
                        if (useGameDialog) {
                            if (window.TextFx) TextFx.set(gameDialogText, marked);
                            else gameDialogText.textContent = shown;
                        }
                    }
                    // 音效 + 句内情绪推断（仅在「默认」段生效；AI 显式情绪优先）
                    if (/[。！？!?]/.test(ch)) {
                        if (!segmentLocked) {
                            const inferred = inferSentenceEmotion(sentenceBuf);
                            voiceEmotion = (inferred !== '默认') ? inferred : nextDefaultVoice();
                        }
                        sentenceBuf = '';
                    } else if (!/[\s…，,、；;：:（）()*]/.test(ch)) {
                        sentenceBuf += ch;
                        speakCount++;
                        if (speakCount % 3 === 1) playSpeakSound(voiceEmotion);
                    }
                    // 与整段回退共用 MadelineCore.speechShouldBreak（句末 45 / 分句 60 / 硬上限 72）
                    // 只在本段未挂起切点时判定；已挂起时后续空白不能再次改写切点
                    if (!pendingBreak) {
                        const curSeg = pending.slice(segStart, typedCount);
                        // 唯一规则来自 MadelineCore；核心脚本没加载时退化为“不切段”，
                        // 不再保留旧的「只认句末标点 + 45 字」兜底规则，避免出现第二套切口
                        const segBreak = (window.MadelineCore && MadelineCore.speechShouldBreak)
                            ? MadelineCore.speechShouldBreak(curSeg)
                            : false;
                        if (segBreak) {
                            if (window.TextFx) histBubble.classList.remove('tfx-typing');
                            pendingBreak = true;
                            breakCut = typedCount;
                            pendingNewRowEmo = voiceEmotion || emotion || '默认';
                        }
                    }
                    chatMessages.scrollTop = chatMessages.scrollHeight;
                    await sleep(45 + Math.random() * 20);
                } else {
                    await sleep(15); // 缓冲已打完，等下一帧 delta
                }
            }

            // 收尾：补全最后一段文本、去掉打字态
            // 例外：最后一块不留尾随空白。挂起切点时，切点之后吸收的空白就是整段尾随空白，直接切在 breakCut。
            // （分段点恰好在流末尾时 lastSeg 仍是刚说完的那一段，histBubble 不会停在空白）
            const lastSeg = pendingBreak
                ? pending.slice(displayStart, breakCut)
                : pending.slice(displayStart, typedCount).replace(/\s+$/, '');
            if (lastSeg) {
                const fullMarked = window.TextFx ? TextFx.autoMark(lastSeg) : lastSeg;
                if (window.TextFx) { TextFx.set(histBubble, fullMarked); histBubble.classList.remove('tfx-typing'); }
                else histBubble.textContent = lastSeg;
            } else if (window.TextFx) {
                histBubble.classList.remove('tfx-typing');
            }
            if (useGameDialog) {
                if (window.TextFx) {
                    if (lastSeg) TextFx.set(gameDialogText, TextFx.autoMark(lastSeg));
                    gameDialogEl.classList.remove('tfx-typing');
                } else if (lastSeg) {
                    // 空尾巴不覆盖：分段点恰好在流末尾时，对话框应保留刚说完的那一段
                    gameDialogText.textContent = lastSeg;
                }
            }
            pmReactToEmotion(voiceEmotion);
            if (useGameDialog && myToken === gameDialogToken) {
                stopPortraitAnim();
                scheduleGameDialogHide();
            }
            resolveDone();
        }).catch(e => { console.warn('流式说话失败:', e); resolveDone(); });

        return {
            append(text) { if (text) pending += text; },
            /** AI 内联情绪切换（位置基于剥离标记后的纯文本，由 MadelineMood.feeder 给出） */
            queueMoods(list) { if (list && list.length) moodQueue = moodQueue.concat(list); },
            finish() { finished = true; },
            /** 中断/异常时立刻收口：不再打字，并让排队任务尽快结束，避免堵住后面要说的话 */
            cancel() { finished = true; pending = ''; typedCount = 0; },
            done
        };
    }

    let lastUserInputTime = 0;
    async function waitUserPause(maxWait) {
        const start = Date.now();
        while (lastUserInputTime && Date.now() - lastUserInputTime < 700 && Date.now() - start < (maxWait || 6000)) {
            await sleep(200);
        }
    }
    async function doAddMadelineMessage(text, emotion, forceGameDialog) {
        emotion = moodLabel(emotion);
        text = String(text || '').replace(/[（(][^（）()]*[）)]/g, '').trim();
        if (!text) return;
        await waitUserPause(6000);
        // 长台词分段统一走 MadelineCore.segmentSpeech（与流式打字同一套切口）
        const messages = (window.MadelineCore && MadelineCore.segmentSpeech) ? MadelineCore.segmentSpeech(text) : [text];
        const useGameDialog = forceGameDialog || !chatOpen;
        // 认领本次说话的世代号：用户中途点关闭会让 gameDialogToken 改变，据此立刻停下，不再隐形说话
        const myToken = gameDialogToken;
        if (useGameDialog) {
            clearTimeout(gameDialogHideTimer);
            openGameDialog(emotion);
        }
        let lastMsgEmotion = emotion || '默认';
        const gameDialogEl = document.getElementById('gameDialog');
        for (const rawMsg of messages) {
            if (useGameDialog && myToken !== gameDialogToken) return; // 已被用户关闭，放弃后面还没说的话
            // 剥离 AI 内联情绪标记，得到纯文本 + 切换点（无标记时退化为原文）
            const plan = window.MadelineMood
                ? MadelineMood.parsePlan(rawMsg)
                : { clean: rawMsg, switches: [] };
            const msg = plan.clean;
            if (!msg) continue;
            const moodQueue = plan.switches.slice();
            const fmsg = window.TextFx ? TextFx.autoMark(msg) : msg;   // 无标记台词自动补三种动画
            // 真实气泡出现，撤掉“发送中”占位
            clearChatPlaceholder();
            const { bubble: histBubble, avImg } = newMadelineRow(emotion);
            if (window.TextFx) TextFx.set(histBubble, fmsg); else histBubble.textContent = msg;
            let sentenceBuf = '';
            // 首情绪锁定规则与流式一致：显式非默认情绪期间不做本地推断
            let segmentLocked = !!(emotion && emotion !== '默认');
            let voiceEmotion = segmentLocked ? emotion : inferReplyEmotion(msg);
            // 到点的 AI 句内情绪切换：立绘 + 头像 + 像素小人 + 后续音色
            const applyMood = (emo) => {
                emo = moodLabel(emo);
                emo = window.MadelineMood ? MadelineMood.normalize(emo) : (emo || '默认');
                if (useGameDialog && myToken === gameDialogToken) startPortraitAnim(emo);
                if (window.MadelineMood) avImg.src = MadelineMood.avatarSrc(emo);
                pmReactToEmotion(emo);
                voiceEmotion = emo;
                segmentLocked = emo !== '默认';
                sentenceBuf = '';
            };
            if (useGameDialog) {
                if (window.TextFx) { TextFx.set(gameDialogText, ''); gameDialogEl.classList.add('tfx-typing'); }
                else gameDialogText.textContent = '';
                let speakCount = 0, ci = 0;
                for (const ch of msg) {
                    if (myToken !== gameDialogToken) return; // 用户中途关闭：立刻停下，不再隐形说话
                    ci++;
                    while (moodQueue.length && moodQueue[0].pos <= ci) applyMood(moodQueue.shift().emo);
                    if (window.TextFx) TextFx.set(gameDialogText, fmsg.slice(0, ci));
                    else gameDialogText.textContent = msg.slice(0, ci);
                    if (/[。！？!?]/.test(ch)) {
                        if (!segmentLocked) {
                            const inferred = inferSentenceEmotion(sentenceBuf);
                            voiceEmotion = (inferred !== '默认') ? inferred : nextDefaultVoice();
                        }
                        sentenceBuf = '';
                    } else if (!/[\s…，,、；;：:（）()*]/.test(ch)) {
                        sentenceBuf += ch;
                        speakCount++;
                        if (speakCount % 3 === 1) playSpeakSound(voiceEmotion);
                    }
                    await sleep(45 + Math.random() * 20);
                }
                if (window.TextFx) { TextFx.set(gameDialogText, fmsg); gameDialogEl.classList.remove('tfx-typing'); }
                if (messages.length > 1) await sleep(1000 + Math.random() * 600);
            } else {
                if (window.TextFx) { TextFx.set(histBubble, ''); histBubble.classList.add('tfx-typing'); }
                else histBubble.textContent = '';
                let speakCount = 0, typeI = 0;
                for (const ch of msg) {
                    typeI++;
                    while (moodQueue.length && moodQueue[0].pos <= typeI) applyMood(moodQueue.shift().emo);
                    if (window.TextFx) TextFx.set(histBubble, fmsg.slice(0, typeI));
                    else histBubble.textContent = msg.slice(0, typeI);
                    if (typeI % 3 === 0) chatMessages.scrollTop = chatMessages.scrollHeight;
                    if (/[。！？!?]/.test(ch)) {
                        if (!segmentLocked) {
                            const inferred = inferSentenceEmotion(sentenceBuf);
                            voiceEmotion = (inferred !== '默认') ? inferred : nextDefaultVoice();
                        }
                        sentenceBuf = '';
                    } else if (!/[\s…，,、；;：:（）()*]/.test(ch)) {
                        sentenceBuf += ch;
                        speakCount++;
                        if (speakCount % 3 === 1) playSpeakSound(voiceEmotion);
                    }
                    await sleep(45 + Math.random() * 20);
                }
                if (window.TextFx) { TextFx.set(histBubble, fmsg); histBubble.classList.remove('tfx-typing'); }
                chatMessages.scrollTop = chatMessages.scrollHeight;
                if (messages.length > 1) await sleep(240 + Math.random() * 200);
            }
            lastMsgEmotion = voiceEmotion;
        }
        pmReactToEmotion(lastMsgEmotion);
        if (useGameDialog && myToken === gameDialogToken) {
            stopPortraitAnim();
            scheduleGameDialogHide();
        }
    }
    function renderUserRow(text) {
        const row = document.createElement('div');
        row.className = 'msg-row user-row';
        const bubble = document.createElement('div');
        bubble.className = 'msg-bubble';
        bubble.textContent = text;
        row.appendChild(bubble);
        chatMessages.appendChild(row);
        chatMessages.scrollTop = chatMessages.scrollHeight;
    }
    function addUserMessage(text) {
        const plain = String(text || '').trim();
        if (!plain) return;
        renderUserRow(plain);
        pushChatLog('user', plain);
    }

    // ===== 聊天历史持久化（与 Badeline 同一套规则：只存最近 20 条，恢复最近 6 条） =====
    // 按账号隔离：换号后不会看到上一个账号的聊天记录（日记页未加载 Store，直接复用 __account）
    function chatLogStorageKey() {
        try { return CHAT_LOG_KEY + ':' + (localStorage.getItem('__account') || 'guest'); } catch (e) { return CHAT_LOG_KEY; }
    }
    function readChatLog() {
        try {
            const arr = JSON.parse(localStorage.getItem(chatLogStorageKey()) || '[]');
            return Array.isArray(arr) ? arr : [];
        } catch (e) { return []; }
    }
    function saveChatLog() {
        if (!draft.current()) return;
        try { localStorage.setItem(chatLogStorageKey(), JSON.stringify(chatLog.slice(-CHAT_LOG_MAX))); } catch (e) { /* 隐私模式静默降级 */ }
    }
    function ensureChatLogLoaded() {
        if (chatLogLoaded) return;
        chatLogLoaded = true;
        chatLog = readChatLog();
    }
    function pushChatLog(role, content, emotion) {
        const text = String(content || '').trim();
        if (!text) return;
        ensureChatLogLoaded();
        const entry = { role: role, content: text };
        if (role === 'assistant') entry.emotion = emotion || '默认';
        chatLog.push(entry);
        saveChatLog();
    }
    // 去掉 AI 的 [m:情绪] 标记与括号动作描述，存“用户实际看到的那句话”
    function loggedSpeech(text) {
        let t = String(text == null ? '' : text);
        if (window.MadelineMood && MadelineMood.parsePlan) t = MadelineMood.parsePlan(t).clean;
        return t.replace(/[（(][^（）()]*[）)]/g, '').trim();
    }
    function renderAssistantRow(text, emotion) {
        const plain = String(text || '').trim();
        if (!plain) return;
        const { bubble } = newMadelineRow(emotion || '默认');
        if (window.TextFx) {
            TextFx.set(bubble, TextFx.autoMark(plain));
            bubble.classList.remove('tfx-typing');
        } else {
            bubble.textContent = plain;
        }
    }
    function renderChatHistory() {
        ensureChatLogLoaded();
        chatLog.slice(-CHAT_LOG_RESTORE).forEach(m => {
            if (!m || !m.content) return;
            if (m.role === 'assistant') renderAssistantRow(m.content, m.emotion);
            else renderUserRow(m.content);
        });
    }

    // ===== 发送占位：头像 + 跳动省略号；所有结束分支统一收口 =====
    function showChatPlaceholder() {
        clearChatPlaceholder();
        const row = document.createElement('div');
        row.className = 'msg-row madeline-row typing-placeholder';
        const avWrap = document.createElement('div');
        avWrap.className = 'msg-avatar-wrap';
        const avImg = document.createElement('img');
        avImg.src = avatarMap[currentEmotion] || avatarMap['默认'];
        avWrap.appendChild(avImg);
        const bubble = document.createElement('div');
        bubble.className = 'msg-bubble';
        bubble.innerHTML = '<span class="typing-dots"><i></i><i></i><i></i></span>';
        row.appendChild(avWrap);
        row.appendChild(bubble);
        chatMessages.appendChild(row);
        chatMessages.scrollTop = chatMessages.scrollHeight;
        chatPlaceholder = { row, bubble };
        return chatPlaceholder;
    }
    function clearChatPlaceholder() {
        if (!chatPlaceholder) return;
        chatPlaceholder.row.remove();
        chatPlaceholder = null;
    }
    function failChatPlaceholder(message) {
        if (!chatPlaceholder) showChatPlaceholder();
        const bubble = chatPlaceholder.bubble;
        bubble.textContent = message;
        chatPlaceholder.row.classList.add('chat-error');
        chatMessages.scrollTop = chatMessages.scrollHeight;
        chatPlaceholder = null;
    }
    renderChatHistory();

    function sleep(ms) { return new Promise(r => setTimeout(r, ms)); }

    // ===== 快速输入框发送 =====
    async function sendQuickMessage() {
        const text = quickInput.value.trim();
        if (!text) return;
        quickInput.value = '';
        addUserMessage(text);
        toggleChat(true);
        showChatPlaceholder();
        let handedOff = false;

        try {
            const res = await api('/chat', 'POST', { content: text });
            const raw = res && res.success && res.data ? res.data.content : '';
            const display = loggedSpeech(raw);
            if (!display) {
                failChatPlaceholder('她好像没听清…再说一次？');
                return;
            }
            const emotion = res.data.emotion || '默认';
            addMadelineMessage(raw, emotion, true);
            pushChatLog('assistant', display, emotion);
            handedOff = true;
            if (res.data.notice) showAgentNotice(res.data.notice);
            // AI 主动发起金羽毛：不 await、不入说话队列——工具类会把建议台词排在
            // 当前回复之后（说完才淡入游戏），对正在进行的对话零打断
            if (res.data.feather && window.featherTrigger) {
                window.featherTrigger.requestFromAI(res.data.emotion || '不安');
            }
        } catch (e) {
            failChatPlaceholder('网络断开了…等一下再试？');
        } finally {
            // 已经交给说话队列时，由 doAddMadelineMessage 在真实气泡出现时移除占位
            if (!handedOff) clearChatPlaceholder();
        }
    }

    quickInput.addEventListener('keydown', e => { if (e.key === 'Enter') sendQuickMessage(); });

    function showQuickInput(show) {
        // Badeline 替班：快捷输入走的是 Madeline 的 /chat，替班期间不暴露
        if (window.isBadelineStandIn && window.isBadelineStandIn()) {
            quickInputBox.style.display = 'none';
            quickInputBox.classList.remove('bubble-active');
            return;
        }
        if (show) {
            quickInputBox.style.display = 'flex';
            quickInputBox.classList.remove('bubble-active');
        } else {
            quickInputBox.classList.add('bubble-active');
        }
    }

    let nightCareSaid = false;

    // ===== 聊天发送 =====
    // 普通聊天链路（/chat 整段回复），agent 链路失败时也回退到这里
    async function replyViaChat(text) {
        try {
            const res = await api('/chat', 'POST', { content: text });
            const raw = res && res.success && res.data ? res.data.content : '';
            const display = loggedSpeech(raw);
            if (!display) {
                failChatPlaceholder('她好像没听清…再说一次？');
                return false;
            }
            const emotion = res.data.emotion || '默认';
            addMadelineMessage(raw, emotion);
            pushChatLog('assistant', display, emotion);
            // 降级告知：这轮是备用模型答的，不说明白用户会以为她人设坏了
            if (res.data.notice) showAgentNotice(res.data.notice);
            // AI 主动发起金羽毛：排队等当前回复说完，对正在进行的对话零打断
            if (res.data.feather && window.featherTrigger) {
                window.featherTrigger.requestFromAI(res.data.emotion || '不安');
            }
            return true;
        } catch (e) {
            failChatPlaceholder('网络断开了…等一下再试？');
            return false;
        }
    }

    // ===== Madeline agent 模式（任务意图：润色/评估文字，一期工具 polishText） =====
    // 意图识别：带任务关键词且消息够长（大概率含原文）才进 agent 链路；闲聊仍走 /chat
    function isAgentTaskIntent(text) {
        return /润色|帮我改|改一下|改改|评估|斧正|帮我看看这/.test(text) && text.length >= 30;
    }

    let agentStepRow = null; // 步骤播报行：同一时刻只保留一条，新 step 替换旧的
    function showAgentStep(say, mood) {
        // 第一条 agent-step 到达即视为“已有真实内容”，撤掉发送占位
        clearChatPlaceholder();
        // 情绪联动：像素小人/立绘立刻反应（与 [m:情绪] 标记同通道的效果）
        if (window.MadelineMood && mood) pmReactToEmotion(MadelineMood.normalize(moodLabel(mood)));
        if (!agentStepRow) {
            agentStepRow = document.createElement('div');
            agentStepRow.className = 'agent-step';
            chatMessages.appendChild(agentStepRow);
        }
        agentStepRow.textContent = '';
        chatMessages.scrollTop = chatMessages.scrollHeight;
        // 快速打字机（20ms/字）；token 防止上一条的定时器串到下一条
        const token = agentStepRow._token = (agentStepRow._token || 0) + 1;
        let i = 0;
        (function tick() {
            if (!agentStepRow || agentStepRow._token !== token) return;
            if (i < say.length) {
                agentStepRow.textContent = say.slice(0, ++i);
                chatMessages.scrollTop = chatMessages.scrollHeight;
                setTimeout(tick, 20);
            }
        })();
    }
    function clearAgentStep() {
        if (agentStepRow) { agentStepRow.remove(); agentStepRow = null; }
    }

    // polish 对照卡片：原文 | 修改后 双栏 + 四维问题清单 + 改动说明；[[ ]] 标记渲染为高亮
    function renderPolishCard(data) {
        const esc = s => String(s == null ? '' : s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
        const hl = s => esc(s).replace(/\[\[(.+?)\]\]/gs, '<span class="pc-hl">$1</span>').replace(/\n/g, '<br>');
        const card = document.createElement('div');
        card.className = 'polish-card';
        let issuesHtml = '';
        (data.issues || []).forEach(it => {
            issuesHtml += '<div class="pc-issue"><span class="pc-dim">' + esc(it.dim) + '</span>' + esc(it.note) + '</div>';
        });
        card.innerHTML =
            '<div class="pc-cols">' +
              '<div class="pc-col"><div class="pc-head">原文</div><div class="pc-body">' + esc(data.original).replace(/\n/g, '<br>') + '</div></div>' +
              '<div class="pc-col pc-col-new"><div class="pc-head">修改后</div><div class="pc-body">' + hl(data.polished) + '</div></div>' +
            '</div>' +
            (issuesHtml ? '<div class="pc-issues">' + issuesHtml + '</div>' : '') +
            (data.changeNote ? '<div class="pc-note">✎ ' + esc(data.changeNote) + '</div>' : '');
        chatMessages.appendChild(card);
        chatMessages.scrollTop = chatMessages.scrollHeight;
    }

    // agent 流式：POST /agent/madeline/stream，事件帧 step/emotion/delta/result/done/error
    async function runAgentStream(text) {
        const token = localStorage.getItem('token');
        const resp = await apiFetch('/agent/madeline/stream', {
            method: 'POST',
            headers: Object.assign(
                { 'Content-Type': 'application/json' },
                token ? { 'Authorization': token } : {}
            ),
            body: JSON.stringify({ message: text })
        });
        if (!resp.ok || !resp.body) throw new Error('agent 流式不可用 HTTP ' + resp.status);
        const reader = resp.body.getReader();
        const decoder = new TextDecoder('utf-8');
        let raw = '', emotion = '默认', streamer = null, polishData = null, serverError = false;
        // 服务端刹车（墙钟/预算/空转）触发时的降级告知，流式结束后作为小字附在消息末尾
        let degradeNote = '';
        // AI 句内情绪标记剥离器：delta 进去，纯文本 + 切换点出来（跨分块安全）
        const moodFeeder = window.MadelineMood ? MadelineMood.feeder() : null;
        let frameBuf = '';
        const sseField = (line, prefix) => {
            let v = line.slice(prefix.length);
            return v.charAt(0) === ' ' ? v.slice(1) : v;
        };
        const parseFrames = (chunk) => {
            frameBuf += chunk;
            let idx;
            while ((idx = frameBuf.indexOf('\n\n')) !== -1) {
                const frame = frameBuf.slice(0, idx);
                frameBuf = frameBuf.slice(idx + 2);
                let event = 'message';
                const dataLines = [];
                for (const line of frame.split('\n')) {
                    if (line.startsWith('event:')) event = sseField(line, 'event:').trim();
                    else if (line.startsWith('data:')) dataLines.push(sseField(line, 'data:'));
                }
                const data = dataLines.join('\n');
                if (event === 'step') {
                    try { const s = JSON.parse(data); showAgentStep(s.say || '', s.mood); } catch (e) { /* 步骤播报解析失败就跳过 */ }
                } else if (event === 'emotion') {
                    emotion = data.trim() || '默认';
                } else if (event === 'delta') {
                    let cleanText = data, moods = null;
                    if (moodFeeder) {
                        const r = moodFeeder.feed(data);
                        cleanText = r.text;
                        moods = r.moods;
                    }
                    raw += cleanText;
                    // 第一个 delta 到达就启动流式说话器（不等句号），步骤播报同时撤下
                    if (!streamer) {
                        clearAgentStep();
                        streamer = startStreamingMadeline(emotion);
                    }
                    if (cleanText) streamer.append(cleanText);
                    if (moods && moods.length) streamer.queueMoods(moods);
                } else if (event === 'result') {
                    try { polishData = JSON.parse(data); } catch (e) { /* 卡片数据坏了就不要卡片 */ }
                } else if (event === 'notice') {
                    // 服务端降级告知：静默降级会让用户拿着不完整的答案去做决定
                    try { degradeNote = (JSON.parse(data).text || '').trim(); } catch (e) { degradeNote = ''; }
                } else if (event === 'error') {
                    serverError = true;
                }
            }
        };
        while (true) {
            const { done, value } = await reader.read();
            if (done) break;
            parseFrames(decoder.decode(value, { stream: true }));
        }
        parseFrames(decoder.decode());
        // 服务端明确报错或一帧正文都没有：抛给外层走 /chat 回退，不静默无反应
        if (serverError || !raw.trim()) throw new Error('agent 流式空响应');
        if (streamer && moodFeeder) {
            const tail = moodFeeder.flush();
            if (tail) { streamer.append(tail); raw += tail; }
        }
        if (streamer) {
            streamer.finish();
            await streamer.done;
        }
        clearAgentStep();
        if (polishData && polishData.tool === 'polishText') renderPolishCard(polishData);
        const fullText = raw.trim();
        if (fullText) {
            pushChatLog('assistant', fullText, emotion);
            if (!isRepeatedSpeech(fullText)) rememberSpeech(fullText);
        }
        // 提示不写入 chatLog：它是这次请求的状态说明，不该进历史记录被反复加载
        if (degradeNote) showAgentNotice(degradeNote);
    }

    /** 降级告知：一行小字，不打断对话，但让用户知道"这次答得不全"而不是"系统坏了" */
    function showAgentNotice(text) {
        const row = document.createElement('div');
        row.className = 'agent-step agent-notice';
        row.textContent = text;
        chatMessages.appendChild(row);
        chatMessages.scrollTop = chatMessages.scrollHeight;
    }

    async function sendChatMessage() {
        const text = chatInput.value.trim();
        if (!text || isTyping) return;
        chatInput.value = '';
        addUserMessage(text);
        if (nightCareSaid && /再写|再待|一会|再陪我|不困|不想睡|睡不着|还早/.test(text)) {
            nightCareSaid = false;
            const reply = '嗯，那我陪着你。不过写完这一段，真的要睡哦。';
            addMadelineMessage(reply, '可爱');
            pushChatLog('assistant', reply, '可爱');
            return;
        }
        isTyping = true;
        chatSendBtn.disabled = true;
        showChatPlaceholder();
        let handedOff = false;

        try {
            // 任务意图（润色/评估）进 agent 工具循环；链路失败回退普通聊天，保证她一定回话
            if (isAgentTaskIntent(text)) {
                try {
                    await runAgentStream(text);
                    return;
                } catch (e) {
                    console.warn('agent 链路失败，回退 /chat:', e);
                    clearAgentStep();
                    // step 行已撤掉，回退到 /chat 时重新挂一个等待占位
                    showChatPlaceholder();
                }
            }
            handedOff = await replyViaChat(text);
        } finally {
            isTyping = false;
            chatSendBtn.disabled = false;
            // 真实气泡会由 doAddMadelineMessage 在创建时撤掉占位；其余分支在这里兜底
            if (!handedOff) clearChatPlaceholder();
        }
    }

    chatSendBtn.addEventListener('click', sendChatMessage);
    chatInput.addEventListener('keydown', e => {
        if (e.key === 'Enter') sendChatMessage();
    });

    // ===== 聊天开关（统一入口） =====
    function toggleChat(force) {
        chatOpen = (force === undefined) ? !chatOpen : force;
        chatDialog.classList.toggle('show', chatOpen);
        if (chatOpen) {
            quickInputBox.style.display = 'none';
            chatInput.focus();
            syncChatViewport();
        } else {
            showQuickInput(true);
        }
    }
    closeChatBtn.addEventListener('click', () => toggleChat(false));

    // ===== 浮动按钮拖拽（点击切换 / 拖拽移动，互不干扰） =====
    let isDragging = false;
    let dragMoved = false;
    let dragStartX, dragStartY;
    let btnStartLeft, btnStartTop;
    let wrapBtnDx = 0, wrapBtnDy = 0;

    function clampBtnPos(x, y) {
        return {
            x: Math.max(4, Math.min(x, window.innerWidth - 60)),
            y: Math.max(4, Math.min(y, window.innerHeight - 60))
        };
    }

    function applyButtonPos(btnX, btnY) {
        wrapper.style.position = 'fixed';
        wrapper.style.left = (btnX - wrapBtnDx) + 'px';
        wrapper.style.top = (btnY - wrapBtnDy) + 'px';
        wrapper.style.right = 'auto';
        wrapper.style.bottom = 'auto';
    }

    function resetButtonPos() {
        wrapper.style.left = '';
        wrapper.style.top = '';
        wrapper.style.right = '12px';
        wrapper.style.bottom = '12px';
    }

    floatButton.addEventListener('pointerdown', e => {
        e.preventDefault();
        isDragging = true;
        dragMoved = false;
        dragStartX = e.clientX;
        dragStartY = e.clientY;
        const btnRect = floatButton.getBoundingClientRect();
        const wrapRect = wrapper.getBoundingClientRect();
        btnStartLeft = btnRect.left;
        btnStartTop = btnRect.top;
        wrapBtnDx = btnRect.left - wrapRect.left;
        wrapBtnDy = btnRect.top - wrapRect.top;
        wrapper.classList.add('dragging');
        floatButton.setPointerCapture(e.pointerId);
    });

    floatButton.addEventListener('pointermove', e => {
        if (!isDragging) return;
        const dx = e.clientX - dragStartX;
        const dy = e.clientY - dragStartY;
        if (!dragMoved && Math.sqrt(dx * dx + dy * dy) < 5) return;
        dragMoved = true;
        const pos = clampBtnPos(btnStartLeft + dx, btnStartTop + dy);
        applyButtonPos(pos.x, pos.y);
    });

    let fbClickTimer = null;
    floatButton.addEventListener('pointerup', () => {
        if (!isDragging) return;
        isDragging = false;
        if (dragMoved) return;
        wrapper.classList.remove('dragging');
        if (PM_BADELINE_STANDIN) {
            if (chatOpen) toggleChat(false);
            if (fbClickTimer) return;
            // 同样 260ms 防抖：单击只说一句（游戏对话框），双击才开历史面板
            fbClickTimer = setTimeout(() => {
                fbClickTimer = null;
                const p = window.__diaryBadelinePanel;
                if (p) p.quickTalk(PM_BADELINE_PET_LINES[Math.floor(Math.random() * PM_BADELINE_PET_LINES.length)]);
            }, 260);
            return;
        }
        toggleChat();
    });

    // 双击按钮：替班时开她的历史面板；平时复位到右下角（防丢保险）
    floatButton.addEventListener('dblclick', () => {
        if (PM_BADELINE_STANDIN) {
            if (fbClickTimer) { clearTimeout(fbClickTimer); fbClickTimer = null; }
            const p = window.__diaryBadelinePanel;
            if (p && !p.isOpen()) p.openChat();
            return;
        }
        resetButtonPos();
    });

    // 窗口缩放后按钮若跑出可视区 → 自动回位
    window.addEventListener('resize', () => {
        const rect = floatButton.getBoundingClientRect();
        if (rect.right < 0 || rect.bottom < 0 || rect.left > window.innerWidth || rect.top > window.innerHeight) {
            resetButtonPos();
        }
    });

    // ===== 雪花粒子系统（实现见 js/snow-bgm.js） =====

    // ===== 明信片打字机 =====
    /**
     * 按可用画布反推字号。
     * 明信片是固定比例卡片（aspect-ratio 1.5:1），文字区从 top 28% 到 bottom 15%，
     * 桌面端约 720×480，28px 字号 + 行高 2 只放得下 4 行、每行约 19 字，一共 76 字。
     * AI 一旦写超，多出来的部分会被 overflow:hidden 直接吃掉——与其裁字，不如让字变小。
     * 做法：先整段灌进去量一次 scrollHeight，超出就逐级减 1px，降到 12px 为止。
     */
    function fitPostcardFont(el, text) {
        el.style.fontSize = '';
        el.style.overflowY = 'hidden';
        el.textContent = text;
        const base = parseFloat(getComputedStyle(el).fontSize) || 24;
        let size = base;
        while (size > 12 && el.scrollHeight > el.clientHeight + 1) {
            size -= 1;
            el.style.fontSize = size + 'px';
        }
        // 12px 仍装不下的极端长文：允许滚动，总比把句子吞掉好
        if (el.scrollHeight > el.clientHeight + 1) el.style.overflowY = 'auto';
        el.textContent = '';
        return size;
    }

    async function typewritePostcard(el, text) {
        fitPostcardFont(el, text);
        // 按总字数反推每字间隔，把整段打字时长压在 3.5 秒左右：长文不至于打到让人以为卡死
        const step = Math.max(18, Math.min(60, Math.round(3500 / Math.max(1, text.length))));
        for (const ch of text) { el.textContent += ch; await sleep(step); }
    }
    // ===== 明信片音效：csides 对 = 发出（每日明信片） / variants 对 = keep（导出明信片） =====
    const PC_SOUNDS = {};
    function pcPlay(name) {
        try {
            if (!PC_SOUNDS[name]) PC_SOUNDS[name] = new Audio('celeste-sounds/' + name);
            const a = PC_SOUNDS[name];
            a.currentTime = 0;
            a.volume = 0.9;
            a.play().catch(() => {});
        } catch (e) { /* 无声降级 */ }
    }

    // ===== 日记本翻页音效：forward = 向右 / back = 向左（官方素材，变体随机） =====
    const JP_SFX = {
        forward: ['ui_world_journal_page_cover_forward_01.wav', 'ui_world_journal_page_cover_forward_02.wav', 'ui_world_journal_page_cover_forward_03.wav'],
        back: ['ui_world_journal_page_main_back_01.wav', 'ui_world_journal_page_main_back_02.wav', 'ui_world_journal_page_main_back_03.wav']
    };
    const JP_AUDIO = {};
    function jpPlay(dir) {
        try {
            const list = JP_SFX[dir];
            const name = list[Math.floor(Math.random() * list.length)];
            if (!JP_AUDIO[name]) JP_AUDIO[name] = new Audio('celeste-sounds/' + name);
            const a = JP_AUDIO[name];
            a.currentTime = 0;
            a.volume = 0.20;
            a.play().catch(() => {});
        } catch (e) { /* 无声降级 */ }
    }

// ===== 每日明信片：当天缓存，一天只有一张 =====
    var dailyPostcardInFlight = null;
    // 拿不到数据时的兜底文案：封面与弹窗共用同一句，避免两处各说各话
    var FALLBACK_POSTCARD = 'A brand new day. Be gentle with yourself.';
    /**
     * 缓存键按账号分。
     * 旧写法用全局键 + 「署名和当前昵称不一致就整条作废」，昵称一改（或后端返回的
     * userName 是账号而不是昵称）就每次进页面都判失效、重新请求一次 LLM——
     * 表现就是「封面上的明信片每次都换一句话」。分键之后，切号天然读到不同的键，
     * 同一个人当天只会有一张。
     */
    function postcardCacheKey() {
        var who = localStorage.getItem('__account') || localStorage.getItem('nickname') || 'anon';
        return 'dailyPostcardCache::' + who;
    }
    function capPostcardWords(text) {
        const s = String(text || '').trim();
        const words = s.split(/\s+/).filter(Boolean);
        // 与提示词硬上限(70词)对齐：单词偏长（平均≥6字符）时收紧到 62 词
        const charCount = s.replace(/\s+/g, '').length;
        const avgLen = words.length ? charCount / words.length : 0;
        const limit = avgLen >= 6 ? 62 : 70;
        if (words.length <= limit) return s;
        return words.slice(0, limit).join(' ') + '…';
    }
    async function getDailyPostcard() {
        const today = new Date().toDateString();
        const cacheKey = postcardCacheKey();
        try {
            const cached = JSON.parse(localStorage.getItem(cacheKey) || 'null');
            // 键里已经带了账号，这里只校验日期和内容；署名单独兜底，避免「有正文没名字」
            if (cached && cached.date === today && cached.message) {
                return {
                    date: cached.date,
                    userName: (cached.userName || '').trim()
                        || localStorage.getItem('nickname') || 'Traveler',
                    message: capPostcardWords(cached.message)
                };
            }
        } catch (e) {}
        if (dailyPostcardInFlight) return dailyPostcardInFlight;
        dailyPostcardInFlight = (async () => {
            for (let attempt = 0; attempt < 2; attempt++) {
                try {
                    const res = await api('/diary/daily-postcard', 'GET');
                    if (res && res.success && res.data && res.data.message) {
                        const out = {
                            date: today,
                            userName: res.data.userName || localStorage.getItem('nickname') || 'Traveler',
                            message: capPostcardWords(res.data.message)
                        };
                        localStorage.setItem(cacheKey, JSON.stringify(out));
                        return out;
                    }
                    // api() 在网络失败时返回 { success:false, msg } 而不抛异常，
                    // 所以必须显式打日志，否则线上只会看到一句兜底文案，查不出是后端挂了
                    if (res && res.msg) console.warn('[postcard] 第 ' + (attempt + 1) + ' 次请求失败：' + res.msg);
                } catch (e) {
                    console.warn('[postcard] 第 ' + (attempt + 1) + ' 次请求异常', e);
                }
                // 后端实例休眠后冷启动要几十秒，首个请求常常直接失败；隔 2 秒补一次，命中率很高
                if (attempt === 0) await new Promise(r => setTimeout(r, 2000));
            }
            // 两次都失败要把 in-flight 复位：否则这个已完成的 promise 会被缓存一整天，
            // 之后弹窗再问也只能拿到兜底文案，看起来就像「封面和明信片不是同一段字」
            dailyPostcardInFlight = null;
            return { date: today, userName: localStorage.getItem('nickname') || 'Traveler', message: FALLBACK_POSTCARD };
        })();
        return dailyPostcardInFlight;
    }
    // ===== 重要日期检测：从 RAG 记忆里找「今天」 =====
    // 只认「明确日期 + 重大事件关键词」，避免普通提到「考试」的记忆被误当成今天。
    const IMPORTANT_WORDS = ['考研', '考公', '国考', '省考', '公务员', '高考', '中考', '专升本', '四六级', '雅思', '托福', '面试', '复试', '笔试', '答辩', '开题', '体检', '政审', '入职', '报到', '签约', '毕业', '开学', '婚礼', '订婚', '纪念日', '生日', '手术', '复查', '住院', '开庭', '庭审', '签证', '搬家', '交房', '还贷', '截止', '比赛', '决赛', '演出'];

    function sameMonthDay(d, today) {
        return d && d.m === today.getMonth() + 1 && d.d === today.getDate() && (!d.y || d.y === today.getFullYear());
    }
    // 从一句话里找出所有可能的日期（含「还有 30 天」这类相对表达，以记忆创建时间为基准）
    function datesInText(text, baseMs) {
        const out = [];
        const push = d => d && out.push(d);
        let m = text.match(/(\d{4})\s*[年\/.\-]\s*(\d{1,2})\s*[月\/.\-]\s*(\d{1,2})\s*[日号]?/);
        if (m) push({ y: +m[1], m: +m[2], d: +m[3] });
        const cn = text.match(/(?:(\d{4})\s*年\s*)?(\d{1,2})\s*月\s*(\d{1,2})\s*[日号]?/);
        if (cn) push({ y: cn[1] ? +cn[1] : null, m: +cn[2], d: +cn[3] });
        const md = text.match(/(?:^|\D)(\d{1,2})\s*[\/.\-]\s*(\d{1,2})(?:\D|$)/);
        if (md) push({ y: null, m: +md[1], d: +md[2] });

        const base = new Date(Number(baseMs) || Date.now());
        const addDays = n => { const d = new Date(base); d.setDate(d.getDate() + n); return d; };
        const rel = text.match(/(?:还有|剩|再过)?\s*(\d{1,3})\s*天(?:后|之后|以后)?/);
        if (rel && /(还有|剩|再过|后|之后|以后)/.test(rel[0])) {
            const d = addDays(+rel[1]);
            push({ y: d.getFullYear(), m: d.getMonth() + 1, d: d.getDate() });
        }
        if (/明天/.test(text)) { const d = addDays(1); push({ y: d.getFullYear(), m: d.getMonth() + 1, d: d.getDate() }); }
        if (/后天/.test(text)) { const d = addDays(2); push({ y: d.getFullYear(), m: d.getMonth() + 1, d: d.getDate() }); }
        const nm = text.match(/下(?:个)?月\s*(\d{1,2})\s*[日号]?/);
        if (nm) {
            const d = new Date(base.getFullYear(), base.getMonth() + 1, +nm[1]);
            push({ y: d.getFullYear(), m: d.getMonth() + 1, d: d.getDate() });
        }
        return out;
    }
    /**
     * /memory/list 的请求合并 + 进程内缓存。
     *
     * 之前这个接口在一屏里被拉两次（首屏判重要日期 + 打开书架读回忆），
     * 而且首屏那次是 `await` 的——明信片开场动画就站在它后面，最坏等满 4s 超时。
     * 现在统一走这里：同一个 promise 全页面共享，失败才允许下次重试。
     */
    var memoryListPromise = null;
    function loadMemoryList() {
        if (memoryListPromise) return memoryListPromise;
        memoryListPromise = api('/memory/list', 'GET', null, 4000).then(function (res) {
            return (res && res.success && Array.isArray(res.data)) ? res.data : [];
        }).catch(function () {
            return [];
        }).then(function (list) {
            // 空结果多半是后端没醒/超时，别把它当定论缓存一整天；下次调用重新请求
            if (!list.length) memoryListPromise = null;
            return list;
        });
        return memoryListPromise;
    }

    /** 给 promise 套一个上限：超时就先走默认分支，别让非关键数据挡住首屏 */
    function withDeadline(promise, ms, fallback) {
        return new Promise(function (resolve) {
            var done = false;
            var timer = setTimeout(function () {
                if (done) return;
                done = true;
                resolve(fallback);
            }, ms);
            promise.then(function (v) {
                if (done) return;
                done = true;
                clearTimeout(timer);
                resolve(v);
            }).catch(function () {
                if (done) return;
                done = true;
                clearTimeout(timer);
                resolve(fallback);
            });
        });
    }

    async function detectImportantDateToday() {
        const today = new Date();
        // 复用当前页面的记忆请求，避免换号后沿用其他账号的日期判断。
        const list = await loadMemoryList();
        if (!draft.current()) return null;
        for (const memory of list) {
            const text = String(memory?.content || '');
            const word = IMPORTANT_WORDS.find(w => text.includes(w));
            if (word && datesInText(text, memory.createDate).some(d => sameMonthDay(d, today))) return word;
        }
        return null;
    }
    // 页面一加载就预热，避免每日明信片为了等结果而延迟开场
    let importantDatePromise = null;
    function warmImportantDate() {
        if (!importantDatePromise) importantDatePromise = detectImportantDateToday();
        return importantDatePromise;
    }
    warmImportantDate();

    // ===== 每日明信片主流程 =====
    async function showDailyPostcard() {
        const overlay = document.getElementById('postcard-overlay');
        const container = document.getElementById('postcard-container');
        const nameEl = document.getElementById('postcardName');
        const msgEl = document.getElementById('postcard-message');
        const closeBtn = document.getElementById('postcard-close');

        // ch6：今天是 RAG 记忆里的重大日期；ch1：第一次收到明信片；其余沿用 csides
        // 等记忆接口最多 350ms：它只是决定用哪套音效，不该让开场动画站在它后面。
        // 超时使用默认动画，当前页仍可复用这次记忆请求。
        const important = await withDeadline(warmImportantDate(), 350, null);
        const firstEver = !localStorage.getItem('postcardDate');
        const pair = important ? 'ch6' : (firstEver ? 'ch1' : 'csides');

        overlay.classList.add('show');
        pcPlay('ui_main_postcard_' + pair + '_in.wav');
        startSnow();

        const pc = await getDailyPostcard();
        // 封面和弹窗共用同一份数据：这里再刷一次，确保首次失败/慢返回后两处仍然一致
        applyCoverPostcard(pc);
        nameEl.textContent = postcardDisplayName(pc.userName);
        await sleep(800);
        container.classList.add('slide-in');
        await sleep(1200);
        await typewritePostcard(msgEl, pc.message);
        await sleep(500);
        closeBtn.classList.add('show');

        closeBtn.onclick = () => {
            pcPlay('ui_main_postcard_' + pair + '_out.wav');
            document.getElementById('bgmPlayer').play().catch(() => {});
            overlay.style.opacity = '0';
            overlay.style.transition = 'opacity 0.6s ease';
            stopSnow();
            setTimeout(() => {
                overlay.classList.remove('show');
                overlay.style.opacity = '';
                overlay.style.transition = '';
                container.classList.remove('slide-in');
                closeBtn.classList.remove('show');
            }, 600);
            localStorage.setItem('postcardDate', new Date().toDateString());
        };
    }
    // ================================================================
    // ===== Madeline 主动冒泡系统 =====
    // ================================================================
    let bubbleTimer = null;
    let isBubbling = false;
    let bubbleEl = null;

    ['pointerdown', 'keydown'].forEach(ev =>
        window.addEventListener(ev, () => { window.__audioGestured = true; }, { once: true })
    );


    function playBubbleSound() {
        try {
            const ctx = new (window.AudioContext || window.webkitAudioContext)();
            const osc = ctx.createOscillator();
            const gain = ctx.createGain();
            osc.connect(gain);
            gain.connect(ctx.destination);
            osc.type = 'sine';
            osc.frequency.setValueAtTime(880, ctx.currentTime);
            osc.frequency.setValueAtTime(1100, ctx.currentTime + 0.08);
            osc.frequency.setValueAtTime(1320, ctx.currentTime + 0.15);
            gain.gain.setValueAtTime(0.15, ctx.currentTime);
            gain.gain.exponentialRampToValueAtTime(0.01, ctx.currentTime + 0.4);
            osc.start(ctx.currentTime);
            osc.stop(ctx.currentTime + 0.4);
            setTimeout(() => ctx.close(), 500);
        } catch (e) { /* 无声降级 */ }
    }



    // 语气采样（目录/语速/音量）统一收口在 MadelineMood 工具类，
    // 句内情绪切换时音色跟着标记走；window.playSpeakSound 保留给羽毛游戏等旧调用
    function playSpeakSound(emotion) {
        if (window.MadelineMood) MadelineMood.blip(moodLabel(emotion));
    }
    window.playSpeakSound = playSpeakSound;
// ===== 回复语气推理：从她说的话推断语气，逐句切换音色 =====
const REPLY_JOY = ['哈哈','嘿嘿','哇','太棒','真好','开心','耶','嗯嗯','加油','你可以','我相信','没问题','好呀','一起'];
const REPLY_SURPRISE = ['诶','哎','居然','竟然','没想到','真的吗','天哪','真的假的','原来'];
const REPLY_SOOTHE = ['别怕','没事','深呼吸','慢慢来','我在','陪着你','别担心','放轻松','不着急'];
const REPLY_SAD = ['抱抱','哭','难过','辛苦','不容易','委屈'];
const REPLY_SPEECHLESS = ['唉','算了','服了','离谱','无言'];
function inferSentenceEmotion(sentence) {
    let best = '默认', bestScore = 0;
    const check = (words, emo) => {
        let s = 0;
        for (const w of words) if (sentence.indexOf(w) !== -1) s++;
        if (s > bestScore) { bestScore = s; best = emo; }
    };
    check(REPLY_JOY, '可爱');
    check(REPLY_SURPRISE, '惊讶');
    check(REPLY_SOOTHE, '不安');
    check(REPLY_SAD, '不开心');
    check(REPLY_SPEECHLESS, '无语');
    if (bestScore >= 2) return best;  // 至少匹配 2 个关键词才切换情绪
    return '默认';  // 单个感叹号不再触发"惊讶"
}
// "默认"占大多数，偶尔用"可爱"增加呼吸感，不再频繁切换
const VOICE_POOL_DEFAULT = ['默认', '默认', '默认', '默认', '可爱'];
function nextDefaultVoice() { return VOICE_POOL_DEFAULT[Math.floor(Math.random() * VOICE_POOL_DEFAULT.length)]; }
function inferReplyEmotion(text) {
    const t = String(text || '');
    const a = analyzeLocalEmotion(t);
    if (a.emotion !== '默认') return a.emotion;
    return inferSentenceEmotion(t);
}
    function createBubbleElement() {
        if (bubbleEl) bubbleEl.remove();
        bubbleEl = document.createElement('div');
        bubbleEl.id = 'madeline-bubble';
        const av = document.createElement('div');
        av.className = 'bubble-avatar';
        const img = document.createElement('img');
        img.src = avatarMap['默认'];
        av.appendChild(img);
        bubbleEl.appendChild(av);
        document.body.appendChild(bubbleEl);
    }

    async function showBubble(text, emotion) {
        if (!canAnalyze()) return;
        if (isBubbling) return;
        isBubbling = true;

        createBubbleElement();
        const em = moodLabel(emotion || '默认') || '默认';
        bubbleEl.querySelector('img').src = avatarMap[em] || avatarMap['默认'];

        // 清空内容但保留 avatar
        const avHtml = bubbleEl.querySelector('.bubble-avatar').outerHTML;
        bubbleEl.innerHTML = '';
        bubbleEl.innerHTML = avHtml;

        quickInputBox.classList.add('bubble-active');
        playBubbleSound();

        bubbleEl.style.display = 'block';
        await sleep(50);
        bubbleEl.classList.add('show');

        const textNode = document.createTextNode('');
        bubbleEl.insertBefore(textNode, bubbleEl.firstChild);

        for (const ch of text) {
            textNode.textContent += ch;
            await sleep(50 + Math.random() * 30);
        }

        await sleep(5000);

        bubbleEl.classList.remove('show');
        await sleep(500);
        bubbleEl.remove();
        bubbleEl = null;

        if (!chatOpen) {
            showQuickInput(true);
        }
        isBubbling = false;
    }

    // P3.1 新增：SSE 订阅主动消息推送（替代原轮询逻辑）
    let proactiveEventSource = null;
    const bubbleSaid = [];

    // 主动说话的归属：她本人（替班或面板打开）在场时，同一批主动台词走她的渲染，
    // 否则仍交给 Madeline —— 触发机制是同一套，只是把话交给当前在场的人
    async function companionSay(msg, emotion) {
        if (!(await draft.ready) || !canAnalyze()) return;
        const p = window.__diaryBadelinePanel;
        if (p && (p.isOpen() || PM_BADELINE_STANDIN)) {
            p.say(msg);
            return;
        }
        await addMadelineMessage(msg, emotion || '默认', false, true);
    }
    
    function subscribeProactiveStream() {
        if (!BASE_URL || !canAnalyze() || proactiveEventSource) return;
        const token = localStorage.getItem('token');
        if (!token) return;
        
        const epoch = pauseEpoch;
        
        proactiveEventSource = new EventSource(BASE_URL + '/proactive/stream?token=' + encodeURIComponent(token));
        
        proactiveEventSource.addEventListener('bubble', async (e) => {
            if (!canAnalyze(epoch)) return;
            try {
                const data = JSON.parse(e.data);
                const msg = data.message.trim();
                if (bubbleSaid.indexOf(msg) === -1) {
                    bubbleSaid.push(msg);
                    if (bubbleSaid.length > 8) bubbleSaid.shift();
                    await companionSay(msg, data.emotion || '默认');
                }
            } catch (err) {
                console.warn('主动消息处理失败:', err);
            }
        });
        
        proactiveEventSource.onerror = () => {
            if (!canAnalyze(epoch)) return;
            console.warn('主动消息流断开，5s 后重连');
            if (proactiveEventSource) proactiveEventSource.close();
            proactiveEventSource = null;
            setTimeout(subscribeProactiveStream, 5000);
        };
    }
    
    // 等账号与暂停状态恢复后再订阅。

    // P3.3 新增：页面加载时恢复 Madeline 情绪状态
    (async function restoreEmotionState() {
        try {
            const res = await api('/diary/emotion/current', 'GET');
            if (res.success && res.data && res.data.emotion) {
                const emotion = res.data.emotion;
                localStorage.setItem('madeline_emotion', emotion);
                // 更新头像（如果有 updateHeaderAvatar 函数）
                if (typeof updateHeaderAvatar === 'function') {
                    updateHeaderAvatar(emotion);
                }
                console.log('Madeline 情绪状态已恢复:', emotion);
            }
        } catch (e) {
            console.warn('恢复情绪状态失败:', e);
        }
    })();

    // P3.4 中断/续接按钮逻辑
    const interruptBtn = document.getElementById('interruptBtn');
    const resumeBtn = document.getElementById('resumeBtn');
    const companionControls = document.getElementById('companionControls');
    
    if (interruptBtn) {
        interruptBtn.addEventListener('click', () => {
            if (companionState.preRunAbort) {
                // 同一套中断：Madeline 与 Badeline 都从这里掐断当前这一轮
                companionState.preRunAbort.abort();
                companionState.preRunAbort = null;
                interruptBtn.style.display = 'none';
                resumeBtn.style.display = 'inline-block';
                if (companionControls) companionControls.style.display = 'flex';  // 让「继续」留在原地
                console.log('已中断本轮回复');
            }
        });
    }
    
    if (resumeBtn) {
        resumeBtn.addEventListener('click', () => {
            resumeBtn.style.display = 'none';
            // 谁被打断就让谁接着说：共用同一个按钮，不另做一套
            if (companionState.abortOwner === 'badeline') {
                companionState.abortOwner = null;
                const p = window.__diaryBadelinePanel;
                if (p && p.resumeLast) p.resumeLast();
                return;
            }
            const lastDraft = contentInput.value.trim();
            if (lastDraft) {
                triggerAiAnalysis(lastDraft, 'resume');
            }
        });
    }
    
    // 监听 companionState.phase 变化，显示/隐藏中断按钮
    function updateCompanionControls() {
        const busy = companionState.phase === 'REPLYING' && companionState.preRunAbort;
        // 中断后「继续」按钮还没点掉：控制条继续留在原位，不能跟着一起消失
        const awaitingResume = resumeBtn && resumeBtn.style.display !== 'none';
        if (busy) {
            if (companionControls) companionControls.style.display = 'flex';
            if (interruptBtn) interruptBtn.style.display = 'inline-block';
            if (resumeBtn) resumeBtn.style.display = 'none';
        } else if (awaitingResume) {
            if (companionControls) companionControls.style.display = 'flex';
        } else if (companionControls) {
            companionControls.style.display = 'none';
        }
    }
    
    // 在 companionState.phase 改变时调用（需在 triggerAiAnalysis 和 releaseReply 调用后）
    setInterval(updateCompanionControls, 500);


    // ================================================================
    // ===== 实时日记伴侣引擎 v2 — Madeline 实时陪写系统 =====
    // ================================================================

    // ===== 配置常量 =====
    const REALTIME_CONFIG = {
        // 自适应防抖：不看字数一律等 2s 是「迟钝感」的主因。
        // 短稿 900ms；长稿回到 2s（避免她写到一半被打断）；句子打完立刻读。
        JUDGE_DEBOUNCE_MS: 900,
        JUDGE_DEBOUNCE_LONG_MS: 2000,
        JUDGE_DEBOUNCE_SENTENCE_MS: 500,
        JUDGE_LONG_TEXT_LEN: 80,
        PAUSE_TRIGGER_MS: 3000,           // v1 扩展：打字停顿 >3s 触发弱信号反应
        SILENCE_COOLDOWN: 4000,           // 她沉默后 4s 即可重新判断（原 8s 过于保守）
        // 停顿触发：不再要求 20 字，也不再在前端掷概率。
        // 停顿时长与打字轨迹权重交给后端：停顿越长、轨迹异常越明显，后端开口概率越高
        PAUSE_MIN_LEN: 4,                 // 后端 <4 字直接沉默，低于这个不发起
        SILENT_RETRY_MAX: 2,              // 一轮沉默后最多重读 2 次（6s、12s），停顿越长概率越高
        SILENT_RETRY_STEP_MS: 6000,
        // v3 预跑：首次预跑阈值 + 中断重启阈值
        PRERUN_MIN_LEN: 30,               // 写到 30 字就起一次预跑（不等防抖）
        PRERUN_TAIL_MARKS: '，。！？!?…；,\n',  // 句末标点 → 立刻预跑
        PRERUN_RESTART_DELTA: 20,         // 预跑期间用户多写 20 字 → 中断重启

        EMOTION_WORDS: {
            '不安': ['担心','焦虑','害怕','紧张','不安','忐忑','恐慌','患得患失','迷茫','彷徨','不知所措','心慌'],
            '惊讶': ['惊讶','意外','震惊','吃惊','惊喜','诧异','惊愕','目瞪口呆','没想到','居然','竟然','万万没想到'],
            '怨恨': ['怨恨','愤怒','生气','恨','憎恨','嫌弃','失望','郁闷','不公','凭什么','可恶','恼火'],
            '不开心': ['悲伤','难过','痛苦','忧郁','沮丧','颓废','消极','不开心','哭','泪','崩溃','绝望','孤独','寂寞'],
            '可爱': ['可爱','甜','暖心','感动','温馨','幸福','开心','快乐','棒','好极了','太棒了','感恩','满足'],
            '无语': ['无语','哑然','沉默','冷场','尴尬','不知道说什么','呵呵','算了','无言','服了','离谱']
        },
        EMOTION_COLORS: {
            '默认': '#A8E6CF', '不安': '#FF6B6B', '惊讶': '#7DCFFF',
            '怨恨': '#FF4444', '不开心': '#9B59B6', '可爱': '#FF69B4', '无语': '#B0B0B0'
        },
        EMOTION_WEIGHTS: { '不安':1.2, '惊讶':1.0, '怨恨':1.3, '不开心':1.2, '可爱':1.0, '无语':0.8 }
    };
    // 暴露情绪词表/色板给 TextFx（日记关键词波浪高亮）
    window.__DIARY_EMOTION_WORDS = REALTIME_CONFIG.EMOTION_WORDS;
    window.__DIARY_EMOTION_COLORS = REALTIME_CONFIG.EMOTION_COLORS;

    const companionState = {
        lastAnalyzedText: '',
        lastAnalyzedLen: 0,
        // 已经真正开口回应过的稿本前缀：新一轮只把这段之后的新内容送给她读，
        // 避免把回复过的旧段落反复重读、说出意思差不多的第二遍。
        repliedText: '',
        currentEmotion: '默认',
        previousEmotion: '默认',
        emotionHistory: [],
        lastJudgeTime: 0,
        isAiPending: false,
        // 决策锁：IDLE=边写边看（允许分析）/ REPLYING=已开口，冻结稿本、不再跟进新内容
        phase: 'IDLE',
        // 回复期间用户又写了新内容 → 说完后补读一次
        pendingCatchup: false,
        isTyping: false,
        typeTimer: null,
        peakEmotion: null,
        // v1 扩展：会话 + 打字轨迹 + v2 按键级原始事件流
        sessionId: (localStorage.getItem('diaryChatSessionId') || ''),
        typingSignal: { delete: 0, undo: 0, pause: 0, lastInputAt: Date.now(), modifyFreq: 0 },
        // v2 新增：按键级时间序列（最多保留最近 500 个事件，内存可控）
        keyEvents: [],          // [{ts: 1234567890, action: 'insert'|'delete'|'undo'}]
        lastKeyTs: 0,
        keyIntervals: [],       // 两次输入间隔 ms
        deleteInsertPairs: 0,   // 检测：delete 后 1s 内 insert 次数 → deleteRetypeRatio 分子
        modifyFreqCounter: 0,
        modifyFreqTimer: null,
        pauseTimer: null,
        silentRetryTimer: null,
        silentRetries: 0,       // 同一稿本的沉默重读次数（用户再输入时清零）
        // v3 预跑（边写边预跑）：首次触发后标记，fetch 存 AbortController 供中断重启
        preRunTriggered: false,
        preRunAbort: null,
        // 当前这一轮流式是谁在说（打断/继续按钮据此派回原主人）
        abortOwner: null,
        preRunDraftLenAtStart: 0
    };
    // ===== 本地快速情绪分析（每次输入都触发） =====
    function analyzeLocalEmotion(text) {
        const scores = {};
        let totalHits = 0;
        for (const [emotion, keywords] of Object.entries(REALTIME_CONFIG.EMOTION_WORDS)) {
            scores[emotion] = 0;
            for (const kw of keywords) {
                let idx = 0;
                let count = 0;
                while ((idx = text.indexOf(kw, idx)) !== -1) {
                    count++;
                    idx += kw.length;
                }
                if (count > 0) {
                    const weight = REALTIME_CONFIG.EMOTION_WEIGHTS[emotion] || 1;
                    scores[emotion] += count * weight;
                    totalHits += count;
                }
            }
        }
        let maxEmotion = '默认';
        let maxScore = 0;
        for (const [emotion, score] of Object.entries(scores)) {
            if (score > maxScore) {
                maxScore = score;
                maxEmotion = emotion;
            }
        }
        const intensity = Math.min(10, Math.round((maxScore / Math.max(1, totalHits)) * 5 + maxScore));
        const sorted = Object.entries(scores)
            .filter(([, s]) => s > 0)
            .sort((a, b) => b[1] - a[1])
            .slice(0, 3)
            .map(([e]) => e);
        return { emotion: maxEmotion, intensity, scores, topEmotions: sorted };
    }


    // ===== 新句子检测与本地快反已移除：情绪不再由关键词扫描决定，改由 AI 读完整日记后选情绪池 =====
// ===== 说话去重：同样的话、开头雷同的话不再重复 =====
    const spokenLines = [];
    function isRepeatedSpeech(line) {
        const t = String(line || '').trim();
        if (!t) return true;
        if (spokenLines.indexOf(t) !== -1) return true;
        if (t.length >= 12) {
            const head = t.slice(0, 12);
            for (const prev of spokenLines) {
                if (prev.length >= 12 && (prev.indexOf(head) !== -1 || t.indexOf(prev.slice(0, 12)) !== -1)) return true;
            }
        }
        return false;
    }
    function rememberSpeech(line) {
        spokenLines.push(String(line).trim());
        if (spokenLines.length > 8) spokenLines.shift();
    }
    // ===== 强痛苦内容检测：AI 链路彻底失败时用本地兜底台词，保证这类内容一定会被看见 =====
    const DISTRESS_WORDS = ['自杀','自伤','自残','不想活','活不下去','想死','撑不下去','熬不下去','了结','解脱','想消失','没有意义','万念俱灰'];
    function isDistressText(t) {
        return DISTRESS_WORDS.some(w => String(t || '').indexOf(w) !== -1);
    }
    // ===== 决策锁释放：说完才放开；期间漏掉的内容只在这里补读一次 =====
    function releaseReply() {
        // 幂等：成功路径已释放过，finally 再调一次不会重复补读
        if (companionState.phase !== 'REPLYING' && !companionState.isAiPending) return;
        companionState.isAiPending = false;
        companionState.phase = 'IDLE';
        if (!companionState.pendingCatchup) return;
        companionState.pendingCatchup = false;
        const t = contentInput.value.trim();
        // 没有新增内容、或低于后端可读门槛（<4 字）就不打扰她；不再要求 20 字
        if (t.length <= companionState.lastAnalyzedLen || t.length < REALTIME_CONFIG.PAUSE_MIN_LEN) return;
        companionState.lastAnalyzedLen = t.length;
        companionState.lastJudgeTime = Date.now();
        const epoch = pauseEpoch;
        setTimeout(() => { if (canAnalyze(epoch)) triggerAiAnalysis(t, 'catchup'); }, 600);
    }

    // ===== 触发 AI 分析（真流式：边生成边逐句说；失败回退整段接口） =====
    async function triggerAiAnalysis(text, triggerType) {
        if (!canAnalyze()) return;
        const epoch = pauseEpoch;
        // 正常路径：isAiPending 和 REPLYING 都要挡
        // 例外：pendingPreRunRestart=true（预跑期间被中断重启）→ 允许进入
        const isPreRunRestart = !!companionState.pendingPreRunRestart;
        if (companionState.isAiPending || companionState.phase === 'REPLYING') {
            if (!isPreRunRestart) return;
        }
        companionState.isAiPending = true;
        // 决策点：从这一刻起冻结稿本，本轮回复不再跟进用户后续输入
        companionState.phase = 'REPLYING';
        companionState.pendingCatchup = false;
        companionState.lastAnalyzedText = text;
        companionState.lastAnalyzedLen = text.length;
        const abortCtrl = new AbortController();
        activeAutoReply = abortCtrl;
        try {
            await requestReply(text, triggerType, isPreRunRestart, abortCtrl, epoch);
        } finally {
            if (activeAutoReply === abortCtrl) {
                activeAutoReply = null;
                if (companionState.preRunAbort === abortCtrl) {
                    companionState.preRunAbort = null;
                    companionState.abortOwner = null;
                }
                releaseReply();
            }
        }
    }

    async function requestReply(text, triggerType, isPreRunRestart, abortCtrl, epoch) {
        const stale = () => abortCtrl.signal.aborted || !canAnalyze(epoch);
        const choice = once;
        // 只送「她还没回应过的那一段」给后端：旧段落已经在会话记忆里了，不必重读。
        // 编辑导致前缀对不上（中间删改）时退回整篇，保证内容不丢。
        const replied = companionState.repliedText || '';
        const delta = (replied && text.indexOf(replied) === 0)
            ? text.slice(replied.length).trim()
            : text.trim();

        const finishMeta = (userEmotion) => {
            updateThemeByEmotion(userEmotion);
            companionState.currentEmotion = userEmotion;
            companionState.previousEmotion = userEmotion;
            if (userEmotion === '不开心') pmComfort();
            else if (isPositive(userEmotion)) pmBounce();
            companionState.emotionHistory.push({
                emotion: userEmotion, time: Date.now(), trigger: triggerType
            });
            if (companionState.emotionHistory.length > 50) {
                companionState.emotionHistory = companionState.emotionHistory.slice(-50);
            }
        };

        // —— 流式：POST + SSE（text/event-stream），按事件帧解析；情绪走 emotion 事件，正文走 delta ——
        let feedbackRow, replyMeta;
        let streamer = null;
        try {
            const token = localStorage.getItem('token');
            // v1 扩展：组装会话 + 打字轨迹数据
            const payload = {
                draft: text,
                replyStyle: refreshPreference(),
                // 本轮新增、尚未回应过的部分（旧部分只留在会话记忆里）
                delta: delta || undefined,
                sessionId: companionState.sessionId || undefined,
                triggerType: triggerType || 'save',
                // v3 预跑重启：告诉后端「打断旧的 + 起新的」
                interrupt: isPreRunRestart ? true : undefined,
                // P3.4 续接：告诉后端恢复上一轮对话
                resume: triggerType === 'resume' ? true : undefined,
                // v2 扩展：按键级原始事件流 + 计算好的轨迹特征
                typingSignal: (() => {
                    const intervals = companionState.keyIntervals;
                    let avgIntervalMs = 0, deleteRetypeRatio = 0, autocorrelation = 0;
                    if (intervals.length > 2) {
                        avgIntervalMs = intervals.reduce((a,b) => a+b, 0) / intervals.length;
                        // deleteRetypeRatio = delete后1s内insert次数 / delete总数
                        const del = companionState.typingSignal.delete || 0;
                        deleteRetypeRatio = del > 0 ? companionState.deleteInsertPairs / del : 0;
                        // 自相关 lag=1：相邻间隔的 Pearson r（简化版）
                        const mean = avgIntervalMs;
                        let num = 0, den1 = 0, den2 = 0;
                        for (let i = 1; i < intervals.length; i++) {
                            const a = intervals[i-1] - mean, b = intervals[i] - mean;
                            num += a * b; den1 += a*a; den2 += b*b;
                        }
                        const den = Math.sqrt(den1) * Math.sqrt(den2);
                        autocorrelation = den > 0 ? num / den : 0;
                    }
                    return {
                        delete: companionState.typingSignal.delete,
                        pause: +(Date.now() - companionState.typingSignal.lastInputAt).toFixed(1),
                        undo: companionState.typingSignal.undo,
                        modifyFreq: companionState.modifyFreqCounter,
                        avgIntervalMs: +avgIntervalMs.toFixed(1),
                        deleteRetypeRatio: +deleteRetypeRatio.toFixed(2),
                        autocorrelation: +autocorrelation.toFixed(3),
                        eventCount: companionState.keyEvents.length,
                        // R5：上传最近 50 条原始按键事件（限长避免 body 过大）
                        events: companionState.keyEvents.slice(-50)
                    };
                })()
            };
            // B6：请求发出后重置轨迹计数器，避免跨轮次累加导致 deleteRetypeRatio 失真
            companionState.deleteInsertPairs = 0;
            companionState.typingSignal.delete = 0;
            companionState.typingSignal.undo = 0;
            companionState.keyIntervals = [];
            companionState.lastKeyTs = 0;
            companionState.keyEvents = [];

            // v3 预跑：用 AbortController 存句柄，供 input handler 触发中断
            abortCtrl.signal.addEventListener('abort', () => streamer?.cancel(), {once:true});
            companionState.preRunAbort = abortCtrl;
            companionState.abortOwner = 'madeline';   // 打断/继续派回这一轮的主人

            const resp = await apiFetch('/diary/companion/stream', {
                method: 'POST',
                headers: Object.assign(
                    { 'Content-Type': 'application/json' },
                    token ? { 'Authorization': token } : {}
                ),
                body: JSON.stringify(payload),
                signal: abortCtrl.signal
            });
            if (!resp.ok || !resp.body) throw new Error('流式不可用 HTTP ' + resp.status);
            const reader = resp.body.getReader();
            const decoder = new TextDecoder('utf-8');
            let raw = '', emotion = '默认', firstSpoken = false, silent = false, busy = false;
            // 断流续读：id: 是 SSE 标准字段，后端每帧都带 seq；meta 在首帧给出 sessionId/turnId
            let lastSeq = 0, replaySessionId = '', replayTurnId = null;
            let doneReceived = false, replayUnavailable = false;
            // AI 句内情绪标记剥离器：delta 进去，纯文本 + 切换点出来（跨分块安全）
            const moodFeeder = window.MadelineMood ? MadelineMood.feeder() : null;
            // SSE 帧解析：按 \n\n 切帧，每帧读 event: / data:（多行 data 按 \n 拼接，剥一个前导空格）
            let frameBuf = '';
            const sseField = (line, prefix) => {
                let v = line.slice(prefix.length);
                return v.charAt(0) === ' ' ? v.slice(1) : v;
            };
            const parseFrames = (chunk) => {
                if (stale()) return;
                frameBuf += chunk;
                let idx;
                while ((idx = frameBuf.indexOf('\n\n')) !== -1) {
                    const frame = frameBuf.slice(0, idx);
                    frameBuf = frameBuf.slice(idx + 2);
                    let event = 'message';
                    const dataLines = [];
                    for (const line of frame.split('\n')) {
                        if (line.startsWith('event:')) event = sseField(line, 'event:').trim();
                        else if (line.startsWith('data:')) dataLines.push(sseField(line, 'data:'));
                        else if (line.startsWith('id:')) {
                            const n = parseInt(sseField(line, 'id:').trim(), 10);
                            if (!isNaN(n) && n > lastSeq) lastSeq = n;
                        }
                    }
                    const data = dataLines.join('\n');
                    if (event === 'meta') {
                        // 首帧握手：断流发生在 done 之前，必须这时就知道拿什么去续读
                        try {
                            const m = JSON.parse(data);
                            if (m.sessionId) replaySessionId = m.sessionId;
                            if (typeof m.turnId === 'number') replayTurnId = m.turnId;
                        } catch (e) {}
                    } else if (event === 'replay-unavailable') {
                        replayUnavailable = true;
                    } else if (event === 'emotion') {
                        emotion = data.trim() || '默认';
                    } else if (event === 'silent') {
                        // 她判断此刻不该开口：安静陪着，不落任何消息
                        silent = true;
                    } else if (event === 'busy') {
                        // 同会话已有一轮在回复（多标签页/重试）：不重试、不回退，避免重复调用 AI
                        busy = true;
                    } else if (event === 'done') {
                        doneReceived = true;
                        // v1 扩展：提取 sessionId/turnId 存回
                        try {
                            const doneData = JSON.parse(data);
                            if (doneData.replyId && doneData.sessionId && !doneData.silent) {
                                replyMeta = { replyId: doneData.replyId, sessionId: doneData.sessionId };
                            }
                            if (doneData.sessionId) {
                                companionState.sessionId = doneData.sessionId;
                                localStorage.setItem('diaryChatSessionId', doneData.sessionId);
                            // P3.3 新增：提取 emotion 并同步到后端
                            if (doneData.emotion) {
                                localStorage.setItem('madeline_emotion', doneData.emotion);
                                api('/diary/emotion/update', 'POST', {
                                    emotion: doneData.emotion,
                                    intensity: 5,
                                    triggerDiaryId: null
                                }).catch(e => console.warn('情绪同步失败:', e));
                            }
                            }
                        } catch (e) {}
                    } else if (event === 'delta') {
                        // 剥离 AI 内联情绪标记 [m:情绪]：标记本身不显示，切换点排队等打字机到点变脸
                        let cleanText = data;
                        let moods = null;
                        if (moodFeeder) {
                            const r = moodFeeder.feed(data);
                            cleanText = r.text;
                            moods = r.moods;
                        }
                        raw += cleanText;
                        // 第一个 delta 到达就启动流式说话器（不等句号）
                        if (!streamer) {
                            streamer = startStreamingMadeline(emotion, row => { feedbackRow = row; });
                            firstSpoken = true;
                        }
                        if (cleanText) streamer.append(cleanText);
                        if (moods && moods.length) streamer.queueMoods(moods);
                    }
                    // done / 其他事件忽略，流关闭即结束
                }
            };
            let streamBroke = false;
            while (true) {
                let chunk;
                try {
                    const r = await reader.read();
                    if (r.done) break;
                    chunk = r.value;
                } catch (netErr) {
                    // 网络抖动：隧道里那一下。别直接回退整段重新调一次 AI，
                    // 先问服务端要「还没收到的帧」——它那边其实还在继续生成。
                    streamBroke = true;
                    break;
                }
                parseFrames(decoder.decode(chunk, { stream: true }));
            }
            // 收尾：把最后不足一帧的残余解完（服务端每帧都以 \n\n 结尾，这里兜底）
            parseFrames(decoder.decode());

            if (stale()) return;
            if (streamBroke && !doneReceived && lastSeq > 0 && replaySessionId) {
                let recovered = false;
                try {
                    const q = new URLSearchParams({
                        sessionId: replaySessionId,
                        afterSeq: String(lastSeq)
                    });
                    if (replayTurnId !== null) q.set('turnId', String(replayTurnId));
                    const rr = await apiFetch('/diary/companion/stream/replay?' + q.toString(), {
                        signal: abortCtrl.signal,
                        headers: token ? { 'Authorization': token } : {}
                    });
                    if (rr.ok && rr.body) {
                        const rd = rr.body.getReader();
                        const rdec = new TextDecoder('utf-8');
                        let rbuf = '';
                        const feedReplay = (s) => {
                            rbuf += s;
                            let k;
                            while ((k = rbuf.indexOf('\n\n')) !== -1) {
                                const one = rbuf.slice(0, k);
                                rbuf = rbuf.slice(k + 2);
                                let ev = 'message';
                                const dl = [];
                                for (const ln of one.split('\n')) {
                                    if (ln.startsWith('event:')) ev = sseField(ln, 'event:').trim();
                                    else if (ln.startsWith('data:')) dl.push(sseField(ln, 'data:'));
                                }
                                if (ev === 'replay-unavailable') { replayUnavailable = true; return; }
                                // 复用主解析器：delta 走同一套情绪剥离与打字机，不重复实现
                                parseFrames(one + '\n\n');
                            }
                        };
                        while (true) {
                            const r = await rd.read();
                            if (r.done) break;
                            feedReplay(rdec.decode(r.value, { stream: true }));
                        }
                        feedReplay(rdec.decode());
                        recovered = !replayUnavailable && raw.trim().length > 0;
                    }
                } catch (e) {
                    console.warn('续读失败，回退整段:', e);
                }
                if (!recovered) { if (streamer) streamer.cancel(); throw new Error('断流且续读不可用'); }
            }
            // 后端说忙：这轮由别的请求负责，直接放弃（绝不走整段回退再调一次 AI）
            if (stale()) return;
            if (busy) {
                companionState.pendingCatchup = false;
                releaseReply();
                return;
            }
            // 她选择沉默：正常结束，不走整段回退；停顿变长后按权重重试（最长 12s）
            if (silent) {
                scheduleSilentRetry(text);
                releaseReply();
                return;
            }
            // 没收到任何 delta：当成失败走整段回退，而不是静默无反应
            if (!raw.trim()) { if (streamer) streamer.cancel(); throw new Error('流式空响应'); }
            // 流结束：吐出可能卡在分块边界的残余纯文本，再通知打字机打完
            if (streamer && moodFeeder) {
                const tail = moodFeeder.flush();
                if (tail) { streamer.append(tail); raw += tail; }
            }
            if (streamer) {
                streamer.finish();
                await streamer.done;
                if (stale()) return;
                if (choice && once === choice) {
                    once = null;
                    refreshPreference();
                }
                if (replyMeta && feedbackRow?.isConnected && draft.current()) {
                    attachReplyFeedback(feedbackRow, replyMeta);
                }
            }
            // 整段去重记录（流式显示已实时，这里只做记忆防复读）
            const fullText = raw.trim();
            if (fullText && !isRepeatedSpeech(fullText)) rememberSpeech(fullText);
            // 表情由 AI 在回复里用 [m:情绪] 指定（emotion 事件），不再用关键词扫描覆盖
            finishMeta(emotion || '默认');
            // 这一轮已经回应过：记住稿本前缀，下一轮只送之后新写的内容
            companionState.repliedText = text;
            releaseReply();
            return;
        } catch (e) {
            // v3 预跑中断：AbortController.abort() 是预期行为，跳过回退接口，等 finally 里 pendingPreRunRestart 重启
            if (stale() || (e && (e.name === 'AbortError' || e.code === 20))) {
                if (streamer) streamer.cancel();   // 旧这轮被中断：立刻收口，别让它继续打字或堵住后面的话
                console.info('[v3 prerun] stream aborted, waiting restart');
                return;
            }
            if (streamer) streamer.cancel();
            console.warn('流式反馈失败，回退整段接口:', e);
        }

        // —— 回退：原整段接口（同样只送未回应过的新内容） ——
        try {
            // 旧接口不支持单次倾听。保留选择，等待下一次成功的流式回复。
            if (stale() || choice) return;
            const res = await api('/diary/companion', 'POST', { draft: delta || text });
            if (stale()) return;
            let shown = false;
            if (res.success && res.data) {
                const feedback = res.data.feedback || '';
                const emotion = res.data.emotion || '默认';
                const userEmotion = res.data.userEmotion || emotion;
                if (feedback && !isRepeatedSpeech(feedback)) { rememberSpeech(feedback); addMadelineMessage(feedback, emotion, false, true); shown = true; }
                finishMeta(userEmotion);
                if (shown) companionState.repliedText = text;
            }
            // AI 整条链路都没给出回应，而内容涉及痛苦：本地兜底一句，绝不能让人写进黑暗里没人应
            if (!shown) localComfort(text);
        } catch (e) {
            if (stale()) return;
            console.warn('AI 分析失败:', e);
            localComfort(text);
        } finally {
            // v3 预跑重启：input handler 在 REPLYING 阶段触发了 abort 并设了 pendingPreRunRestart
            // 旧请求已结束，这里立刻起新请求（带 interrupt=true），让后端 mark 旧的 + acquire 新的
            if (!stale() && companionState.pendingPreRunRestart) {
                companionState.pendingPreRunRestart = false;
                const t = contentInput.value.trim();
                if (t.length >= REALTIME_CONFIG.PRERUN_MIN_LEN) {
                    companionState.preRunTriggered = true;   // 重启也算触发过了
                    companionState.preRunDraftLenAtStart = t.length;
                    triggerAiAnalysis(t, 'prerun');
                }
            }

            // v1 扩展：保存触发后，Madeline 反应结束 → 自动判断是否出羽毛
            if (!stale() && triggerType === 'save' && window.featherTrigger && window.featherTrigger.isBadMood(companionState.currentEmotion)) {
                window.featherTrigger.requestFromSave(companionState.currentEmotion);
            }
        }
    }

    function localComfort(text) {
        if (!isDistressText(text)) return;
        const pool = [
            '……我看到了。这段我认真读完了，我在这儿，哪也不去。',
            '先别一个人扛着。跟我说说，你现在身边有人吗？',
            '嗯……这一段我先收好了。你不用马上好起来，我先陪你把今天写完。'
        ];
        addMadelineMessage(pool[Math.floor(Math.random() * pool.length)], '不开心');
    }

    // ===== 核心：输入事件处理 =====
    let aiJudgeTimer = null;
    // 停顿判定：有未读的新内容就送读，冷却期内顺延。
    // 开口概率不再在前端掷，交给后端用「文字判断 + 停顿权重 + 轨迹权重」决定
    function schedulePauseCheck() {
        return setTimeout(() => {
            if (companionState.isAiPending || companionState.phase === 'REPLYING') return;
            const t = contentInput.value.trim();
            if (t.length < REALTIME_CONFIG.PAUSE_MIN_LEN || t.length <= companionState.lastAnalyzedLen) return;
            // 她刚判断过（多半刚沉默）：等冷却期过去再送，避免请求轰炸
            if (Date.now() - companionState.lastJudgeTime <= REALTIME_CONFIG.SILENCE_COOLDOWN) {
                companionState.pauseTimer = schedulePauseCheck();
                return;
            }
            companionState.lastJudgeTime = Date.now();
            triggerAiAnalysis(t, 'pause');
        }, REALTIME_CONFIG.PAUSE_TRIGGER_MS);
    }
    // 沉默后重读：同一稿本在停顿 6s / 12s 时再送一次，
    // 停顿越久，后端算出的开口权重越高，第二次/第三次更容易开口
    function scheduleSilentRetry(text) {
        if (companionState.silentRetries >= REALTIME_CONFIG.SILENT_RETRY_MAX) return;
        if (contentInput.value.trim() !== text) return;   // 已有新内容，走正常判定，不重读旧稿
        clearTimeout(companionState.silentRetryTimer);
        const delay = REALTIME_CONFIG.SILENT_RETRY_STEP_MS * (companionState.silentRetries + 1);
        companionState.silentRetryTimer = setTimeout(() => {
            if (companionState.isAiPending || companionState.phase === 'REPLYING') return;
            const t = contentInput.value.trim();
            if (t !== text || t.length < REALTIME_CONFIG.PAUSE_MIN_LEN) return;
            companionState.silentRetries++;
            companionState.lastJudgeTime = Date.now();
            triggerAiAnalysis(t, 'pause');
        }, delay);
    }
    // v2 辅助：计算 deleteRetypeRatio（delete 后 1s 内出现 insert 视为"重输"）
    let recentDeleteAt = 0;
    contentInput.addEventListener('input', (e) => {
        if (!canAnalyze()) return;
        const now = Date.now();
        companionState.typingSignal.lastInputAt = now;

        // v1 扩展：打字轨迹收集
        let action = 'insert';
        if (e.inputType === 'deleteContentBackward' || e.inputType === 'deleteContentForward') {
            companionState.typingSignal.delete++;
            action = 'delete';
            recentDeleteAt = now;
        }
        if (e.inputType === 'historyUndo') {
            companionState.typingSignal.undo++;
            action = 'undo';
        }
        // v2 扩展：delete 后 1s 内 insert → 重输计数 +1
        if (action === 'insert' && recentDeleteAt && now - recentDeleteAt < 1000) {
            companionState.deleteInsertPairs++;
        }
        // v2 扩展：按键间隔序列
        if (companionState.lastKeyTs > 0) {
            const gap = now - companionState.lastKeyTs;
            companionState.keyIntervals.push(gap);
            if (companionState.keyIntervals.length > 100) companionState.keyIntervals.shift();
        }
        companionState.lastKeyTs = now;
        // v2 扩展：按键事件原始流（限长 500）
        companionState.keyEvents.push({ ts: now, action });
        if (companionState.keyEvents.length > 500) companionState.keyEvents.shift();

        // 修改频率：2s 内多少次 input
        companionState.modifyFreqCounter++;
        clearTimeout(companionState.modifyFreqTimer);
        companionState.modifyFreqTimer = setTimeout(() => { companionState.modifyFreqCounter = 0; }, 2000);

        // v1 扩展：停顿触发（>3s 无输入 → triggerType='pause'）
        // 不再要求「必须停顿才回话」，也不再要求 20 字：停顿只影响后端开口权重
        clearTimeout(companionState.pauseTimer);
        clearTimeout(companionState.silentRetryTimer);
        companionState.silentRetries = 0;
        companionState.pauseTimer = schedulePauseCheck();

        lastUserInputTime = Date.now();
        const text = contentInput.value.trim();

        // 决策锁：她已经开口 → 这一轮必须说完，用户继续打字也不再中断；新内容等她说完再补读一次
        if (companionState.phase === 'REPLYING') {
            clearTimeout(aiJudgeTimer);
            clearTimeout(companionState.pauseTimer);
            if (text.length > companionState.lastAnalyzedLen) companionState.pendingCatchup = true;
            return;
        }

        companionState.isTyping = true;
        clearTimeout(companionState.typeTimer);
        companionState.typeTimer = setTimeout(() => {
            companionState.isTyping = false;
        }, 500);

        if (text.length === 0) {
            clearTimeout(aiJudgeTimer);
            companionState.preRunTriggered = false; // 清空：下次输入可以重新预跑
            companionState.repliedText = '';        // 清空：新的一篇，重新从零读
            return;
        }

        // v3 预跑（边写边预跑）：首次输入就起一次请求，不等防抖
        // 条件：还没触发过预跑 且 (≥30 字 或 句末标点)
        const tail = text.slice(-1);
        const tailMarked = REALTIME_CONFIG.PRERUN_TAIL_MARKS.indexOf(tail) !== -1;
        if (!companionState.preRunTriggered && !companionState.isAiPending
                && (text.length >= REALTIME_CONFIG.PRERUN_MIN_LEN || tailMarked)) {
            companionState.preRunTriggered = true;
            companionState.preRunDraftLenAtStart = text.length;
            companionState.lastJudgeTime = Date.now();
            companionState.preRunIsFirstRun = true;
            triggerAiAnalysis(text, tailMarked ? 'input' : 'prerun');
            clearTimeout(aiJudgeTimer);   // 预跑已经起了，取消原来的防抖
            return;
        }

        // 表情/反应完全交给 AI：内容变化后由防抖请求让她先读日记再决定情绪，本地不再用关键词抢先变脸
        clearTimeout(aiJudgeTimer);
        // 自适应防抖：句子写完立刻读（500ms）；短稿 900ms；长稿 2s 防止打断思路
        const delay = judgeDelayFor(text);
        aiJudgeTimer = setTimeout(() => {
            const t = contentInput.value.trim();
            if (t.length === 0) return;
            if (t.length <= companionState.lastAnalyzedLen) return; // 没有新内容
            if (companionState.isAiPending) return;
            // 不设说话冷却：开不开口完全交给 AI 判断；仅保留沉默后 4s 间隔防请求轰炸
            const now = Date.now();
            if (now - companionState.lastJudgeTime <= REALTIME_CONFIG.SILENCE_COOLDOWN) return; // 刚判断过（多半刚沉默）
            companionState.lastJudgeTime = now;
            triggerAiAnalysis(t, 'modify');   // v1 扩展：triggerType='modify'（自适应防抖触发）
        }, delay);
    });

    /**
     * 自适应防抖时长：
     * - 句末标点收尾 → 她读得懂整句，立刻开口（500ms）
     * - 长稿（≥80 字）→ 回到 2s，避免写到一半被打断
     * - 其余短稿 → 900ms
     */
    function judgeDelayFor(text) {
        const tail = text.slice(-1);
        if ('。！？!?…\n；;'.indexOf(tail) !== -1) return REALTIME_CONFIG.JUDGE_DEBOUNCE_SENTENCE_MS;
        if (text.length >= REALTIME_CONFIG.JUDGE_LONG_TEXT_LEN) return REALTIME_CONFIG.JUDGE_DEBOUNCE_LONG_MS;
        return REALTIME_CONFIG.JUDGE_DEBOUNCE_MS;
    }

    // v1 扩展：ESC 键中断当前流式生成（Madeline 正在说话时按）
    document.addEventListener('keydown', (e) => {
        if (e.key === 'Escape' && companionState.isAiPending) {
            const token = localStorage.getItem('token');
            apiFetch('/diary/companion/stream', {
                method: 'POST',
                headers: Object.assign({ 'Content-Type': 'application/json' }, token ? { 'Authorization': token } : {}),
                body: JSON.stringify({
                    draft: '',
                    sessionId: companionState.sessionId,
                    triggerType: 'interrupt',
                    interrupt: true
                })
            }).catch(() => {});
            // 用户主动喊停：立刻解冻，且不补读（他要的就是这一刻安静）
            companionState.isAiPending = false;
            companionState.phase = 'IDLE';
            companionState.pendingCatchup = false;
        }
    });

    function attachReplyFeedback(row, reply) {
        const group = document.createElement('div');
        const status = document.createElement('span');
        status.setAttribute('role', 'status');
        let busy = false;
        group.className = 'reply-feedback';
        for (const label of ['👍', '👎', '太长，今天简短些']) {
            const reason = label === '太长，今天简短些' ? 'too_long' : undefined;
            const feedback = reason ? '👎' : label;
            const button = document.createElement('button');
            button.type = 'button';
            button.textContent = label;
            if (reason) button.dataset.reason = reason;
            button.setAttribute('aria-label', reason ? label : feedback === '👍' ? '有帮助' : '没帮助');
            button.setAttribute('aria-pressed', 'false');
            button.onclick = async () => {
                if (busy || !draft.current() || button.getAttribute('aria-pressed') === 'true') return;
                busy = true;
                status.textContent = '';
                try {
                    const res = await apiFetch('/diary/companion/feedback', {
                        method: 'POST',
                        headers: { 'Content-Type': 'application/json', Authorization: localStorage.getItem('token') },
                        body: JSON.stringify({ ...reply, feedback, reason })
                    });
                    if (!res.ok || !(await res.json()).success) throw new Error();
                    if (reason && draft.current()) savePreference('short_today');
                    for (const item of group.querySelectorAll('button')) {
                        item.setAttribute('aria-pressed', String(item === button));
                        item.style.opacity = item === button ? '1' : '.4';
                    }
                } catch {
                    status.textContent = '未保存，请重试';
                } finally {
                    busy = false;
                }
            };
            group.appendChild(button);
        }
        group.appendChild(status);
        const atBottom = chatMessages.scrollHeight - chatMessages.clientHeight - chatMessages.scrollTop < 24;
        row.appendChild(group);
        if (atBottom) chatMessages.scrollTop = chatMessages.scrollHeight;
    }
    // ===== 保存特效：帧动画出现在日记本右下角 =====
    const SAVE_FRAMES = [];
    for (let i = 0; i <= 20; i++) {
        SAVE_FRAMES.push('save/saveIcon' + String(i).padStart(5, '0') + '.png');
    }
    const saveIcons = [];

    // ===== 草莓音效（外层作用域，供 saveDiary 调用） =====
    const berrySound = new Audio('celeste-sounds/strawberry.wav');
    berrySound.volume = 0.7;
    function playBerrySound() {
        if (!window.__audioGestured) return;
        try { berrySound.currentTime = 0; berrySound.play().catch(() => {}); } catch (e) {}
    }
// ===== 保存成功音效 =====
    const saveSuccessSound = new Audio('celeste-sounds/ui_main_savefile_rename_start.wav');
    saveSuccessSound.volume = 0.7;
    function playSaveSuccessSound() {
        if (!window.__audioGestured) return;
        try { saveSuccessSound.currentTime = 0; saveSuccessSound.play().catch(() => {}); } catch (e) {}
    }

    function initSaveIcons() {
        pageEls.forEach((page, idx) => {
            const img = document.createElement('img');
            img.src = 'save/nonanimated.png';
            img.alt = 'save';
            img.className = 'journal-save';
            img.style.cssText = 'position:absolute; bottom:8%; right:15%; width:110px; height:110px; z-index:10; cursor:pointer; image-rendering:pixelated;';
            img.addEventListener('click', function() {
                if (contentInput && contentInput.value.trim()) {
                    saveDiary();
                }
            });
            page.appendChild(img);
            saveIcons.push(img);
        });
    }
    initSaveIcons();

    function playSaveAnimation() {
        const curIcon = saveIcons[bookCur];
        if (!curIcon) return;
        playSaveSuccessSound();
        let frame = 0;
        curIcon.src = SAVE_FRAMES[0];
        const timer = setInterval(() => {
            frame++;
            if (frame >= SAVE_FRAMES.length) {
                clearInterval(timer);
                curIcon.src = 'save/nonanimated.png';
                return;
            }
            curIcon.src = SAVE_FRAMES[frame];
        }, 60);
    }
    // ================================================================
    // ===== 主线4：草莓与篝火（收集系统） =====
    // ================================================================
    function berryBalanceLocal() {
        return window.berryBalance();
    }
    function applyBerryBgm() {
        const p = localStorage.getItem('berryBgm');
        const src = document.querySelector('#bgmPlayer source');
        if (src && p) { src.src = 'bgm/' + p + '.mp3'; }
    }

    function refreshShopUI() {
        const c = document.getElementById('sbCount');
        if (c) c.textContent = berryBalanceLocal();
    }
    function initStrawberryShop() {
        if (document.getElementById('strawberryBonfire')) return;
        const w = document.createElement('div');
        w.id = 'strawberryBonfire';
        w.title = '我的草莓';
        w.innerHTML =
            '<div class="sb-straw"><img src="celeste-collectables/strawberry.png" alt="strawberry"><span id="sbCount">0</span></div>';
        document.body.appendChild(w);
        w.addEventListener('click', () => {
            badelineSay('为草莓数欢呼吧！那是你成长过程的见证');
        });
        refreshShopUI();
        // 草莓数变化（写日记/草莓籽组合/商店消费）时实时刷新这一栏
        window.addEventListener('berries:change', refreshShopUI);
        // 进页面先与后端权威余额对账（跨设备写日记/消费后保持一致）
        if (typeof window.syncBerryBalance === 'function') syncBerryBalance();
    }
    function updateBonfire(d) {
        const fire = document.getElementById('sbFire');
        const cnt = document.getElementById('sbCount');
        if (!fire || !cnt) return;
        cnt.textContent = d.total;
        const s = d.streak;
        let sz, clr, clr2, show = false;
        if (s >= 30)      { sz = 26; clr = '#ff4444'; clr2 = '#ffe36d'; show = true; }
        else if (s >= 7)  { sz = 20; clr = '#ff6600'; clr2 = '#ffcc00'; show = true; }
        else if (s >= 3)  { sz = 15; clr = '#ff8800'; clr2 = '#ffaa33'; show = true; }
        else if (s >= 1)  { sz = 9;  clr = '#ffaa44'; clr2 = '#ffcc66'; show = true; }
        else              { sz = 0; clr = '#888'; clr2 = '#aaa'; }
        fire.querySelectorAll('.sb-flame,.sb-spark,.sb-smoke,.sb-label').forEach(e => e.remove());
        if (show) {
            const fl = document.createElement('div');
            fl.className = 'sb-flame';
            fl.style.cssText = 'width:' + sz + 'px;height:' + (sz * 1.4) + 'px;background:radial-gradient(ellipse at bottom,' + clr2 + ',' + clr + ' 70%,transparent);box-shadow:0 0 ' + (sz / 2) + 'px ' + clr + ';';
            fire.insertBefore(fl, fire.firstChild);
            if (s >= 3) for (let i = 0; i < 2; i++) {
                const sp = document.createElement('div');
                sp.className = 'sb-spark';
                sp.style.cssText = 'left:' + (30 + Math.random() * 40) + '%;bottom:' + (4 + sz * 0.6) + 'px;animation-delay:' + (Math.random() * 1.2) + 's;';
                fire.appendChild(sp);
            }
            const lb = document.createElement('div');
            lb.className = 'sb-label';
            lb.textContent = s >= 30 ? '\u2605' + s : s + '天';
            fire.appendChild(lb);
        } else {
            const sm = document.createElement('div');
            sm.className = 'sb-smoke';
            sm.style.cssText = 'left:50%;bottom:6px;transform:translateX(-50%);';
            fire.insertBefore(sm, fire.firstChild);
        }
    }
    function onSaveStreak(epoch) {
        const today = new Date().toDateString();
        const last = localStorage.getItem('diaryLastSaveDate') || '';
        const prev = parseInt(localStorage.getItem('diaryStreak') || '0');
        let streak;
        if (!last) streak = 1;
        else if (last === today) streak = prev;
        else {
            const y = new Date(); y.setDate(y.getDate() - 1);
            streak = (last === y.toDateString()) ? prev + 1 : 1;
        }
        localStorage.setItem('diaryStreak', String(streak));
        localStorage.setItem('diaryLastSaveDate', today);
        const total = parseInt(localStorage.getItem('diarySaveCount') || '0');
        updateBonfire({ total: total, streak: streak });
        refreshShopUI();
        if (!canAnalyze(epoch)) return;
        const lines3 = ['三天了！篝火生起来了……我们在这里扎营了。', '连续三天！山上的篝火最温暖。'];
        const lines7 = ['一周了！你真的坚持下来了……我很感动。', '七天连续，这篝火够照亮整个山脊了。'];
        const lines30 = ['三十天……你已经是山上的老朋友了。', '传说连续写三十天日记的人，能看见山顶的星星。'];
        if (streak === 3) addMadelineMessage(lines3[Math.floor(Math.random() * lines3.length)], '可爱');
        if (streak === 7) addMadelineMessage(lines7[Math.floor(Math.random() * lines7.length)], '可爱');
        if (streak === 30) addMadelineMessage(lines30[Math.floor(Math.random() * lines30.length)], '可爱');
    }
    // ===== 保存日记（含最终分析 + 状态重置） =====
    async function respondToSave(title, content, epoch) {
        if (!canAnalyze(epoch)) return;
        // 总结和动画独立于保存确认；模型超时不能卡住下一次保存。
        const sum = await api('/diary/summary', 'POST', { title, content }, 30000);
        if (!canAnalyze(epoch) || !sum?.success || !sum.data?.message) return;
        const emotion = sum.data.emotion || '默认';
        await addMadelineMessage(sum.data.message, emotion, false, true);
        if (canAnalyze(epoch) && window.featherTrigger?.isBadMood(emotion)) {
            window.featherTrigger.requestFromSave(emotion);
        }
    }

    let savingDiary = false;
    async function saveDiary() {
        if (savingDiary || !draft.current()) return;
        const title = titleInput.value.trim();
        const content = contentInput.value.trim();
        if (!content) { showToast('写点什么再保存吧~', 'error'); return; }
        const sent = draft.beginSave();
        if (!sent) return;
        const payload = sent.payload;
        const epoch = pauseEpoch;
        if (paused) payload.pauseCompanion = true;
        savingDiary = true;
        cancelEdit.disabled = true;
        if (saveBtn) { saveBtn.disabled = true; saveBtn.textContent = 'Saving...'; }

        let confirmed = false;
        try {
            const res = await api('/diary', 'POST', payload, 30000);
            if (!draft.current()) return;
            if (res.success) {
                confirmed = true;
                draft.acknowledge(sent, res.data);
                playSaveAnimation();
                showToast(payload.id ? '更新成功！' : '保存成功！', 'success');
                companionState.lastAnalyzedText = '';
                companionState.lastAnalyzedLen = 0;
                companionState.emotionHistory = [];
                updateThemeByEmotion('默认');
                respondToSave(title, content, epoch).catch(() => {});
                setTimeout(() => {
                    if (canAnalyze(epoch) && typeof proactiveBubble === 'function') proactiveBubble();
                }, 2000);

                // ---- 困境检测 → 生成课件写进 berryos 桌面格子 ----
                // 节流：同一次保存只触发一次；日记页不弹、不加载播放器，只把结果写进缓存
                if (canAnalyze(epoch) && window.BerryDetect && window.BerryPPTGen && !window._pptTriggeredThisSession) {
                    window._pptTriggeredThisSession = true;
                    detectionSnapshot = payload.content;
                    setTimeout(async function () {
                        try {
                            if (canAnalyze(epoch)) await window.BerryPPTGen.triggerAndGenerate();
                        } catch (e) { /* 失败不打断保存流程 */ }
                        finally { detectionSnapshot = null; }
                    }, 4000);
                }
                if (canAnalyze(epoch)) pmCelebrate();
                if (!payload.id) {
                    const saveCnt = parseInt(localStorage.getItem('diarySaveCount') || '0') + 1;
                    localStorage.setItem('diarySaveCount', String(saveCnt));
                    syncBerryBalance();
                    if (canAnalyze(epoch)) pmMilestone(saveCnt);
                    playBerrySound();
                    renderCoverStamps();
                }
                onSaveStreak(epoch);
            } else {
                draft.failed();
                showToast(res.msg || '保存失败', 'error');
            }
        } catch (e) {
            if (!confirmed && draft.current()) draft.failed();
            console.error('保存流程异常:', e);
        } finally {
            savingDiary = false;
            cancelEdit.disabled = false;
            if (saveBtn) { saveBtn.disabled = false; saveBtn.textContent = 'SAVE'; }
        }
    }
    if (saveBtn) saveBtn.addEventListener('click', saveDiary);
    // 按钮已移除，Ctrl+S 保存
    window.addEventListener('keydown', e => {
        if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 's') { e.preventDefault(); saveDiary(); }
    });
    // ================================================================
    // ===== 初始化 =====
    // ================================================================
    // ===== 像素 Madeline 行为树 v3（贴地行走 + 坐/睡/醒/摔） =====
    const pm = document.getElementById('pixelMadeline');

    let pmCurName = '';

    // 新动作沿用 Celeste 原始 32×32 帧，全部走 PM_FRAMES / pmSetSrc 同一条序列播放路径
    const PM_PLAYER = 'Atlases/Gameplay/characters/player/';
    // 替班 Badeline：身体帧（暗紫 NPC 套）与头发贴图（亮紫、含 hair/bangs）在两个目录
    const PM_BADELINE_BODY = 'Atlases/Gameplay/characters/badeline/';
    const PM_BADELINE_HAIR = 'Atlases/Gameplay/characters/player_badeline';
    const PM_SRC = {
        move: 'celeste-gui/madeline-move.gif',
        fun: 'celeste-gui/madeline-fun.gif',
        bounce: 'celeste-gui/bounceline.gif',
        sit: 'celeste-gui/madeline-sitdown.gif',
        sleep: 'celeste-gui/madeline-sleep.gif',
        wake: 'celeste-gui/madeline-wakeup.gif',
        fall: 'celeste-player/fallPose00.png',
        idleA: PM_PLAYER + 'idleA00.png',
        idleC: PM_PLAYER + 'idleC00.png',
        lookUp: PM_PLAYER + 'lookUp00.png',
        shaking: PM_PLAYER + 'shaking00.png',
        hug: PM_PLAYER + 'hug00.png',
        tired: PM_PLAYER + 'tired00.png'
    };
    const pmState = {
        x: window.innerWidth * 0.15,
        y: window.innerHeight - 80,
        dir: 1,
        mode: 'walk',
        modeUntil: 0,
        targetX: null,
        targetY: null,
        hopT: -1,
        poseUntil: 0,
        poseReturn: '',
        wasHopping: false,
        nextMurmur: 0
    };

    // ===== Badeline 替班（持久接管）=====
    // 独立键、无过期：镜之房间 Badeline 出场完成时写入 '1'（shelf.js），日记页只认这个键。
    // 唯一出口：右上「恢复 Madeline」按钮（清键 → 回 Madeline）。
    const SHIFT_KEY = 'badelineDiaryStandInV1';
    function readShiftDiary() {
        try { return localStorage.getItem(SHIFT_KEY) === '1'; } catch (e) { return false; }
    }
    function clearShiftDiary() {
        try { localStorage.removeItem(SHIFT_KEY); } catch (e) {}
    }
    let PM_BADELINE_STANDIN = readShiftDiary();
    let baAnim = null;   // Badeline 替班的 PNG 序列播放器（png-anim.js）
    let baMode = 'lookUp';
    let baModeUntil = 0;
    let baEmotionUntil = 0;
    const baLastReact = { angry: -1e9, gloomy: -1e9, concerned: -1e9, positive: -1e9 };
    let baQuickTalk = false;   // 单击台词期间忽略面板情绪，避免同一次点击既 laugh 又 tired
    let baHoverSince = 0, baHoverCoolUntil = 0, baHoverCapUntil = 0;
    if (PM_BADELINE_STANDIN) {
        // 尺寸改由 class 控制：序列帧是 blob URL，匹配不到 [src*="badeline/"] 的属性选择器
        pm.classList.add('is-badeline');
        pmCurName = 'badeline';
        pm.alt = 'Badeline';
        pm.title = 'Badeline 在替班';
        pmState.mode = 'badeline';
        pmState.dir = 1;
        if (window.PngAnim) {
            // onFrame 每帧把本体当前帧同步给头发叠层（见 baHairFrame）
            baAnim = window.PngAnim.create(pm, { onFrame: baHairFrame });
            pm.src = window.PngAnim.frameUrl('lookUp', 0);   // 先出首帧，避免闪一下 Madeline
            baAnim.play('lookUp');
            // 与常态 lookUp 时长一致，避免首帧就被动作树立刻切走
            baModeUntil = performance.now() + 2000 + Math.random() * 2000;
        } else {
            pm.src = 'celeste-player/badeline/lookingUp_f.gif';   // 播放器缺席时的静态兜底
        }
        // 128px 立绘按脚底贴地摆放（默认 y 是按 56px 算的，直接沿用会溢出屏幕）
        pmState.y = window.innerHeight - (pm.offsetHeight || 128) - 8;
        pm.style.transform = 'translate(' + Math.round(pmState.x) + 'px,' + Math.round(pmState.y) + 'px)';
        const resetBtn = document.createElement('button');
        resetBtn.type = 'button';
        resetBtn.textContent = '恢复 Madeline';
        resetBtn.style.cssText = 'position:fixed;right:14px;top:14px;z-index:900;padding:6px 12px;border-radius:999px;' +
            'border:1px solid rgba(190,150,255,.55);background:rgba(28,12,50,.8);color:#e8dcff;' +
            'font-size:12px;letter-spacing:.12em;cursor:pointer;';
        resetBtn.addEventListener('click', () => {
            clearShiftDiary();
            PM_BADELINE_STANDIN = false;
            if (baAnim) { baAnim.stop(); baAnim = null; }
            // 头发贴图/颜色是按替班态载入的，回 Madeline 需要重新按 player 套装加载
            pmHairHide();
            pmHairReady = false; pmHairFailed = false;
            pmHairTex = null; pmHairObj = null;
            pmHairAct = ''; pmHairFrameSrc = ''; pmHairLastT = 0;
            pmHairInit();
            pm.classList.remove('is-badeline');
            pmCurName = '';
            pm.alt = 'Madeline';
            pm.title = '点我聊天';
            pmState.mode = 'walk';
            pmState.dir = 1;
            pmState.modeUntil = 0;
            pmState.targetX = null;
            pmSetSrc(PM_SRC.move);
            resetBtn.remove();
        });
        document.body.appendChild(resetBtn);
    }
    // 供羽毛拦截复用现有驻场状态（只读，不参与过期/恢复逻辑）
    window.isBadelineStandIn = function () { return PM_BADELINE_STANDIN; };

    // ===== Badeline 替班动作树（PNG 序列）=====
    // 结构与参数对齐 shelf 那套：常态加权轮换 idle / lookUp / tired；一次性动作播完回 lookUp；
    // 生气类情绪打断一切，播完回落到抬头待机。差别只在本页没有游荡位移，
    // 所以 shelf 的「走到目标后站定」换成本页的等价条件：鼠标不在头顶 + 没有情绪窗口。
    const BA_ANGRY = {
        angry: 1, angryAlt: 1, yell: 1, freakA: 1, freakB: 1, freakC: 1,
        '怨恨': 1, '恼火': 1, '强压怒火': 1, '喊叫': 1, '崩溃边缘': 1, '风暴': 1, '失控': 1
    };
    const BA_GLOOMY = {
        sad: 1, upset: 1, sigh: 1,
        '低落': 1, '委屈': 1, '叹息': 1, '不开心': 1, '悲伤': 1, '孤独': 1, '难过': 1, '伤心': 1
    };
    // 关切/不安类：与 shelf 的 EMO_TO_MODE 一致，落到抬头
    const BA_CONCERNED = {
        worried: 1, worriedAlt: 1, concerned: 1, serious: 1,
        '不安': 1, '强装镇定': 1, '关切': 1, '认真': 1
    };
    const BA_POSITIVE = {
        peaceful: 1, surprised: 1,
        '可爱': 1, '惊讶': 1, '开心': 1
    };
    // 常态动作时长（ms），与 shelf 的 DUR 一致
    const BA_DUR = { lookUp: [2000, 4000], idle: [1200, 2600] };
    const BA_ONE_SHOT = { tired: 1, laugh: 1, angry: 1 };
    // 情绪窗口：窗口内空闲动作不抢镜
    const BA_HOLD = { angry: 6000, gloomy: 4000, concerned: 3000, positive: 3000 };

    function baClipMs(name) {
        const p = window.PngAnim && window.PngAnim.PRESETS[name];
        if (!p) return 0;
        const d = Array.isArray(p.delay) ? p.delay[0] : p.delay;
        return p.n * d;
    }
    function baDuration(name, now) {
        if (name === 'lookUp' || name === 'idle') {
            const r = BA_DUR[name];
            return now + r[0] + Math.random() * (r[1] - r[0]);
        }
        return now + baClipMs(name) + 600;   // 一次性：onEnd 为主，modeUntil 只兜底
    }
    // 一次性动作播完：回 lookUp 待机；中途被别的模式接管则忽略旧回调
    function baClipEnd(name) {
        return function () {
            if (baMode !== name || !BA_ONE_SHOT[name]) return;
            baEnter('lookUp');
        };
    }
    function baEnter(name, now) {
        if (!baAnim || !window.PngAnim || !window.PngAnim.PRESETS[name]) return;
        now = now || performance.now();
        baMode = name;
        baModeUntil = baDuration(name, now);
        baAnim.play(name, { next: null, onEnd: baClipEnd(name) });
    }
    // 常态加权池：沿用 shelf 的 lookUp .24 / tired .10，roam+sleep 的份额归 idle
    // （本页没有游荡与睡姿，站立待机就是常态）
    function baPickMode(now) {
        const pool = [['idle', .66], ['lookUp', .24], ['tired', .10]]
            .filter(p => p[0] !== baMode);
        const total = pool.reduce((s, p) => s + p[1], 0);
        let r = Math.random() * total;
        for (const [k, w] of pool) {
            r -= w;
            if (r <= 0) { baEnter(k, now); return; }
        }
        baEnter(pool[0][0], now);
    }
    // 头顶悬停区：参数与 Madeline 的 PM_LOOK 完全一致
    // （左右各半宽 +24px、头顶上方 4–160px、停留 500ms、冷却 900ms、单次上限 30s）
    function baLookZone() {
        const bw = layoutCache.bw, bh = layoutCache.bh;
        const cx = pmState.x + bw * 0.44;     // 32×32 帧的可视身体中心
        const headTop = pmState.y + bh * 0.47;
        const dx = Math.abs(pmPointer.x - cx);
        const dy = pmPointer.y - headTop;
        return pmPointer.valid && dx <= bw / 2 + PM_LOOK.side &&
               dy <= -PM_LOOK.aboveMin && dy >= -PM_LOOK.aboveMax;
    }
    function baHoverTick(now) {
        if (!pmPointer.valid) { baHoverSince = 0; return false; }
        if (baMode === 'lookUp' && baHoverCapUntil) {
            if (!baLookZone()) {
                // 鼠标离开头顶：立刻收回站定，并按 PM_LOOK 冷却
                baHoverCapUntil = 0;
                baHoverCoolUntil = now + PM_LOOK.cooldown;
                baEnter('idle', now);
            } else if (now >= baHoverCapUntil) {
                // 单次抬头上限：退出后进入冷却
                baHoverCapUntil = 0;
                baHoverCoolUntil = now + PM_LOOK.cooldown;
                baEnter('idle', now);
            }
            return true;
        }
        if (!baLookZone() || now < baEmotionUntil) { baHoverSince = 0; return false; }
        if (BA_ONE_SHOT[baMode]) return true;   // 一次性动作/情绪反应不打断
        if (!baHoverSince) baHoverSince = now;
        if (now - baHoverSince < PM_LOOK.dwell) return true;
        if (now < baHoverCoolUntil) return true;
        baEnter('lookUp', now);
        baHoverCapUntil = now + PM_LOOK.cap;
        baHoverSince = 0;
        return true;
    }
    function baReactToEmotion(raw, fallbackRaw) {
        if (!PM_BADELINE_STANDIN || !baAnim || baQuickTalk) return;
        const emo = String(raw == null ? '' : raw).trim();
        if (!emo) return;
        const now = performance.now();
        let kind = '', name = '';
        if (BA_ANGRY[emo]) { kind = 'angry'; name = 'angry'; }
        else if (BA_GLOOMY[emo]) { kind = 'gloomy'; name = 'tired'; }
        else if (BA_CONCERNED[emo]) { kind = 'concerned'; name = 'lookUp'; }
        else if (BA_POSITIVE[emo]) { kind = 'positive'; name = 'laugh'; }
        // 并集键（surprised/peaceful）优先；它不在本套里时退回 Badeline 角色键（如 panic→worried）
        if (!kind) {
            if (fallbackRaw && fallbackRaw !== emo) return baReactToEmotion(fallbackRaw);
            return;
        }
        if (baMode === name) {   // 同一种反应正在播：只续情绪窗口，不重启帧表
            baEmotionUntil = Math.max(baEmotionUntil, now + BA_HOLD[kind]);
            return;
        }
        if (now - baLastReact[kind] < 2500) return;   // 反应式冷却，防连续消息刷屏
        if (baMode === 'angry') return;               // 生气反应优先，不被别的情绪顶掉
        baLastReact[kind] = now;
        baEmotionUntil = Math.max(baEmotionUntil, now + BA_HOLD[kind]);
        baHoverSince = 0;
        baEnter(name, now);
    }
    // 单击：先播一次身体反应（与 shelf 一致），再走 260ms 防抖的游戏对话框
    function baLaugh() {
        if (!baAnim || baMode === 'angry') return;
        baHoverSince = 0;
        baEnter('laugh', performance.now());
    }
    // 播放器每帧回调：把 Badeline 本体当前帧交给头发叠层（用原始帧路径查锚点元数据）
    function baHairFrame(act, i) {
        if (!PM_BADELINE_STANDIN || !window.PngAnim) return;
        pmHairSwitch(act, window.PngAnim.frameUrl(act, i), i);
    }
    function baTick(now) {
        if (!baAnim) return;
        if (baHoverTick(now)) return;
        if (BA_ONE_SHOT[baMode] && now >= baModeUntil) { baEnter('lookUp', now); return; }  // onEnd 失效兜底
        if (now < baEmotionUntil) return;   // 情绪窗口内：空闲动作不抢
        if (now >= baModeUntil) baPickMode(now);
    }
    // ===== 布局缓存：禁区 rect / 精灵尺寸 300ms 刷新一次，帧循环不再触发强制布局 =====
    let layoutCache = { rects: [], bw: 56, bh: 56, groundY: 0, ts: -1e9 };
    function refreshLayoutCache() {
        const zones = [];
        if (gameDialog.classList.contains('show')) zones.push({ r: gameDialog.getBoundingClientRect(), m: 14 });
        const book = document.getElementById('journalBook');
        if (book) zones.push({ r: book.getBoundingClientRect(), m: 14 });
        const acts = document.querySelector('.diary-actions');
        if (acts) zones.push({ r: acts.getBoundingClientRect(), m: 16 });
        layoutCache.rects = zones;
        layoutCache.bw = pm.offsetWidth || layoutCache.bw;
        layoutCache.bh = pm.offsetHeight || layoutCache.bh;
        layoutCache.groundY = window.innerHeight - layoutCache.bh - 8;
        layoutCache.ts = performance.now();
    }
    setInterval(refreshLayoutCache, 300);
    window.addEventListener('resize', refreshLayoutCache);
    window.addEventListener('scroll', refreshLayoutCache, true);

    function pmGroundY() {
        if (performance.now() - layoutCache.ts > 500) refreshLayoutCache();
        return layoutCache.groundY;
    }
    const PM_FRAMES = {};
    const PM_FRAME_DELAY = {};   // 每个序列自己的帧间隔（缺省 55ms，与 fallPose 一致）
    const PM_FRAME_LOOP = {};    // 需要循环的动作（tired）
    PM_FRAMES[PM_SRC.fall] = (function () {
        const a = [];

        for (let i = 0; i < 11; i++) a.push('celeste-player/fallPose' + String(i).padStart(2, '0') + '.png');
        return a;
    })();
    function pmRegisterFrames(key, prefix, count, delay, loop) {
        const a = [];
        for (let i = 0; i < count; i++) a.push(PM_PLAYER + prefix + String(i).padStart(2, '0') + '.png');
        PM_FRAMES[key] = a;
        PM_FRAME_DELAY[key] = delay;
        if (loop) PM_FRAME_LOOP[key] = true;
    }
    pmRegisterFrames(PM_SRC.idleA, 'idleA', 12, 70, false);
    pmRegisterFrames(PM_SRC.idleC, 'idleC', 12, 70, false);
    pmRegisterFrames(PM_SRC.lookUp, 'lookUp', 8, 90, false);
    pmRegisterFrames(PM_SRC.tired, 'tired', 4, 160, true);
    // ===== 头发叠层：只给缺发的 player atlas 动作补发 =====
    // 基准来自已烘焙 GIF（madeline-move / madeline-fun / bounceline）逐帧实测：
    //   主色 #AC3232、暗部 #5A1A1A、描边 #040000；
    //   发顶约在头顶上方 0.25 个身体高，发尾约到头顶下方 0.66 个身体高，
    //   发团重心向身后偏移约 0.2 个身体高。
    // celeste-hair.js 只读引用，不修改；这里只负责锚点、朝向与画布同步。
    const PM_HAIR_BAKED = [
        'madeline-move.gif', 'madeline-fun.gif', 'bounceline.gif',
        'madeline-sitdown.gif', 'madeline-sleep.gif', 'madeline-wakeup.gif',
        'fallPose', 'halfWakeUp', 'wakeUp/'
    ];
    function pmNeedsHair(src) {
        if (!src) return false;
        if (src.indexOf(PM_BADELINE_BODY) === 0) return true;   // 替班 badeline 身体帧同样缺发
        if (src.indexOf(PM_PLAYER) !== 0) return false;
        for (let i = 0; i < PM_HAIR_BAKED.length; i++) {
            if (src.indexOf(PM_HAIR_BAKED[i]) !== -1) return false;
        }
        return true;
    }
    const pmHairCanvas = document.createElement('canvas');
    pmHairCanvas.id = 'pixelMadelineHair';
    pmHairCanvas.width = 32;
    pmHairCanvas.height = 32;
    pmHairCanvas.setAttribute('aria-hidden', 'true');
    document.body.appendChild(pmHairCanvas);
    const pmHairCtx = pmHairCanvas.getContext('2d');
    const PM_HAIR_META = Object.create(null);   // src -> {w, h}：只记帧尺寸，锚点按原作规则算
    let pmHairTex = null, pmHairObj = null, pmHairReady = false, pmHairFailed = false;
    let pmHairAct = '', pmHairFrameSrc = '', pmHairVisible = false, pmHairLastT = 0;

    // 原作 PlayerHair 的锚点只认精灵 Origin，不认像素内容：
    //   Nodes[0] = RenderPosition(脚底) + (0,-9*Scale.Y) + HairOffset*(Facing,1)
    // characters/player 与 characters/badeline 的帧统一 Origin (16,32)（Sprites.xml <Justify .5,1>），
    // 所以这里只记录帧尺寸；更新时用 (宽/2, 高) 当脚底，(0,-9) 由 Hair.update 内部减。
    // HairOffset 逐帧不同，直接抄原作 Sprites.xml <Metadata><Frames path="..." hair="x,y[:bangs]|...">：
    //   索引 = 该动作 PNG 目录里的帧号（0 起），与 PngAnim.frameUrl / PM_FRAMES 序号一致；
    //   x 在 Hair.update 里乘朝向；第三项 :n 指定刘海帧（bangs0n）。
    // 两套 metadata 各自独立：替班身体帧读 badeline，Madeline 读 player。
    const PM_HAIR_OFF_BAD = {
        lookUp: [[0, -2], [0, -2], [0, -2], [0, -2], [-1, -1, 1], [-1, -2, 1], [-1, -2, 1], [-1, -2, 1], [-1, -3, 1]],
        idle:   [[0, -2], [0, -2], [0, -2], [0, -2], [0, -1], [0, -1], [0, -1], [0, -1], [0, -1]],
        tired:  [[0, 1], [0, 2], [0, 1], [0, 0]],
        laugh:  [[0, -3], [0, -3], [0, -3], [0, -2], [0, -2], [0, -2]],
        angry:  [[-1, -3], [-1, -3], [-1, -3], [-1, -2], [-1, -2], [-1, -2]]
    };
    const PM_HAIR_OFF_PLAYER = {
        idleA:   [[0, -2], [-1, -2, 1], [-1, -2, 2], [-1, -2, 2], [-1, -2, 2], [-1, -1, 2], [-1, -1, 2], [-1, -1, 2], [-1, -1, 1], [-1, -1, 1], [-1, -1], [0, -1]],
        idleC:   [[0, -2], [-1, -2], [-2, -2], [-2, -2], [-2, -2], [-2, -2], [1, -1], [2, 0], [0, 0], [-1, -1], [0, -1], [0, -1]],
        lookUp:  [[0, -2], [0, -2], [0, -2], [0, -2], [-1, -2, 1], [-1, -2, 1], [-1, -2, 1], [-1, -2, 1], [-1, -3, 1]],
        tired:   [[0, 1], [0, 2], [0, 1], [0, 0]],
        shaking: [[0, -1]],
        hug:     [[0, 2]]
    };
    function pmHairOffset(act, idx, frameSrc) {
        const table = PM_BADELINE_STANDIN ? PM_HAIR_OFF_BAD : PM_HAIR_OFF_PLAYER;
        const key = PM_BADELINE_STANDIN ? act
            : String(act || frameSrc).split('/').pop().replace(/\.(png|gif)$/i, '').replace(/\d+$/, '');
        const row = table[key];
        return (row && (row[idx] || row[row.length - 1])) || [0, 0];
    }
    function pmHairMeasure(src, im) {
        try {
            PM_HAIR_META[src] = { w: im.naturalWidth || 32, h: im.naturalHeight || 32 };
        } catch (e) { /* 静默：量不出来就不叠发 */ }
    }
    function pmHairPreload(src) {
        if (!pmNeedsHair(src)) return;
        const im = new Image();
        im.onload = () => pmHairMeasure(src, im);
        im.src = src;
    }
    function pmHairInit() {
        if (pmHairReady || pmHairFailed) return;
        try {
            const s = document.createElement('script');
            s.src = 'js/celeste-hair.js';
            s.onload = () => {
                try {
                    if (!window.CelesteHair) { pmHairFailed = true; return; }
                    // 替班：亮紫 player_badeline 贴图 + #672141 填充 + #23152E 描边
                    window.CelesteHair.load(
                        PM_BADELINE_STANDIN ? PM_BADELINE_HAIR : PM_PLAYER,
                        PM_BADELINE_STANDIN ? '#672141' : window.CelesteHair.MADELINE,
                        PM_BADELINE_STANDIN ? '#23152E' : '#000000'
                    ).then(tex => {
                        if (!tex || !tex[0] || !tex[0].hair) { pmHairFailed = true; return; }
                        pmHairTex = tex;
                        pmHairObj = new window.CelesteHair.Hair(tex, 4);
                        pmHairObj.nodes = [];
                        pmHairReady = true;
                    }).catch(() => { pmHairFailed = true; });
                } catch (e) { pmHairFailed = true; }
            };
            s.onerror = () => { pmHairFailed = true; };
            document.head.appendChild(s);
        } catch (e) { pmHairFailed = true; }
    }
    function pmHairHide() {
        if (!pmHairVisible) return;
        pmHairVisible = false;
        pmHairCanvas.style.display = 'none';
    }
    let pmHairIdx = 0;   // 当前动作内的帧号（查原作逐帧 HairOffset）
    function pmHairSwitch(act, frameSrc, idx) {
        if (pmHairAct !== act) {
            pmHairAct = act;
            pmHairLastT = 0;
            if (pmHairObj) pmHairObj.nodes = [];
            try { pmHairCtx.clearRect(0, 0, 32, 32); } catch (e) {}
            pmHairHide();
        }
        pmHairFrameSrc = frameSrc || '';
        pmHairIdx = idx || 0;
    }
    function pmHairUpdate(now) {
        try {
            if (!pmHairReady || pmHairFailed) { pmHairHide(); return; }
            // 替班态由 baHairFrame 直接喂帧；Madeline 仍按当前动作名判定是否缺发
            if (!PM_BADELINE_STANDIN && !pmNeedsHair(pmCurName)) { pmHairHide(); return; }
            if (!pmHairFrameSrc) { pmHairHide(); return; }
            const m = PM_HAIR_META[pmHairFrameSrc];
            if (!m) { pmHairHide(); return; }   // 该帧还没量完：静默跳过，不阻塞行为树
            const off = pmHairOffset(pmHairAct, pmHairIdx, pmHairFrameSrc);
            const ax = m.w / 2 + off[0], ay = m.h - 9 + off[1];   // 原作发根：脚底(帧底边中心) - 9 + 逐帧 HairOffset
            if (pmHairObj.nodes.length !== 4) {
                pmHairObj.nodes = [];
                for (let i = 0; i < 4; i++) pmHairObj.nodes.push({ x: ax - i * 2, y: ay + i * 2 });
                pmHairLastT = now;
            }
            if (!pmHairLastT) pmHairLastT = now;
            const dt = Math.min(0.05, Math.max(0.001, (now - pmHairLastT) / 1000));
            pmHairLastT = now;
            // 本体在本地空间永远朝右，朝向翻转由外层的 scaleX(-1) 统一完成
            pmHairObj.update(m.w / 2, m.h, 1, off[0], off[1], dt, 1);
            pmHairCtx.clearRect(0, 0, 32, 32);
            pmHairObj.draw(pmHairCtx, p => p, 1, off[2] || 0, 1);
            pmHairCanvas.style.width = layoutCache.bw + 'px';
            pmHairCanvas.style.height = layoutCache.bh + 'px';
            pmHairCanvas.style.transform = pm.style.transform;
            if (!pmHairVisible) {
                pmHairVisible = true;
                pmHairCanvas.style.display = 'block';
            }
        } catch (e) { pmHairHide(); }
    }
    pmHairInit();

    // 替班：预量 badeline 五套帧的头顶/脚底锚点（路径与 PngAnim 出帧完全一致）
    if (PM_BADELINE_STANDIN && window.PngAnim) {
        Object.keys(window.PngAnim.PRESETS).forEach(k => {
            const p = window.PngAnim.PRESETS[k];
            for (let i = 0; i < p.n; i++) pmHairPreload(window.PngAnim.frameUrl(p.anim, i));
        });
    }

    // 预加载新帧，首次播放不闪白（PM_FRAMES 里已含 fallPose）
    Object.values(PM_FRAMES).forEach(frames => frames.forEach(pmHairPreload));
    [PM_SRC.shaking, PM_SRC.hug].forEach(pmHairPreload);

    // ===== 汗滴叠层：独立透明 PNG，跟随本体的尺寸 / 朝向 / 抖动 / 跳跃位移 =====
    const pmSweat = document.createElement('img');
    pmSweat.id = 'pixelMadelineSweat';
    pmSweat.alt = '';
    pmSweat.setAttribute('aria-hidden', 'true');
    document.body.appendChild(pmSweat);
    const PM_SWEAT = {
        danger: { prefix: 'sweat/danger', count: 6, delay: 100 },
        still:  { prefix: 'sweat/still',  count: 6, delay: 120 },
        climb:  { prefix: 'sweat/climb',  count: 8, delay: 80 }
    };
    const pmSweatFrames = {};
    Object.keys(PM_SWEAT).forEach(k => {
        const d = PM_SWEAT[k];
        const a = [];
        for (let i = 0; i < d.count; i++) a.push(PM_PLAYER + d.prefix + String(i).padStart(2, '0') + '.png');
        pmSweatFrames[k] = a;
        a.forEach(s => { const im = new Image(); im.src = s; });
    });
    let pmSweatCur = '', pmSweatTimer = null, pmSweatIdx = 0;
    function pmSweatStop() {
        if (pmSweatTimer) { clearInterval(pmSweatTimer); pmSweatTimer = null; }
        pmSweatCur = '';
        pmSweat.style.display = 'none';
    }
    function pmSweatPlay(name) {
        if (pmSweatCur === name) return;
        pmSweatStop();
        const frames = pmSweatFrames[name];
        if (!frames) return;
        pmSweatCur = name;
        pmSweatIdx = 0;
        pmSweat.src = frames[0];
        pmSweat.style.display = 'block';
        pmSweatTimer = setInterval(() => {
            pmSweatIdx = (pmSweatIdx + 1) % frames.length;
            pmSweat.src = frames[pmSweatIdx];
        }, PM_SWEAT[name].delay);
    }
    // 只有这三类动作出汗：发抖=紧张(danger)、低落站姿=静止(still)、正向行走/庆祝=爬升(climb)
    function pmSweatForAction() {
        if (PM_BADELINE_STANDIN || chatOpen) return '';
        const m = pmState.mode;
        if (m === 'shaking') return 'danger';
        if (m === 'tired') return 'still';
        if (m === 'walk' || m === 'celebrate') {
            return isPositive(companionState.currentEmotion) ? 'climb' : '';
        }
        return '';
    }
    function pmUpdateSweat() {
        const name = pmSweatForAction();
        if (!name) { if (pmSweatCur) pmSweatStop(); return; }
        pmSweatPlay(name);
        // 与本体同一块 32×32 坐标空间、同一显示尺寸与同一个 transform，像素完全对齐；
        // 汗滴帧本身只有几颗不透明像素，其余透明，不会盖住身体。
        pmSweat.style.width = layoutCache.bw + 'px';
        pmSweat.style.height = layoutCache.bh + 'px';
        pmSweat.style.transform = pm.style.transform;
    }

    // ===== 鼠标头顶悬停：lookUp 触发区（防抖 + 冷却 + 硬上限） =====
    // 水平：以身体中心为轴，左右各 (半宽 + 24px)；垂直：头顶上方 4–160px。
    // 连续停留 500ms 才进入；移出立即回 idle；离开后 900ms 内不重复进入；单次最长 30s。
    const PM_LOOK = { dwell: 500, cooldown: 900, side: 24, aboveMin: 4, aboveMax: 160, cap: 30000 };
    const pmPointer = { x: -1e9, y: -1e9, valid: false };
    let pmDwellSince = 0;
    let pmLookCooldownUntil = 0;
    function pmClearPointer() { pmPointer.valid = false; pmDwellSince = 0; }
    window.addEventListener('pointermove', e => {
        if (e.pointerType === 'touch') { pmClearPointer(); return; }
        pmPointer.x = e.clientX; pmPointer.y = e.clientY; pmPointer.valid = true;
    }, { passive: true });
    window.addEventListener('blur', pmClearPointer);
    document.addEventListener('mouseleave', pmClearPointer);
    document.addEventListener('pointerout', e => { if (e.relatedTarget === null) pmClearPointer(); });

    function pmIsAtlasAmbient() {
        return pmCurName === PM_SRC.idleA || pmCurName === PM_SRC.idleC || pmCurName === PM_SRC.tired;
    }
    // 原始 32×32 帧的可视身体中心在 x≈14/32，头发顶在 y≈15/32；GIF 从画面顶部开始。
    function pmLookZone() {
        const bw = layoutCache.bw, bh = layoutCache.bh;
        const atlas = pmIsAtlasAmbient() || pmCurName === PM_SRC.lookUp;
        const cx = pmState.x + bw * (atlas ? 0.44 : 0.5);
        const headTop = pmState.y + bh * (atlas ? 0.47 : 0);
        const dx = Math.abs(pmPointer.x - cx);
        const dy = pmPointer.y - headTop;   // 负值 = 在头顶之上
        return {
            cx: cx, headTop: headTop,
            inZone: pmPointer.valid && dx <= bw / 2 + PM_LOOK.side &&
                    dy <= -PM_LOOK.aboveMin && dy >= -PM_LOOK.aboveMax
        };
    }
    function pmCancelLookUp(now) {
        if (pmState.mode === 'lookUp') {
            pmState.mode = 'idle';
            pmState.modeUntil = now + 600 + Math.random() * 400;
            pmSetSrc(PM_SRC.move);
        }
        pmDwellSince = 0;
        pmLookCooldownUntil = now + PM_LOOK.cooldown;
    }
    // 点击/对话优先：把短动作或沉郁站姿立刻收回 idle（lookUp 由 pmCancelLookUp 单独处理）
    function pmEndSpecial(now) {
        if (pmState.mode === 'shaking' || pmState.mode === 'hug' || pmState.mode === 'tired') {
            pmState.mode = 'idle';
            pmState.modeUntil = now + 600 + Math.random() * 400;
        }
    }
    let pmIdleAlt = false;
    // 站定后才播 idleA / idleC，两者严格轮流；移动由 pmStartWalk 立即改回 move
    function pmPlayIdleAct(now) {
        if (PM_BADELINE_STANDIN || chatOpen) return;
        if (pmState.mode !== 'idle' || pmState.poseUntil > 0) return;
        if (pmLookZone().inZone) return;   // 鼠标已在头顶：让 lookUp 优先
        pmIdleAlt = !pmIdleAlt;
        pmSetSrc(pmIdleAlt ? PM_SRC.idleA : PM_SRC.idleC);
    }
    function pmPointerTick(now) {
        if (PM_BADELINE_STANDIN) return;
        const zone = pmLookZone();
        if (pmState.mode === 'lookUp') {
            if (chatOpen || !zone.inZone) pmCancelLookUp(now);
            return;
        }
        if (chatOpen || !pmPointer.valid || !zone.inZone || pmState.poseUntil > 0) { pmDwellSince = 0; return; }
        if (pmState.mode !== 'idle' && pmState.mode !== 'tired') { pmDwellSince = 0; return; }
        if (pmState.y <= pmGroundY() - 60) { pmDwellSince = 0; return; }
        if (!pmDwellSince) pmDwellSince = now;
        if (now - pmDwellSince < PM_LOOK.dwell) return;
        if (now < pmLookCooldownUntil) return;
        if (!canInterrupt('lookUp', now)) return;   // 驻留不足时保留计时，下一帧再试
        enterMode('lookUp', now);
        pmDwellSince = 0;
    }
    let pmFrameTimer = null;
    function pmForceSize() {
        // 尺寸由 CSS（#pixelMadeline / .is-badeline）控制，此处仅触发布局缓存刷新
        refreshLayoutCache();
    }
    function pmSetSrc(name) {
        if (PM_BADELINE_STANDIN) return;   // 替班期间不被 Madeline 的换帧逻辑覆盖
        if (pmFrameTimer) { clearInterval(pmFrameTimer); pmFrameTimer = null; }
        const frames = PM_FRAMES[name];
        if (frames) {
            let i = 0;
            const loop = !!PM_FRAME_LOOP[name];
            const delay = PM_FRAME_DELAY[name] || 55;
            pm.src = frames[0];
            pmHairSwitch(name, frames[0], 0);
            pmFrameTimer = setInterval(() => {
                i++;
                if (i >= frames.length) {
                    if (!loop) { clearInterval(pmFrameTimer); pmFrameTimer = null; return; }
                    i = 0;
                }
                pm.src = frames[i];
                pmHairSwitch(name, frames[i], i);
                pmForceSize();
            }, delay);
        } else if (pm.src.indexOf(name) === -1) {
            pm.src = name;
            pmHairSwitch(name, name, 0);
        } else {
            pmHairSwitch(name, name, 0);
        }
        pmCurName = name;
        pmForceSize();
    }

    let zoneScoldUntil = 0;
    let pmCaution = false;

    function blockedAt(tx, ty, tight) {
        if (performance.now() - layoutCache.ts > 500) refreshLayoutCache();
        // tight 仅用于点击判定：不吃惩罚边距、边距减半、只算身体中心 40%，避免大图盒误判
        const extra = (!tight && performance.now() < zoneScoldUntil) ? 12 : 0;
        const bw = tight ? layoutCache.bw * 0.4 : layoutCache.bw;
        const bh = tight ? layoutCache.bh * 0.4 : layoutCache.bh;
        const bx = tight ? tx + layoutCache.bw * 0.3 : tx;
        const by = tight ? ty + layoutCache.bh * 0.3 : ty;
        for (const z of layoutCache.rects) {
            const r = z.r, m = Math.round((tight ? z.m * 0.5 : z.m) + extra);
            if (!r || (r.width === 0 && r.height === 0)) continue;
            if (bx < r.right + m && bx + bw > r.left - m &&
                by < r.bottom + m && by + bh > r.top - m) return true;
        }
        return false;
    }
    function pmPickTarget() {
                const gy = pmGroundY();
                const maxX = window.innerWidth - pm.offsetWidth - 8;
                const book = document.getElementById('journalBook');
                const r = book ? book.getBoundingClientRect() : null;
                const cands = [];
                for (let i = 0; i < 10; i++) {
                    cands.push({ x: 8 + Math.random() * (maxX - 16), y: 60 + Math.random() * (gy - 68) });
                }
                if (r) {
                    const leftW = r.left - 20 - pm.offsetWidth;
                    if (leftW > 16) {
                        for (let i = 0; i < 5; i++) cands.push({ x: 8 + Math.random() * (leftW - 8), y: 60 + Math.random() * (gy - 68) });
                    }
                    const rightX = r.right + 20;
                    if (rightX + pm.offsetWidth < maxX - 8) {
                        for (let i = 0; i < 5; i++) cands.push({ x: rightX + Math.random() * (maxX - rightX - 8), y: 60 + Math.random() * (gy - 68) });
                    }
                    const topH = r.top - 24 - pm.offsetHeight;
                    if (topH > 68) {
                        for (let i = 0; i < 5; i++) cands.push({ x: 8 + Math.random() * (maxX - 16), y: 60 + Math.random() * (topH - 60) });
                    }
                }
            for (const c of cands) {
                if (!pmCaution || !blockedAt(c.x, c.y)) return { x: c.x, y: c.y };
            }
                for (const fx of [0.04, 0.96, 0.15, 0.85]) {
                const tx = Math.min(maxX, window.innerWidth * fx);
                    if (!pmCaution || !blockedAt(tx, gy)) return { x: tx, y: gy };
            }
                return { x: 8, y: gy };
            }
            function pmDetour(now) {
                const book = document.getElementById('journalBook');
                const r = book ? book.getBoundingClientRect() : null;
                if (!r) { pmStartWalk(now); return; }
                const aboveY = Math.max(60, r.top - pm.offsetHeight - 18);
                const belowY = Math.min(pmGroundY(), r.bottom + 18);
                const ty = (pmState.y - aboveY < belowY - pmState.y) ? aboveY : belowY;
                if (!blockedAt(pmState.x, ty)) {
                    pmState.targetY = ty;
                    return;
                }
                pmStartWalk(now);
            }
            function pmStartWalk(now) {
        pmState.mode = 'walk';
        const t = pmPickTarget();
        pmState.targetX = t.x;
        pmState.targetY = t.y;
        pmState.modeUntil = now + 9000;
        pmSetSrc(PM_SRC.move);
    }
    function pmCelebrate() {
        const gy = pmGroundY();
        const acts = document.querySelector('.diary-actions');
        const rect = acts ? acts.getBoundingClientRect() : null;
        const maxX = window.innerWidth - pm.offsetWidth - 8;
        let tx;
        if (rect) {
            const cands = [
                rect.left - pm.offsetWidth - 18,
                rect.right + 18,
                rect.left + rect.width / 2 - pm.offsetWidth / 2
            ];
            tx = cands.find(v => v >= 4 && v <= maxX && !blockedAt(v, gy));
        }
        if (tx === undefined) {
            for (let v = 4; v <= maxX; v += 24) {
                if (!blockedAt(v, gy)) { tx = v; break; }
            }
        }
        if (tx === undefined) return;
        pmState.hopT = 0;
        pmState.mode = 'celebrate';
        pmState.targetX = tx;
        pmState.targetY = gy;
        pmState.modeUntil = performance.now() + 12000;
        pmSetSrc(PM_SRC.move);
    }

    // ===== 接入共享内核 madeline-core.js：情绪分组 / 加权随机 / 模式表 / enterMode / 中断优先级 =====
    const MC = window.MadelineCore;
    const isPositive = MC.isPositive, isGloomy = MC.isGloomy, isNight = MC.isNight;
    const weightedPick = MC.weightedPick;
    const pmCore = MC.createCore({
        state: pmState, src: PM_SRC, setSrc: pmSetSrc,
        startWalk: pmStartWalk, groundY: pmGroundY, celebrate: pmCelebrate,
        getEmotion: () => companionState.currentEmotion
    });
    const PM_MODES = pmCore.modes;
    const enterMode = pmCore.enterMode;
    const canInterrupt = pmCore.canInterrupt;
    const tryInterrupt = pmCore.tryInterrupt;
    const requestMode = pmCore.requestMode;
    const pmCurrentAction = pmCore.currentAction;
    // fall（摔一跤）：贴地短动作，播放 fallPose 帧序列（pmSetSrc 拦截帧播放），低频随机触发
    PM_MODES.fall = { src: 'fall', movable: false, canHop: false, priority: 15, ground: true, dur: () => 620 };
    // 新动作：同一套 PM_MODES / enterMode 规则，退出全部由 modeUntil 或鼠标条件兜底
    PM_MODES.lookUp = { src: 'lookUp', movable: false, canHop: false, priority: 25, ground: true, dur: () => PM_LOOK.cap };
    PM_MODES.shaking = { src: 'shaking', movable: false, canHop: false, priority: 45, ground: true, dur: () => 420 };
    PM_MODES.hug = { src: 'hug', movable: false, canHop: false, priority: 32, ground: true, dur: () => 1600 };
    PM_MODES.tired = { src: 'tired', movable: false, canHop: false, priority: 18, ground: true, dur: () => 3600 + Math.random() * 2400 };

    function pmNextMode(now) {
        const e = companionState.currentEmotion;
        const lively = isPositive(e), gloomy = isGloomy(e);
        const night = isNight();
        const nearGround = pmState.y > pmGroundY() - 60;

        const weights = [
            ['walk',  lively ? 0.34 : 0.45],
            ['bounce', (lively ? 0.26 : 0.05) * (night ? 0.4 : 1)],
            ['fun',    0.16],
            ['look',   0.12],
            ['sit',    (gloomy ? 0.24 : 0.12) + (night ? 0.15 : 0)],
            ['fall',   (lively ? 0.08 : 0.05) * (night ? 0.5 : 1)],
            ['tired',  gloomy ? 0.16 : 0],
        ];
        // 过滤掉不满足前置条件的（如 sit/bounce/fall/tired 需贴地）
        const pool = weights.filter(([k]) =>
            (k === 'sit' || k === 'bounce' || k === 'fall' || k === 'tired') ? nearGround : true);
        // avoidKey 用具体动作名：fun/look 落地成 idle/lookaround，
        // 用 pmState.mode 永远排除不到真正的上一个动作
        enterMode(weightedPick(pool, pmCurrentAction()), now);
    }

    // ===== 正向情绪触发：开心蹦跳（bounceline）——经中断优先级判定 =====
    function pmBounce() {
        if (chatOpen) return;
        tryInterrupt('bounce', performance.now());
    }

    // ===== 不安情绪的短促反应：发抖（单帧 + 位移抖动，420ms 后回 idle）=====
    function pmShake(now) {
        if (PM_BADELINE_STANDIN || chatOpen) return;
        if (pmState.mode === 'sleep' || pmState.mode === 'celebrate' || pmState.mode === 'peek') return;
        if (pmState.y <= pmGroundY() - 60) return;
        pmCancelLookUp(now);
        enterMode('shaking', now);   // 情绪反应直接进入，避免被 800ms 最小驻留挡回去
    }

    // ===== 情绪→身体：说完一句话后，用动作回应当前语气 =====
    // 走 requestMode（冷却 + 驻留仲裁）：不再裸调 enterMode，避免高优先级模式
    // （peek/celebrate）被低优先级动作瞬间顶掉，也避免连续消息导致动作刷屏
    function pmReactToEmotion(em) {
        if (PM_BADELINE_STANDIN) { baReactToEmotion(em); return; }
        if (chatOpen || pmState.mode === 'sleep' || pmState.mode === 'celebrate') return;
        const now = performance.now();
        if (isPositive(em)) {
            if (Math.random() < 0.5) {
                pmBounce();
            } else if (Math.random() < 0.6) {
                requestMode('fun', now);
            } else {
                pmState.hopT = 0;
            }
        } else if (em === '不安' && Math.random() < 0.5) {
            pmShake(now);
        } else if (isGloomy(em) && Math.random() < 0.6) {
            requestMode('sit', now);
        }
    }
    // 进入睡眠：每次入睡都重新起算梦话计时（醒来不清的话，第二次睡下会立刻冒梦话）
    function pmEnterSleep(now) {
        pmState.mode = 'sleep';
        pmState.modeUntil = now + 20000 + Math.random() * 25000;
        pmState.nextMurmur = now + 12000 + Math.random() * 15000;
        pmSetSrc(PM_SRC.sleep);
    }
    function pmThink(now) {
        const e0 = companionState.currentEmotion;
        if (companionState.isTyping && pmState.mode !== 'celebrate') {
            if (pmState.mode !== 'peek') {
                pmState.mode = 'peek';
                const bk = document.getElementById('journalBook');
                const rect = bk ? bk.getBoundingClientRect() : null;
                const gy = pmGroundY();
                const maxX = window.innerWidth - pm.offsetWidth - 8;
                let px = Math.max(8, window.innerWidth * 0.1);
                if (rect) {
                    const leftX = rect.left - pm.offsetWidth - 18;
                    const rightX = rect.right + 18;
                    if (leftX >= 4 && !blockedAt(leftX, gy)) px = leftX;
                    else if (rightX <= maxX && !blockedAt(rightX, gy)) px = rightX;
                }
                pmState.targetX = px;
                pmState.targetY = gy;
                pmSetSrc(PM_SRC.move);
            }
            return;
        }
        if (pmState.mode === 'peek') { pmState.mode = 'idle'; pmState.modeUntil = 0; }

        if (pmState.mode === 'sleep' && now >= pmState.nextMurmur) {
            pmState.nextMurmur = now + 18000 + Math.random() * 22000;
            addMadelineMessage(dreamLines[Math.floor(Math.random() * dreamLines.length)], '默认');
        }

        if (now >= pmState.modeUntil) {
            // 新增动作一旦到期/兜底，都先明确回到站立的 idle，再走常规轮换
            if (pmState.mode === 'lookUp') {
                pmCancelLookUp(now);      // 鼠标事件失效时的硬退出（30s 上限）
                return;
            }
            if (pmState.mode === 'shaking' || pmState.mode === 'hug' || pmState.mode === 'tired') {
                pmState.mode = 'idle';
                pmState.modeUntil = now + 500 + Math.random() * 400;
                pmSetSrc(PM_SRC.move);
                return;
            }
            if (pmState.mode === 'sit') {
                const e = companionState.currentEmotion;
                const hour = new Date().getHours();
                const sleepy = (hour >= 23 || hour < 6 || e === '悲伤' || e === '孤独') ? 0.4 : 0.2;
                if (Math.random() < sleepy) {
                    pmEnterSleep(now);
                } else if (Math.random() < 0.5) {
                    // 坐下后起身张望（用 fun 素材）
                    pmState.mode = 'lookaround';
                    pmState.modeUntil = now + 2000 + Math.random() * 2000;
                    pmSetSrc(PM_SRC.fun);
                } else {
                    pmStartWalk(now);
                }
            } else if (pmState.mode === 'sleep') {
                pmState.mode = 'wake';
                pmState.modeUntil = now + 2300;
                pmSetSrc(PM_SRC.wake);
            } else if (pmState.mode === 'wake') {
                pmState.mode = 'idle';
                pmState.modeUntil = 0;
                pmNextMode(now);
            } else if (pmState.mode === 'lookaround') {
                // 张望完毕，继续行走
                pmStartWalk(now);
            } else {
                pmNextMode(now);
            }
        }
    }

    let pmLast = performance.now();
    function pmLoop(now) {
        const dt = Math.min(0.05, (now - pmLast) / 1000);
        pmLast = now;

        // Badeline 替班：保持站位不动，不跑 Madeline 行为树；只跑她自己的动作树
        if (PM_BADELINE_STANDIN) {
            if (pmSweatCur) pmSweatStop();
            baTick(now);
            pm.style.transform = 'translate(' + Math.round(pmState.x) + 'px,' + Math.round(pmState.y) + 'px)';
            pmHairUpdate(now);   // 头发叠层跟随本体最终 transform
            requestAnimationFrame(pmLoop);
            return;
        }

        if (pmState.poseUntil > 0 && now >= pmState.poseUntil) {
            pmState.poseUntil = 0;
            pmSetSrc(pmState.poseReturn || PM_SRC.move);
        }
        const posing = pmState.poseUntil > 0;

        // 对话优先：聊天打开时立刻把头顶抬头/站姿小动作收回站立
        if (chatOpen) {
            if (pmState.mode === 'lookUp') {
                pmCancelLookUp(now);
            } else if (pmIsAtlasAmbient() || pmState.mode === 'shaking' || pmState.mode === 'hug' || pmState.mode === 'tired') {
                pmEndSpecial(now);   // 短动作 / 沉郁站姿一律收回
                pmState.mode = 'idle';
                pmState.modeUntil = now + 600;
                pmSetSrc(PM_SRC.move);
            }
        } else {
            pmPointerTick(now);
        }

        if (!chatOpen) {
            pmThink(now);
            const speed = 120;
            const movable = !posing && (PM_MODES[pmState.mode] || {}).movable && pmState.targetX !== null;
            if (movable) {
                const dx = pmState.targetX - pmState.x;
                const dy = pmState.targetY - pmState.y;
                const dist = Math.sqrt(dx * dx + dy * dy);
                if (dist > 5) {
                    if (dx > 0.5) pmState.dir = 1;
                    else if (dx < -0.5) pmState.dir = -1;
                    let nx = pmState.x + (dx / dist) * speed * dt;
                    let ny = pmState.y + (dy / dist) * speed * dt;
                    // 自己还站在禁区里时先放行（正在逃离），出去了才恢复绕行
                    if (pmCaution && !blockedAt(pmState.x, pmState.y) && blockedAt(nx, ny)) {
                        if (!blockedAt(nx, pmState.y)) ny = pmState.y;
                        else if (!blockedAt(pmState.x, ny)) nx = pmState.x;
                        else { pmDetour(now); nx = pmState.x; ny = pmState.y; }
                    }
                    pmState.x = nx;
                    pmState.y = ny;
                } else if (pmState.mode === 'walk') {
                    pmState.mode = 'idle';
                    pmState.modeUntil = now + 900 + Math.random() * 600;
                    pmPlayIdleAct(now);   // 站定后才播 idleA / idleC；移动时不会进入
                }else if (pmState.mode === 'celebrate') {
                    pmState.mode = 'idle';
                    pmState.modeUntil = now + 2600;
                    pmState.poseUntil = now + 2200;
                    pmState.poseReturn = PM_SRC.move;
                    pmSetSrc(PM_SRC.fun);
                }
            }

            pmState.x = Math.max(4, Math.min(pmState.x, window.innerWidth - layoutCache.bw - 4));
            pmState.y = Math.max(60, Math.min(pmState.y, pmGroundY()));
            // 已经在走/逃跑途中不再重选目标，避免每帧换方向瞎动
            if (pmCaution && !(PM_MODES[pmState.mode] || {}).movable && blockedAt(pmState.x, pmState.y)) pmStartWalk(now);

        }

        let hopOffset = 0;
        const hopping = pmState.hopT >= 0 && (PM_MODES[pmState.mode] || {}).canHop && !posing;
        if (pmState.hopT >= 0) {
            pmState.hopT += dt;
            if (pmState.hopT >= 0.5) {
                pmState.hopT = -1;
                if (pmState.wasHopping) {
                    pmState.poseUntil = now + 650;
                    pmState.poseReturn = PM_SRC.move;
                    pmSetSrc(PM_SRC.fall);
                }
            } else {
                hopOffset = Math.sin((pmState.hopT / 0.5) * Math.PI) * 26;
            }
        }
        pmState.wasHopping = hopping;
        if (hopOffset > 0) pmSetSrc(PM_SRC.move);

        // 单帧发抖靠位移做出来：幅度随剩余时间衰减，40ms 左右的往复
        let shakeX = 0;
        if (pmState.mode === 'shaking' && now < pmState.modeUntil) {
            const left = pmState.modeUntil - now;
            shakeX = Math.sin(now * 0.09) * Math.min(3, left / 140);
        }
        pm.style.transform = 'translate(' + (pmState.x + shakeX) + 'px,' + (pmState.y - hopOffset) + 'px)' + (pmState.dir < 0 ? ' scaleX(-1)' : '');
        pmUpdateSweat();   // 叠层跟随本体的最终 transform
        pmHairUpdate(now); // 头发叠层跟随本体的最终 transform
        requestAnimationFrame(pmLoop);
    }

    requestAnimationFrame(pmLoop);
    if (pmCaution && blockedAt(pmState.x, pmState.y)) {
        let found = false;
        for (let v = 8; v <= window.innerWidth - 72; v += 24) {
            if (!blockedAt(v, pmGroundY())) { pmState.x = v; pmState.y = pmGroundY(); found = true; break; }
        }
        if (!found) { pmState.x = 8; pmState.y = 60; }
    }
    window.addEventListener('resize', () => { pmState.y = Math.min(pmState.y, pmGroundY()); });
    // ===== 金羽毛随笔弹框：统一交给 diary-2.js 的 Vue 面板（居中弹出/退场动画）=====
    // Vue 尚未就绪时退化为直接显形兜底，不参与动画状态
    function showFeatherNote() {
        if (typeof window.showFeatherNote === 'function' && window.showFeatherNote !== showFeatherNote) {
            window.showFeatherNote();
            return;
        }
        var box = document.getElementById('featherNoteBox');
        if (!box) return;
        box.style.display = 'block';
        box.classList.add('slide-in');
        var input = document.getElementById('featherInput');
        if (input) { input.value = ''; input.focus(); }
    }
    window.showFeatherNote = showFeatherNote;
    // ===== 金羽毛“第二段”陪伴：游戏结束后，等画面淡出，Madeline 再回到日记页说一句收尾的话 =====
    const FEATHER_AFTER_LINES = [
        '呼吸平稳多了吧？我一直都在。想写点什么，或者就这样歇一会儿，都可以。',
        '羽毛落下了，心里那块石头是不是也轻了一点？慢慢来，不着急。',
        '做得很好。把刚才这份平静留着，需要的时候，我们随时再来一次。'
    ];
    let featherAfterBusy = false;
    function sayAfterFeather() {
        if (featherAfterBusy) return; // 一次游戏只收尾一句，落地/关闭不会重复触发
        featherAfterBusy = true;
        // 等淡出动画（约 .7s）走完，对话框再弹出，衔接更自然
        setTimeout(() => {
            const line = FEATHER_AFTER_LINES[Math.floor(Math.random() * FEATHER_AFTER_LINES.length)];
            const done = addMadelineMessage(line, '可爱', true);
            const release = () => { featherAfterBusy = false; };
            if (done && done.then) done.then(release, release); else release();
        }, 900);
    }
    window.addEventListener('feather-finished', () => { sayAfterFeather(); });
    window.addEventListener('feather-landed', (e) => {
        sayAfterFeather();
        if (window._featherBadMood) {
            showFeatherNote();
        } else {
            if (bookCur === 0) { bookGoto(1); }
        }
    });
    let lastComfortAt = 0;
    function pmComfort() {
        if (performance.now() - lastComfortAt < 10 * 60 * 1000) return;
        lastComfortAt = performance.now();
        const bk = document.getElementById('journalBook');
        const rect = bk ? bk.getBoundingClientRect() : null;
        const gy = pmGroundY();
        const maxX = window.innerWidth - pm.offsetWidth - 8;
        let px = Math.max(8, window.innerWidth * 0.12);
        if (rect) {
            const rightX = rect.right + 18;
            const leftX = rect.left - pm.offsetWidth - 18;
            if (rightX + pm.offsetWidth <= maxX && !blockedAt(rightX, gy)) px = rightX;
            else if (leftX >= 4 && !blockedAt(leftX, gy)) px = leftX;
        }
        pmState.mode = 'peek';
        pmState.targetX = px;
        pmState.targetY = gy;
        pmSetSrc(PM_SRC.move);
    }

    const dreamLines = ['唔……再睡五分钟……', '（梦话）雪……别停……', '嗯……山顶……快到了……', '（翻身）……草莓……', '……别关灯……'];
    function pmMilestone(cnt) {
        const lines = {
            5: '第五篇啦！这本日记越来越像你了。',
            10: '第十篇！看，坚持一件事也没那么难，对吧？',
            20: '二十篇了……回头看看第一篇，你会吓一跳的。',
            30: '三十篇……这本子快装不下你的故事了，我好喜欢。',
            50: '五十篇！要不要给自己鼓个掌？',
            100: '第一百篇。这座山，你一步一步走上来了。'
        };
        if (lines[cnt]) addMadelineMessage(lines[cnt], '可爱');
    }
    let pauseTimer = null;
    let lastPauseCare = 0;
    const pauseLines = ['写到一半停下来也没关系，我等你。', '慢慢想，字会自己来的。', '深呼吸一下……我在旁边呢。'];
    contentInput.addEventListener('input', () => {
        clearTimeout(pauseTimer);
        if (!canAnalyze()) return;
        pauseTimer = setTimeout(() => {
            if (!canAnalyze()) return;
            if (chatOpen || !contentInput.value.trim()) return;
            if (performance.now() - lastPauseCare < 5 * 60 * 1000) return;
            lastPauseCare = performance.now();
            addMadelineMessage(pauseLines[Math.floor(Math.random() * pauseLines.length)], '可爱', false, true);
        }, 25000);
    });

    const petLines = ['嘿嘿…再摸一下也可以哦。', '唔，头发要被你摸乱啦。', '谢谢你，今天也辛苦了。', '嗯！感觉又充上电了。', '山顶的风，都没你这么温柔。'];
    const shooLines = ['好～我去别处逛逛！', '那我走啦，想找我双击就行。', '溜了溜了～想我了就写进日记里。', '收到！换个地方待着～'];
    function pmShoo() {
        if (pmState.mode === 'sleep') {
            addMadelineMessage(dreamLines[Math.floor(Math.random() * dreamLines.length)], '默认');
            pmState.mode = 'wake';
            pmState.modeUntil = performance.now() + 2300;
            pmSetSrc(PM_SRC.wake);
            return;
        }
        addMadelineMessage(shooLines[Math.floor(Math.random() * shooLines.length)], '可爱');
        pmStartWalk(performance.now());
        pmState.hopT = 0;
    }
    const scoldLines = ['呀！？对、对不起！我挡到你了，马上挪开！', '呜哇！抱歉抱歉，我这就走，接下来一阵子都不靠近这里！', '噫！是我不对…我绕远路走，真的！'];
    function pmScold() {
        pmCancelLookUp(performance.now());   // 点击优先：先退出抬头
        pmEndSpecial(performance.now());     // 点击优先：短动作 / 沉郁站姿立即收回
        addMadelineMessage(scoldLines[Math.floor(Math.random() * scoldLines.length)], '惊讶');
        pmCaution = true;
        zoneScoldUntil = performance.now() + 3 * 60 * 1000;
        pmState.poseUntil = performance.now() + 900;
        pmState.poseReturn = PM_SRC.move;
        pmSetSrc(PM_SRC.fun);
        const gy = pmGroundY();
        const maxX = window.innerWidth - pm.offsetWidth - 8;
        const farX = pmState.x < window.innerWidth / 2 ? maxX - 8 : 8;
        if (!blockedAt(farX, gy)) { pmState.targetX = farX; pmState.targetY = gy; }
        else { const t = pmPickTarget(); pmState.targetX = t.x; pmState.targetY = t.y; }
        pmState.mode = 'walk';
        pmState.modeUntil = performance.now() + 9000;
        pmState.hopT = 0;
    }
    function pmPet() {
        if (pmState.mode === 'sleep') {
            addMadelineMessage(dreamLines[Math.floor(Math.random() * dreamLines.length)], '默认');
            return;
        }
        const now = performance.now();
        pmCancelLookUp(now);   // 点击优先：先退出抬头
        pmEndSpecial(now);     // 点击优先：短动作 / 沉郁站姿立即收回
        addMadelineMessage(petLines[Math.floor(Math.random() * petLines.length)], '可爱');
        // 低落时被摸：张手抱 1600ms，然后由 pmThink 明确回 idle
        if (isGloomy(companionState.currentEmotion) && pmState.y > pmGroundY() - 60) {
            pmState.poseUntil = 0;
            enterMode('hug', now);
            return;
        }
        pmState.poseUntil = now + 1300;
        pmState.poseReturn = PM_SRC.move;
        pmSetSrc(PM_SRC.fun);
    }
    let pmClickTimer = null;
    // 替班时的单击台词：与书架页同一范式，只说一句、不进历史
    const PM_BADELINE_PET_LINES = [
        '……别乱戳，我又不会跑。',
        '哼，写你的去。',
        '找我有事？说。',
        '我在这儿，跑不了。'
    ];
    // 单击 = 游戏对话框（260ms 防抖），双击 = 历史面板；与 shelf.js 的 Badeline 一致
    pm.addEventListener('click', () => {
        if (PM_BADELINE_STANDIN) {
            if (pmClickTimer) return;
            baLaugh();   // 被戳一下：先播身体反应，播完自己回 lookUp，不影响单击/双击判定
            pmClickTimer = setTimeout(() => {
                pmClickTimer = null;
                baQuickTalk = true;   // 台词期间不再让面板情绪触发身体动作
                const p = window.__diaryBadelinePanel;
                if (p) p.quickTalk(PM_BADELINE_PET_LINES[Math.floor(Math.random() * PM_BADELINE_PET_LINES.length)]);
                else baQuickTalk = false;
            }, 260);
            return;
        }
        if (pmClickTimer) return;
        pmClickTimer = setTimeout(() => {
            pmClickTimer = null;
            if (blockedAt(pmState.x, pmState.y, true)) pmScold();
            else pmPet();
        }, 260);
    });
    // 双击像素 Madeline → 开关聊天历史记录框；替班时开她的历史面板
    pm.addEventListener('dblclick', () => {
        if (pmClickTimer) { clearTimeout(pmClickTimer); pmClickTimer = null; }
        if (PM_BADELINE_STANDIN) {
            const p = window.__diaryBadelinePanel;
            if (p && !p.isOpen()) p.openChat();
            return;
        }
        toggleChat();
    });



    // ===== 主线2：回忆书架 =====
    const shelfBtn = document.createElement('button');
    shelfBtn.id = 'shelfBtn';
    // Deleted:shelfBtn.textContent = '📚 回忆书架';
    shelfBtn.title = '回忆书架';
    // Deleted:shelfBtn.innerHTML = '<img src="Atlases/Gui/collectables/cassette.png" alt="回忆书架">';
    shelfBtn.innerHTML = '<img src="celeste-collectables/cassette/idle00.png" alt="回忆书架">';
    const shelfBtnImg = shelfBtn.querySelector('img');
    const SHELF_CASSETTE_FRAMES = [];
    for (let i = 0; i < 19; i++) SHELF_CASSETTE_FRAMES.push('celeste-collectables/cassette/idle' + String(i).padStart(2, '0') + '.png');
    let shelfBtnTimer = null, shelfBtnFi = 0;
    shelfBtn.addEventListener('mouseenter', () => {
        if (shelfBtnTimer) return;
        shelfBtnTimer = setInterval(() => { shelfBtnFi = (shelfBtnFi + 1) % 19; shelfBtnImg.src = SHELF_CASSETTE_FRAMES[shelfBtnFi]; }, 90);
    });
    shelfBtn.addEventListener('mouseleave', () => {
        if (shelfBtnTimer) { clearInterval(shelfBtnTimer); shelfBtnTimer = null; }
        shelfBtnFi = 0; shelfBtnImg.src = SHELF_CASSETTE_FRAMES[0];
    });
    document.body.appendChild(shelfBtn);

    const shelfPanel = document.createElement('div');
    shelfPanel.id = 'shelfPanel';
    shelfPanel.innerHTML =
        '<div class="shelf-head"><h3>回忆书架</h3><button class="shelf-close">✕</button></div>' +
        '<div id="shelfList"></div>' +
        '<div id="shelfDetail">' +
        '<button class="sd-back">← 返回列表</button>' +
        '<div class="sd-title"></div><div class="sd-date"></div><div class="sd-content"></div>' +
        '<div class="sd-actions"><button class="sd-edit">回去编辑这篇</button><button class="sd-del danger">删掉它</button></div>' +
        '</div>';
    document.body.appendChild(shelfPanel);


    const shelfList = shelfPanel.querySelector('#shelfList');
    const shelfDetail = shelfPanel.querySelector('#shelfDetail');
    let shelfData = [];
    let shelfCur = null;

    function shelfFmtDate(v) {
        if (!v) return '';
        const d = new Date(typeof v === 'number' || /^\d+$/.test(String(v)) ? Number(v) : v);
        if (isNaN(d.getTime())) return String(v);
        return d.getFullYear() + '-' + String(d.getMonth() + 1).padStart(2, '0') + '-' + String(d.getDate()).padStart(2, '0');
    }
    async function shelfLoad() {
        shelfList.innerHTML = '<div class="shelf-empty">正在搬书……</div>';
        const res = await api('/diary/list?page=1&pageSize=50&type=day', 'GET');
        if (res.success && res.data && Array.isArray(res.data.list)) {
            shelfData = res.data.list;
            if (!shelfData.length) { shelfList.innerHTML = ''; return; }
            shelfList.innerHTML = shelfData.map((d, i) =>
                '<div class="shelf-card" data-i="' + i + '">' +
                '<div class="sc-title">' + escHtml(d.title || '无题') + '</div>' +
                '<div class="sc-date">' + shelfFmtDate(d.updateDate || d.createDate) + '</div>' +
                '<div class="sc-snippet">' + escHtml((d.content || '').slice(0, 60)) + '</div>' +
                '</div>').join('');
        } else {
            shelfList.innerHTML = '<div class="shelf-empty">书架暂时打不开（' + escHtml(res.msg || '未知错误') + '）</div>';
        }
    }
    function shelfShowList() { shelfDetail.classList.remove('show'); shelfList.style.display = ''; }
    // ===== 主线2.5：记忆联动 =====
    let memCache = null;
    const memMentioned = new Set();
    async function shelfLoadMemories() {
        // 与首屏共用同一个请求：同一次页面生命周期里 /memory/list 只发一次
        memCache = await loadMemoryList();
    }
    function shelfMemoryRecall(text, days) {
        if (!text || days <= 0) return;
        if (!memCache) { shelfLoadMemories().then(() => shelfMemoryRecall(text, days)); return; }
        const clean = t => String(t).replace(/[^\u4e00-\u9fa5a-zA-Z0-9]/g, '');
        const grams = t => { const g = []; const c = clean(t); for (let i = 0; i < c.length - 1; i++) g.push(c.slice(i, i + 2)); return g; };
        let best = null, bestScore = 0;
        for (const m of memCache) {
            if (!m.content || memMentioned.has(m.id)) continue;
            let score = 0;
            for (const g of grams(m.content)) if (clean(text).indexOf(g) !== -1) score++;
            if (score > bestScore) { bestScore = score; best = m; }
        }
        if (!best || bestScore < 2) {
            const cand = memCache.filter(m => m.content && !memMentioned.has(m.id))
                .sort((a, b) => (b.importance || 0) - (a.importance || 0))[0];
            if (cand && memMentioned.size === 0) { best = cand; bestScore = 1; }
        }
        if (best) {
            memMentioned.add(best.id);
            const lines = bestScore >= 2
                ? ['说起来，你之前提到过——' + best.content + '……现在怎么样了？',
                   '我记得你说过，' + best.content + '。后来有好一点吗？',
                   '这一页让我想起你提过的那件事：' + best.content + '。我一直记着哦。']
                : ['翻到这一页，忽然想起你之前说过——' + best.content + '。'];
            setTimeout(() => addMadelineMessage(lines[Math.floor(Math.random() * lines.length)], '可爱'), 3400);
        }
    }
    function shelfShowDetail(i) {
        const d = shelfData[i];
        if (!d) return;
        shelfCur = d;
        shelfList.style.display = 'none';
        shelfDetail.querySelector('.sd-title').textContent = d.title || '无题';
        shelfDetail.querySelector('.sd-date').textContent = shelfFmtDate(d.updateDate || d.createDate);
        shelfDetail.querySelector('.sd-content').textContent = d.content || '';
        shelfDetail.classList.add('show');
        const created = new Date(typeof d.createDate === 'number' || /^\d+$/.test(String(d.createDate)) ? Number(d.createDate) : d.createDate);
        const days = Math.max(0, Math.floor((Date.now() - created.getTime()) / 86400000));
        if (days > 0) addMadelineMessage('这是 ' + days + ' 天前写下的……那时候的你，还好吗？', '可爱');
        shelfMemoryRecall(d.content || '', days);
    }
    shelfBtn.addEventListener('click', () => { location.href = 'shelf.html'; });
    shelfPanel.querySelector('.shelf-close').addEventListener('click', () => shelfPanel.classList.remove('open'));
    shelfPanel.querySelector('.sd-back').addEventListener('click', shelfShowList);
    shelfList.addEventListener('click', ev => {
        const card = ev.target.closest('.shelf-card');
        if (card) shelfShowDetail(+card.dataset.i);
    });
    shelfDetail.querySelector('.sd-edit').addEventListener('click', () => {
        if (!shelfCur || savingDiary || !draft.openEntry(shelfCur)) return;
        shelfPanel.classList.remove('open');
        addMadelineMessage('我把那一页翻开放好了，改完记得保存哦。', '可爱');
        window.scrollTo({ top: 0, behavior: 'smooth' });
    });
    shelfDetail.querySelector('.sd-del').addEventListener('click', async () => {
        if (!shelfCur) return;
        if (!confirm('确定要删掉这篇日记吗？删了就找不回来了。')) return;
        const res = await api('/diary?diaryId=' + encodeURIComponent(shelfCur.id), 'DELETE');
        if (res.success) {
            addMadelineMessage('好，我替你合上这一页了。', '默认');
            shelfShowList();
            shelfLoad();
        } else {
            showToast(res.msg || '删除失败', 'error');
        }
    });

    (async function init() {
        // BGM
        const bgmPlayer = document.getElementById('bgmPlayer');
        applyBerryBgm();
        bgmPlayer.loop = true; // 显式确保循环：兜底防止进度 seek 到结尾等原因导致 loop 失效
        const savedDiaryTime = parseFloat(localStorage.getItem('bgmTimeDiary') || '0');
        // 仅在安全范围内恢复进度：接近/超过时长会把音频卡在结尾、不再循环，这种情况从头播
        const hasDur = () => bgmPlayer.duration && !isNaN(bgmPlayer.duration);
        const restoreBgmTime = () => {
            if (savedDiaryTime > 0 && (!hasDur() || savedDiaryTime < bgmPlayer.duration - 1.5)) {
                try { bgmPlayer.currentTime = savedDiaryTime; } catch (e) {}
            }
        };
        if (bgmPlayer.readyState >= 1) restoreBgmTime();
        else bgmPlayer.addEventListener('loadedmetadata', restoreBgmTime, { once: true });
        // 兜底循环：万一 ended 触发（原生 loop 未生效，如曾 seek 到结尾），手动从头再播
        bgmPlayer.addEventListener('ended', () => { bgmPlayer.currentTime = 0; bgmPlayer.play().catch(() => {}); });
        bgmPlayer.volume = 0.3;
        bgmPlayer.play().catch(() => {});
        // 保存进度时避开结尾，防止把 ≈时长 的值写回导致下次加载卡在结尾
        setInterval(() => {
            const t = bgmPlayer.currentTime;
            if (t > 0 && (!hasDur() || t < bgmPlayer.duration - 1)) localStorage.setItem('bgmTimeDiary', t);
        }, 2000);
        function tryPlayBGM() { bgmPlayer.play().then(() => { document.removeEventListener('click', tryPlayBGM); document.removeEventListener('keydown', tryPlayBGM); }).catch(() => {}); }
        document.addEventListener('click', tryPlayBGM);
        document.addEventListener('keydown', tryPlayBGM);

        const savedEmotion = localStorage.getItem('lastEmotion') || '默认';
        updateThemeByEmotion(savedEmotion);
        // ===== 主线5：时段人格 =====
        const _nowH = new Date().getHours();
        const morningLines = ['早安……我刚醒。今天也一起写点什么吧。', '早上好呀！清晨的山上空气最新鲜了。', '早~ 我刚睡醒，你来得正好。'];
        const dayLines = ['Hey! I\'m Madeline. Let\'s record life together.', '你来啦。我一直在这儿等你呢。', '今天想记点什么？一件小事也可以哦。'];
        const eveningLines = ['回来啦。这一天，过得还好吗？', '晚上好~ 坐下来慢慢说。', '天快黑了，正是写几笔的好时候。'];
        const deepNightLines = ['这么晚还没睡呀……那我陪你，但别太晚哦。', '夜里山上很安静。写一点，我们就去睡好不好？', '唔……好晚了。我在呢，陪着你。'];
        let _greet;
        if (_nowH >= 5 && _nowH < 9) {
            _greet = morningLines[Math.floor(Math.random() * morningLines.length)];
            pmState.poseUntil = performance.now() + 2000;
            pmState.poseReturn = PM_SRC.move;
            pmSetSrc(PM_SRC.wake);
        } else if (_nowH >= 9 && _nowH < 18) {
            _greet = dayLines[Math.floor(Math.random() * dayLines.length)];
        } else if (_nowH >= 18 && _nowH < 23) {
            _greet = eveningLines[Math.floor(Math.random() * eveningLines.length)];
        } else {
            _greet = deepNightLines[Math.floor(Math.random() * deepNightLines.length)];
        }
        companionSay(_greet, '可爱');

        // 久别重逢（超过 7 天没来）
        const _lastVisit = parseInt(localStorage.getItem('pmLastVisit') || '0');
        const _gapDays = _lastVisit ? Math.floor((Date.now() - _lastVisit) / 86400000) : 0;
        localStorage.setItem('pmLastVisit', String(Date.now()));
        if (_gapDays >= 7) {
            const reunionLines = [
                '你回来了……已经过了 ' + _gapDays + ' 天了呢，还好吗？',
                '又见到你了。这段时间发生的事，想说给我听吗？',
                '我把本子都擦干净了，就在等你回来呀。'
            ];
            setTimeout(() => companionSay(reunionLines[Math.floor(Math.random() * reunionLines.length)], '可爱'), 2600);
        }

        // 深夜催睡（23 点后，停留满 8 分钟，只催一次）
        if (_nowH >= 23 || _nowH < 5) {
            setTimeout(() => {
                const h2 = new Date().getHours();
                if ((h2 >= 23 || h2 < 5) && !nightCareSaid) {
                    nightCareSaid = true;
                    const careLines = ['已经好晚了……写完这一段，我们就去睡好不好？', '我都有点困了。你早点写完，早点休息哦。', '别熬太久嘛，明天我还会在这里的。'];
                    companionSay(careLines[Math.floor(Math.random() * careLines.length)], '可爱');
                }
            }, 8 * 60 * 1000);
        }

        showQuickInput(true);

        const editId = new URLSearchParams(location.search).get('edit');
        if (editId && await draft.ready) {
            history.replaceState(null, '', 'diary.html');
            api('/diary/detail?diaryId=' + encodeURIComponent(editId), 'GET').then(r => {
                if (!draft.current()) return;
                const entry = r.success && r.data;
                if (!entry || String(entry.id) !== editId || entry.type === 'dream') {
                    showToast('暂时无法打开这篇日记', 'error');
                } else if (!savingDiary && draft.openEntry(entry)) {
                    badelineSay('从书架翻出来啦，改完记得 SAVE 哦。');
                }
            });
        }

        // 每日明信片（每天只弹一次）
        const today = new Date().toDateString();
        const lastShown = localStorage.getItem('postcardDate');
        if (lastShown !== today) {
            // 展示前就落盘：不点 ✕ 直接刷新也不会当天重复弹；关闭按钮保留同值写入
            localStorage.setItem('postcardDate', today);
            await showDailyPostcard();
        }


    // ================================================================
    // ===== 主线7：明信片导出 =====
    // ================================================================
    function renderPostcardCanvas(canvas, title, dateStr, content, summary, strawCount) {
        var ctx = canvas.getContext('2d');
        var W = 1200, H = 800;
        canvas.width = W; canvas.height = H;
        ctx.fillStyle = '#0f1729'; ctx.fillRect(0, 0, W, H);
        var grad = ctx.createLinearGradient(0, 0, 0, 320);
        grad.addColorStop(0, '#1a2744'); grad.addColorStop(1, '#0f1729');
        ctx.fillStyle = grad; ctx.fillRect(0, 0, W, 320);
        for (var i = 0; i < 50; i++) {
            ctx.fillStyle = 'rgba(255,255,255,' + (Math.random() * 0.4 + 0.1) + ')';
            var sx = Math.random() * W, sy = Math.random() * 260, ss = Math.random() * 2 + 0.5;
            ctx.fillRect(Math.floor(sx), Math.floor(sy), ss, ss);
        }
        ctx.fillStyle = '#1e2d4a';
        ctx.beginPath(); ctx.moveTo(0, 300);
        ctx.lineTo(120, 170); ctx.lineTo(280, 230); ctx.lineTo(480, 110);
        ctx.lineTo(680, 190); ctx.lineTo(880, 130); ctx.lineTo(1060, 200);
        ctx.lineTo(W, 260); ctx.lineTo(W, 320); ctx.lineTo(0, 320);
        ctx.closePath(); ctx.fill();
        ctx.fillStyle = '#253552';
        ctx.beginPath(); ctx.moveTo(0, 310);
        ctx.lineTo(200, 250); ctx.lineTo(400, 280); ctx.lineTo(600, 220);
        ctx.lineTo(800, 265); ctx.lineTo(1000, 235); ctx.lineTo(W, 285);
        ctx.lineTo(W, 320); ctx.lineTo(0, 320);
        ctx.closePath(); ctx.fill();
        ctx.fillStyle = '#ffe36d';
        ctx.font = '22px "Press Start 2P",monospace';
        ctx.fillText('MOUNTAIN DIARY', 60, 380);
        ctx.fillStyle = 'rgba(255,227,109,.45)';
        ctx.font = '13px "Press Start 2P",monospace';
        ctx.fillText(dateStr || '', 60, 410);
        ctx.fillStyle = '#ffe36d';
        ctx.fillRect(60, 425, W - 120, 2);
        ctx.fillStyle = '#fff';
        ctx.font = '24px "Renogare","Microsoft YaHei",sans-serif';
        var dt = (title || '无题').substring(0, 36);
        ctx.fillText(dt, 60, 470);
        ctx.fillStyle = 'rgba(255,255,255,.82)';
        ctx.font = '15px "Renogare","CelesteZH","Microsoft YaHei",sans-serif';
        var snip = (content || '').substring(0, 280);
        var words = snip.split('');
        var line = '', ly = 510, mh = 630, ml = Math.floor((W - 120) / 15);
        for (var ci = 0; ci < words.length; ci++) {
            if (words[ci] === '\n') { ctx.fillText(line, 60, ly); line = ''; ly += 28; if (ly > mh) break; continue; }
            if ((line + words[ci]).length > ml) { ctx.fillText(line, 60, ly); line = words[ci]; ly += 28; if (ly > mh) break; }
            else line += words[ci];
        }
        if (line && ly <= mh) ctx.fillText(line, 60, ly);
        if (summary) {
            var sy2 = Math.min(ly + 45, 660);
            ctx.fillStyle = 'rgba(255,227,109,.5)';
            ctx.fillRect(60, sy2 - 12, W - 120, 1);
            ctx.fillStyle = 'rgba(255,227,109,.75)';
            ctx.font = '14px "Renogare","CelesteZH","Microsoft YaHei",sans-serif';
            var st = summary.substring(0, 80);
            ctx.fillText('\u201c' + st + '\u201d', 80, sy2 + 14);
        }
        ctx.fillStyle = 'rgba(255,255,255,.35)';
        ctx.font = '11px "Press Start 2P",monospace';
        ctx.fillText('\u00d7' + (strawCount || 0) + '  \u2014 Madeline', 60, H - 36);
        ctx.fillStyle = 'rgba(255,230,109,.25)';
        for (var bx = 0; bx < W; bx += 8) { ctx.fillRect(bx, 0, 4, 4); ctx.fillRect(bx, H - 4, 4, 4); }
        for (var by = 0; by < H; by += 8) { ctx.fillRect(0, by, 4, 4); ctx.fillRect(W - 4, by, 4, 4); }
    }
        function exportPostcard(data) {
            var modal = document.getElementById('postcardExportModal');
            if (!modal) {
                modal = document.createElement('div');
                modal.id = 'postcardExportModal';
                modal.innerHTML = '<canvas id="postcardCanvas"></canvas><div class="pe-actions"><button id="peDownload">\u2b07 下载明信片</button><button class="pe-close" id="peClose">\u2715 关闭</button></div>';
                document.body.appendChild(modal);
                document.getElementById('peClose').addEventListener('click', function() { modal.classList.remove('show'); pcPlay('ui_main_postcard_variants_out.wav'); });
                modal.addEventListener('click', function(e) { if (e.target === modal) { modal.classList.remove('show'); pcPlay('ui_main_postcard_variants_out.wav'); } });
            }
            var canvas = document.getElementById('postcardCanvas');
            renderPostcardCanvas(canvas, data.title, data.date, data.content, data.summary, parseInt(localStorage.getItem('diarySaveCount') || '0'));
            document.getElementById('peDownload').onclick = function() {
                var url = canvas.toDataURL('image/png');
                var a = document.createElement('a');
                a.download = 'mountain-diary-' + (data.date || '').replace(/\D/g, '').slice(0, 8) + '.png';
                a.href = url;
                document.body.appendChild(a); a.click(); document.body.removeChild(a);
            };
            modal.classList.add('show');
            pcPlay('ui_main_postcard_variants_in.wav');
        }

    // ===== 书架面板集成导出按钮 =====
    (function shelfPostcardHook() {
        var tryHook = setInterval(function() {
            var editBtn = document.querySelector('#shelfDetail .sd-edit');
            if (!editBtn || editBtn.dataset.hooked) return;
            editBtn.dataset.hooked = '1';
            var exp = document.createElement('button');
            exp.textContent = '🖼 导出明信片';
            exp.addEventListener('click', function() {
                if (!shelfCur) return;
                var dd = shelfFmtDate(shelfCur.updateDate || shelfCur.createDate);
                exportPostcard({ title: shelfCur.title, date: dd, content: shelfCur.content, summary: '' });
            });
            editBtn.parentNode.insertBefore(exp, editBtn.nextSibling);
        }, 500);
        setTimeout(function() { clearInterval(tryHook); }, 30000);
    })();
        // ===== 节日彩蛋（公历自动判定 + 农历硬编码表） =====
        const HOLIDAY_EGGS = {
            '1-1':   { e: '可爱', l: ['新年快乐！今年的山刚开门，我们一起慢慢爬。', '新的一年，新的路线。我还是走在你前面等你。'] },
            '2-14':  { e: '可爱', l: ['情人节快乐～今天我就是你的 Valentine！', '山顶那颗心是最好的礼物，我们去把它取下来吧。'] },
            '4-1':   { e: '惊讶', l: ['嘿嘿，我把你的草莓藏起来了～……开玩笑的，在页面里呢。', '愚人节快乐！今天的雪是柠檬味的，别尝。'] },
            '5-1':   { e: '可爱', l: ['劳动节快乐！今天不写日记也算正经休息。', '登山的人也要有休息日，今天推荐躺平。'] },
            '6-1':   { e: '可爱', l: ['儿童节快乐！今天谁都可以当小孩。', '今日任务：尽情玩。日记嘛，可写可不写。'] },
            '10-1':  { e: '可爱', l: ['国庆快乐！长假正好用来慢慢爬山。', '假期模式开启～写一篇，还是出去走走？'] },
            '10-24': { e: '惊讶', l: ['1024！程序员节快乐，愿你的代码一次跑通、日记永不丢失～', '今天的 bug 都被我吓跑啦，放心写。'] },
            '10-31': { e: '不安', l: ['万圣夜……镜子里那位 Badeline 今天化了妆。', '不给草莓就捣蛋！……好吧，给你唱首歌也行。'] },
            '11-11': { e: '无语', l: ['双十一……购物车是空的，背包里全是故事。', '别冲动消费，我念一段日记给你冷静一下？'] },
            '12-25': { e: '可爱', l: ['圣诞快乐～雪山就是全世界最大的圣诞树！', '叮叮当～你的草莓今天挂上去当装饰了。'] },
            '1-25':  { e: '惊讶', l: ['今天是 Celeste 的生日！谢谢你陪我爬这座山。', '1 月 25，登山纪念日。还记得第一次冲刺吗？'] },
            // 农历固定表（2026-2027），到期可续加
            '2026-2-16':  { e: '可爱', l: ['除夕夜！山下的灯都亮了，吃完饺子再写也不迟。'] },
            '2026-2-17':  { e: '可爱', l: ['春节快乐！新年第一页日记，留给最想说的话。', '过年好～红包拿来……啊不，草莓拿来！'] },
            '2026-6-19':  { e: '可爱', l: ['端午安康！粽子要趁热吃，日记要趁想写。'] },
            '2026-9-25':  { e: '可爱', l: ['中秋快乐～山顶的月亮，比哪里的都圆。'] },
            '2027-2-5':   { e: '可爱', l: ['除夕夜！这一年辛苦啦，山上见。'] },
            '2027-2-6':   { e: '可爱', l: ['春节快乐！新的一年，继续一步一步来。'] },
            '2027-6-9':   { e: '可爱', l: ['端午安康！今天的风里有粽叶香。'] },
            '2027-9-15':  { e: '可爱', l: ['中秋快乐～把月亮写进今天的日记里吧。'] }
        };
        (function holidayGreet() {
            const d = new Date();
            const fullKey = d.getFullYear() + '-' + (d.getMonth() + 1) + '-' + d.getDate();
            const mdKey = (d.getMonth() + 1) + '-' + d.getDate();
            const egg = HOLIDAY_EGGS[fullKey] || HOLIDAY_EGGS[mdKey];
            if (!egg) return;
            const stamp = 'diaryHoliday_' + mdKey + '_' + d.getFullYear();
            if (localStorage.getItem(stamp) === d.toDateString()) return;
            localStorage.setItem(stamp, d.toDateString());
            setTimeout(() => addMadelineMessage(egg.l[Math.floor(Math.random() * egg.l.length)], egg.e), 2500);
        })();


    const idleCareLines = ['还在吗？…我先坐着等你。', '慢慢来，我不催你。', '要是累了，就歇一会儿再写。'];
    let lastIdleCare = 0;
    let idleCareTimer = setTimeout(idleCare, 180000);
    function idleCare() {
        if (!chatOpen && contentInput.value.trim() && performance.now() - lastIdleCare > 5 * 60 * 1000) {
            lastIdleCare = performance.now();
            companionSay(idleCareLines[Math.floor(Math.random() * idleCareLines.length)], '可爱');
        }
        idleCareTimer = setTimeout(idleCare, 180000);
    }
    ['mousedown', 'keydown', 'touchstart'].forEach(evt =>
        document.addEventListener(evt, () => {
            clearTimeout(idleCareTimer);
            idleCareTimer = setTimeout(idleCare, 180000);
        }, { passive: true })
    );
    // 她的台词走共享面板的对话框渲染（她的头像 / 名字 / 音色）；模块缺席时退回原来的管线
    function badelineSay(text) {
        var p = window.__diaryBadelinePanel;
        if (p) { p.say(text); return; }
        addMadelineMessage(text, '可爱');
    }

    // ===== Badeline 面板：日记页独立挂载，走她自己的流式接口与提示词 =====
    // 面板与对话框的 DOM 由共享模块按书架页同一份结构注入，日记页这边不复制 shelf.js 的面板代码。
    // 打断 / 继续复用上面 Madeline 那套：一轮流式把 AbortController 交给同一个 companionState。
    if (window.BadelinePanel) {
        window.__diaryBadelinePanel = BadelinePanel.mount({
            openingLines: [
                '……你还在写啊。',
                '别停，我听着呢。',
                '这一页，比昨天诚实。',
                '写不下去就写我。反正我也住在这儿。'
            ],
            // 日记页没有书架那套心光谱数据；关系状态由后端从日记推导。
            // 注意：后端 BadelineChatParam.hearts 是 List<HeartItem>（Jackson 强类型），
            // 必须传空数组；传字符串 "[]" 会在反序列化阶段直接失败。
            payload: function () { return []; },
            // 日记页没有立绘尺寸切换与退场演出，面板自己成立
            onOpen: function () {},
            // 面板说话时的情绪 → 她自己的身体动作（生气/难过/开心）
            onEmotion: function (emo, unionEmo) { baReactToEmotion(unionEmo || emo, emo); },
            onTalkEnd: function () { baQuickTalk = false; },
            // 关面板即收工：掐断这一轮，并把打断/继续那条控制条还原
            abortOnClose: true,
            onClose: function () {
                if (companionState.abortOwner === 'badeline') {
                    companionState.abortOwner = null;
                    companionState.preRunAbort = null;
                    releaseReply();
                    if (resumeBtn) resumeBtn.style.display = 'none';
                }
                return 'free';
            },
            onStreamStart: function (ctrl) {
                if (companionState.preRunAbort) return;   // Madeline 正在说：这一轮不抢打断条
                companionState.abortOwner = 'badeline';
                companionState.preRunAbort = ctrl;
                companionState.phase = 'REPLYING';
            },
            onStreamEnd: function (aborted, ctrl) {
                if (companionState.abortOwner !== 'badeline') return;
                if (companionState.preRunAbort === ctrl) companionState.preRunAbort = null;
                releaseReply();
                if (!aborted) companionState.abortOwner = null;  // 被打断时留给「继续」认领
            }
        });
        // 面板挂载前排队的主动冒泡（开场问候、道别等），此时按顺序补说
        while (pmPendingSays.length) {
            const m = pmPendingSays.shift();
            window.__diaryBadelinePanel.say(m.text, m.emotion);
        }
    }
    initStrawberryShop();
    })();

})();
