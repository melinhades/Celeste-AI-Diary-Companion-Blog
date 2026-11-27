// cassette.exe · 第六章 CH6_OLDLADY 对话层
//
// 数据来源（本地 Celeste 安装 Content/Dialog/Simplified Chinese.txt，键 CH6_OLDLADY）：
//   房间 lvl_b-00 的 granny_06_intro 在 .bin 里带 dialog 属性指向 CH6_OLDLADY，
//   原作 NPC06_Granny.Intro() 里 Textbox.Say("CH6_OLDLADY", onContinue, onEnd)。
//   这里按原作顺序逐句还原，保留全部内联标记，只把演出指令翻译成场景调用：
//     {n}            换行
//     {*}…{/*}       强调（原作高亮关键字，如「我已经放下了」的「放下」）
//     {~}…{~}        抖动
//     {0.4} / {.4}   打字到此停顿 N 秒
//     {+MOUNTAIN}    变量插值，按高亮样式显示（MOUNTAIN→山，PART_OF_ME→我的一部分）
//     {trigger N …}  演出：0 镜头推近 / 1 开始笑 / 2 停止笑 /
//                    3 向右走 / 4 向左走 / 5 稍等 / 6 转向右边
//
// 立绘：[GRANNY right normal] → Atlases/Portraits/granny/normalXX.png，side=right 时头像贴框右侧；
//       [MADELINE left …] 同理贴左侧；行尾 flip = 角色翻面。
// 语音：Granny 走 granny-sounds/{emo}/{group}/{emo}_{group}_NN.wav，
//       Madeline 走 celeste-sounds/madeline/{emo}/{group}/…，命名规则一致。
//       逐字时每 3 个字符触发一次 blip，标点处停顿。
(function () {
    'use strict';

    var dlg = document.getElementById('cxDlg');
    var box = dlg && dlg.querySelector('.cx-dlg-box');
    var faceEl = document.getElementById('cxDlgFace');
    var nameEl = document.getElementById('cxDlgName');
    var textEl = document.getElementById('cxDlgText');
    var caretEl = document.getElementById('cxDlgCaret');
    var talkEl = document.getElementById('cxTalk');
    var scene = window.CxScene;
    if (!dlg || !box || !faceEl || !nameEl || !textEl || !caretEl || !talkEl || !scene) return;

    // ===== 台词（CH6_OLDLADY，24 句，顺序与标记均照原文）=====
    // trig 在这一句显示之前执行（对应原文里写在这两句之间的 {trigger N …}）。
    var SCRIPT_A = [
        { who: 'granny', face: 'normal', side: 'right', text: '哦，又见面了。' },
        { who: 'madeline', face: 'upset', side: 'left', text: '你当然在这里。' },
        { who: 'granny', face: 'mock', side: 'right', text: '这就放弃了，我知道了。', trig: ['zoom'] },
        { who: 'madeline', face: 'upset', side: 'left', text: '不，我掉下来了。{n}结束了。' },
        { who: 'granny', face: 'normal', side: 'right', text: '或许这样最好。{n}这{+MOUNTAIN}是无情的。' },
        { who: 'madeline', face: 'upset', side: 'left', text: '是啊，我懂了。{n}我不够强壮，爬不了你这座破{+MOUNTAIN}。' },
        { who: 'madeline', face: 'distracted', side: 'left', text: '如果你乐意，可以再嘲笑我一次。' },
        { who: 'madeline', face: 'upset', side: 'left', text: '我不是真的在嘲笑你...', trig: ['laughOn'] },
        { who: 'granny', face: 'normal', side: 'right', text: '有时候你必须懂得适时放手。{n}你会挺过去的。', trig: ['laughOff'] },
        {
            who: 'madeline', face: 'angry', side: 'left', trig: ['walkRight'],
            text: '你知道吗？{n}在爬出这个山洞的时候，我有大量的时间去思考...{n}而且这事我已经{*}放下了。{/*}'
        },
        {
            who: 'madeline', face: 'upset', side: 'left', flip: true, trig: ['walkLeft'],
            text: '那个{0.4}{+PART_OF_ME}{0.4}是对的，这事我做不到。'
        },
        { who: 'madeline', face: 'panic', side: 'left', flip: true, text: '我要...回家去过我忧伤的生活，{n}永远{.4}悲惨下去。' },
        { who: 'granny', face: 'normal', side: 'right', text: '你显然还没放下。', trig: ['wait'] },
        { who: 'madeline', face: 'upset', side: 'left', text: '闭嘴，我知道。', trig: ['turnRight'] },
        { who: 'madeline', face: 'distracted', side: 'left', text: '我不想放弃...{n}但不管我多努力尝试，她都能在我的每一步搞破坏。' },
        { who: 'granny', face: 'normal', side: 'right', text: '好多孩子都来这儿爬{n}这座{+MOUNTAIN}，最后都放弃了。{n}可惜你掉下来了，我当时都有点相信你能爬上去了。' },
        { who: 'madeline', face: 'sad', side: 'left', text: '凭什么我就这么特殊？' },
        { who: 'granny', face: 'normal', side: 'right', text: '我从没见过对自己那么愤怒的人。', trig: ['laughOn'] },
        { who: 'granny', face: 'laugh', side: 'right', text: '说实话，我还以为你登顶就是为了给自己找不自在呢。' },
        { who: 'madeline', face: 'upset', side: 'left', text: '天啊，谢谢了。', trig: ['laughOff'] },
        { who: 'granny', face: 'normal', side: 'right', text: '你谈论的这个女孩，听起来她在扯你后腿。{n}跟她谈谈吧。{n}弄明白她为什么那么害怕。' },
        { who: 'madeline', face: 'sad', side: 'left', text: '你觉得她...害怕？' },
        { who: 'madeline', face: 'distracted', side: 'left', text: '我猜自己从没那么想过。' },
        { who: 'granny', face: 'normal', side: 'right', text: '别浪费我们俩的时间了，直接问她。{n}你还有什么可怕的？' }
    ];

    // ===== CH6_OLDLADY_B：第一次谈完后再走近，接第二段（原作同一次对话的续篇）=====
    var SCRIPT_B = [
        { who: 'madeline', face: 'sad', side: 'left', text: '我不知道该怎么找到她...' },
        { who: 'granny', face: 'normal', side: 'right', text: '她就是{+PART_OF_YOU}，对吗？{n}如果你去找她，要不了多久就能找到。' },
        { who: 'madeline', face: 'upset', side: 'left', text: '...所以，你听说过这{+MOUNTAIN}的力量。' },
        { who: 'granny', face: 'normal', side: 'right', text: '我当然知道，我在这里生活。{n}我提醒过你。' },
        { who: 'madeline', face: 'upset', side: 'left', text: '你需要提高自己的表达技巧。' },
        { who: 'granny', face: 'normal', side: 'right', text: '对人们来说，一窥真相是件好事。{n}即使大多数人没法接受自己看到的真相。' },
        { who: 'granny', face: 'normal', side: 'right', text: '即使你跑回你的车上，驾车回家{n}也没什么好害臊的。' },
        { who: 'granny', face: 'normal', side: 'right', text: '总有一天你会准备好的，{n}到那时你再回来就是了。' }
    ];

    var SCRIPTS = [SCRIPT_A, SCRIPT_B];
    var scriptIdx = 0;
    var LINES = SCRIPTS[0];

    var NAMES = { granny: '老奶奶', madeline: 'Madeline' };
    var FACE_DIR = { granny: 'Atlases/Portraits/granny/', madeline: 'Atlases/Portraits/madeline/' };
    // 立绘表情名 = 文件名前缀
    var FACE_FALLBACK = { panic: 'upset', normal: 'normal' };
    // 原作 {+VAR}：对话变量表（中文版里的实际取值）
    var VARS = { MOUNTAIN: '山', PART_OF_ME: '我的一部分', PART_OF_YOU: '你的一部分' };

    // ===== 打字机参数 =====
    var CHARS_PER_SEC = 34;
    var PUNCT_PAUSE = 0.17;
    var PUNCT = /[，。！？…；：、]$/;

    var open = false;
    var lineIdx = 0;
    var chars = [];          // [{c, cls, wait}] 当前行的字符流
    var total = 0;
    var revealed = 0;
    var typeAcc = 0;
    var paused = 0;
    var painted = -1;

    // ===== 内联标记解析：原文 → 扁平字符流 =====
    // cls 只有 hl（强调）和 shake（抖动）两种；wait 挂在字符后，打字到此停一下。
    function parse(raw) {
        var out = [];
        var cls = '';
        var i = 0;
        while (i < raw.length) {
            var ch = raw.charAt(i);
            if (ch === '{') {
                var end = raw.indexOf('}', i);
                if (end > i) {
                    var tag = raw.slice(i + 1, end);
                    if (tag === 'n') {
                        out.push({ c: '\n', cls: cls });
                        i = end + 1; continue;
                    }
                    if (tag === '*') { cls = 'hl'; i = end + 1; continue; }
                    if (tag === '/*') { cls = ''; i = end + 1; continue; }
                    if (tag === '~') { cls = cls === 'shake' ? '' : 'shake'; i = end + 1; continue; }
                    if (tag.charAt(0) === '+') {
                        var v = VARS[tag.slice(1).toUpperCase()] || tag.slice(1);
                        for (var k = 0; k < v.length; k++) out.push({ c: v.charAt(k), cls: 'hl' });
                        i = end + 1; continue;
                    }
                    if (/^\.?\d+(\.\d+)?$/.test(tag)) {
                        // 停顿挂到前一个字符上；行首停顿退化为行内初始延迟
                        var w = parseFloat(tag);
                        if (out.length) out[out.length - 1].wait = (out[out.length - 1].wait || 0) + w;
                        i = end + 1; continue;
                    }
                }
            }
            out.push({ c: ch, cls: cls });
            i += 1;
        }
        return out;
    }

    function esc(s) {
        return s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
    }
    function wrap(cls, s) {
        var h = esc(s).replace(/\n/g, '<br>');
        return cls ? '<span class="cx-' + cls + '">' + h + '</span>' : h;
    }

    // ===== 资源预取：进入对话前把立绘读进缓存，避免逐句闪白 =====
    var FACE_AVAILABLE = {
        'granny:normal': 1, 'granny:mock': 1, 'granny:laugh': 1, 'granny:creepA': 1, 'granny:creepB': 1,
        'madeline:upset': 1, 'madeline:sad': 1, 'madeline:angry': 1,
        'madeline:distracted': 1, 'madeline:panic': 1, 'madeline:normal': 1
    };
    function faceSrc(who, face) {
        var f = face;
        if (!FACE_AVAILABLE[who + ':' + f]) f = FACE_FALLBACK[f] || 'normal';
        return FACE_DIR[who] + f + '00.png';
    }
    function preloadFaces() {
        var seen = {};
        for (var s = 0; s < SCRIPTS.length; s++) {
            for (var i = 0; i < SCRIPTS[s].length; i++) {
                var src = faceSrc(SCRIPTS[s][i].who, SCRIPTS[s][i].face);
                if (seen[src]) continue;
                seen[src] = 1;
                var im = new Image();
                im.src = src;
            }
        }
    }

    // ===== 语音：文件名 {emo}_{group}_{NN}.wav，group 取 mid_A/B/C =====
    function pad2(n) { return ('0' + n).slice(-2); }
    function blip(who, face) {
        if (!window.Sfx) return;
        if (who === 'granny') {
            var emo = (face === 'mock' || face === 'laugh') ? face : 'normal';
            var grp = 'mid_' + 'ABC'.charAt((Math.random() * 3) | 0);
            var n = 1 + ((Math.random() * 10) | 0);
            window.Sfx.play(emo + '/' + grp + '/' + emo + '_' + grp + '_' + pad2(n),
                { dir: 'granny-sounds/', volume: 0.22 });
        } else {
            var me = { upset: 'upset', angry: 'angry', sad: 'sad', distracted: 'distracted' }[face] || 'upset';
            var mg = 'mid_' + 'ABC'.charAt((Math.random() * 3) | 0);
            var mn = 1 + ((Math.random() * 4) | 0);
            window.Sfx.play(me + '/' + mg + '/' + me + '_' + mg + '_' + pad2(mn),
                { dir: 'celeste-sounds/madeline/', volume: 0.22 });
        }
    }
    function uiSfx(name) {
        if (!window.Sfx) return;
        window.Sfx.play('textbox/' + name, { dir: 'celeste-sounds/', volume: 0.5 });
    }

    // ===== 老奶奶笑声（原作 GrannySFX / event:char/granny/laugh_*）=====
    // 音节拼接统一交给 js/cassette-granny-laugh.js：同一引擎既做「点她笑 10 秒」的彩蛋，
    // 也做对话里的 trigger 1/2（start 开、laughOff 才停），动画与声音共用一条时间线。
    function laughOn() {
        if (window.CxGrannyLaugh) window.CxGrannyLaugh.start();
    }
    function laughOff() {
        if (window.CxGrannyLaugh) window.CxGrannyLaugh.stop();
    }

    // ===== 渲染一句 =====
    // 每次只在 revealed 变化时重建一次 innerHTML：文字带强调/抖动 span，
    // 逐字用 textContent 就表达不了这些片段，所以按 cls 分段拼。
    function paint() {
        var html = '';
        var cur = null;
        var buf = '';
        for (var i = 0; i < revealed; i++) {
            var c = chars[i];
            if (c.cls !== cur) {
                if (buf) html += wrap(cur, buf);
                buf = '';
                cur = c.cls;
            }
            buf += c.c;
        }
        if (buf) html += wrap(cur, buf);
        textEl.innerHTML = html;
        caretEl.hidden = revealed >= total;
    }

    // ===== 演出 trigger =====
    var homeX = 0;
    function runTrig(list) {
        if (!list) return;
        for (var i = 0; i < list.length; i++) {
            switch (list[i]) {
                case 'zoom': scene.setZoom(1.38); break;            // {trigger 0 Zoom in}
                case 'laughOn': laughOn(); break;                    // {trigger 1 Start laughing}
                case 'laughOff': laughOff(); break;                  // {trigger 2 Stop laughing}
                case 'walkRight': scene.walkTo(homeX + 11); break;   // {trigger 3 Maddy walks right}
                case 'walkLeft': scene.walkTo(homeX); break;         // {trigger 4 Maddy walks left}
                case 'turnRight': scene.face(1); break;              // {trigger 6 Maddy turns right}
                // {trigger 5 Wait a bit}：老奶奶沉默一拍再开口
                case 'wait': paused = 0.9; break;
                default: break;
            }
        }
    }

    function showLine(i) {
        var ln = LINES[i];
        var isRight = ln.side === 'right';
        box.classList.toggle('is-right', isRight);
        box.classList.remove('is-done');

        nameEl.textContent = NAMES[ln.who];
        nameEl.classList.toggle('is-madeline', ln.who === 'madeline');

        var src = faceSrc(ln.who, ln.face);
        if (faceEl.getAttribute('src') !== src) faceEl.setAttribute('src', src);
        faceEl.alt = NAMES[ln.who];

        // 行尾 flip：翻到另一面（原作 [MADELINE left upset flip]）
        if (ln.flip) scene.face(-scene.facing());

        chars = parse(ln.text);
        total = chars.length;
        revealed = 0;
        typeAcc = 0;
        paused = 0;
        painted = -1;
        // trigger 放在重置之后：{trigger 5 Wait a bit} 要写 paused，不能被上面的 0 冲掉
        runTrig(ln.trig);
        paint();
    }

    function finishLine() {
        if (revealed < total) {
            revealed = total;
            paint();
        }
        box.classList.add('is-done');
    }

    function nextLine() {
        if (revealed < total) { finishLine(); return; }
        lineIdx++;
        if (lineIdx >= LINES.length) { closeDialog(); return; }
        uiSfx('ui_game_textbox_madeline_in');
        showLine(lineIdx);
    }

    // ===== 开 / 关 =====
    function startDialog() {
        if (open) return;
        open = true;
        // 正在笑（彩蛋）时开对话：先收住，免得笑声压过台词
        if (window.CxGrannyLaugh) window.CxGrannyLaugh.stop();
        if (scriptIdx >= SCRIPTS.length) scriptIdx = SCRIPTS.length - 1;
        LINES = SCRIPTS[scriptIdx];
        lineIdx = 0;
        dlg.hidden = false;
        talkEl.hidden = true;
        document.body.classList.add('cx-talking');
        // 重播入场动画
        dlg.style.animation = 'none';
        void dlg.offsetWidth;
        dlg.style.animation = '';

        scene.freeze(true);
        var npc = scene.npc();
        scene.faceTo(npc.x);
        homeX = scene.player().x;

        uiSfx('ui_game_textbox_madeline_in');
        showLine(0);
    }

    function closeDialog() {
        if (!open) return;
        open = false;
        dlg.hidden = true;
        box.classList.remove('is-done');
        document.body.classList.remove('cx-talking');
        uiSfx('ui_game_textbox_madeline_out');
        if (window.CxGrannyLaugh) window.CxGrannyLaugh.stop();
        scene.setZoom(1);
        scene.freeze(false);
        // 对话中按住的左右键在解冻后会继续生效，这里清一次按键表
        if (scene.resetKeys) scene.resetKeys();
        reopenAfter = performance.now() + 700;
        // 开场时把提示藏了但 near 仍为 true；这里复位，让下一帧按距离重新判定并恢复提示
        near = false;
        // 角色朝回 NPC，避免关对话后突然背对
        var npc = scene.npc();
        scene.faceTo(npc.x);
        // 第一次谈完 → 下次走近接 CH6_OLDLADY_B；之后停在 B 段重复
        if (scriptIdx < SCRIPTS.length - 1) scriptIdx++;
    }

    // ===== 主循环：打字推进 + 靠近判定 =====
    var last = 0;
    function loop(now) {
        var dt = last ? Math.min(0.05, (now - last) / 1000) : 0;
        last = now;

        if (open) {
            if (paused > 0) {
                paused -= dt;
            } else if (revealed < total) {
                typeAcc += dt;
                var step = 1 / CHARS_PER_SEC;
                while (typeAcc >= step && revealed < total) {
                    typeAcc -= step;
                    revealed++;
                    var c = chars[revealed - 1];
                    var w = c.wait || 0;
                    if (PUNCT.test(c.c)) w = Math.max(w, PUNCT_PAUSE);
                    if (w > 0) { paused = w; break; }
                    if (revealed % 3 === 0) blip(LINES[lineIdx].who, LINES[lineIdx].face);
                }
                if (revealed >= total) box.classList.add('is-done');
                if (revealed !== painted) { painted = revealed; paint(); }
            }
        } else {
            updateProximity();
        }

        window.requestAnimationFrame(loop);
    }

    var near = false;
    var lastLeft = -1, lastTop = -1;
    // 结束后的冷却：否则玩家按着 ↑ 走过最后一句会立刻重开一遍
    var reopenAfter = 0;
    function updateProximity() {
        if (!scene.isReady()) { if (!talkEl.hidden) talkEl.hidden = true; near = false; return; }
        var p = scene.player();
        var n = scene.npc();
        var isNear = Math.abs(p.x - n.x) < 46 && Math.abs(p.y - n.y) < 28;
        if (isNear !== near) {
            near = isNear;
            talkEl.hidden = !isNear;
        }
        if (isNear) {
            // NPC 不动 → 屏幕坐标只在 resize 时变，写进 style 前先比一次，
            // 免掉每帧一次样式重算（原来这里占主线程时间的大头）
            var head = scene.npcHead();
            var lx = Math.round(head.x), ly = Math.round(head.y);
            if (lx !== lastLeft || ly !== lastTop) {
                lastLeft = lx;
                lastTop = ly;
                talkEl.style.left = lx + 'px';
                talkEl.style.top = ly + 'px';
            }
        }
    }

    // ===== 输入 =====
    function onKey(e) {
        var k = (e.key || '').toLowerCase();
        var isTalk = (k === 'arrowup' || k === ' ' || k === 'enter' || k === 'z' || k === 'x');
        if (open) {
            if (isTalk) {
                e.preventDefault();
                if (!e.repeat) nextLine();
            } else if (k === 'escape') {
                e.preventDefault();
                closeDialog();
            }
            return;
        }
        if (near && isTalk && !e.repeat && performance.now() >= reopenAfter) {
            e.preventDefault();
            startDialog();
        }
    }
    document.addEventListener('keydown', onKey, true);

    box.addEventListener('click', function () {
        if (open) nextLine();
    });
    talkEl.addEventListener('click', function (e) {
        e.preventDefault();
        startDialog();
    });
    talkEl.style.pointerEvents = 'auto';

    preloadFaces();
    window.requestAnimationFrame(loop);
})();
