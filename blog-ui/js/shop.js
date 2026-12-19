    // ===== 音频手势解锁（修复音效不生效） =====
    ['pointerdown', 'keydown'].forEach(function(ev) {
        window.addEventListener(ev, function() { window.__audioGestured = true; }, { once: true });
    });

    // ===== BGM 1212 循环 =====
    var bgmList = ['bgm/checking-in.mp3', 'bgm/farewell.mp3'];
    var bgmIndex = parseInt(localStorage.getItem('shopBgmIndex') || '0');
    if (bgmIndex >= bgmList.length) bgmIndex = 0;
    var bgmPlayer = document.getElementById('bgmPlayer');
    bgmPlayer.src = bgmList[bgmIndex];
    bgmPlayer.volume = 0.3;
    var savedTime = parseFloat(localStorage.getItem('shopBgmTime') || '0');
    if (savedTime > 0) bgmPlayer.currentTime = savedTime;
    bgmPlayer.play().catch(function(){});
    bgmPlayer.addEventListener('ended', function() {
        bgmIndex = (bgmIndex + 1) % bgmList.length;
        localStorage.setItem('shopBgmIndex', String(bgmIndex));
        localStorage.setItem('shopBgmTime', '0');
        bgmPlayer.src = bgmList[bgmIndex];
        bgmPlayer.play().catch(function(){});
    });
    setInterval(function() { localStorage.setItem('shopBgmTime', String(bgmPlayer.currentTime)); }, 2000);
    function tryPlayBGM() { bgmPlayer.play().then(function(){ document.removeEventListener('click', tryPlayBGM); document.removeEventListener('keydown', tryPlayBGM); }).catch(function(){}); }
    document.addEventListener('click', tryPlayBGM);
    document.addEventListener('keydown', tryPlayBGM);

    // ===== 开场备忘录：由右侧省略号按钮触发 =====
    var memoEl = document.getElementById('shopMemo');
    var memoTimer = null;
    function hideOpeningMemo() {
        memoEl.classList.remove('show');
        if (memoTimer) { clearTimeout(memoTimer); memoTimer = null; }
    }
    function playOpeningMemo() {
        hideOpeningMemo();
        requestAnimationFrame(function(){ requestAnimationFrame(function(){ memoEl.classList.add('show'); }); });
        memoTimer = setTimeout(hideOpeningMemo, 5000);
    }
    memoEl.addEventListener('click', hideOpeningMemo);

    // ===== Oshiro 立绘帧动画 =====
    var OSHIRO_FRAMES = { normal:13, nervous:8, worried:8, drama:6, lostcontrol:6, serious:8, sidehappy:8, sidesuspicious:8, sideworried:9 };
    var OSHIRO_EMOTION = { '默认':'normal', '不安':'nervous', '不开心':'worried', '怨恨':'drama', '惊讶':'lostcontrol', '无语':'serious', '可爱':'sidehappy' };
    var oshiroPortrait = document.getElementById('oshiroPortrait');
    var dialogPortraitImg = document.getElementById('gameDialogPortraitImg');
    var currentEmotion = 'normal';
    var frameIdx = 0;
    var frameTimer = null;

    function startPortraitAnim(emotion) {
        currentEmotion = emotion || 'normal';
        frameIdx = 0;
        if (frameTimer) clearInterval(frameTimer);
        var count = OSHIRO_FRAMES[currentEmotion] || 13;
        frameTimer = setInterval(function() {
            frameIdx = (frameIdx + 1) % count;
            var src = 'Atlases/Portraits/oshiro/' + currentEmotion + String(frameIdx).padStart(2, '0') + '.png';
            if (oshiroPortrait) oshiroPortrait.src = src;
            dialogPortraitImg.src = src;
        }, 120);
    }
    startPortraitAnim('normal');

    // ===== Oshiro 音效（情绪化语速/音量） =====
    var OS_VARIANTS = ['mid_a', 'mid_b', 'mid_c', 'end'];
    var OS_FILE_MAP = { 'mid_a': 'mid_A', 'mid_b': 'mid_B', 'mid_c': 'mid_C', 'end': 'end' };
    var OS_MAX_NUM = { 'mid_a': 10, 'mid_b': 10, 'mid_c': 8, 'end': 10 };
    var OS_RATE = { '不安':[0.82,0.95], '不开心':[0.8,0.92], '惊讶':[1.02,1.2], '怨恨':[0.95,1.15], '可爱':[0.95,1.12], '无语':[0.85,0.96], '默认':[0.9,1.08] };
    var OS_VOL = { '不安':0.62, '不开心':0.55, '惊讶':0.9, '怨恨':0.85, '可爱':0.85, '无语':0.6, '默认':0.78 };
    var osSpeakSeq = 0;
    var osDialogEmotion = '默认';
    var oshiroBlipAudio = new Audio();
    function playOshiroSound() {
        if (!window.__audioGestured) return;
        var dirVariant;
        if (osSpeakSeq % 5 === 0) {
            dirVariant = 'end';
        } else {
            dirVariant = OS_VARIANTS[osSpeakSeq % 3];
        }
        var fileVariant = OS_FILE_MAP[dirVariant];
        var maxNum = OS_MAX_NUM[dirVariant];
        var num = String(Math.floor(Math.random() * maxNum) + 1).padStart(2, '0');
        var src = 'celeste-sounds/oshiro/worried/' + dirVariant + '/worried_' + fileVariant + '_' + num + '.wav';
        try {
            var rr = OS_RATE[osDialogEmotion] || OS_RATE['默认'];
            oshiroBlipAudio.src = src;
            oshiroBlipAudio.volume = (OS_VOL[osDialogEmotion] || 0.78) + (Math.random() - 0.5) * 0.08;
            oshiroBlipAudio.playbackRate = rr[0] + Math.random() * (rr[1] - rr[0]);
            oshiroBlipAudio.currentTime = 0;
            oshiroBlipAudio.play().catch(function(){});
        } catch (e) {}
    }

    // ===== Oshiro 对话框（打字机 + 音效） =====
    var gameDialog = document.getElementById('gameDialog');
    var dialogText = document.getElementById('gameDialogText');
    var dialogTimer = null;
    var dialogTypeTimer = null;

    function showOshiroDialog(text, emotion) {
        var emo = OSHIRO_EMOTION[emotion] || emotion || 'normal';
        osDialogEmotion = emotion || '默认';
        if (OSHIRO_FRAMES[emo]) startPortraitAnim(emo);
        dialogText.textContent = '';
        gameDialog.classList.add('show');
        if (window.TextFx) gameDialog.classList.add('tfx-typing');
        if (dialogTimer) clearTimeout(dialogTimer);
        if (dialogTypeTimer) clearInterval(dialogTypeTimer);

        var ftext = window.TextFx ? TextFx.autoMark(text) : text;  // 无标记台词自动补三种动画
        var charIdx = 0;
        dialogTypeTimer = setInterval(function() {
            if (charIdx >= ftext.length) {
                clearInterval(dialogTypeTimer);
                dialogTypeTimer = null;
                if (window.TextFx) { TextFx.set(dialogText, ftext); gameDialog.classList.remove('tfx-typing'); }
                dialogTimer = setTimeout(function() { gameDialog.classList.remove('show'); }, 6000);
                return;
            }
            var ch = ftext[charIdx];
            charIdx++;
            if (window.TextFx) TextFx.set(dialogText, ftext.slice(0, charIdx));
            else dialogText.textContent += ch;
            /* 标记符 { } ~ * 不参与发声计数 */
            var isMarker = ch === '{' || ch === '}' || ch === '~' || ch === '*';
            if (!isMarker && !/[\s。！？!?…，,、；;：:（）()*]/.test(ch)) {
                osSpeakSeq++;
                if (osSpeakSeq % 3 === 1) playOshiroSound();
            }
        }, 50);

        // 害怕情绪（不安/不开心）→ 像素小人坐下
        if (emotion === '不安' || emotion === '不开心') {
            osSitScared();
        }
    }
    // 点击对话框立即关闭（与 Madeline 的对话交互一致）
    gameDialog.addEventListener('click', function() {
        if (dialogTimer) { clearTimeout(dialogTimer); dialogTimer = null; }
        if (dialogTypeTimer) { clearInterval(dialogTypeTimer); dialogTypeTimer = null; }
        gameDialog.classList.remove('tfx-typing');
        gameDialog.classList.remove('show');
    });
    // ===== 像素 Oshiro 行为：默认四处游逛，害怕才坐 =====
    var pixelOshiro = document.getElementById('pixelOshiro');
    // REA Sprites.xml<oshiro>: appear 0-30(.08) → idle；idle 31-41(.08)；move 42-52(.06)；
    // fall 73-81 → idle_ground 82-86(.09)；side 87-93(.1)；recover 94-101 → idle；
    // sweep 0-6 = sweeping，sweep 7-18 = putBroomAway
    var OS_SRC = {
        appear: 'appear', idle: 'idle', idle_ground: 'idle_ground',
        move: 'move', sweeping: 'sweeping', putBroomAway: 'putBroomAway',
        fall: 'fall', recover: 'recover', side: 'side'
    };
    var OS_DIR = 'Atlases/Gameplay/characters/oshiro/';
    var OS_ANIMS = {
        appear:       { p:'oshiro', from:0,  to:30,  delay:0.08, next:'idle' },
        idle:         { p:'oshiro', from:31, to:41,  delay:0.08, loop:true },
        move:         { p:'oshiro', from:42, to:52,  delay:0.06, loop:true },
        fall:         { p:'oshiro', from:73, to:81,  delay:0.07, next:'idle_ground' },
        idle_ground:  { p:'oshiro', from:82, to:86,  delay:0.09, loop:true },
        side:         { p:'oshiro', from:87, to:93,  delay:0.10, loop:true },
        recover:      { p:'oshiro', from:94, to:101, delay:0.08, next:'idle' },
        sweeping:     { p:'sweep',  from:0,  to:6,   delay:0.08, loop:true },
        putBroomAway: { p:'sweep',  from:7,  to:18,  delay:0.08, next:'idle' }
    };
    var osAnimName = '';
    var osAnimIdx = 0;
    var osAnimTimer = null;
    var osPreloaded = {};
    (function preloadOshiroFrames() {
        function pre(p, i) {
            var key = p + i;
            if (osPreloaded[key]) return;
            var im = new Image();
            im.src = OS_DIR + p + (i < 10 ? '0' : '') + i + '.png';
            osPreloaded[key] = im;
        }
        for (var i = 0; i <= 101; i++) pre('oshiro', i);
        for (var j = 0; j <= 18; j++) pre('sweep', j);
    })();
    function osShowFrame(p, i) {
        var src = OS_DIR + p + (i < 10 ? '0' : '') + i + '.png';
        if (pixelOshiro.src.indexOf(src) === -1 || pixelOshiro.getAttribute('data-frame') !== (p + i)) {
            pixelOshiro.setAttribute('data-frame', p + i);
            pixelOshiro.src = src;
        }
    }
    function osPlay(name) {
        var a = OS_ANIMS[name] || OS_ANIMS.idle;
        if (osAnimName === name && a.loop) return;
        osAnimName = name;
        osAnimIdx = 0;
        if (osAnimTimer) { clearTimeout(osAnimTimer); osAnimTimer = null; }
        osStep(name);
    }
    function osStep(name) {
        var a = OS_ANIMS[name];
        if (!a || osAnimName !== name) return;
        var frame = a.from + osAnimIdx;
        osShowFrame(a.p, frame);
        osAnimTimer = setTimeout(function() {
            if (osAnimName !== name) return;
            osAnimIdx++;
            if (osAnimIdx > a.to - a.from) {
                if (a.loop) osAnimIdx = 0;
                else if (a.next) { osPlay(a.next); return; }
                else osAnimIdx = a.to - a.from;
            }
            osStep(name);
        }, a.delay * 1000);
    }
    function osSetSrc(name) { if (OS_ANIMS[name]) osPlay(name); }
    var osMode = '';
    var osWanderTimer = null;

    // ===== 房间边界：REA lvl_0x-a（3-CelestialResort.bin, 320×184, 40×23 tiles）空腔轮廓 =====
    var HALL_W = 320, HALL_H = 184, ROOM_FLOOR_Y = 152;
    var ROOM_POLY = [
        [0,184], [0,112], [48,112], [48,88], [80,88], [80,24],
        [120,24], [120,16], [136,16], [136,8], [184,8], [184,16],
        [200,16], [200,24], [240,24], [240,88], [272,88], [272,112],
        [320,112], [320,184]
    ];
    // cover 缩放：320×184 原生像素铺满视口（与旧截图的 center/cover 数学一致）
    var roomGeo = { s:1, ox:0, oy:0, scale:1 };
    function recalcRoomGeo() {
        var vw = window.innerWidth, vh = window.innerHeight;
        var s = Math.max(vw / HALL_W, vh / HALL_H);
        roomGeo.s = s;
        roomGeo.ox = (vw - s * HALL_W) / 2;
        roomGeo.oy = (vh - s * HALL_H) / 2;
        roomGeo.scale = s / 8;   // 兼容旧代码：8 * scale = s
    }
    function nXY(x, y) {
        return { x: x * roomGeo.s + roomGeo.ox, y: y * roomGeo.s + roomGeo.oy };
    }
    function nToXY(nx, ny) {
        return nXY(nx * HALL_W, ny * HALL_H);
    }
    function roomScreenPoly() {
        recalcRoomGeo();
        return ROOM_POLY.map(function (p) { return nXY(p[0], p[1]); });
    }
    function pointInPoly(x, y, poly) {
        var inside = false;
        for (var i = 0, j = poly.length - 1; i < poly.length; j = i++) {
            var xi = poly[i].x, yi = poly[i].y, xj = poly[j].x, yj = poly[j].y;
            if (((yi > y) !== (yj > y)) &&
                (x < (xj - xi) * (y - yi) / ((yj - yi) || 1e-9) + xi)) inside = !inside;
        }
        return inside;
    }
    // sprite 整个盒子（四角）都要在房间内
    function boxInRoom(x, y, w, h, poly) {
        return pointInPoly(x, y, poly) && pointInPoly(x + w, y, poly) &&
               pointInPoly(x, y + h, poly) && pointInPoly(x + w, y + h, poly);
    }

    // ===== lvl_0x-a 原始图层数据（REA 导出；bg=4→bgWood, solids=9→wood, autotile mask 顺序） =====
    var HALL_TILESET = { bg: 'bgWood', fg: 'wood' };
    var HALL_SETS = {
        bg: [["x0x-111-x1x","0,0;1,0;2,0;3,0"],["x1x-111-x0x","0,1;1,1;2,1;3,1"],["x1x-011-x1x","0,2;1,2;2,2;3,2"],["x1x-110-x1x","0,3;1,3;2,3;3,3"],["x0x-111-x0x","0,4;1,4;2,4;3,4"],["x1x-010-x1x","0,5;1,5;2,5;3,5"],["x0x-010-x1x","0,6;1,6;2,6;3,6"],["x1x-010-x0x","0,7;1,7;2,7;3,7"],["x0x-011-x0x","0,8;1,8;2,8;3,8"],["x0x-110-x0x","0,9;1,9;2,9;3,9"],["x0x-010-x0x","0,10;1,10;2,10;3,10"],["x0x-011-x1x","0,11;1,11;2,11;3,11"],["x0x-110-x1x","0,12;1,12;2,12;3,12"],["x1x-011-x0x","0,13;1,13;2,13;3,13"],["x1x-110-x0x","0,14;1,14;2,14;3,14"],["111-111-110","4,0"],["110-111-111","4,1"],["111-111-011","4,2"],["011-111-111","4,3"],["110-111-110","4,4"],["010-111-111","4,5"],["011-111-011","4,6"],["111-111-010","4,7"],["010-111-110","4,8"],["010-111-011","4,9"],["011-111-010","4,10"],["110-111-010","4,11"],["010-111-010","4,12"],["110-111-011","4,13"],["011-111-110","4,14"],["000-111-011","4,9"],["000-111-110","4,8"],["011-111-000","4,10"],["110-111-000","4,11"],["010-110-110","4,8"],["010-011-011","4,9"],["110-110-010","4,10"],["011-011-010","4,11"],["111-011-010","4,10"],["111-110-010","4,11"],["010-011-111","4,9"],["010-110-111","4,8"]],
        fg: [["x0x-111-x1x","0,0;1,0;2,0;3,0"],["x1x-111-x0x","0,1;1,1;2,1;3,1"],["x1x-011-x1x","0,2;1,2;2,2;3,2"],["x1x-110-x1x","0,3;1,3;2,3;3,3"],["x0x-111-x0x","0,4;1,4;2,4;3,4"],["x1x-010-x1x","0,5;1,5;2,5;3,5"],["x0x-010-x1x","0,6;1,6;2,6;3,6"],["x1x-010-x0x","0,7;1,7;2,7;3,7"],["x0x-011-x0x","0,8;1,8;2,8;3,8"],["x0x-110-x0x","0,9;1,9;2,9;3,9"],["x0x-010-x0x","0,10;1,10;2,10;3,10"],["x0x-011-x1x","0,11;1,11;2,11;3,11"],["x0x-110-x1x","0,12;1,12;2,12;3,12"],["x1x-011-x0x","0,13;1,13;2,13;3,13"],["x1x-110-x0x","0,14;1,14;2,14;3,14"],["111-111-110","4,0"],["110-111-111","4,1"],["111-111-011","4,2"],["011-111-111","4,3"],["110-111-110","4,4"],["010-111-111","4,5"],["011-111-011","4,6"],["111-111-010","4,7"],["010-111-110","4,8"],["010-111-011","4,9"],["011-111-010","4,10"],["110-111-010","4,11"],["010-111-010","4,12"],["110-111-011","4,13"],["011-111-110","4,14"]]
    };
    var HALL_CENTER = {
        bg: '5,0;5,1;5,2;5,3;5,4;5,5;5,6;5,7;5,8;5,9;5,10;5,11;5,12;5,13;5,14',
        fg: '5,0;5,1;5,2;5,3;5,4;5,5;5,6;5,7;5,8;5,9;5,10;5,11;5,12;5,13;5,14'
    };
    var HALL_ROOM = {
        bg: ["0000000000000000000000000000000000000000","0000000000000000044444400000000000000000","0000000000000004444444444000000000000000","0000000000444404444444444044440000000000","0000000000444404444444444044440000000000","0000000000444404444444444044440000000000","0000000000440004444444444000440000000000","0000000000440004444444444000440000000000","0000000000440004444444444000440000000000","0000000000440004444444444000440000000000","0000000000440004444444444000440000000000","0000004444440004444444444000444444000000","0000004444440004444444444000444444000000","0000004444444444444444444444444444000000","4440004444444444444444444444444444000044","4440004444444444444444444444444444444444","4444444444444444444444444444444444444444","4444444444444444444444444444444444444444","4444444444444444444444444444444444444444","0000000000000000000000000000000000000000","0000000000000000000000000000000000000000","0000000000000000000000000000000000000000","0000000000000000000000000000000000000000"],
        solids: ["9999999999999999999999999999999999999999","9999999999999999900000099999999999999999","9999999999999990000000000999999999999999","9999999999000090000000000900009999999999","9999999999000090000000000900009999999999","9999999999000090000000000900009999999999","9999999999000090000000000900009999999999","9999999999000000000000000000009999999999","9999999999000000000000000000009999999999","9999999999000000000000000000009999999999","9999999999000000000000000000009999999999","9999990000000000000000000000000000999999","9999990000000000000000000000000000999999","9999990000000000000000000000000000999999","0009990000000000000000000000000000999900","0009990000000000000000000000000000000000","0000000000000000000000000000000000000000","0000000000000000000000000000000000000000","0000000000000000000000000000000000000000","9999999999999999999999999999999999999999","9999999999999999999999999999999999999999","9999999999999999999999999999999999999999","9999999999999999999999999999999999999999"],
        decals: [
            {l:'bgdecals',t:'3-resort/desk.png',x:180,y:144,sx:1,sy:1,w:32,h:16},
            {l:'bgdecals',t:'3-resort/bellhopcart_a.png',x:132,y:136,sx:1,sy:1,w:32,h:32},
            {l:'bgdecals',t:'3-resort/keyrack.png',x:216,y:128,sx:1,sy:1,w:32,h:32},
            {l:'bgdecals',t:'3-resort/painting_d.png',x:160,y:72,sx:1,sy:1,w:80,h:80},
            {l:'bgdecals',t:'3-resort/window.png',x:104,y:96,sx:1,sy:1,w:16,h:16},
            {l:'bgdecals',t:'3-resort/window.png',x:112,y:96,sx:1,sy:1,w:16,h:16},
            {l:'bgdecals',t:'3-resort/window.png',x:112,y:76,sx:1,sy:1,w:16,h:16},
            {l:'bgdecals',t:'3-resort/window.png',x:104,y:76,sx:1,sy:1,w:16,h:16},
            {l:'bgdecals',t:'3-resort/window.png',x:112,y:56,sx:1,sy:1,w:16,h:16},
            {l:'bgdecals',t:'3-resort/window.png',x:104,y:56,sx:1,sy:1,w:16,h:16},
            {l:'bgdecals',t:'3-resort/window.png',x:104,y:64,sx:1,sy:1,w:16,h:16},
            {l:'bgdecals',t:'3-resort/window.png',x:112,y:64,sx:1,sy:1,w:16,h:16},
            {l:'bgdecals',t:'3-resort/window.png',x:104,y:84,sx:1,sy:1,w:16,h:16},
            {l:'bgdecals',t:'3-resort/window.png',x:112,y:84,sx:1,sy:1,w:16,h:16},
            {l:'bgdecals',t:'3-resort/window.png',x:216,y:84,sx:1,sy:1,w:16,h:16},
            {l:'bgdecals',t:'3-resort/window.png',x:208,y:84,sx:1,sy:1,w:16,h:16},
            {l:'bgdecals',t:'3-resort/window.png',x:216,y:64,sx:1,sy:1,w:16,h:16},
            {l:'bgdecals',t:'3-resort/window.png',x:208,y:64,sx:1,sy:1,w:16,h:16},
            {l:'bgdecals',t:'3-resort/window.png',x:208,y:56,sx:1,sy:1,w:16,h:16},
            {l:'bgdecals',t:'3-resort/window.png',x:216,y:56,sx:1,sy:1,w:16,h:16},
            {l:'bgdecals',t:'3-resort/window.png',x:208,y:76,sx:1,sy:1,w:16,h:16},
            {l:'bgdecals',t:'3-resort/window.png',x:216,y:76,sx:1,sy:1,w:16,h:16},
            {l:'bgdecals',t:'3-resort/window.png',x:216,y:96,sx:1,sy:1,w:16,h:16},
            {l:'bgdecals',t:'3-resort/window.png',x:208,y:96,sx:1,sy:1,w:16,h:16},
            {l:'bgdecals',t:'3-resort/curtain_side_c.png',x:136,y:24,sx:1,sy:1,w:32,h:32},
            {l:'bgdecals',t:'3-resort/curtain_side_c.png',x:184,y:24,sx:-1,sy:1,w:32,h:32},
            {l:'bgdecals',t:'3-resort/curtain_side_c.png',x:320,y:128,sx:-1,sy:1,w:32,h:32},
            {l:'bgdecals',t:'3-resort/guestbook.png',x:244,y:144,sx:1,sy:1,w:16,h:16},
            {l:'fgdecals',t:'3-resort/curtain_side_b.png',x:64,y:104,sx:1,sy:1,w:32,h:32},
            {l:'fgdecals',t:'3-resort/curtain_side_c.png',x:256,y:104,sx:-1,sy:1,w:32,h:32},
            {l:'fgdecals',t:'3-resort/curtain_side_b.png',x:96,y:40,sx:1,sy:1,w:32,h:32},
            {l:'fgdecals',t:'3-resort/curtain_side_b.png',x:224,y:40,sx:-1,sy:1,w:32,h:32},
            {l:'fgdecals',t:'3-resort/cobweb_b.png',x:16,y:120,sx:1,sy:1,w:16,h:16},
            {l:'fgdecals',t:'3-resort/vent.png',x:256,y:68,sx:1,sy:1,w:16,h:16},
            {l:'fgdecals',t:'3-resort/vent.png',x:64,y:68,sx:1,sy:1,w:16,h:16}
        ]
    };

    // ===== lvl_0x-a 房间实体（REA EntityData + BinaryPacker nodes） =====
    // cobweb 不是贴图，而是 Celeste.Cobweb 的骨骼线网：anchorA = 实体位置，node[0] = anchorB，
    // 其余 node 作为 offshoot 从主曲线分支。节点的 x/y 是房间绝对坐标。
    var HALL_ENTITIES = {
        lanterns: [{ x: 128, y: 48 }, { x: 192, y: 48 }],
        cobwebs: [
            { a: { x: 120, y: 32 }, b: { x: 200, y: 16 }, off: [{ x: 200, y: 32 }, { x: 160, y: 8 }] },
            { a: { x: 80, y: 80 }, b: { x: 112, y: 32 }, off: [{ x: 112, y: 32 }, { x: 112, y: 48 }, { x: 80, y: 64 }, { x: 80, y: 40 }] }
        ],
        door: { x: 272, y: 152 }
    };
    var HALL_ENTITY_IMG = {
        door: 'objects/door/door04.png'
    };
    var WEB_COLOR = 'rgba(214,208,224,.5)';       // AreaData.CobwebColor 的浅灰紫
    var WEB_EDGE = 'rgba(173,167,182,.5)';        // Color.Lerp(color, #0f0e17, 0.2)
    var WEB_OFF_T = [0.36, 0.52, 0.44, 0.6];      // Calc.Random 0.3..0.7 的固定取样

    // ===== 大厅绘制：bg autotile → bg 贴花 → solids autotile → fg 贴花（与原版深度顺序一致） =====
    var hallCanvas = document.getElementById('hallCanvas');
    var hallImgs = {};
    var hallSeed = 0x5eed1234;
    function hallRnd() {
        hallSeed = (hallSeed * 1664525 + 1013904223) >>> 0;
        return hallSeed / 4294967296;
    }
    function hallPickVariant(list) {
        var arr = list.split(';');
        return arr[Math.floor(hallRnd() * arr.length)] || arr[0];
    }
    function hallTileFlags(rows, x, y) {
        var flags = [], cols = HALL_W / 8, nrows = HALL_H / 8;
        for (var i = 0; i < 9; i++) {
            var nx = x + (i % 3) - 1, ny = y + (i / 3 | 0) - 1;
            if (nx < 0 || ny < 0 || nx >= cols || ny >= nrows) flags.push(1); // EdgesExtend
            else flags.push(rows[ny].charAt(nx) === '0' ? 0 : 1);
        }
        return flags;
    }
    function hallMaskMatch(mask, flags) {
        var k = 0;
        for (var i = 0; i < mask.length; i++) {
            var ch = mask.charAt(i), v;
            if (ch === '0') v = 0; else if (ch === '1') v = 1;
            else if (ch === 'x' || ch === 'X') v = 2; else continue;
            if (v === 0 && flags[k] !== 0) return false;
            if (v === 1 && flags[k] !== 1) return false;
            k++;
        }
        return true;
    }
    function hallDrawLayer(ctx, rows, img, sets, center) {
        if (!img) return;
        for (var y = 0; y < HALL_H / 8; y++) {
            for (var x = 0; x < HALL_W / 8; x++) {
                if (rows[y].charAt(x) === '0') continue;
                var flags = hallTileFlags(rows, x, y), coord = null;
                var allSolid = true;
                for (var f = 0; f < 9; f++) if (flags[f] === 0) { allSolid = false; break; }
                if (allSolid) coord = hallPickVariant(center);
                else {
                    for (var s = 0; s < sets.length; s++) {
                        if (hallMaskMatch(sets[s][0], flags)) { coord = hallPickVariant(sets[s][1]); break; }
                    }
                }
                if (!coord) continue;
                var p = coord.split(','), tx = +p[0], ty = +p[1];
                ctx.drawImage(img, tx * 8, ty * 8, 8, 8, x * 8, y * 8, 8, 8);
            }
        }
    }
    function hallDrawDecals(ctx, layer) {
        HALL_ROOM.decals.forEach(function (d) {
            if (d.l !== layer) return;
            var img = hallImgs[d.t];
            if (!img) return;
            ctx.save();
            ctx.translate(d.x, d.y);
            ctx.scale(d.sx, d.sy);
            ctx.drawImage(img, -d.w / 2, -d.h / 2);
            ctx.restore();
        });
    }
    // Celeste.Cobweb.DrawCobweb：二次贝塞尔（中点下垂 8px + sin*4），12 段主线 + 4 段分支
    // scale：大厅原生像素 → 屏幕像素的缩放（hallCanvas 画静态时传 1，gameStage 动态画时传 roomGeo.s）
    function webCurvePoint(a, b, t, wave, scale) {
        var s = scale || 1;
        var cx = (a.x + b.x) / 2;
        var cy = (a.y + b.y) / 2 + 8 * s + Math.sin(wave) * 4 * s;
        var u = 1 - t;
        return {
            x: u * u * a.x + 2 * t * u * cx + t * t * b.x,
            y: u * u * a.y + 2 * t * u * cy + t * t * b.y
        };
    }
    function webDrawCurve(ctx, a, b, segs, wave, branches, scale) {
        var s = scale || 1;
        var p0 = webCurvePoint(a, b, 0, wave, s);
        for (var i = 1; i <= segs; i++) {
            var t = i / segs;
            var p1 = webCurvePoint(a, b, t, wave, s);
            ctx.strokeStyle = (i > 2 && i < segs - 1) ? WEB_COLOR : WEB_EDGE;
            ctx.beginPath();
            ctx.moveTo(p0.x, p0.y);
            ctx.lineTo(p1.x, p1.y);
            ctx.stroke();
            p0 = p1;
        }
        if (!branches) return;
        for (var k = 0; k < branches.length; k++) {
            var f = WEB_OFF_T[k % WEB_OFF_T.length];
            webDrawCurve(ctx, webCurvePoint(a, b, f, wave, s), branches[k], 4, wave, false, s);
        }
    }
    // 门是静态贴图，保留在 hallCanvas 一次性绘制；
    // 蛛网搬到 gameStage 由主循环驱动 waveTimer 摆动（±4px），见主循环 cobwebWave
    function hallDrawEntities(ctx) {
        var door = hallImgs[HALL_ENTITY_IMG.door];
        if (door) ctx.drawImage(door, HALL_ENTITIES.door.x - 16, HALL_ENTITIES.door.y - 24);
    }
    function composeHall() {
        var ctx = hallCanvas.getContext('2d');
        ctx.imageSmoothingEnabled = false;
        ctx.clearRect(0, 0, HALL_W, HALL_H);
        hallDrawLayer(ctx, HALL_ROOM.bg, hallImgs[HALL_TILESET.bg], HALL_SETS.bg, HALL_CENTER.bg);
        hallDrawDecals(ctx, 'bgdecals');
        hallDrawLayer(ctx, HALL_ROOM.solids, hallImgs[HALL_TILESET.fg], HALL_SETS.fg, HALL_CENTER.fg);
        hallDrawDecals(ctx, 'fgdecals');
        hallDrawEntities(ctx);
    }
    function loadHallAssets() {
        var list = [
            'Atlases/Gameplay/tilesets/' + HALL_TILESET.bg + '.png',
            'Atlases/Gameplay/tilesets/' + HALL_TILESET.fg + '.png'
        ];
        HALL_ROOM.decals.forEach(function (d) {
            var src = 'Atlases/Gameplay/decals/' + d.t;
            if (list.indexOf(src) === -1) list.push(src);
        });
        Object.keys(HALL_ENTITY_IMG).forEach(function (k) {
            var src = 'Atlases/Gameplay/' + HALL_ENTITY_IMG[k];
            if (list.indexOf(src) === -1) list.push(src);
        });
        return Promise.all(list.map(function (src) {
            return new Promise(function (resolve) {
                var im = new Image();
                im.onload = function () {
                    var key;
                    if (src.indexOf('tilesets/') >= 0) key = src.replace('Atlases/Gameplay/tilesets/', '').replace(/\.png$/, '');
                    else if (src.indexOf('decals/') >= 0) key = src.replace('Atlases/Gameplay/decals/', '');
                    else key = src.replace('Atlases/Gameplay/', '');
                    hallImgs[key] = im;
                    resolve();
                };
                im.onerror = function () { resolve(); };
                im.src = src;
            });
        }));
    }
    // ===== resortLantern：DOM 层（holder 挂架 + 3 帧灯体），屏幕位置随 cover 缩放 =====
    var LANTERN_FRAMES = [0, 1, 2, 1, 0];   // REA：Sprite.AddLoop("light", 0.3s, 5 frames)
    var lanternIdx = 0;
    function layoutLanterns() {
        var s = roomGeo.s;
        var els = document.querySelectorAll('.resort-lantern');
        for (var i = 0; i < els.length; i++) {
            var ent = HALL_ENTITIES.lanterns[i];
            if (!ent) continue;
            var p = nXY(ent.x - 8, ent.y - 24);   // 底边中心 (x,y) → 左上角
            els[i].style.left = p.x + 'px';
            els[i].style.top = p.y + 'px';
            els[i].style.width = (16 * s) + 'px';
            els[i].style.height = (24 * s) + 'px';
        }
    }
    function startLanternAnim() {
        setInterval(function () {
            lanternIdx = (lanternIdx + 1) % LANTERN_FRAMES.length;
            var frame = LANTERN_FRAMES[lanternIdx];
            var bodies = document.querySelectorAll('.resort-lantern .lantern-body');
            for (var i = 0; i < bodies.length; i++) {
                if (bodies[i].getAttribute('data-frame') === String(frame)) continue;
                bodies[i].setAttribute('data-frame', String(frame));
                bodies[i].src = 'Atlases/Gameplay/objects/resortLantern/lantern0' + frame + '.png';
            }
        }, 300);
    }
    // ===== resortLantern 运行时状态机（逐字段对齐 REA: Celeste.ResortLantern）=====
    //   .ctor  : Wiggler.Create(this, freq=2.5, amp=1.2, cb, false, false) + StartZero=true
    //            VertexLight(White, 0.95, 32, 64) + BloomPoint(0.8, 8)（lvl_0x-a 非 Dark 房间 →
    //            Lighting.Alpha = area_3 DarknessAlpha 0.15：整屏 15% 压暗，灯笼用 32/64 半径挖亮；
    //            BloomPoint 的柔光由 DOM .lantern-glow 承载，见 shop.css / renderLight）
    //   Update : collideTimer-=dt; alphaTimer+=dt; alpha=0.95+Sin(alphaTimer*1.0)*0.05（同写 light/bloom.Alpha）
    //            Wiggler: sineAdd=2π*1.2, inc=1/2.5, value=Cos(sineCounter)*Counter; Rotation=value*mult*30°
    //   OnPlayer: collideTimer<=0 && player.Speed!=Zero → collideTimer=0.5, mult=Choose(±1), wiggler.Start()
    //   摆动作用在灯体（holder 挂架固定），transform-origin 取挂点 → 灯罩绕自身倾摆，与原版一致
    var LANTERN_STATE = [];
    document.querySelectorAll('.resort-lantern').forEach(function (el, i) {
        var ent = HALL_ENTITIES.lanterns[i] || { x: 128, y: 48 };
        LANTERN_STATE.push({
            el: el,
            body: el.querySelector('.lantern-body'),
            glow: el.querySelector('.lantern-glow'),
            wx: ent.x,                     // 灯笼碰撞盒中心（世界 X = 房间原生 X）
            wy: ent.y - ROOM_FLOOR_Y,      // 世界 Y（脚底 y=0 = 地板 152）→ 48-152 = -104
            collideTimer: 0,
            curAlpha: 1,                   // IL: VertexLight/BloomPoint.Alpha = 0.95+Sin(t)*0.05（供光照 RT 使用）
            alphaTimer: i * 1.3,           // 两盏错相位，避免同步呼吸
            wig: { inc: 1 / 2.5, add: Math.PI * 2 * 1.2, sine: Math.PI / 2, counter: 0, value: 0, mult: 1, active: false }
        });
    });
    // IL: OnPlayer —— 玩家带速度撞进灯笼 8×8 碰撞盒：collideTimer 未冷却才触发，一次摆动持续约 2.5s
    function lanternBump(L) {
        if (L.collideTimer > 0) { L.collideTimer = 0.5; return; }   // IL: else 分支也重置 collideTimer=0.5
        L.collideTimer = 0.5;
        L.wig.mult = Math.random() < 0.5 ? -1 : 1;                   // IL: mult = Calc.Random.Choose(1, -1)
        L.wig.counter = 1;                                           // IL: Wiggler.Start（StartZero → value 从 0 起）
        L.wig.sine = Math.PI / 2;
        L.wig.value = 0;
        L.wig.active = true;
        if (L.el) L.el.classList.add('wiggling');
    }
    // 每帧推进：呼吸 alpha → glow 明暗；Wiggler → 灯体旋转角（dt 走引擎时间，冻结时随之暂停）
    function lanternStep(L, dt) {
        if (L.collideTimer > 0) L.collideTimer = Math.max(0, L.collideTimer - dt);
        L.alphaTimer += dt;
        var alpha = 0.95 + Math.sin(L.alphaTimer * 1.0) * 0.05;       // IL: 0.95 + Sin(t)*0.05 → [0.90,1.00]
        L.curAlpha = alpha;
        // DOM 柔光跟随呼吸；SetSpotlight 时 nonSpotlightAlphaMultiplier 归 0 → 同步压灭
        if (L.glow) L.glow.style.opacity = (alpha * LIGHT.nsMul).toFixed(3);
        var w = L.wig;
        if (w.active) {
            w.sine += w.add * dt;
            w.counter -= w.inc * dt;
            if (w.counter <= 0) {
                w.counter = 0; w.active = false; w.value = 0;
                if (L.el) L.el.classList.remove('wiggling');
            } else {
                w.value = Math.cos(w.sine) * w.counter;               // IL: value = Cos(sineCounter)*Counter
            }
        }
        if (L.body) L.body.style.transform = 'rotate(' + (w.value * w.mult * 30).toFixed(2) + 'deg)';
    }
    // 保留点击互动：无音源/够不到时也能手动触发同一套 Wiggler（碰撞触发见主循环）
    LANTERN_STATE.forEach(function (L) {
        L.el.addEventListener('click', function (e) { e.stopPropagation(); lanternBump(L); });
    });
    // ===== 光照 / Bloom：对齐 Celeste.LightingRenderer + BloomRenderer =====
    // REA：chapter 3 的 area_3 → DarknessAlpha=0.15、BloomBase=0、BloomStrength=1（AreaData.cs L916-918）；
    //      GameplayBuffers.Light = 320×180，LightingRenderer.BaseColor = Black、Alpha 默认 0.1 由 LevelLoader
    //      L312 改为 areaData.DarknessAlpha；光源 additive 写入 Light RT，Render 时用 InvertDither +
    //      DestinationTransparencySubtract 把未被照亮的像素压暗 Lighting.Alpha。
    // 这里用等价近似：整屏铺黑 alpha=Lighting.Alpha，再 destination-out 在灯位按 Start/End 半径线性挖亮；
    // bloom 用 BloomPoint 半径 + util/bloomgradient，以 mix-blend-mode:screen 叠加（BlurredScreenToMask→AdditiveMaskToScreen）。
    var hallLight = document.getElementById('hallLight');
    var hallBloom = document.getElementById('hallBloom');
    var lightCtx = hallLight ? hallLight.getContext('2d') : null;
    var bloomCtx = hallBloom ? hallBloom.getContext('2d') : null;
    var LIGHT = {
        enabled: !!(lightCtx && bloomCtx),
        baseAlpha: 0.15,          // area_3 DarknessAlpha
        alpha: 0.15,              // Level.Lighting.Alpha
        bloomStrength: 1,
        bloom: true,              // BloomRenderer（低端/减动效关闭）
        rtScale: 1,               // 光照 RT 分辨率系数（0.5 → 160×92）
        nsMul: 1,                 // nonSpotlightAlphaMultiplier：SetSpotlight 时 2/s → 0
        inSpot: false,
        spot: null,               // { x, y, alpha }：Oshiro VertexLight(White, 1, 32, 64)
        degraded: false,
        perfFrames: 0, perfTime: 0
    };
    (function initLightQuality() {
        var mobile = /Mobi|Android|iPhone|iPad|iPod/i.test(navigator.userAgent) || window.innerWidth < 820;
        var cores = navigator.hardwareConcurrency || 4;
        var reduced = !!(window.matchMedia && window.matchMedia('(prefers-reduced-motion: reduce)').matches);
        LIGHT.rtScale = (mobile || cores <= 4) ? 0.5 : 1;
        LIGHT.bloom = !reduced && cores > 2;
    })();
    var bloomImg = null;
    (function loadBloomGradient() {
        var im = new Image();
        im.onload = function () { bloomImg = im; };
        im.onerror = function () { bloomImg = null; };
        im.src = 'Atlases/Gameplay/util/bloomgradient.png';
    })();
    // 光照画布与房间同尺寸（CSS 由 roomGeo 决定），内部 RT 按 rtScale 降分辨率
    function layoutLight() {
        if (!LIGHT.enabled) return;
        recalcRoomGeo();
        var w = Math.max(2, Math.round(HALL_W * LIGHT.rtScale));
        var h = Math.max(2, Math.round(HALL_H * LIGHT.rtScale));
        [[hallLight, lightCtx], [hallBloom, bloomCtx]].forEach(function (pair) {
            var c = pair[0], x = pair[1];
            if (!c || !x) return;
            c.style.left = roomGeo.ox + 'px';
            c.style.top = roomGeo.oy + 'px';
            c.style.width = (HALL_W * roomGeo.s) + 'px';
            c.style.height = (HALL_H * roomGeo.s) + 'px';
            if (c.width !== w || c.height !== h) { c.width = w; c.height = h; }
            x.imageSmoothingEnabled = true;
        });
    }
    // 线性衰减：0..StartRadius 全亮，StartRadius..EndRadius 线性到 0（LightingRenderer.SetGradient）
    function lightCarve(c, x, y, alpha, startR, endR) {
        if (alpha <= 0 || endR <= 0) return;
        var g = c.createRadialGradient(x, y, 0, x, y, endR);
        g.addColorStop(0, 'rgba(0,0,0,1)');
        g.addColorStop(Math.min(1, startR / endR), 'rgba(0,0,0,1)');
        g.addColorStop(1, 'rgba(0,0,0,0)');
        c.globalAlpha = Math.min(1, alpha);
        c.fillStyle = g;
        c.beginPath();
        c.arc(x, y, endR, 0, Math.PI * 2);
        c.fill();
    }
    // BloomPoint：bloomgradient 以 Radius*2 为直径（BloomRenderer.Apply 的 num = 1/gradient.Width）
    function bloomPoint(c, x, y, alpha, radius) {
        if (!bloomImg || alpha <= 0 || radius <= 0) return;
        var d = radius * 2;
        c.globalAlpha = Math.max(0, Math.min(1, alpha)) * LIGHT.bloomStrength;
        c.drawImage(bloomImg, x - radius, y - radius, d, d);
    }
    function lightStep(dt) {
        if (!LIGHT.enabled) return;
        // nonSpotlightAlphaMultiplier：SetSpotlight 时 2/s 归 0，Unset 时 2/s 回 1（LightingRenderer.Update）
        if (dt > 0) {
            var target = LIGHT.inSpot ? 0 : 1;
            if (LIGHT.nsMul < target) LIGHT.nsMul = Math.min(target, LIGHT.nsMul + dt * 2);
            else LIGHT.nsMul = Math.max(target, LIGHT.nsMul - dt * 2);
            // 自适应降级：连续 90 帧平均 >22ms → 光照 RT 减半 + 关 bloom（只降一次）
            if (!LIGHT.degraded) {
                LIGHT.perfFrames++;
                LIGHT.perfTime += dt;
                if (LIGHT.perfFrames >= 90) {
                    if (LIGHT.perfTime / LIGHT.perfFrames > 0.022) {
                        LIGHT.rtScale = 0.5;
                        LIGHT.bloom = false;
                        LIGHT.degraded = true;
                        layoutLight();
                    }
                    LIGHT.perfFrames = 0; LIGHT.perfTime = 0;
                }
            }
        }
        renderLight();
    }
    function renderLight() {
        if (!LIGHT.enabled) return;
        var a = Math.min(1, Math.max(0, LIGHT.alpha + (ambientA || 0)));   // IL: Lighting.Alpha += 0.5，4/s 衰减
        lightCtx.setTransform(LIGHT.rtScale, 0, 0, LIGHT.rtScale, 0, 0);
        lightCtx.globalCompositeOperation = 'source-over';
        lightCtx.globalAlpha = 1;
        lightCtx.clearRect(0, 0, HALL_W, HALL_H);
        if (a > 0.002) {
            lightCtx.fillStyle = 'rgba(0,0,0,' + a.toFixed(4) + ')';
            lightCtx.fillRect(0, 0, HALL_W, HALL_H);
        }
        lightCtx.globalCompositeOperation = 'destination-out';
        // resortLantern：VertexLight(White, 0.95+Sin(t)*0.05, 32, 64)
        for (var i = 0; i < LANTERN_STATE.length; i++) {
            var L = LANTERN_STATE[i];
            var la = (L.curAlpha == null ? 1 : L.curAlpha) * LIGHT.nsMul;
            lightCarve(lightCtx, L.wx, ROOM_FLOOR_Y + L.wy, la, 32, 64);
        }
        // Oshiro 聚光：VertexLight((0,-8), White, 1, 32, 64)
        if (LIGHT.spot) lightCarve(lightCtx, LIGHT.spot.x, LIGHT.spot.y, SPOT.alpha, 32, 64);
        lightCtx.globalCompositeOperation = 'source-over';
        lightCtx.globalAlpha = 1;

        if (!bloomCtx) return;
        bloomCtx.setTransform(LIGHT.rtScale, 0, 0, LIGHT.rtScale, 0, 0);
        bloomCtx.globalCompositeOperation = 'source-over';
        bloomCtx.globalAlpha = 1;
        bloomCtx.clearRect(0, 0, HALL_W, HALL_H);
        // 灯笼的 BloomPoint(0.8, 8) 不再直贴 bloomgradient：16px 直径下贴图核心完全不透明，
        // 放大后就是硬边白球（真机逐层对照已确认）；灯笼柔光改由 .lantern-glow 的 DOM 渐变承担。
        if (LIGHT.bloom && bloomImg && LIGHT.spot) {
            // IL: BloomPoint((0,-8), 1, 16)；UnsetSpotlight 后 bloom 1→0，但 light.Alpha 保持 1
            bloomPoint(bloomCtx, LIGHT.spot.x, LIGHT.spot.y, SPOT.bloomAlpha, 16);
        }
        bloomCtx.globalAlpha = 1;
    }
    layoutLight();   // 主循环可能在阵容资源之前启动，先把光照画布铺到房间矩形上
    function layoutHall() {
        recalcRoomGeo();
        hallCanvas.style.width = (HALL_W * roomGeo.s) + 'px';
        hallCanvas.style.height = (HALL_H * roomGeo.s) + 'px';
        hallCanvas.style.left = roomGeo.ox + 'px';
        hallCanvas.style.top = roomGeo.oy + 'px';
        layoutOshiroSize();
        layoutLanterns();
        layoutLight();
    }
    // ===== Oshiro 精灵：96×96 帧，origin (0.5, 0.667)，前台站位 (184,152) =====
    var osAtDesk = false;
    function layoutOshiroSize() {
        var s = roomGeo.s;
        pixelOshiro.style.width = (96 * s) + 'px';
        pixelOshiro.style.height = (96 * s) + 'px';
    }
    function osShowAtDesk() {
        layoutOshiroSize();
        var p = nXY(184, ROOM_FLOOR_Y);
        pixelOshiro.style.display = 'block';
        pixelOshiro.style.left = (p.x - 48 * roomGeo.s) + 'px';
        pixelOshiro.style.top = (p.y - 64 * roomGeo.s + osYOff * roomGeo.s) + 'px';
        osAtDesk = true;
    }
    // 初始位置：前台（仅开场演出/召唤后显示）
    window.addEventListener('resize', function () {
        layoutHall();
        layoutDots();
        if (osAtDesk) osShowAtDesk();
    });

    // ===== 悬停提示按钮：跟随房间 cover 定位 =====
    // anchor = 新大厅（320×184 原生空间）里的位置；每层 size=画布边长(原生px)，
    // ox/oy = 该图锚点在画布中的比例（idle 黑点中心、resort 挂环中心）
    var IDLE_ANCHOR = { ox:63.5/128, oy:91.5/128 };
    var DOT_ZOOM = 0.6;   // 图标整体缩放（0.6 = 在原尺寸上缩小 40%）
    var DOTS_CFG = {
        dotMid: { anchor:{ x:170, y:132 }, layers:[      // 前台桌面服务铃 (desk x164..196, y136..152)
            { cls:'dot-idle',  size:36*DOT_ZOOM, ox:IDLE_ANCHOR.ox, oy:IDLE_ANCHOR.oy },
            { cls:'dot-hover', size:56*DOT_ZOOM, ox:0.5, oy:260/320 }   // resort.png 320×320，56 房间像素 = 1.56× idle 指针
        ]},
        dotRight: { anchor:{ x:244, y:132 }, layers:[    // 留言簿 guestbook (244,144)，顶边 136
            { cls:'dot-idle',  size:36*DOT_ZOOM, ox:IDLE_ANCHOR.ox, oy:IDLE_ANCHOR.oy },
            { cls:'dot-hover', size:36*DOT_ZOOM, ox:IDLE_ANCHOR.ox, oy:IDLE_ANCHOR.oy }
        ]}
    };
    function layoutDots() {
        recalcRoomGeo();
        var s = 8 * roomGeo.scale;   // 320×184 原生像素 → 屏幕像素
        Object.keys(DOTS_CFG).forEach(function(id) {
            var cfg = DOTS_CFG[id], el = document.getElementById(id);
            var a = nToXY(cfg.anchor.x / HALL_W, cfg.anchor.y / HALL_H);
            var boxes = cfg.layers.map(function(L) {
                var w = L.size * s;
                return { L:L, w:w, l:a.x - w * L.ox, t:a.y - w * L.oy };
            });
            var minL = Math.min.apply(null, boxes.map(function(b){return b.l;}));
            var minT = Math.min.apply(null, boxes.map(function(b){return b.t;}));
            var maxR = Math.max.apply(null, boxes.map(function(b){return b.l + b.w;}));
            var maxB = Math.max.apply(null, boxes.map(function(b){return b.t + b.w;}));
            boxes.forEach(function(bx) {
                var im = el.querySelector('.' + bx.L.cls);
                im.style.left = (bx.l - minL) + 'px';   // 相对按钮盒子
                im.style.top = (bx.t - minT) + 'px';
                im.style.width = bx.w + 'px';
                im.style.height = bx.w + 'px';
            });
            el.style.left = minL + 'px';
            el.style.top = minT + 'px';
            el.style.width = (maxR - minL) + 'px';
            el.style.height = (maxB - minT) + 'px';
        });
    }
    layoutDots();
    window.addEventListener('resize', layoutDots);
    document.getElementById('dotMid').addEventListener('click', summonOshiro);
    document.getElementById('dotRight').addEventListener('click', playOpeningMemo);

    // ===== 房间内二维游走：随机选点（必须在轮廓内）+ 避开弹框 =====
    function osCurXY() {
        return {
            x: parseFloat(pixelOshiro.style.left || '40'),
            y: parseFloat(pixelOshiro.style.top || '60')
        };
    }
    // 地面线：lvl_0x-a 地板表面 y=152（帧原点 0.667 → 顶边 = 地面 - 64×s）
    function osGroundY() {
        recalcRoomGeo();
        var floorScreen = nXY(0, ROOM_FLOOR_Y).y;
        return Math.max(0, floorScreen - 64 * roomGeo.s);
    }
    function osBlockedAt(tx, ty) {
        var zones = [];
        var dlg = document.getElementById('gameDialog');
        if (dlg && dlg.classList.contains('show')) zones.push(dlg.getBoundingClientRect());
        var chat = document.getElementById('oshiroChatDialog');
        if (chat && chat.classList.contains('show')) zones.push(chat.getBoundingClientRect());
        var w = pixelOshiro.offsetWidth || 512, h = pixelOshiro.offsetHeight || 512;
        for (var i = 0; i < zones.length; i++) {
            var r = zones[i], m = 16;
            if (!r || (r.width === 0 && r.height === 0)) continue;
            if (tx < r.right + m && tx + w > r.left - m && ty < r.bottom + m && ty + h > r.top - m) return true;
        }
        return false;
    }
    function osPickTarget() {
        var poly = roomScreenPoly();
        var w = pixelOshiro.offsetWidth || 512, h = pixelOshiro.offsetHeight || 512;
        var minX = Infinity, minY = Infinity, maxX = -Infinity, maxY = -Infinity;
        poly.forEach(function (p) {
            minX = Math.min(minX, p.x); minY = Math.min(minY, p.y);
            maxX = Math.max(maxX, p.x); maxY = Math.max(maxY, p.y);
        });
        for (var t = 0; t < 80; t++) {
            var cx = minX + Math.random() * (maxX - minX);
            var cy = minY + Math.random() * (maxY - minY);
            if (!boxInRoom(cx, cy, w, h, poly)) continue;
            if (!osBlockedAt(cx, cy)) return { x: cx, y: cy };
        }
        // 兜底：房间中部已知安全点
        var p = nToXY(0.50, 0.55);
        return { x: p.x - w / 2, y: p.y - h / 2 };
    }
    function osWander() {
        if (osMode === 'sit' || osMode === 'greet' || osMode === 'trip') {
            osWanderTimer = setTimeout(osWander, 3000);
            return;
        }
        var cur = osCurXY();
        var tgt = osPickTarget();
        var dist = Math.sqrt((tgt.x - cur.x) * (tgt.x - cur.x) + (tgt.y - cur.y) * (tgt.y - cur.y));
        var dur = Math.max(1500, Math.min(8000, dist * (12 + Math.random() * 5)));

        osSetSrc(OS_SRC.move);
        pixelOshiro.style.transform = tgt.x < cur.x ? 'scaleX(-1)' : '';
        pixelOshiro.style.transition = 'left ' + dur + 'ms linear, top ' + dur + 'ms linear';
        pixelOshiro.style.left = tgt.x + 'px';
        pixelOshiro.style.top = tgt.y + 'px';

        osWanderTimer = setTimeout(function() {
            pixelOshiro.style.transform = '';
            if (osMode === 'sit') return;
            var roll = Math.random();
            if (roll < 0.06) {
                osGotoGroundThen(osTrip);
            } else if (roll < 0.22) {
                osGotoGroundThen(osSweep);
            } else if (roll < 0.32) {
                osGotoGroundThen(osRest);
            } else if (roll < 0.42) {
                osGotoGroundThen(osGreet);
            } else if (roll < 0.50) {
                osGotoGroundThen(osSideLook);
            } else {
                osWander();
            }
        }, dur + 200);
    }
    // 静止动作（绊倒/扫地/歇息）必须贴地：在半空就先走到地面再做
    function osGotoGroundThen(fn) {
        var cur = osCurXY();
        var gy = osGroundY();
        if (Math.abs(cur.y - gy) < 30) { fn(); return; }
        var dur = Math.max(600, Math.abs(gy - cur.y) * 8);
        osSetSrc(OS_SRC.move);
        pixelOshiro.style.transition = 'top ' + dur + 'ms linear';
        pixelOshiro.style.top = gy + 'px';
        osWanderTimer = setTimeout(fn, dur + 120);
    }

    function osSweep() {
        osSetSrc(OS_SRC.sweeping);
        setTimeout(function() {
            osSetSrc(OS_SRC.putBroomAway);
            setTimeout(osWander, 1500);
        }, 3200);
    }

    function osRest() {
        osSetSrc(OS_SRC.idle);
        setTimeout(osWander, 2500 + Math.random() * 2000);
    }

    // 新行为：招呼客人（side 素材，侧身挥手）
    function osGreet() {
        osSetSrc(OS_SRC.side);
        var greetLines = ['欢迎光临！今天想喝点什么？', '您来啦，快请进～', '今天天气不错呢，适合住一晚。'];
        if (Math.random() < 0.4) {
            showOshiroDialog(greetLines[Math.floor(Math.random() * greetLines.length)], '可爱');
        }
        setTimeout(function() {
            osSetSrc(OS_SRC.idle);
            setTimeout(osWander, 1200 + Math.random() * 1000);
        }, 2800);
    }

    // 新行为：侧身张望（side 素材，四处看看）
    function osSideLook() {
        osSetSrc(OS_SRC.side);
        setTimeout(function() {
            osSetSrc(OS_SRC.idle);
            setTimeout(function() {
                osSetSrc(OS_SRC.side);
                setTimeout(osWander, 1800 + Math.random() * 1200);
            }, 1500);
        }, 1500);
    }

    function osSitScared() {
        osMode = 'sit';
        pixelOshiro.style.transition = 'top 400ms ease';
        pixelOshiro.style.top = osGroundY() + 'px';
        osSetSrc(OS_SRC.idle_ground);
        setTimeout(function() {
            if (osMode === 'sit') {
                osMode = '';
                osSetSrc(OS_SRC.recover);
                setTimeout(osWander, 1500);
            }
        }, 9000);
    }

    // ===== 绊倒：fall.gif 上岗（走路途中小概率触发） =====
    function osTrip() {
        osMode = 'trip';
        osSetSrc(OS_SRC.fall);
        setTimeout(function() {
            osSetSrc(OS_SRC.idle_ground);
            var lines = ['呀…！失礼了失礼了……', '地、地板怎么突然……', '唔……被您看到丢脸的一面了。'];
            showOshiroDialog(lines[Math.floor(Math.random() * lines.length)], '惊讶');
            setTimeout(function() {
                osSetSrc(OS_SRC.recover);
                setTimeout(function() { osMode = ''; osWander(); }, 1600);
            }, 4200);
        }, 1300);
    }

    // ===== 成交庆祝：侧身得意姿态 =====
    function osCelebrate() {
        osMode = 'greet';
        osSetSrc(OS_SRC.side);
        setTimeout(function() { if (osMode === 'greet') osMode = ''; }, 3000);
    }

    // 召唤 Oshiro：由前台服务铃按钮触发（首次点击播放 CS03 登场，之后只问候）
    var osSummoned = false;
    function summonOshiro() {
        if (introActive) return;
        if (!osSummoned) {
            playOshiroIntro();
            return;
        }
        osSetSrc(OS_SRC.side);
        showOshiroDialog('我就在这里呀～需要帮忙的话，随时招呼一声。', '可爱');
    }

    // ===== CS03_OshiroLobby 开场复刻（REA：Locked→Shake→Lighting/VertexLight→ZoomTo((170,126),2,0.5)→
    //       Shake→Sprite.Visible + Play("appear")→sparks→1.4s→UnsetSpotlight→ZoomBack→Textbox） =====
    var sceneZoom = document.getElementById('sceneZoom');
    var introFx = document.getElementById('introFx');
    var introSkip = document.getElementById('introSkip');
    var fxctx = introFx.getContext('2d');
    var introActive = false;
    var introRun = 0;
    var madeline = null;                 // 由主循环的 CelesteCharacter.create 赋值（cutWalkTo / playOshiroIntro 共用同一实例）
    var fxParts = [], fxRunning = false;
    var introLock = false;               // IL: player.StateMachine.Locked = true
    var introWalk = null;                // IL: DummyWalkTo 的目标（64 px/s）
    var osYOff = 0;                      // IL: oshiro.Y -= 16 / Approach(Y, from, 40*dt)
    var SPOT = { lift: 0, alpha: 0, bloomAlpha: 0 };  // IL: light.Position 从 target-UnitY*48 滑到 target；alpha/bloomAlpha 进光照 RT
    var ambientA = 0;                    // IL: Lighting.Alpha += 0.5，再以 4/s 衰减
    var sparkAcc = 0, sparksOn = false;  // IL: createSparks && OnInterval(0.025)
    var cam = { k:1, fx:0, fy:0, sx:0, sy:0 };
    function resizeFx() {
        introFx.width = window.innerWidth;
        introFx.height = window.innerHeight;
        if (fxctx) fxctx.imageSmoothingEnabled = false;
    }
    window.addEventListener('resize', resizeFx);
    resizeFx();
    function applyCam() {
        var cx = window.innerWidth / 2, cy = window.innerHeight / 2;
        sceneZoom.style.transformOrigin = cam.fx + 'px ' + cam.fy + 'px';
        sceneZoom.style.transform = 'translate(' + (cx - cam.fx + cam.sx) + 'px,' +
            (cy - cam.fy + cam.sy) + 'px) scale(' + cam.k + ')';
    }
    function resetCam() {
        cam.k = 1; cam.sx = 0; cam.sy = 0;
        cam.fx = window.innerWidth / 2; cam.fy = window.innerHeight / 2;
        applyCam();
    }
    resetCam();
    function introShake(amount) {
        var t0 = performance.now(), dur = 300;
        (function tick(now) {
            var t = Math.min(1, (now - t0) / dur);
            if (t >= 1) { cam.sx = 0; cam.sy = 0; applyCam(); return; }
            var amp = amount * (1 - t) * 7;
            cam.sx = (Math.random() * 2 - 1) * amp;
            cam.sy = (Math.random() * 2 - 1) * amp;
            applyCam();
            requestAnimationFrame(tick);
        })(t0);
    }
    function camTo(fx, fy, k, dur) {
        return new Promise(function (resolve) {
            var t0 = performance.now(), f0 = cam.fx, y0 = cam.fy, k0 = cam.k;
            (function tick(now) {
                var t = Math.min(1, (now - t0) / dur);
                var e = 0.5 - 0.5 * Math.cos(Math.PI * t);
                cam.fx = f0 + (fx - f0) * e;
                cam.fy = y0 + (fy - y0) * e;
                cam.k = k0 + (k - k0) * e;
                applyCam();
                if (t < 1) requestAnimationFrame(tick); else resolve();
            })(t0);
        });
    }
    // IL: VertexLight 局部坐标 (0,-8)，实体 Y 再上浮 16 → 世界 y = 脚底 - 24；
    // 入场时 light.Position 从 target - UnitY*48 滑到 target。
    function setSpot() {
        // 直接写进 320×184 光照 RT（不再每帧重建 CSS radial-gradient）
        LIGHT.spot = {
            x: 184,
            y: ROOM_FLOOR_Y + osYOff - 8 + SPOT.lift    // IL: VertexLight 局部 (0,-8)，实体上浮 16
        };
    }
    // IL: CS03.Update — createSparks && Level.OnInterval(0.025)：每 25ms 1 枚，
    // 位置 = 脚底 + (0,-12) + 独立 ±(4..12)，方向朝外；P_AppearSpark: life .4-.7, speed 30-60, accel (0,200)
    function emitSpark() {
        var foot = nXY(184, ROOM_FLOOR_Y);
        var offX = (4 + Math.random() * 8) * (Math.random() < 0.5 ? -1 : 1) * roomGeo.s;
        var offY = (4 + Math.random() * 8) * (Math.random() < 0.5 ? -1 : 1) * roomGeo.s;
        var cx = foot.x, cy = foot.y + (osYOff - 12) * roomGeo.s;
        var px = cx + offX, py = cy + offY;
        var ang = Math.atan2(py - cy, px - cx);
        var spd = (30 + Math.random() * 30) * roomGeo.s;
        fxParts.push({
            x: px, y: py,
            vx: Math.cos(ang) * spd, vy: Math.sin(ang) * spd,
            age: 0, ttl: 0.4 + Math.random() * 0.3,
            size0: 8 * roomGeo.s * (0.6 + Math.random() * 0.6)
        });
        if (!fxRunning) { fxRunning = true; requestAnimationFrame(fxLoop); }
    }
    function fxLoop(now) {
        if (!introActive) {
            fxRunning = false;
            fxctx.clearRect(0, 0, introFx.width, introFx.height);
            return;
        }
        fxctx.clearRect(0, 0, introFx.width, introFx.height);
        var dt = 1 / 60;
        // IL: Lighting.Alpha += 0.5，随后以 4/s 衰减（约 0.125s）——直接叠加到光照 RT 的 alpha 上（不再用暖色遮罩）
        if (ambientA > 0) ambientA = Math.max(0, ambientA - 4 * dt);
        if (sparksOn) {
            sparkAcc += dt;
            while (sparkAcc >= 0.025) { sparkAcc -= 0.025; emitSpark(); }
        }
        for (var i = fxParts.length - 1; i >= 0; i--) {
            var p = fxParts[i];
            p.age += dt;
            if (p.age >= p.ttl) { fxParts.splice(i, 1); continue; }
            p.x += p.vx * dt; p.y += p.vy * dt; p.vy += 200 * roomGeo.s * dt;
            var size = p.size0 * (1 - p.age / p.ttl);
            if (size < 1) size = 1;
            fxctx.fillStyle = 'rgba(255,252,238,' + (1 - p.age / p.ttl).toFixed(3) + ')';
            fxctx.fillRect(p.x - size / 2, p.y - size / 2, size, size);
        }
        requestAnimationFrame(fxLoop);
    }
    function wait(ms) { return new Promise(function (r) { setTimeout(r, ms); }); }
    // IL: Player.DummyWalkTo —— 以 64 px/s 逼近目标；walkBackwards 时保持朝右倒退
    function cutWalkTo(target, backwards) {
        return new Promise(function (resolve) {
            if (Math.abs(madeline.x - target) < 0.5) { resolve(); return; }
            introWalk = { target: target, backwards: !!backwards, resolve: resolve };
        });
    }
    function easeCubeOut(t) { return 1 - Math.pow(1 - t, 3); }
    function easeCubeIn(t) { return t * t * t; }
    // IL: Tween.Create(Oneshot, CubeOut/CubeIn, 0.5s)：light.Alpha/bloom.Alpha 与
    // light.Position = Lerp(target-UnitY*48, target, t.Percent)
    function spotTween(a0, a1, lift0, lift1, dur, ease) {
        return new Promise(function (resolve) {
            var t0 = performance.now();
            (function tick(now) {
                var t = Math.min(1, (now - t0) / dur), e = ease(t);
                var closing = a1 < a0;
                // IL tween1：light.Alpha = bloom.Alpha = t.Percent；tween2：只让 bloom 1→0，light 保持 1
                SPOT.bloomAlpha = a0 + (a1 - a0) * e;
                SPOT.alpha = closing ? a0 : SPOT.bloomAlpha;
                SPOT.lift = lift0 + (lift1 - lift0) * e;
                // IL: SetSpotlight 时 Lighting.Alpha → 1；UnsetSpotlight 时回到 startLightAlpha（0.15）
                LIGHT.alpha = LIGHT.baseAlpha + (1 - LIGHT.baseAlpha) * (closing ? 1 - e : e);
                setSpot();
                if (t < 1) requestAnimationFrame(tick); else resolve();
            })(t0);
        });
    }
    // IL: while (oshiro.Y != from) oshiro.Y = Approach(Y, from, DeltaTime*40)
    function osReturnY() {
        return new Promise(function (resolve) {
            if (osYOff >= 0) { osYOff = 0; osShowAtDesk(); resolve(); return; }
            var last = performance.now();
            (function tick(now) {
                var dt = Math.min((now - last) / 1000, 0.05); last = now;
                osYOff = Math.min(0, osYOff + 40 * dt);
                osShowAtDesk();
                if (osYOff < 0) requestAnimationFrame(tick); else resolve();
            })(last);
        });
    }
    // IL: CS03 在 UnsetSpotlight 后是 Textbox.Say(..., ZoomOut)——
    // 对白期间镜头仍保持 2× 近景，玩家关闭文本框后才 ZoomBack。
    function holdZoomUntilDialogClosed() {
        var run = introRun, done = false;
        var dlg = document.getElementById('gameDialog');
        var obs = new MutationObserver(function () {
            if (!dlg.classList.contains('show')) back();
        });
        var timer = setTimeout(back, 12000);
        async function back() {
            if (done) return;
            done = true;
            obs.disconnect();
            clearTimeout(timer);
            if (introActive || run !== introRun) return;
            await wait(200);                                   // IL: ZoomOut → yield 0.2
            if (introActive || run !== introRun) return;
            document.body.classList.remove('intro');
            await camTo(window.innerWidth / 2, window.innerHeight / 2, 1, 500);  // IL: ZoomBack(0.5)
            if (introActive || run !== introRun) return;
            await wait(200);                                   // IL: yield 0.2
            if (!introActive && run === introRun) resetCam();
        }
        obs.observe(dlg, { attributes: true, attributeFilter: ['class'] });
    }
    function finishIntro(welcome) {
        introRun++;
        introActive = false;
        introSkip.style.display = 'none';
        // IL: OnEnd / skip —— 解除锁定，把提灯/上浮/火花/光照恢复到常态
        introLock = false;
        if (introWalk) { var w = introWalk; introWalk = null; w.resolve(); }
        osYOff = 0; SPOT.lift = 0; SPOT.bloomAlpha = 0; ambientA = 0;
        LIGHT.alpha = LIGHT.baseAlpha; LIGHT.inSpot = false;
        // IL: UnsetSpotlight 之后 VertexLight 仍留在 Oshiro 身上（light.Alpha=1），只解除聚光状态
        if (SPOT.alpha > 0) setSpot(); else LIGHT.spot = null;
        sparksOn = false; sparkAcc = 0;
        fxParts.length = 0;
        fxctx.clearRect(0, 0, introFx.width, introFx.height);
        osShowAtDesk();
        osSetSrc(OS_SRC.idle);
        osSummoned = true;
        if (welcome) {
            showOshiroDialog('欢迎光临！有什么能为您效劳的吗？', '可爱');
            holdZoomUntilDialogClosed();
        } else {
            document.body.classList.remove('intro');
            resetCam();
        }
    }
    function skipIntro() {
        if (!introActive) return;
        finishIntro(true);
    }
    introSkip.addEventListener('click', function (e) { e.stopPropagation(); skipIntro(); });
    document.addEventListener('keydown', function (e) { if (introActive && e.key === 'Escape') skipIntro(); });
    async function playOshiroIntro() {
        if (introActive || !madeline) return;   // 角色实例尚未加载完时不启动演出
        var id = ++introRun;
        introActive = true;
        document.body.classList.add('intro');
        introSkip.style.display = 'flex';
        document.getElementById('gameDialog').classList.remove('show');
        document.getElementById('oshiroChatDialog').classList.remove('show');
        pixelOshiro.style.display = 'none';
        osSummoned = false;
        osAtDesk = false;
        resetCam();
        osYOff = 0; SPOT.lift = 0; SPOT.alpha = 0; SPOT.bloomAlpha = 0; ambientA = 0;
        LIGHT.alpha = LIGHT.baseAlpha; LIGHT.spot = null; LIGHT.inSpot = false;
        sparksOn = false; sparkAcc = 0;
        introLock = true;                                // IL: State=11 + Locked=true
        setSpot();
        fxParts.length = 0;
        if (!fxRunning) { fxRunning = true; requestAnimationFrame(fxLoop); }

        // IL: yield 0.5 → player.DummyWalkTo(oshiro.X - 16) → Facing = Right
        await wait(500); if (id !== introRun) return;
        await Promise.race([cutWalkTo(184 - 16), wait(4000)]);
        if (id !== introRun) return;
        introWalk = null;
        madeline.facing = 1;

        // IL: sfx.Play(sequence_oshiro_intro) → yield 1.4（本地无该音源，见 docs 素材缺口）
        await wait(1400); if (id !== introRun) return;
        introShake(0.3);                                 // IL: level.Shake()
        ambientA = 0.5;                                  // IL: Lighting.Alpha += 0.5（4/s 衰减）

        // IL: oshiro.Y -= 16；light 从上方 48px 滑入，Alpha/Bloom 0→1（CubeOut 0.5s）
        // IL: NPC03_Oshiro_Lobby 构造函数 Sprite.Visible=false，此处只亮灯，立绘仍隐藏
        osYOff = -16;
        LIGHT.inSpot = true;                             // IL: SetSpotlight → 其它灯 2/s 淡出
        await spotTween(0, 1, -48, 0, 500, easeCubeOut);
        if (id !== introRun) return;
        await wait(200); if (id !== introRun) return;    // IL: yield 0.2

        // IL: ZoomTo((170,126), 2, 0.5)（SineInOut）
        await camTo(nXY(170, 126).x, nXY(170, 126).y, 2, 500);
        if (id !== introRun) return;
        await wait(600); if (id !== introRun) return;    // IL: yield 0.6
        introShake(0.3);                                 // IL: level.Shake()

        // IL: Sprite.Visible = true; Play("appear")（0-30 帧，约 2.48s）
        osShowAtDesk();
        osSetSrc(OS_SRC.appear);
        // IL: player.DummyWalkToExact(X - 12, walkBackwards)
        await Promise.race([cutWalkTo(madeline.x - 12, true), wait(1000)]);
        if (id !== introRun) return;
        introWalk = null;
        madeline.facing = 1;

        await wait(600); if (id !== introRun) return;    // IL: yield 0.6（shaking）
        sparksOn = true; sparkAcc = 0;                   // IL: createSparks = true
        await wait(400); if (id !== introRun) return;    // IL: yield 0.4
        sparksOn = false;                                // IL: createSparks = false
        await wait(200); if (id !== introRun) return;    // IL: yield 0.2
        introShake(0.3);                                 // IL: level.Shake() + Rumble
        await wait(1400); if (id !== introRun) return;   // IL: yield 1.4

        // IL: UnsetSpotlight → bloom 1→0（CubeIn 0.5s），Y 以 40/s 归位
        LIGHT.inSpot = false;                            // IL: UnsetSpotlight → 其它灯 2/s 恢复
        await Promise.all([spotTween(1, 0, 0, 0, 500, easeCubeIn), osReturnY()]);
        if (id !== introRun) return;
        finishIntro(true);
    }
    function startShopScene() {
        layoutHall();
        pixelOshiro.style.display = 'none';
        osAtDesk = false;
        osSummoned = false;
        osSetSrc(OS_SRC.idle);
    }
    startLanternAnim();
    loadHallAssets().then(function () { composeHall(); startShopScene(); });

    // ===== 点击 / 双击（参照 pixelMadeline） =====
    var osClickTimer = null;
    pixelOshiro.addEventListener('click', function() {
        if (osClickTimer) return;
        osClickTimer = setTimeout(function() {
            osClickTimer = null;
            osMode = 'greet';
            osSetSrc(OS_SRC.side);
            var greetings = ['嗯？有什么需要帮忙的吗？', '啊，你好你好！随便看看～', '旅馆随时为你敞开大门！', '需要一间能看到雪景的房吗？'];
            showOshiroDialog(greetings[Math.floor(Math.random() * greetings.length)], '可爱');
            setTimeout(function() {
                if (osMode === 'greet') osMode = '';
            }, 2500);
        }, 260);
    });
    pixelOshiro.addEventListener('dblclick', function() {
        if (osClickTimer) { clearTimeout(osClickTimer); osClickTimer = null; }
        toggleOshiroChat();
    });

    // ===== 聊天历史框（消息列表交 Vue v-for，滚动/输入仍为 vanilla） =====
    var oshiroChatDialog = document.getElementById('oshiroChatDialog');
    var oshiroChatMessages = document.getElementById('oshiroChatMessages');
    const ochMessages = Vue.ref([]);
    Vue.createApp({
        setup() { return { ochMessages }; }
    }).mount('#oshiroChatMessages');
    document.getElementById('ochCloseBtn').addEventListener('click', function() {
        oshiroChatDialog.classList.remove('show');
    });
    function toggleOshiroChat() {
        oshiroChatDialog.classList.toggle('show');
        if (oshiroChatDialog.classList.contains('show')) {
            oshiroChatMessages.scrollTop = oshiroChatMessages.scrollHeight;
            document.getElementById('ochInput').focus();
        }
    }
    function appendOchMsg(role, text) {
        ochMessages.value.push({ role: role, text: text });
        Vue.nextTick(function () { oshiroChatMessages.scrollTop = oshiroChatMessages.scrollHeight; });
    }
    document.getElementById('ochSendBtn').addEventListener('click', function() {
        sendChat();
    });
    document.getElementById('ochInput').addEventListener('keydown', function(e) {
        if (e.key === 'Enter') sendChat();
    });
    document.getElementById('ochInput').addEventListener('keydown', function(e) {
        if (e.key === 'Enter') document.getElementById('ochSendBtn').click();
    });

    // ===== 心之水晶：AI 命名兜底 =====
    var CRYSTAL_FALLBACK = {
        blue:   { color: 'blue',   title: '不知所谓的机器', desc: '山底的冰凉水声，替你把心事泡得很轻。' },
        red:    { color: 'red',    title: '不肯熄的心',     desc: '那些没说出口的火，烧着烧着就成了灯。' },
        yellow: { color: 'yellow', title: '甜得过分的心',   desc: '草莓攒出来的小太阳，专照阴天。' }
    };
    function fxSound(name, volume) {
        if (!window.__audioGestured) return;
        try {
            var a = new Audio('celeste-sounds/' + name);
            a.volume = volume == null ? 0.8 : volume;
            a.play().catch(function () {});
        } catch (e) {}
    }

    // 获取仪式音效：按心色选专属集（intro/loop/outro 三段式；黄心用 gold 目录）
    function heartSfxBase(color) {
        if (color === 'red') return 'crystalredheart/crystalheart_red_get_';
        if (color === 'yellow') return 'crystalgoldheart/crystalheart_gold_get_';
        return 'crystalblueheart/crystalheart_blue_get_';
    }

    // ================================================================
    // ===== 水晶之心：Madeline 漫游 + 冲刺收集 =====
    // IL 取证（REA / 本地 Celeste.dll + Content/Graphics/Sprites*.xml）：
    //   Celeste.HeartGem.Awake —— sprite.Play("spin")；Collider = Hitbox(16,16,-8,-8)；
    //                        ScaleWiggler = Wiggler(0.5s, 4Hz) → Scale = 1 + 0.25*Value；
    //                        moveWiggler = Wiggler(0.8s, 2Hz, StartZero)；
    //                        bloom(0.75,16) + light(Lerp(Aqua|Red|Gold, White, .5), 1, 32, 64)；
    //                        IsFake：ghost 心 Color = White*0.8，bloom/light.Alpha = 0
    //   HeartGem.Update   —— sprite.Position = UnitY*sin(timer*2)*2 + moveWiggleDir*(-8)*moveWiggle.Value；
    //                        未收集时每 0.1s 发 1 粒 shine 粒子
    //   HeartGem.OnPlayer —— collected / level.Frozen 短路；DashAttacking → Collect；
    //                        否则 bounce 音 + PointBounce + moveWiggler/ScaleWiggler.Start()
    //   HeartGem.OnLoop("spin") —— pulse 音 + ScaleWiggler.Start() + Displacement.AddBurst(0.35,8,48,0.25)
    //   HeartGem.CollectRoutine —— 白心闪现 → Freeze(0.2) → TimeRate=0.5 + 10×AbsorbOrb + Shake(0.3)
    //                        + Flash(White) + FormationBackdrop(Display=1, Alpha=1) + 心 Visible=false
    //                        → 2s 内 TimeRate→0（rate 0.25/s raw）→ TimeRate=1、level.Frozen=true
    //                        → Poem 1s CubeOut 淡入 → 按键 → Ease.CubeIn(1-t) 0.5s 淡出（rate 2）
    //                        → player.Depth=0 → EndCutscene（FormationBackdrop.Display=false）
    //   Level.Flash       —— flash → Approach(1, dt*10) 后 Approach(0, dt*3)（0.33s 内衰减）
    //   FormationBackdrop —— fade = Approach(Display?1:0, RawDeltaTime*3)；Render = Black*fade*Alpha*0.85
    //   Celeste.FakeHeart —— Collect：Freeze(0.05) + Shake(0.3) + SlashFx.Burst(Position, Angle(player.Speed))
    //                        + player.RefillDash()；**无**音效 / 无碎片 / 无白闪；respawnTimer = 3s
    //   <DoFakeRoutineWithBird> —— 诗文本淡出（CubeIn(1-p), p += RawDeltaTime/0.2）后
    //                        Poem.Heart.Play("break")（GUI heartgem3 frames 11-32 @0.07），
    //                        每帧 Shake += DeltaTime（驱动心抖动/放大），Animating=false → poem.RemoveSelf()
    //   Celeste.AbsorbOrb —— consumeDelay=0.7+rand*0.3、burstSpeed=80+rand*40、burstDir=rand*2π；
    //                        飞散(burst→0 @120/s) → SimpleCurve(控制点=中点+垂线*len*(0.05+rand*0.45))
    //                        → 汇聚 percent→1 (rate RawDeltaTime/duration, duration=0.3+rand*0.25)，
    //                        位置=curve.GetPoint(CubeIn(percent))，Color=White*(1-eased)
    //   Sprites.xml        —— 世界心 heartgem0-3 / heartGemGhost / heartGemWhite:
    //                        spin = frames "0*10,1-13" delay 0.1（24 帧 / 2.4s）
    //   SpritesGui.xml     —— GUI 心 heartgem0-3: spin = "0*10,1-10" @0.08（20 帧 / 1.6s）；
    //                        heartgem3 额外有 break = frames "11-32" @0.07
    //                        （图集实测：26/28/30/32 为 240x240 空帧、25/27/29/31 与 25 同图
    //                          → 本项目只播 11-25 并补 0.35s 淡出，避免空帧闪烁）
    // ================================================================
    (function () {
        var canvas = document.getElementById('gameStage');
        if (!canvas || !window.CelesteCharacter) return;
        var ctx = canvas.getContext('2d');
        function resize() {
            canvas.width = window.innerWidth; canvas.height = window.innerHeight;
            ctx.imageSmoothingEnabled = false;
        }
        window.addEventListener('resize', resize); resize();

        // ===== 世界坐标：1 单位 = 房间原生像素（320×184 空间），脚底 y=0 = 地板（lvl_0x-a y=152） =====
        var ROOM_W = 320;
        var FLOOR_NATIVE_Y = ROOM_FLOOR_Y;                      // 152
        var WALL_L = 1, WALL_R = ROOM_W - 1;                    // 底部开间左右边界
        var CEIL_Y = -(FLOOR_NATIVE_Y - 8);                     // 屋顶最低处 → 引擎 y 上限
        var BODY_H = 30;
        var BLOCKS = [
            { x1: -1e4, x2: WALL_L, y1: -1e4, y2: 0 },
            { x1: WALL_R, x2: 1e4,  y1: -1e4, y2: 0 }
        ];
        function groundAt() { return 0; }
        function overlapsY(b, y) { return y > b.y1 + 1 && y - BODY_H < b.y2; }
        function wallNearAt(x, y, dir) {
            var best = null;
            for (var i = 0; i < BLOCKS.length; i++) {
                var b = BLOCKS[i];
                if (!overlapsY(b, y)) continue;
                var fx = dir > 0 ? b.x1 : b.x2;
                var d = (fx - x) * dir;
                if (d >= -1 && d <= 6 && (best === null || Math.abs(fx - x) < Math.abs(best - x))) best = fx;
            }
            return best;
        }
        function wallCollidesAt(edgeX, y, dir) {
            var best = null;
            for (var i = 0; i < BLOCKS.length; i++) {
                var b = BLOCKS[i];
                if (!overlapsY(b, y)) continue;
                if (dir > 0) { if (edgeX > b.x1 && edgeX <= b.x2 && (best === null || b.x1 < best)) best = b.x1; }
                else         { if (edgeX < b.x2 && edgeX >= b.x1 && (best === null || b.x2 > best)) best = b.x2; }
            }
            return best;
        }
        // 世界 → 屏幕（与 body 背景 center/cover 对齐，复用 nToXY）
        function toScreen(p) { return nToXY(p.x / ROOM_W, (FLOOR_NATIVE_Y + p.y) / HALL_H); }
        function zoomNow() { return 8 * roomGeo.scale; }        // 每原生像素 → 屏幕像素

        // ===== 输入（聊天框/输入框聚焦时让位） =====
        var keys = {};
        var jumpEdge = false, dashEdge = false;
        function typingFocus() {
            var el = document.activeElement;
            return el && (el.tagName === 'INPUT' || el.tagName === 'TEXTAREA');
        }
        window.addEventListener('keydown', function (e) {
            if (typingFocus()) return;
            var k = e.key.toLowerCase();
            if (!keys[k]) { if (k === 'c') jumpEdge = true; if (k === 'x') dashEdge = true; }
            keys[k] = true;
            if (k === ' ' || k.indexOf('arrow') === 0) e.preventDefault();
        });
        window.addEventListener('keyup', function (e) { keys[e.key.toLowerCase()] = false; });
        window.addEventListener('blur', function () { keys = {}; jumpEdge = dashEdge = false; });
        window.addEventListener('blur', function () { keys = {}; });

        // ===== 素材加载 =====
        var HG_DIR = 'Atlases/Gameplay/collectables/heartGem';
        var COLOR_SUBDIR = { blue: '0', red: '1', yellow: '2' };   // IL: AreaMode 0=Aqua 1=Red 2=Gold
        // Sprites.xml spin: frames="0*10,1-13" delay=0.1
        var SPIN_SEQ = [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13];
        var SPIN_DELAY = 0.1;
        function pad2(i) { return String(i).padStart(2, '0'); }
        function loadImg(src) {
            return new Promise(function (res) {
                var im = new Image();
                im.onload = function () { res(im); };
                im.onerror = function () { res(null); };
                im.src = src;
            });
        }
        var heartFrames = { real: { blue: [], red: [], yellow: [] }, ghost: [] };
        var orbImg = null;
        Object.keys(COLOR_SUBDIR).forEach(function (c) {
            var dir = HG_DIR + '/' + COLOR_SUBDIR[c] + '/';
            for (var i = 0; i < 14; i++) (function (i, c) {
                heartFrames.real[c].push(null);
                loadImg(dir + pad2(i) + '.png').then(function (im) { heartFrames.real[c][i] = im; });
            })(i, c);
        });
        for (var gi = 0; gi < 14; gi++) (function (i) {
            heartFrames.ghost.push(null);
            loadImg(HG_DIR + '/ghost' + pad2(i) + '.png').then(function (im) { heartFrames.ghost[i] = im; });
        })(gi);
        loadImg(HG_DIR + '/orb.png').then(function (im) { orbImg = im; });

        // IL: CollectRoutine —— SpriteBank.Create("heartGemWhite")（20x20，spin 同 heartgem 序列）
        heartFrames.white = [];
        for (var wi = 0; wi < 14; wi++) (function (i) {
            heartFrames.white.push(null);
            loadImg(HG_DIR + '/white' + pad2(i) + '.png').then(function (im) { heartFrames.white[i] = im; });
        })(wi);

        // IL: SpritesGui.xml heartgem0-3：spin = "0*10,1-10" @0.08；heartgem3 另有 break = "11-32" @0.07
        var GUI_SPIN_SEQ = [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10];
        var GUI_FRAME_DELAY = 0.08;
        var GUI_BREAK_FROM = 11, GUI_BREAK_TO = 25, GUI_BREAK_DELAY = 0.07;
        // 取证：SpritesGui.xml 写的是 break = "11-32"，但 Gui 图集里 26/28/30/32 是空帧、
        //       25/27/29/31 与 25 完全同图（同一 md5）→ 直接播 11-32 会「碎裂图 / 空白」交替闪烁。
        //       故只播 11-25（15 帧 1.05s），再花 0.35s 把最后一片压扁淡出，总时长 1.4s ≈ 原版 21×0.07
        var GUI_BREAK_SEQ = (function () {
            var a = [];
            for (var i = GUI_BREAK_FROM; i <= GUI_BREAK_TO; i++) a.push(i);
            return a;
        })();
        var GUI_BREAK_HOLD = GUI_BREAK_SEQ.length * GUI_BREAK_DELAY;   // 1.05
        var GUI_BREAK_FADE = 0.35;
        var GUI_BREAK_TOTAL = GUI_BREAK_HOLD + GUI_BREAK_FADE;         // 1.4
        // IL: Poem —— GuiSpriteBank "heartgem"+mode：0/1/2 = spin00-10（240x240）；3 = FakeHeart0000-0032
        var GUI_HG = 'Atlases/Gui/collectables/heartgem';
        var GUI_HEART_FRAMES = { blue: [], red: [], yellow: [], fake: [] };
        Object.keys(COLOR_SUBDIR).forEach(function (c) {
            for (var i = 0; i < 11; i++) (function (c, i) {
                GUI_HEART_FRAMES[c].push(null);
                loadImg(GUI_HG + '/' + COLOR_SUBDIR[c] + '/spin' + pad2(i) + '.png')
                    .then(function (im) { GUI_HEART_FRAMES[c][i] = im; });
            })(c, i);
        });
        for (var fi = 0; fi < 33; fi++) (function (i) {
            GUI_HEART_FRAMES.fake.push(null);
            loadImg(GUI_HG + '/3/FakeHeart' + String(i).padStart(4, '0') + '.png')
                .then(function (im) { GUI_HEART_FRAMES.fake[i] = im; });
        })(fi);

        // IL: Poem.BeforeRender 的粒子贴图是 `OVR.Atlas["snow"]`。OVR 由 `Graphics/Atlases/Overworld`
        // 加载（见 Celeste.OVR.Load），不是 Gameplay/particles/snow.png。
        // Overworld/snow.png 是 256×256 的柔和白色光斑；Gameplay 版只有 8×8、可透明像素仅 3×2，
        // 用它绘制会被竖向压成 1px 细丝，几乎看不见 —— 这是上一版“没有粒子”的直接原因。
        var snowImg = null;
        // 素材兜底：Overworld 缺失 → Gameplay → 程序化软光斑（可替换钩子，不静默省略）
        loadImg('Atlases/Overworld/snow.png').then(function (im) {
            if (im) { snowImg = im; return; }
            loadImg('Atlases/Gameplay/particles/snow.png').then(function (fb) {
                snowImg = fb || makeSnowFallback();
            });
        });
        function makeSnowFallback() {
            var c = document.createElement('canvas'); c.width = 64; c.height = 64;
            var g2 = c.getContext('2d');
            var grd = g2.createRadialGradient(32, 32, 0, 32, 32, 32);
            grd.addColorStop(0, 'rgba(255,255,255,1)');
            grd.addColorStop(1, 'rgba(255,255,255,0)');
            g2.fillStyle = grd; g2.fillRect(0, 0, 64, 64);
            return c;
        }

        // ===== 灰尘兔（Celeste.DustGraphic）· 第三章轨道运动 =====
        // 取证（§22.6）：DustGraphic 全库 4 个宿主 —— credits 的 DustyRoutine + 第三章三种 spinner：
        //   DustStaticSpinner  不位移；
        //   DustTrackSpinner   沿 Start→End 往返（Percent 由 dt/MoveTimes 推进，SineInOut 缓动，端点停顿）；
        //   DustRotateSpinner  绕 center 匀速圆周（1.8s/圈，眼睛朝切线）。
        // 商店页按“排列组合”随机拼装：每次刷新抽取 3~8 只 + 每只一条闭环轨道
        // （row 直线行 / orbit 圆周 / track 往返 / static 原地），参数（半径、周期、方向、相位、速度档）全部重掷。
        var DUST = window.CelesteDustBunny;
        var dustScene = null;
        // 探针：把世界坐标（原生像素，脚底 y=0）映射回房间轮廓，保证轨道不出墙。
        // 四角各内缩 7px = 16×16 贴图的半尺寸，因此判定位本身已含贴图不越界。
        // 轮廓直接在 lvl_0x-a 空腔多边形上判：nToXY 是同一个仿射变换，两域等价，
        // 且不依赖 roomGeo 快照 → 窗口缩放后判定依然成立。
        function makeDustProbe() {
            var npoly = ROOM_POLY.map(function (p) { return { x: p[0] / HALL_W, y: p[1] / HALL_H }; });
            var hw = 7 / ROOM_W, hh = 7 / HALL_H;                // 贴图半宽 / 半高
            function inside(x, y) {
                if (x < WALL_L || x > WALL_R || y > 2 || y < CEIL_Y) return false;
                var nx = x / ROOM_W, ny = (FLOOR_NATIVE_Y + y) / HALL_H;
                return pointInPoly(nx - hw, ny - hh, npoly) &&
                       pointInPoly(nx + hw, ny - hh, npoly) &&
                       pointInPoly(nx - hw, ny + hh, npoly) &&
                       pointInPoly(nx + hw, ny + hh, npoly);
            }
            return { minX: WALL_L, maxX: WALL_R, floorY: 0, ceilY: CEIL_Y, inside: inside };
        }
        if (DUST) DUST.load();


        // IL: SlashFx —— effects/slash/00-03，Sprite.Add("play","",0.1,4帧)
        var slashFrames = [];
        for (var sfi = 0; sfi < 4; sfi++) (function (i) {
            slashFrames.push(null);
            loadImg('Atlases/Gameplay/effects/slash/' + pad2(i) + '.png')
                .then(function (im) { slashFrames[i] = im; });
        })(sfi);

        // 颜色乘法近似：source-in 保留原 alpha，把贴图整体染成目标色
        function tintCopy(img, cssColor) {
            if (!img) return null;
            if (img.__tint && img.__tint[cssColor]) return img.__tint[cssColor];
            var c = document.createElement('canvas');
            c.width = img.width; c.height = img.height;
            var g = c.getContext('2d');
            g.drawImage(img, 0, 0);
            g.globalCompositeOperation = 'source-in';
            g.fillStyle = cssColor;
            g.fillRect(0, 0, c.width, c.height);
            img.__tint = img.__tint || {};
            img.__tint[cssColor] = c;
            return c;
        }

        // ===== 水晶之心实体 =====
        var HEART_POS = { x: 160, y: -20 };                     // 房间中部，心中心在玩家脚底上方 20px
        var heart = {
            mode: 'none',          // 'real'（已写日记，三色）| 'fake'（未写日记，ghost 帧）| 'none'（已收集）
            color: 'blue', title: '', desc: '',
            timer: 0, frameT: 0, frameI: 0,
            shineT: 0,
            bounceSfxDelay: 0,                         // IL: bounceSfxDelay = 0.1
            scaleWig: newWiggler(0.5, 4, false),       // IL: ScaleWiggler = Wiggler(0.5s, 4Hz)
            moveWig: newWiggler(0.8, 2, true),         // IL: moveWiggler = Wiggler(0.8s, 2Hz) + StartZero
            moveDir: { x: 0, y: -1 }                   // IL: moveWiggleDir
        };
        function todayStr() { return new Date().toDateString(); }
        // 颜色与文案：由后端 /diary/heart-crystal（LLM 按近 10 篇日记投票 + 生成标题/描述）
        function initHeart() {
            var wrote = localStorage.getItem('diaryLastSaveDate') === todayStr();
            if (!wrote) { heart.mode = 'fake'; return; }
            heart.mode = 'real';
            var count = localStorage.getItem('diarySaveCount') || '0';
            try {
                var cache = JSON.parse(localStorage.getItem('heartCrystalDay') || 'null');
                if (cache && cache.date === todayStr() && cache.count === count && COLOR_SUBDIR[cache.color]) {
                    heart.color = cache.color; heart.title = cache.title; heart.desc = cache.desc;
                }
            } catch (e) {}
            api('/diary/heart-crystal', 'GET', null, 12000).then(function (res) {
                var d = res && res.success && res.data;
                if (d && COLOR_SUBDIR[d.color]) {
                    heart.color = d.color;
                    heart.title = d.title || CRYSTAL_FALLBACK[d.color].title;
                    heart.desc = d.desc || CRYSTAL_FALLBACK[d.color].desc;
                    try {
                        localStorage.setItem('heartCrystalDay', JSON.stringify({
                            date: todayStr(), count: count, color: heart.color, title: heart.title, desc: heart.desc
                        }));
                    } catch (e) {}
                } else if (!heart.title) {
                    heart.title = CRYSTAL_FALLBACK[heart.color].title;
                    heart.desc = CRYSTAL_FALLBACK[heart.color].desc;
                }
            }).catch(function () {
                if (!heart.title) {
                    heart.title = CRYSTAL_FALLBACK[heart.color].title;
                    heart.desc = CRYSTAL_FALLBACK[heart.color].desc;
                }
            });
        }

        // ================================================================
        // ===== Poem（IL: Celeste.Poem —— 80 粒子 + GUI 240px 巨大心 + 中心文字） =====
        // colors = ["8cc7fa","ff668a","fffc24","ffffff"]（mode 0/1/2 = 蓝/红/黄，3 = fake）
        // Update: Percent += DeltaTime/Duration*ParticleSpeed（Duration = 0.5+rand*0.5），>1 重掷
        // BeforeRender: e=SineIn(Percent)；Position = Heart.Position + Direction*(1-e)*1920；
        //               Scale = (1+e*2, 0.25*(0.25+(1-e)*0.75))；贴图 snow（8x8）；
        //               Rotation = Angle(-Direction)；Color*(1-e)；
        //               然后 Heart.Position += Range(-1,1)*16*Shake；Heart.Scale = 1 + Shake*0.1
        // 淡入 1s Ease.CubeOut / 淡出 Ease.CubeIn(1-t)，t += RawDeltaTime*2（0.5s）
        // ================================================================
        var POEM_COLORS = { blue: '#8cc7fa', red: '#ff668a', yellow: '#fffc24', fake: '#ffffff' };
        function sineIn(t) { return 1 - Math.cos(t * Math.PI / 2); }        // IL: Ease.SineIn
        function cubeIn(t) { return t * t * t; }                            // IL: Ease.CubeIn
        function cubeOut(t) { return 1 - cubeIn(1 - t); }                   // IL: Ease.CubeOut
        function hexA(hex, a) {
            var n = parseInt(hex.slice(1), 16);
            return 'rgba(' + ((n >> 16) & 255) + ',' + ((n >> 8) & 255) + ',' + (n & 255) + ',' + a + ')';
        }

        // IL: Poem.DrawPoem —— 文本两侧 poemside 64px 装饰
        var poemsideImg = null;
        loadImg('Atlases/Gui/poemside.png').then(function (im) { poemsideImg = im; });
        function poemsideFor(col) { return poemsideImg ? tintCopy(poemsideImg, col) : null; }

        var poem = null;
        var fxc = document.getElementById('hgFx');
        var fxctx = fxc ? fxc.getContext('2d') : null;
        var poemSharp = null, poemGlow = null;   // IL: poem RT / smoke RT（离屏）
        function resizeFx() {
            if (!fxc) return;
            fxc.width = window.innerWidth; fxc.height = window.innerHeight;
            fxctx.imageSmoothingEnabled = true;   // IL: GUI 层线性采样（240px 心）
        }
        if (fxc) { window.addEventListener('resize', resizeFx); resizeFx(); }

        function newPoemParticle() {
            var a = Math.random() * Math.PI * 2;
            return {
                dir: { x: Math.cos(a), y: Math.sin(a) },
                p: Math.random(),                                   // IL: Particle.Reset(NextFloat)
                dur: 0.5 + Math.random() * 0.5                      // IL: Duration = 0.5 + NextFloat()*0.5
            };
        }
        function openPoem(color, title, desc, flow) {
            var fake = color === 'fake';
            poem = {
                color: color, fake: fake, flow: flow || 'real',
                spinFrames: fake ? null : GUI_HEART_FRAMES[color],
                frameI: 0, frameT: 0, delay: GUI_FRAME_DELAY,
                anim: 'spin', animDone: false,
                tint: (fake || color === 'yellow') ? 1 : 0.6,    // IL: (AreaMode==CSide || IsFake) ? 1 : 0.6
                title: title || '', desc: desc || '',
                textAlpha: 1, particleSpeed: 1, shake: 0,        // IL: TextAlpha / ParticleSpeed / Shake
                breakT: 0, breakFade: 1,                         // 假心 break：帧计时 / 末段淡出
                particles: [],
                timer: 0,
                alpha: 0, t: 0, phase: 'in'
            };
            for (var i = 0; i < 80; i++) poem.particles.push(newPoemParticle());
        }
        // IL: Poem.Heart —— "heartgem"+mode，spin 为 Loop（0*10,1-10 @0.08）；fake 另有 break（11-32 @0.07）
        function poemHeartImg() {
            if (!poem) return null;
            if (poem.fake) {
                var idx = poem.anim === 'break' ? poem.frameI : GUI_SPIN_SEQ[poem.frameI];
                return GUI_HEART_FRAMES.fake[idx] || null;
            }
            return poem.spinFrames ? poem.spinFrames[GUI_SPIN_SEQ[poem.frameI]] : null;
        }
        function advancePoemHeart(rdt) {
            if (poem.anim === 'break') {                        // IL: Heart.Play("break")，FrameTimer 累加
                poem.breakT += rdt;
                var step = Math.floor(poem.breakT / GUI_BREAK_DELAY);
                if (step > GUI_BREAK_SEQ.length - 1) step = GUI_BREAK_SEQ.length - 1;
                poem.frameI = GUI_BREAK_SEQ[step];
                poem.breakFade = poem.breakT <= GUI_BREAK_HOLD ? 1
                    : Math.max(0, 1 - (poem.breakT - GUI_BREAK_HOLD) / GUI_BREAK_FADE);
                if (poem.breakT >= GUI_BREAK_TOTAL) poem.animDone = true;   // IL: !Heart.Animating
                return;
            }
            poem.frameT += rdt;
            while (poem.frameT >= poem.delay) {
                poem.frameT -= poem.delay;
                poem.frameI = (poem.frameI + 1) % GUI_SPIN_SEQ.length;
            }
        }
        function closePoem() {
            poem = null;
            if (poemEl) { poemEl.classList.remove('show'); poemEl.style.opacity = '0'; }
            if (poemTip) poemTip.style.visibility = '';
        }
        function updatePoem(rdt) {
            if (!poem) { if (poemEl) poemEl.style.opacity = '0'; return; }
            poem.timer += rdt;                                   // IL: timer += Engine.DeltaTime（MagicGlow noiseEase 的时间源，见 drawPoemGlow）
            advancePoemHeart(rdt);
            for (var i = 0; i < poem.particles.length; i++) {
                var p = poem.particles[i];
                p.p += rdt / p.dur * poem.particleSpeed;          // IL: Percent += dt/Duration*ParticleSpeed
                if (p.p > 1) { var np = newPoemParticle(); np.p = 0; poem.particles[i] = np; }
            }
            if (poem.flow === 'fake') {                           // 假心演出由 tickRitual 驱动
                if (poemEl) poemEl.style.opacity = poem.alpha.toFixed(3);
                return;
            }
            if (poem.phase === 'in') {
                poem.t += rdt;
                poem.alpha = poem.t >= 1 ? 1 : cubeOut(poem.t);   // IL: poem.Alpha = Ease.CubeOut(t)，1s
                if (poem.t >= 1) poem.phase = 'hold';
            } else if (poem.phase === 'out') {
                poem.t += rdt * 2;                              // IL: t += RawDeltaTime*2 → 0.5s
                poem.alpha = poem.t >= 1 ? 0 : cubeIn(1 - poem.t);  // IL: Ease.CubeIn(1-t)
                if (poem.t >= 1) { closePoem(); return; }
            }
            if (poemEl) poemEl.style.opacity = poem.alpha.toFixed(3);
        }

        // IL: Poem.DrawPoem(Offset, color) —— 整块文本居中于 (960,540)+Offset；
        // 两侧 poemside 中心 ±(w/2+64)（w = 文本宽度）；四份 Black 副本偏移恒为 ±2（非缩放）；颜色 * TextAlpha
        function drawPoemText(ctx, cx, cy, g, color, dx, dy) {
            var title = poem.title || '', desc = poem.desc || '';
            var ts = Math.max(12, Math.round(84 * g));
            var ds = Math.max(9, Math.round(34 * g));
            var family = "'CelesteZH','Renogare','Microsoft YaHei',sans-serif";
            ctx.save();
            ctx.translate(dx, dy);
            ctx.textAlign = 'center';
            ctx.textBaseline = 'middle';
            ctx.fillStyle = color;
            // 描述折行（IL: PixelFontSize.AutoNewline(text, 1024)）
            var descLines = [], maxW = 1024 * g, cur = '';
            if (desc) {
                ctx.font = ds + 'px ' + family;
                for (var i = 0; i < desc.length; i++) {
                    var next = cur + desc[i];
                    if (ctx.measureText(next).width > maxW && cur) { descLines.push(cur); cur = desc[i]; }
                    else cur = next;
                }
                if (cur) descLines.push(cur);
            }
            ctx.font = ts + 'px ' + family;
            var w = ctx.measureText(title).width;
            ctx.font = ds + 'px ' + family;
            for (var k = 0; k < descLines.length; k++) w = Math.max(w, ctx.measureText(descLines[k]).width);
            var tLH = ts * 1.15, dLH = ds * 1.5, gap = descLines.length ? ts * 0.18 : 0;
            var totalH = tLH + (descLines.length ? gap + dLH * descLines.length : 0);
            var top = cy - totalH / 2;
            ctx.font = ts + 'px ' + family;
            ctx.fillText(title, cx, top + tLH / 2);
            if (descLines.length) {
                ctx.font = ds + 'px ' + family;
                for (var k2 = 0; k2 < descLines.length; k2++) {
                    ctx.fillText(descLines[k2], cx, top + tLH + gap + dLH * (k2 + 0.5));
                }
            }
            var side = poemsideFor(color);
            if (side) {
                var ss = 64 * g;
                ctx.drawImage(side, cx - (w / 2 + 64 * g) - ss / 2, cy - ss / 2, ss, ss);
                ctx.drawImage(side, cx + (w / 2 + 64 * g) - ss / 2, cy - ss / 2, ss, ss);
            }
            ctx.restore();
        }

        // 官方 NoelFB/CelesteEffects 已发布 MagicGlow.fx 的 HLSL 源码（推翻旧注释「编译产物、无源」），逐行语义：
        //   noiseval = SAMPLE(noise, uv * noiseSample + float2(0, noiseEase))   —— 噪声贴图随时间向上滚动
        //   pos      = uv + (noiseval.gb - 0.5) * pixel * noiseDistort * 2      —— 采样坐标被噪声 g/b 扭曲
        //   color    = Σ_{i=0..16} SAMPLE(text, pos + (0, pixel.y * direction * i)) * (1 - 0.06*i)
        //              ↑ 17 次「向下」采样（shader 注释原文 sample downwards (smoke moves up)）→ 画面逐级向上拖影，
        //                权重 1.00,0.94,…,0.04 线性递减 —— 这就是巨心背后那缕升腾的彩色烟迹
        //   out      = color * noiseval.r * alpha                                —— 噪声 r 通道把烟撕成丝缕
        // Poem 调用处的参数值（direction/noiseSample/noiseEase 速度/alpha）IL 取证未标注 → 按视觉标定（缺口）
        var MG_TAPS = 17;             // shader：17 个采样头，权重 1.00 → 0.04（步长 -0.06）
        var MG_STEP = 0.012;          // 每头间距 = smoke RT 高的 1.2%（≈ shader 的 direction 像素数，标定）
        var MG_GAIN = 0.16;           // ≈ alpha 参数（叠加 17 头后整层再按 IL 乘 White*0.3）
        var MG_SWAY_HZ = 2.2;         // ≈ noiseDistort 的横向摆动（用 sin 近似噪声 g/b 扰动）
        var MG_SWAY_PH = 0.85;
        var mgScratch = null, mgNoise = null, mgPat = null;

        function mgNoiseTile() {
            var T = 128, c = document.createElement('canvas');
            c.width = T; c.height = T;
            var x = c.getContext('2d'), img = x.createImageData(T, T), d = img.data;
            function lat(ix, iy, p) {                       // 周期性格点 hash → 贴图无缝循环
                ix = (ix % p + p) % p; iy = (iy % p + p) % p;
                var h = Math.sin(ix * 127.1 + iy * 311.7 + p * 74.7) * 43758.5453;
                return h - Math.floor(h);
            }
            function vn(u, v, p) {                          // 双线性插值 value noise（smoothstep）
                var gx = u * p, gy = v * p, x0 = Math.floor(gx), y0 = Math.floor(gy);
                var fx = gx - x0, fy = gy - y0;
                fx = fx * fx * (3 - 2 * fx); fy = fy * fy * (3 - 2 * fy);
                var a = lat(x0, y0, p), b = lat(x0 + 1, y0, p), cc = lat(x0, y0 + 1, p), e = lat(x0 + 1, y0 + 1, p);
                return a + (b - a) * fx + (cc - a) * fy + (a - b - cc + e) * fx * fy;
            }
            for (var py = 0; py < T; py++) {
                for (var px = 0; px < T; px++) {
                    var u = px / T, v = py / T;
                    var n = vn(u, v, 6) * 0.6 + vn(u, v, 13) * 0.4;   // 两个八度
                    var o = (py * T + px) * 4;
                    d[o] = d[o + 1] = d[o + 2] = 255;
                    d[o + 3] = Math.round(255 * Math.min(1, Math.max(0.12, n * 1.5 - 0.15)));
                }
            }
            x.putImageData(img, 0, 0);
            return c;
        }

        // IL: MagicGlow —— 把 src（poem RT）画成 17 头升腾烟迹，噪声撕丝 + 随 timer 滚动（noiseEase）
        function drawPoemGlow(ctx, src, w, h, timer) {
            if (!mgNoise) mgNoise = mgNoiseTile();
            ctx.globalCompositeOperation = 'source-over';
            var step = Math.max(2, h * MG_STEP);
            for (var i = MG_TAPS - 1; i >= 0; i--) {        // 远→近绘制，本体压在最上层
                var wt = 1 - i * 0.06;                       // shader 权重：1.00, 0.94, ..., 0.04
                var sway = Math.sin(timer * MG_SWAY_HZ + i * MG_SWAY_PH) * step * 0.6;
                ctx.globalAlpha = wt * MG_GAIN;
                ctx.drawImage(src, sway, -i * step, w, h);   // 「向下采样」→ 影像逐级上移
            }
            ctx.globalAlpha = 1;
            // ≈ color * noiseval.r：噪声按 alpha 抠出烟丝；图案随 timer 上滚（= noiseEase）
            ctx.save();
            ctx.globalCompositeOperation = 'destination-in';
            if (!mgPat) mgPat = ctx.createPattern(mgNoise, 'repeat');
            ctx.translate(0, -((timer * 0.35) % 1) * 128);
            ctx.fillStyle = mgPat;
            ctx.fillRect(0, 0, w, h + 128);
            ctx.restore();
        }

        function poemLayer(el, w, h) {
            if (!el) el = document.createElement('canvas');
            if (el.width !== w || el.height !== h) { el.width = w; el.height = h; }
            return el;
        }

        function drawPoem() {
            if (!fxctx || !poem) return;
            var W = fxc.width, H = fxc.height;
            fxctx.clearRect(0, 0, W, H);
            var g = Math.min(W / 1920, H / 1080);
            var cx = W / 2, cy = H / 2;
            var col = POEM_COLORS[poem.color] || POEM_COLORS.blue;

            // —— poem RT：透明底，粒子 → 心 → 文字/装饰（IL: BeforeRender）——
            poemSharp = poemLayer(poemSharp, W, H);
            var p = poemSharp.getContext('2d');
            p.clearRect(0, 0, W, H);
            p.imageSmoothingEnabled = true;
            var snow = tintCopy(snowImg, col);
            if (snow) {
                // IL: mTexture.DrawCentered(position, color, scale, rotation) —— 贴图原始尺寸（1920 空间）× scale
                var sw = snow.width * g, sh = snow.height * g;
                for (var i = 0; i < poem.particles.length; i++) {
                    var pt = poem.particles[i];
                    var e = sineIn(pt.p);
                    var px = cx + pt.dir.x * (1 - e) * 1920 * g;     // IL: Heart.Position + Direction*(1-e)*1920
                    var py = cy + pt.dir.y * (1 - e) * 1920 * g;
                    var sx = 1 + e * 2;                               // IL: Scale.X = 1 + e*2
                    var sy = 0.25 * (0.25 + (1 - e) * 0.75);          // IL: Scale.Y（非等比压扁）
                    p.save();
                    p.translate(px, py);
                    p.rotate(Math.atan2(-pt.dir.y, -pt.dir.x));       // IL: Rotation = Angle(-Direction)
                    p.globalAlpha = Math.max(0, 1 - e);               // IL: Color = Poem.Color * (1-e)
                    p.scale(sx, sy);
                    p.drawImage(snow, -sw / 2, -sh / 2, sw, sh);
                    p.restore();
                }
                p.globalAlpha = 1;
            }
            var img = poemHeartImg();
            if (img) {
                // IL: Heart.Position += Range(-1,1)*16*Shake；Heart.Scale = One*(1 + Shake*0.1)
                var jx = (Math.random() * 2 - 1) * 16 * poem.shake;
                var jy = (Math.random() * 2 - 1) * 16 * poem.shake;
                // 图集在 25 帧后没有更强的分离帧（26/28/30/32 是空帧）→ 末段淡出时把整张
                // 再放大 55%，让三片碎裂「向外炸开」而不是原地消失
                var burst = poem.anim === 'break' ? 1 + (1 - poem.breakFade) * 0.55 : 1;
                var hs = img.width * g * (1 + poem.shake * 0.1) * burst;   // GUI 240px
                p.globalAlpha = poem.tint * poem.breakFade;           // IL: Heart.Color = White * tint
                p.drawImage(img, cx - hs / 2 + jx, cy - hs / 2 + jy, hs, hs);
                p.globalAlpha = 1;
            }
            if (poem.textAlpha > 0) {
                var off = 2 * g;                                      // IL: 四份 Black 副本偏移恒为 ±2
                p.globalAlpha = poem.textAlpha;
                drawPoemText(p, cx, cy, g, '#000000', -off, 0);
                drawPoemText(p, cx, cy, g, '#000000', off, 0);
                drawPoemText(p, cx, cy, g, '#000000', 0, -off);
                drawPoemText(p, cx, cy, g, '#000000', 0, off);
                drawPoemText(p, cx, cy, g, col, 0, 0);
                p.globalAlpha = 1;
            }

            // —— smoke RT：半分辨率（IL: 960x540），MagicGlow → GaussianBlur ——
            var hw = Math.max(1, Math.round(W / 2)), hh = Math.max(1, Math.round(H / 2));
            poemGlow = poemLayer(poemGlow, hw, hh);
            var q = poemGlow.getContext('2d');
            q.clearRect(0, 0, hw, hh);
            q.imageSmoothingEnabled = true;
            mgScratch = poemLayer(mgScratch, hw, hh);        // MagicGlow 先在中转 RT 上叠加拖尾
            var ms = mgScratch.getContext('2d');
            ms.clearRect(0, 0, hw, hh);
            ms.imageSmoothingEnabled = true;
            drawPoemGlow(ms, poemSharp, hw, hh, poem.timer); // IL: MagicGlow(poem RT) 17 头烟迹 + 噪声撕丝
            q.filter = 'blur(' + Math.max(2, 6 * g) + 'px)'; // IL: GaussianBlur（整张 smoke 模糊）
            q.drawImage(mgScratch, 0, 0);
            q.filter = 'none';

            // —— IL: Render —— smoke（White*0.3）→ poem（整体透明度由 #heartGet 的 opacity 承担）——
            fxctx.globalAlpha = 0.3;
            fxctx.drawImage(poemGlow, 0, 0, W, H);
            fxctx.globalAlpha = 1;
            fxctx.drawImage(poemSharp, 0, 0);
        }

        // ===== 仪式状态 =====
        var ritual = null;         // { kind:'real'|'fake', phase, t, orbs, introA, loopA }
        var freezeT = 0;           // IL: Celeste.Freeze(t) —— 场景全停（raw 计时）
        var timeRate = 1;          // IL: Engine.TimeRate
        var frozen = false;        // IL: level.Frozen —— 引擎停走，orb（FrozenUpdate）继续
        var shakeT = 0, flashA = 0, glitchT = 0;
        // IL: FormationBackdrop —— fade = Approach(Display ? 1 : 0, RawDeltaTime*3)；Render 铺满 camera 的 85% 黑幕。
        // 原作是 level 级组件（只压暗房间）；本项目房间 + 商店 UI 同屏 → 用独立黑幕层（z-index 1900，低于 #heartGet）
        var backdropFade = 0, backdropTarget = 0, veilA = -1;
        var veil = document.createElement('div');
        veil.id = 'hgVeil';
        veil.style.cssText = 'position:fixed;inset:0;z-index:1900;background:#000;opacity:0;pointer-events:none;';
        document.body.appendChild(veil);
        function syncVeil() {
            if (Math.abs(backdropFade - veilA) < 0.002) return;
            veilA = backdropFade;
            veil.style.opacity = (0.85 * backdropFade).toFixed(3);
        }
        var shines = [], slashes = [], orbs = [];

        function approach(v, target, step) {
            return v < target ? Math.min(v + step, target) : Math.max(v - step, target);
        }
        function yoyo(t) { return t < 0.5 ? t * 2 : (1 - t) * 2; }

        // IL: Monocle.Wiggler —— Value = cos(sineCounter) * Counter，Counter 从 1 线性递减到 0；
        //     StartZero 时 sineCounter 从 π/2 起（Value 由 0 起步），否则从 0 起（Value 由 1 起步）
        function newWiggler(dur, freq, startZero) {
            return {
                inc: 1 / dur, add: Math.PI * 2 * freq, startZero: !!startZero,
                counter: 1, sine: 0, value: 0, active: false
            };
        }
        function wigStart(w) {
            w.counter = 1;
            w.sine = w.startZero ? Math.PI / 2 : 0;
            w.value = w.startZero ? 0 : 1;
            w.active = true;
        }
        function wigUpdate(w, dt) {
            if (!w.active) return;
            w.sine += w.add * dt;
            w.counter -= w.inc * dt;
            if (w.counter <= 0) { w.counter = 0; w.active = false; }
            w.value = Math.cos(w.sine) * w.counter;
        }

        // ===== AbsorbOrb（IL 三阶段移植；原作的"目标死亡飞散"分支本项目不可达，省略） =====
        function newOrb(ox, oy) {
            return {
                x: ox == null ? HEART_POS.x : ox, y: oy == null ? HEART_POS.y : oy,
                alpha: 1,
                consumeDelay: 0.7 + Math.random() * 0.3,
                burstSpeed: 80 + Math.random() * 40,
                burstDir: Math.random() * Math.PI * 2,
                percent: 0, duration: 0, curve: null,
                rot: 0, sx: 1, sy: 1, dead: false
            };
        }
        function bezPoint(c, t) {
            var u = 1 - t;
            return {
                x: u * u * c.sx0 + 2 * u * t * c.cx + t * t * c.ex,
                y: u * u * c.sy0 + 2 * u * t * c.cy + t * t * c.ey
            };
        }
        function bezLen10(c) {   // IL: curve.GetLengthParametric(10)
            var len = 0, prev = bezPoint(c, 0);
            for (var i = 1; i <= 10; i++) {
                var p = bezPoint(c, i / 10);
                len += Math.sqrt((p.x - prev.x) * (p.x - prev.x) + (p.y - prev.y) * (p.y - prev.y));
                prev = p;
            }
            return len;
        }
        function orbScale(v) {   // IL: (Min(2, 0.5+v*0.02), Max(0.05, 0.5-v*0.004))
            return { x: Math.min(2, 0.5 + v * 0.02), y: Math.max(0.05, 0.5 - v * 0.004) };
        }
        function updateOrb(o, rdt) {
            var tx = madeline.x, ty = madeline.y - 15;          // IL: AbsorbInto.Center
            if (o.consumeDelay > 0) {
                o.x += Math.cos(o.burstDir) * o.burstSpeed * rdt;
                o.y += Math.sin(o.burstDir) * o.burstSpeed * rdt;
                o.burstSpeed = approach(o.burstSpeed, 0, rdt * 120);
                o.rot = o.burstDir;
                var s = orbScale(o.burstSpeed); o.sx = s.x; o.sy = s.y;
                o.consumeDelay -= rdt;
                if (o.consumeDelay <= 0) {
                    // IL: SimpleCurve(start, end, mid + perp*|Δ|*(0.05+rand*0.45))，duration=0.3+rand*0.25
                    var dx = tx - o.x, dy = ty - o.y;
                    var len = Math.sqrt(dx * dx + dy * dy) || 1e-6;
                    var off = len * (0.05 + Math.random() * 0.45) * (Math.random() < 0.5 ? -1 : 1);
                    o.curve = {
                        sx0: o.x, sy0: o.y, ex: tx, ey: ty,
                        cx: (o.x + tx) / 2 - dy / len * off,
                        cy: (o.y + ty) / 2 + dx / len * off
                    };
                    o.duration = 0.3 + Math.random() * 0.25;
                }
            } else {
                o.curve.ex = tx; o.curve.ey = ty;               // IL: curve.End 持续追踪目标
                o.percent = approach(o.percent, 1, rdt / o.duration);
                var e = cubeIn(o.percent);
                var q = bezPoint(o.curve, e);
                o.x = q.x; o.y = q.y;
                var v = yoyo(e) * bezLen10(o.curve);
                var s2 = orbScale(v); o.sx = s2.x; o.sy = s2.y;
                var q2 = bezPoint(o.curve, cubeIn(Math.min(1, o.percent + 0.01)));
                o.rot = Math.atan2(q2.y - o.y, q2.x - o.x);
                o.alpha = 1 - e;                                // IL: Color = White * (1 - eased)
                if (o.percent >= 1) o.dead = true;
            }
        }

        // ===== SlashFx（IL: Celeste.SlashFx.Burst —— 单条 sprite，4 帧 × 0.1s，OnFinish = RemoveSelf） =====
        // IL: Position = position；Direction = AngleToVector(direction)；Sprite.Play("play",1,0)；
        //     Rotation = (|direction-π| > 0.01) ? direction : 0；每帧 Position += Direction*8*dt
        function slashBurst(wx, wy, angle) {
            slashes.push({
                x: wx, y: wy, dx: Math.cos(angle), dy: Math.sin(angle),
                rot: Math.abs(angle - Math.PI) > 0.01 ? angle : 0,
                frame: 0, t: 0, ttl: 0.4
            });
        }

        // ===== 假心 bounce 音（REA: event:/new_content/game/10_farewell/fakeheart_bounce
        //   + event:/game/general/crystalheart_bounce —— FMOD 内部循环 16 个 sample，
        //   本地素材 fakeHeart/game_10_fakeheart_bounce_01.wav ~ bounce_16.wav） =====
        var FAKE_BOUNCE_COUNT = 16;
        function bouncePing() {
            if (!window.__audioGestured) return;
            // 随机选一个 bounce 文件（FMOD event 内部随机选 sample）
            var idx = (Math.random() * FAKE_BOUNCE_COUNT | 0) + 1;
            var name = 'fakeHeart/game_10_fakeheart_bounce_' + String(idx).padStart(2, '0') + '.wav';
            fxSound(name, 0.55);
        }

        // IL: HeartGem.Collider = Hitbox(16, 16, -8, -8)（中心对齐）；玩家沿用项目 BODY_H
        function heartHit(m) {
            return m.x + 4 > HEART_POS.x - 8 && m.x - 4 < HEART_POS.x + 8 &&
                   m.y > HEART_POS.y - 8 && m.y - BODY_H < HEART_POS.y + 8;
        }
        // IL: Player.PointBounce(from) —— v = SafeNormalize(Center - from)；Y∈(-0.2, 0.4] → -0.2；
        //     Speed = v*220；Speed.X *= 1.5；|X| < 100 → (X == 0 ? -Facing*100 : Sign(X)*100)；
        //     RefillDash() + RefillStamina()（本项目无体力系统）
        function pointBounce(m) {
            var dx = m.x - HEART_POS.x, dy = (m.y - BODY_H / 2) - HEART_POS.y;
            var len = Math.sqrt(dx * dx + dy * dy) || 1e-6;
            var nx = dx / len, ny = dy / len;
            if (ny > -0.2 && ny <= 0.4) ny = -0.2;
            m.vx = nx * 220 * 1.5;
            m.vy = ny * 220;
            if (Math.abs(m.vx) < 100) m.vx = (m.vx === 0 ? -m.facing : (m.vx > 0 ? 1 : -1)) * 100;
            refillDashOf(m);
        }
        // IL: HeartGem.Awake —— bloom(0.75, 16) + light(Lerp(色, White, .5), 1, 32, 64)；fake 时 light.Alpha = 0
        // 缺口：原作走 Bloom 相机通道（着色器无源）→ 此处用同色 radial 柔光近似
        var HEART_GLOW = { blue: '#7fffff', red: '#ff7f7f', yellow: '#ffeb7f' };
        function drawHeartGlow(c, sx, sy, Z2, col) {
            var R = 34 * Z2;
            var bg = c.createRadialGradient(sx, sy, 0, sx, sy, R);
            bg.addColorStop(0, hexA(col, 0.42));
            bg.addColorStop(0.4, hexA(col, 0.12));
            bg.addColorStop(1, hexA(col, 0));
            c.fillStyle = bg;
            c.beginPath(); c.arc(sx, sy, R, 0, Math.PI * 2); c.fill();
        }

        // ===== 诗文本 overlay（IL: Poem —— 心/粒子/文字/装饰全部由 #hgFx 画布绘制，透明底露出场景） =====
        var poemEl = document.getElementById('heartGet');
        var poemTip = poemEl ? poemEl.querySelector('.hg-poem-tip') : null;
        function showPoem(clickable) {
            poemEl.style.opacity = '0';
            poemEl.classList.add('show');
            if (poemTip) poemTip.style.visibility = clickable === false ? 'hidden' : '';
            resizeFx();
        }
        poemEl.addEventListener('click', function () {
            if (!ritual || ritual.kind !== 'real' || ritual.phase !== 'poem') return;
            if (!poem || poem.phase !== 'hold') return;           // 淡入完成前不可跳过
            endRealRitual();
        });

        // ===== 收下的心写回心门颗数 =====
        // heartDoorHearts 是「已收下的心」的唯一真源：shelf 的心门按它的长度点四颗心，
        // Badeline 聊天也拿它当人格光谱。（商店炼金删除后这里就断链了，导致心门永远是 0 颗）
        // 同一天只记一颗：重复进店看到同一颗心不会再收一次。
        function recordHeart() {
            // 后端的 AI 命名可能还没回来，用同色兜底文案，避免记下一颗无字心
            var fb = CRYSTAL_FALLBACK[heart.color] || CRYSTAL_FALLBACK.blue;
            var cr = { color: heart.color, title: heart.title || fb.title, desc: heart.desc || fb.desc, date: todayStr() };
            var arr = [];
            try {
                var raw = JSON.parse(localStorage.getItem('heartDoorHearts') || 'null');
                if (Array.isArray(raw)) arr = raw;
            } catch (e) {}
            for (var i = 0; i < arr.length; i++) {
                if (arr[i] && (arr[i].date === cr.date || (!arr[i].date && arr[i].color === cr.color && arr[i].title === cr.title))) return;
            }
            arr.push(cr);
            try { localStorage.setItem('heartDoorHearts', JSON.stringify(arr)); } catch (e) {}
            try { localStorage.setItem('crystalHeart', JSON.stringify(cr)); } catch (e) {}   // 兼容旧展示：同步最新一颗
        }
        window.__recordHeart = recordHeart;   // 调试/冒烟入口（与 window.__audioGestured 同类）

        // ===== 真心收集仪式（IL: HeartGem.CollectRoutine 时间轴） =====
        function startRealRitual() {
            ritual = { kind: 'real', phase: 'freeze', t: 0, introA: null, loopA: null };
            freezeT = 0.2;                                        // IL: Celeste.Freeze(0.2)
            // IL: CollectRoutine 第 0 帧即播放 crystalheart_*_get（intro→loop 为同一 FMOD event）
            if (window.__audioGestured) {
                try {
                    ritual.introA = new Audio('celeste-sounds/' + heartSfxBase(heart.color) + 'intro.wav');
                    ritual.introA.volume = 0.85;
                    ritual.introA.play().catch(function () {});
                    // IL: event 的 intro 段落自然结束后才进入 loop；本地拆成两个 wav，用 ended 接续
                    ritual.introA.addEventListener('ended', startRealLoop);
                } catch (e) {}
            }
        }
        function startRealLoop() {
            if (!ritual || ritual.kind !== 'real' || ritual.phase === 'poemout') return;
            if (!(window.__audioGestured && window.GaplessAudio)) return;
            try {
                if (ritual.loopA) return;
                ritual.loopA = window.GaplessAudio.loop('celeste-sounds/' + heartSfxBase(heart.color) + 'loop.wav', { volume: 0.3 });
                var lp = ritual.loopA.start(); if (lp && lp.catch) lp.catch(function () {});
            } catch (e) {}
        }
        function realAfterFreeze() {
            ritual.phase = 'slow'; ritual.t = 0;
            timeRate = 0.5;                                       // IL: Engine.TimeRate = 0.5
            for (var i = 0; i < 10; i++) orbs.push(newOrb());   // IL: 10 × AbsorbOrb(Position)
            shakeT = 0.3;                                         // IL: level.Shake(0.3)
            flashA = 1;                                           // IL: level.Flash(White, drawPlayer:false)
            backdropTarget = 1;                                   // IL: FormationBackdrop.Display=true; Alpha=1
            heart.mode = 'none';                                  // IL: Visible = false（连白心一起隐去）
        }
        function realPoemPhase() {
            ritual.phase = 'poem';
            timeRate = 1; frozen = true;                          // IL: TimeRate=1; level.Frozen = true
            recordHeart();                                        // IL: RegisterAsCollected —— 在慢放结束、Frozen 之后写入
            if (!ritual.introA) startRealLoop();                  // 无 intro 时直接 loop；有 intro 时由 ended 接续
            showPoem(true);
            openPoem(heart.color, heart.title, heart.desc, 'real');   // IL: new Poem(text, mode, tint)
        }
        function endRealRitual() {
            try { if (ritual.introA) ritual.introA.pause(); if (ritual.loopA) ritual.loopA.stop(0.08); } catch (e) {}
            fxSound(heartSfxBase(heart.color) + 'outro.wav', 0.85);   // IL: sfx.Param("end", 1)
            backdropTarget = 0;                                       // IL: FormationBackdrop.Display = false
            if (ritual) ritual.phase = 'poemout';
            if (poem) { poem.phase = 'out'; poem.t = 0; }             // IL: CubeIn(1-t)，t += RawDeltaTime*2
        }

        // ===== 假心（第九章 emptyheart）：IL Celeste.FakeHeart.Collect + <DoFakeRoutineWithBird> =====
        // REA 取证：
        //   FakeHeart.Collect —— Freeze(0.05) + Shake(0.3) + SlashFx.Burst(Position, Angle)
        //                        + player.RefillDash()；Visible=false；respawnTimer=3s
        //   DoFakeRoutineWithBird —— 诗文本淡出 → Poem.Heart.Play("break") → 破心动画
        //                        → 10×AbsorbOrb + Shake(0.3) + Glitch(0.8 @4/s)
        //   SkipFakeHeartCutscene —— sfx.Play("intermission_heartgroove") → Param("end", 0)
        //                        （FMOD event 内部 intro→loop，结束时 Param("end", 1) 触发 outro）
        //   本地素材：fakeHeart/game_10_fakeheart_get_intro_*.wav（9 个版本随机选）
        //          + fakeHeart/game_10_fakeheart_get_loop.wav（GaplessAudio 循环）
        //          + fakeHeart/game_10_fakeheart_get_outro.wav（结束）
        var FAKE_HEART_GET_INTROS = [
            'fakeHeart/game_10_fakeheart_get_intro_1st.wav',
            'fakeHeart/game_10_fakeheart_get_intro_birb.wav',
            'fakeHeart/game_10_fakeheart_get_intro_covert.wav',
            'fakeHeart/game_10_fakeheart_get_intro_laugher.wav',
            'fakeHeart/game_10_fakeheart_get_intro_mountain.wav',
            'fakeHeart/game_10_fakeheart_get_intro_tasbot.wav',
            'fakeHeart/game_10_fakeheart_get_intro_team_01.wav',
            'fakeHeart/game_10_fakeheart_get_intro_team_02.wav',
            'fakeHeart/game_10_fakeheart_get_intro_team_03.wav',
            'fakeHeart/game_10_fakeheart_get_intro_team_04.wav'
        ];
        function startFakeRitual() {
            var ang = Math.atan2(madeline.vy, madeline.vx);        // IL: Calc.Angle(player.Speed)
            freezeT = 0.05;                                       // IL: Celeste.Freeze(0.05)
            shakeT = 0.3;                                         // IL: level.Shake(0.3)
            slashBurst(HEART_POS.x, HEART_POS.y, ang);            // IL: SlashFx.Burst(Position, angle)
            refillDashOf(madeline);                               // IL: player.RefillDash()
            heart.mode = 'none';
            frozen = true;                                        // IL: level.Frozen = true（Poem 走 FrozenUpdate）
            // 三段式音效：intro（随机选一个） → loop → outro
            var fakeIntroName = FAKE_HEART_GET_INTROS[Math.random() * FAKE_HEART_GET_INTROS.length | 0];
            var fakeIntroA = null;
            if (window.__audioGestured) {
                try {
                    fakeIntroA = new Audio('celeste-sounds/' + fakeIntroName);
                    fakeIntroA.volume = 0.85;
                    fakeIntroA.play().catch(function () {});
                } catch (e) {}
            }
            ritual = { kind: 'fake', phase: 'fadein', t: 0, introA: fakeIntroA, loopA: null };
            backdropTarget = 1;                                   // IL: FormationBackdrop.Display = true
            showPoem(false);
            openPoem('fake', '', '', 'fake');
        }

        function tickRitual(rdt) {
            if (ritual.kind === 'real') {
                if (ritual.phase === 'freeze') {
                    if (freezeT <= 0) realAfterFreeze();
                } else if (ritual.phase === 'slow') {
                    ritual.t += rdt;
                    timeRate = approach(timeRate, 0, rdt * 0.25); // IL: 2s 内 TimeRate→0
                    if (ritual.t >= 2) { ritual.phase = 'settle'; ritual.t = 0; }
                } else if (ritual.phase === 'settle') {
                    ritual.t += rdt;
                    if (ritual.t >= 1 / 60) realPoemPhase();       // IL: 慢放后额外 yield null 一帧
                } else if (ritual.phase === 'poemout') {
                    if (!poem) { frozen = false; ritual = null; }  // 淡出结束 → 解除 Frozen
                }
            } else if (ritual.kind === 'fake') {
                // IL 时序：心淡入 → 停留 → 文本 0.2s CubeIn(1-p) 淡出（同时 FormationBackdrop.Display=false）
                //         → Heart.Play("break")（11-25 @0.07 + 0.35s 淡出）→ !Animating → poem.RemoveSelf()
                //         → 10×AbsorbOrb → Shake(0.3) → Glitch.Value=0.8（4/s 衰减）→ 0.25s
                if (ritual.phase === 'fadein') {
                    ritual.t += rdt;
                    if (poem) poem.alpha = ritual.t >= 0.5 ? 1 : cubeOut(ritual.t / 0.5);
                    if (ritual.t >= 0.5) { ritual.phase = 'hold'; ritual.t = 0; }
                } else if (ritual.phase === 'hold') {
                    ritual.t += rdt;
                    if (ritual.t >= 0.6) { ritual.phase = 'textout'; ritual.t = 0; }
                } else if (ritual.phase === 'textout') {
                    ritual.t += rdt;
                    backdropTarget = 0;                            // IL: FormationBackdrop.Display = false
                    if (poem) {
                        poem.textAlpha = 1 - cubeIn(ritual.t / 0.2); // IL: TextAlpha = CubeIn(1-p)，p += rdt/0.2
                        poem.particleSpeed = poem.textAlpha;
                    }
                    if (ritual.t >= 0.2 && poem) {
                        poem.anim = 'break';                       // IL: Poem.Heart.Play("break", 0, 0)
                        poem.frameI = GUI_BREAK_FROM;
                        poem.frameT = 0;
                        poem.breakT = 0; poem.breakFade = 1;
                        poem.delay = GUI_BREAK_DELAY;
                        poem.textAlpha = 0;
                        poem.particleSpeed = 0;                    // IL: ParticleSpeed = TextAlpha（淡出后为 0）
                        // 启动 loop（IL: sfx.Param("end", 0) 触发 FMOD event 从 intro 切 loop）
                        if (window.__audioGestured && window.GaplessAudio) {
                            try {
                                ritual.loopA = window.GaplessAudio.loop(
                                    'celeste-sounds/fakeHeart/game_10_fakeheart_get_loop.wav',
                                    { volume: 0.5 });
                                var lp = ritual.loopA.start(); if (lp && lp.catch) lp.catch(function () {});
                            } catch (e) {}
                        }
                        ritual.phase = 'break';
                        ritual.t = 0;
                    }
                } else if (ritual.phase === 'break') {
                    if (poem) poem.shake += rdt;                   // IL: Shake += DeltaTime → 心抖动 + 放大
                    if (!poem || poem.animDone) {                   // IL: !Heart.Animating → poem.RemoveSelf()
                        // IL: AbsorbOrb 从屏幕中心（camera + (320,180)*0.5）飞向玩家一侧
                        // 世界坐标换算：nToXY(0.5,0.5) 反解 ⇒ (160, -60.6)
                        for (var fi2 = 0; fi2 < 10; fi2++) orbs.push(newOrb(HEART_POS.x, -60));
                        glitchT = 0.8;                              // IL: Glitch.Value = 0.8（4/s 衰减）
                        shakeT = 0.3;                               // IL: level.Shake(0.3)
                        ritual.phase = 'out'; ritual.t = 0;
                    }
                } else if (ritual.phase === 'out') {
                    ritual.t += rdt;
                    if (poem) poem.alpha = Math.max(0, 1 - ritual.t / 0.25);
                    if (ritual.t >= 0.3) {
                        // 停 intro/loop（IL: sfx.Param("end", 1) 触发 FMOD event 从 loop 切 outro）
                        try { if (ritual.introA) ritual.introA.pause(); if (ritual.loopA) ritual.loopA.stop(0.08); } catch (e) {}
                        fxSound('fakeHeart/game_10_fakeheart_get_outro.wav', 0.85);
                        if (poem) closePoem();
                        ritual = null;
                        frozen = false;
                        showOshiroDialog('那颗心……是空的。也许，先去日记里写点什么？', '不安');
                    }
                }
            }
        }

        // 兼容：新版引擎有 dashAttacking getter / refillDash()，旧版只有 dashAttackTimer、dashes/maxDashes 字段
        function isDashAttacking(m) {
            return typeof m.dashAttacking === 'boolean' ? m.dashAttacking : m.dashAttackTimer > 0;
        }
        function refillDashOf(m) {
            if (typeof m.refillDash === 'function') m.refillDash();
            else if (m.dashes < m.maxDashes) m.dashes = m.maxDashes;
        }

        // ===== 主循环 =====
        var last = 0;   // madeline 在外层作用域声明，供开场演出复用
        CelesteCharacter.create({
            base: 'Atlases/Gameplay/characters/player',
            color: CelesteHair.MADELINE, x: 100, y: 0
        }).then(function (m) {
            madeline = m;
            m.setGround(groundAt);
            m.setWallAt(wallNearAt);
            m.setSolidPoint((x, y) => y < 0 && (x < WALL_L || x >= WALL_R));
            m.setWallCollideFn(wallCollidesAt);
            initHeart();
            requestAnimationFrame(frame);
        });

        var advancePlayer = CelesteCharacter.createFixedStep(function (edt) {
            var input = {
                left: keys['a'] || keys['arrowleft'],
                right: keys['d'] || keys['arrowright'],
                down: keys['s'] || keys['arrowdown'],
                up: keys['w'] || keys['arrowup'],
                jumpHeld: !!keys['c'],
                jumpPressed: jumpEdge,
                grabHeld: !!keys['z'],
                grabPressed: !!keys['z'],
                dashPressed: dashEdge, dashHeld: !!keys['x'],
                aimX: (keys['d'] || keys['arrowright'] ? 1 : 0) - (keys['a'] || keys['arrowleft'] ? 1 : 0),
                aimY: (keys['s'] || keys['arrowdown'] ? 1 : 0) - (keys['w'] || keys['arrowup'] ? 1 : 0)
            };
            if (introLock) {
                // IL: State=11 + Locked=true —— 演出期间玩家不接受按键，只走脚本 DummyWalkTo
                input = { left: false, right: false, down: false, up: false,
                    jumpHeld: false, jumpPressed: false, grabHeld: false, grabPressed: false,
                    dashPressed: false, aimX: 0, aimY: 0 };
                if (introWalk) {
                    var wdir = (introWalk.target > madeline.x) ? 1 : -1;
                    input.right = wdir > 0; input.left = wdir < 0; input.aimX = wdir;
                }
            }
            madeline.update(edt, input);
            if (introWalk) {
                // IL: DummyMaxSpeed = 64；抵达后 DummyMoving = false
                if (madeline.vx > 64) madeline.vx = 64;
                if (madeline.vx < -64) madeline.vx = -64;
                if (introWalk.backwards) madeline.facing = 1;
                if (Math.abs(madeline.x - introWalk.target) <= 1) {
                    madeline.vx = 0;
                    var wcb = introWalk; introWalk = null; wcb.resolve();
                }
            }
            if (madeline.y < CEIL_Y) { madeline.y = CEIL_Y; if (madeline.vy < 0) madeline.vy = 0; }
            jumpEdge = dashEdge = false;
        });

        var cobwebWave = 0;                         // 蛛网摆动相位（Celeste.Cobweb 静态场景无 waveTimer，这里接 rdt 驱动）
        function frame(ts) {
            var rdt = last ? Math.min((ts - last) / 1000, 0.05) : 1 / 60;
            last = ts;
            cobwebWave += rdt * 1.5;                // 1.5 rad/s ≈ 2.38 Hz，与原作摆动节奏一致
            if (freezeT > 0) freezeT -= rdt;
            if (ritual) tickRitual(rdt);
            updatePoem(rdt);

            // —— 引擎推进（Freeze/Frozen/TimeRate 作用于引擎 dt；orb 属 FrozenUpdate 走 raw dt） ——
            var edt = (freezeT > 0 || frozen) ? 0 : rdt * timeRate;
            if (edt > 0) advancePlayer(edt);
            else jumpEdge = dashEdge = false;

            // —— resortLantern：碰撞触发（IL: OnPlayer，需 Speed!=Zero）+ 呼吸/Wiggler 推进（走引擎 dt，冻结即停）——
            for (var li = 0; li < LANTERN_STATE.length; li++) {
                var LN = LANTERN_STATE[li];
                if (madeline && LN.collideTimer <= 0 &&
                    (Math.abs(madeline.vx) > 1 || Math.abs(madeline.vy) > 1) &&   // IL: player.Speed != Vector2.Zero
                    madeline.x + 4 > LN.wx - 4 && madeline.x - 4 < LN.wx + 4 &&   // IL: Hitbox(8,8,-4,-4)
                    madeline.y > LN.wy - 4 && madeline.y - BODY_H < LN.wy + 4) {
                    lanternBump(LN);
                }
                lanternStep(LN, edt);
            }

            // —— 心的 bob / spin / shine / wiggle（未收集时） ——
            if (heart.mode !== 'none') {
                var hdt = (freezeT > 0 || frozen) ? 0 : rdt * timeRate;   // IL: 受 Freeze/TimeRate 支配
                heart.timer += hdt;
                heart.frameT += hdt;
                heart.bounceSfxDelay -= hdt;
                wigUpdate(heart.scaleWig, hdt);                        // IL: ScaleWiggler.Value
                wigUpdate(heart.moveWig, hdt);                         // IL: moveWiggler.Value
                while (heart.frameT >= SPIN_DELAY) {
                    heart.frameT -= SPIN_DELAY;
                    heart.frameI = (heart.frameI + 1) % SPIN_SEQ.length;
                    if (heart.frameI === 0) {                          // IL: OnLoop("spin") → pulse + ScaleWiggler.Start()
                        fxSound('crystalheart_pulse.wav', 0.3);
                        wigStart(heart.scaleWig);
                    }
                }
                heart.shineT -= hdt;
                if (heart.shineT <= 0) {                        // IL: 每 0.1s Emit(shine, 1, Center, One*8)
                    heart.shineT = 0.1;
                    shines.push({
                        x: HEART_POS.x + (Math.random() * 2 - 1) * 8,
                        y: HEART_POS.y + (Math.random() * 2 - 1) * 8,
                        t: 0, ttl: 0.7
                    });
                }
                // —— 命中（IL: HeartGem.OnPlayer —— collected / level.Frozen 短路；
                //          DashAttacking → Collect；否则 bounce 音 + PointBounce + 两个 Wiggler.Start） ——
                if (!ritual && !frozen && madeline && heartHit(madeline)) {
                    if (isDashAttacking(madeline)) {
                        if (heart.mode === 'real') startRealRitual();
                        else startFakeRitual();
                    } else if (heart.bounceSfxDelay <= 0) {
                        heart.bounceSfxDelay = 0.1;
                        // IL: moveWiggleDir = (Center - player.Center).SafeNormalize(Vector2.UnitY)
                        var dxh = HEART_POS.x - madeline.x, dyh = HEART_POS.y - (madeline.y - BODY_H / 2);
                        var lh = Math.sqrt(dxh * dxh + dyh * dyh);
                        heart.moveDir.x = lh < 1e-4 ? 0 : dxh / lh;
                        heart.moveDir.y = lh < 1e-4 ? 1 : dyh / lh;
                        pointBounce(madeline);
                        wigStart(heart.scaleWig);
                        wigStart(heart.moveWig);
                        bouncePing();                        // 缺口：无 gem_gem_bounce 音源，合成近似
                    }
                }
            }

            // —— 灰尘兔（引擎 dt：Freeze / TimeRate 同样作用于它们，IL: DustGraphic 走 Engine.DeltaTime）——
            if (DUST && DUST.ready()) {
                if (!dustScene) dustScene = DUST.createEnsemble(makeDustProbe());
                dustScene.step(edt);
            }

            // —— 粒子/特效推进 ——
            for (var i = shines.length - 1; i >= 0; i--) {
                var sh = shines[i];
                sh.t += rdt; sh.y -= 12 * rdt;
                if (sh.t >= sh.ttl) shines.splice(i, 1);
            }
            for (var si = slashes.length - 1; si >= 0; si--) {
                var sl = slashes[si];
                sl.t += rdt;
                sl.x += sl.dx * 8 * rdt; sl.y += sl.dy * 8 * rdt;   // IL: Position += Direction*8*dt
                sl.frame = Math.min(3, Math.floor(sl.t / 0.1));    // IL: Sprite "play" 0.1s/帧
                if (sl.t >= sl.ttl) slashes.splice(si, 1);
            }
            if (shakeT > 0) shakeT -= rdt;
            // IL: Level.Flash —— flash → Approach(1, dt*10) 后 Approach(0, dt*3)
            if (flashA > 0) flashA = Math.max(0, flashA - (edt > 0 ? edt : rdt) * 3);
            // IL: FormationBackdrop —— fade = Approach(Display ? 1 : 0, RawDeltaTime*3)
            backdropFade = approach(backdropFade, backdropTarget, rdt * 3);
            syncVeil();
            // IL: Celeste.Glitch.Value -= DeltaTime*4（碰到 0 为止）
            if (glitchT > 0) glitchT = Math.max(0, glitchT - (edt > 0 ? edt : rdt) * 4);
            for (var oi = orbs.length - 1; oi >= 0; oi--) {
                updateOrb(orbs[oi], rdt);
                if (orbs[oi].dead) orbs.splice(oi, 1);
            }

            // ===== 绘制 =====
            var Z = zoomNow();
            ctx.clearRect(0, 0, canvas.width, canvas.height);
            ctx.save();
            if (shakeT > 0) {
                var amp = 3 * Z * (shakeT / 0.3);
                ctx.translate((Math.random() * 2 - 1) * amp, (Math.random() * 2 - 1) * amp);
            }
            // shine 粒子（IL: ParticleTypes 静态初始化 —— P_BlueShine Size=1、#5caefa/白 Blink、InAndOut、
            //   Direction=-π/2、Range=1.3962634(±40°)、Speed 5-10、Life 0.6-1；每 0.1s Emit(1, Center, One*8)。
            //   本地无对应粒子贴图，仍用 2px 白点近似）
            shines.forEach(function (sh) {
                var p = toScreen(sh);
                ctx.fillStyle = 'rgba(255,255,255,' + (0.85 * (1 - sh.t / sh.ttl)).toFixed(3) + ')';
                var s2 = 2 * Z;
                ctx.fillRect(p.x - s2 / 2, p.y - s2 / 2, s2, s2);
            });
            // 心（IL: sprite.Position = UnitY*sin(timer*2)*2 + moveWiggleDir*(-8)*moveWiggle.Value；
            //     Scale = 1 + 0.25*ScaleWiggler.Value；fake → ghost 帧 * White*0.8 且无 bloom/light）
            if (heart.mode !== 'none') {
                var frames = heart.mode === 'real' ? heartFrames.real[heart.color] : heartFrames.ghost;
                var img = frames && frames[SPIN_SEQ[heart.frameI]];
                if (img) {
                    var bob = Math.sin(heart.timer * 2) * 2;    // IL: UnitY * (sin(timer*2)*2)
                    var mvx = -8 * heart.moveWig.value * heart.moveDir.x;
                    var mvy = -8 * heart.moveWig.value * heart.moveDir.y;
                    var hp = toScreen({ x: HEART_POS.x + mvx, y: HEART_POS.y + bob + mvy });
                    var sc = 1 + 0.25 * heart.scaleWig.value;
                    var w = img.width * Z * sc, h = img.height * Z * sc;
                    if (heart.mode === 'real') {
                        drawHeartGlow(ctx, hp.x, hp.y, Z, HEART_GLOW[heart.color] || HEART_GLOW.blue);
                    } else {
                        ctx.globalAlpha = 0.8;                  // IL: Color = White * 0.8（ghost）
                    }
                    ctx.drawImage(img, hp.x - w / 2, hp.y - h / 2, w, h);
                    ctx.globalAlpha = 1;
                }
            }
            // 白心（IL: CollectRoutine —— heartGemWhite 只在 Freeze(0.2) 期间闪现；
            //     随后 Entity.Visible=false 并心一同隐去，故不在 slow 阶段全程存在）
            if (ritual && ritual.kind === 'real' && ritual.phase === 'freeze') {
                var wImg = heartFrames.white[SPIN_SEQ[heart.frameI]];
                if (wImg) {
                    // IL: HeartGem.Update —— white.Position = sprite.Position；white.Scale = sprite.Scale
                    var wsc = 1 + 0.25 * heart.scaleWig.value;
                    var wBob = Math.sin(heart.timer * 2) * 2;
                    var wmvx = -8 * heart.moveWig.value * heart.moveDir.x;
                    var wmvy = -8 * heart.moveWig.value * heart.moveDir.y;
                    var wp = toScreen({ x: HEART_POS.x + wmvx, y: HEART_POS.y + wBob + wmvy });
                    var ww = wImg.width * Z * wsc, wh = wImg.height * Z * wsc;
                    ctx.drawImage(wImg, wp.x - ww / 2, wp.y - wh / 2, ww, wh);
                }
            }
            // AbsorbOrb（orb.png CenterOrigin + 旋转 + 非等比缩放 + 淡出）
            if (orbs.length && orbImg) {
                orbs.forEach(function (o) {
                    var p = toScreen(o);
                    ctx.save();
                    ctx.translate(p.x, p.y);
                    ctx.rotate(o.rot);
                    ctx.globalAlpha = Math.max(0, o.alpha);
                    var ow = orbImg.width * Z * o.sx, oh = orbImg.height * Z * o.sy;
                    ctx.drawImage(orbImg, -ow / 2, -oh / 2, ow, oh);
                    ctx.restore();
                });
                ctx.globalAlpha = 1;
            }
            // SlashFx 精灵（FakeHeart —— 24x8，4 帧）
            slashes.forEach(function (sl) {
                var sImg = slashFrames[sl.frame];
                if (!sImg) return;
                var p = toScreen(sl);
                ctx.save();
                ctx.translate(p.x, p.y);
                ctx.rotate(sl.rot);
                var sw = sImg.width * Z, shh = sImg.height * Z;
                ctx.drawImage(sImg, -sw / 2, -shh / 2, sw, shh);
                ctx.restore();
            });
            // 蛛网（Celeste.Cobweb.DrawCobweb：二次贝塞尔 12 段 + 4 分支，wave 接 cobwebWave 摆动 ±4px）
            // 深度 = 大厅层之上、灰尘兔之下（灰尘兔 Depth -50，蛛网贴背景 ≈ -200）
            ctx.save();
            ctx.lineWidth = 1;
            var cwScale = roomGeo.s;
            HALL_ENTITIES.cobwebs.forEach(function (cw) {
                var sa = nXY(cw.a.x, cw.a.y);
                var sb = nXY(cw.b.x, cw.b.y);
                var soff = cw.off.map(function (o) { return nXY(o.x, o.y); });
                webDrawCurve(ctx, sa, sb, 12, cobwebWave, soff, cwScale);
            });
            ctx.restore();
            // 灰尘兔（IL: Entity.Depth = -50 < 玩家 Depth 0 → 在 Madeline 之前画 = 下层）
            // 门遮挡：door04.png 32×24 底边中心(272,152)，游戏空间 x∈[256,288] y∈[-24,0]
            if (dustScene) {
                var DOOR_XL = 256, DOOR_XR = 288, DOOR_YT = -24, DOOR_YB = 0;
                for (var di = 0; di < dustScene.bunnies.length; di++) {
                    var b = dustScene.bunnies[di];
                    b.__origAlpha = b.alpha;
                    if (b.x > DOOR_XL && b.x < DOOR_XR && b.y > DOOR_YT && b.y < DOOR_YB) b.alpha = 0;
                }
                dustScene.draw(ctx, toScreen, Z);
                for (var di2 = 0; di2 < dustScene.bunnies.length; di2++) {
                    var b2 = dustScene.bunnies[di2];
                    if (b2.__origAlpha != null) { b2.alpha = b2.__origAlpha; b2.__origAlpha = null; }
                }
            }
            // Madeline
            madeline.draw(ctx, toScreen, Z);
            ctx.restore();
            // IL: FormationBackdrop 黑幕 → 由 .veil 层承担（盖住房间 + 商店 UI，低于 #heartGet）
            // IL: Celeste.Glitch —— 横向切片错位（Value 0.8 → 0）
            if (glitchT > 0.02) {
                var gz = Math.min(1, glitchT);
                for (var gs = 0; gs < 7; gs++) {
                    var gy = Math.random() * canvas.height;
                    var gh = 6 + Math.random() * 34;
                    var gox = (Math.random() * 2 - 1) * 24 * gz;
                    if (Math.abs(gox) < 1) continue;
                    ctx.drawImage(canvas, 0, gy, canvas.width, gh, gox, gy, canvas.width, gh);
                }
            }
            // 白闪
            if (flashA > 0) {
                ctx.fillStyle = 'rgba(223,233,255,' + Math.min(1, flashA).toFixed(3) + ')';
                ctx.fillRect(0, 0, canvas.width, canvas.height);
            }
            // Poem（GUI 240px 巨大心 + 80 粒子；文字由 DOM overlay 同步透明度）
            drawPoem();
            // 光照 RT + Bloom 后处理（独立画布，不改变上面的演出绘制顺序）
            lightStep(rdt);
            requestAnimationFrame(frame);
        }
    })();

    // ===== Oshiro AI 聊天 =====
    var chatHistory = [];
    function sendChat() {
        var input = document.getElementById('ochInput');
        var btn = document.getElementById('ochSendBtn');
        if (!input) return;
        var msg = input.value.trim();
        if (!msg) return;
        chatHistory.push({role:'user', content:msg});
        appendOchMsg('user', msg);
        input.value = '';
        if (btn) btn.disabled = true;
        api('/diary/oshiro-chat', 'POST', {
            message: msg,
            history: chatHistory.slice(-6).map(function (x) { return JSON.stringify(x); })
        }).then(function(res) {
            if (btn) btn.disabled = false;
            if (!res || !res.success) {
                var fallback = '啊……我好像没听清。能再说一遍吗？';
                chatHistory.push({role:'assistant', content:fallback});
                appendOchMsg('assistant', fallback);
                showOshiroDialog(fallback, '不安');
                return;
            }
            var reply = (typeof res.data === 'object' && res.data !== null) ? (res.data.message || '') : (res.data || '');
            var emotion = (typeof res.data === 'object' && res.data !== null) ? (res.data.emotion || '默认') : '默认';
            chatHistory.push({role:'assistant', content:reply});
            appendOchMsg('assistant', reply);
            showOshiroDialog(reply, emotion);
        }).catch(function() {
            if (btn) btn.disabled = false;
            var fallback = '诶？信号好像不太好……稍等一下？';
            appendOchMsg('assistant', fallback);
            showOshiroDialog(fallback, '不安');
        });
    }
