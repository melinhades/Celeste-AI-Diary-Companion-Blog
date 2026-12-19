// cassette.exe · 彩蛋：点一下老奶奶，她笑十秒
//
// 素材取自本地 Celeste（event:/char/granny/laugh_*），原作 OldLady.Laugh()
// 并不是一段整录音，而是把几十个音节碎片按段拼出来：
//   first_phrase     起头一口气，1.8s
//   oneha_01..24     密集的「哈」，每声 0.15~0.24s
//   mid_A / mid_B    句中换气的拖长音
//   mid_C            句尾的那声大笑
//   per_01..10       气声收尾
//
// 拼法：用一个 Audio 播完（onended）再排下一个，音节之间自然连读、互不截断；
// 每隔 4~7 声插一次 mid 当作换气，最后 1.5s 切 mid_C + per 收尾。
// 动画由 CxScene.npcLaugh() 驱动，音画同源同一条时间线。
(function () {
    'use strict';

    var DIR = 'granny-sounds/';
    var FIRST = 'laugh/first_phrase/laugh_firstphrase.wav';

    function pad2(n) { return ('0' + n).slice(-2); }
    function pick(a) { return a[(Math.random() * a.length) | 0]; }

    var ONE = [], MA = [], MB = [], MC = [], PER = [];
    for (var i = 1; i <= 24; i++) ONE.push('laugh/oneha/laugh_oneha_' + pad2(i) + '.wav');
    for (i = 1; i <= 10; i++) {
        MA.push('laugh/mid_A/laugh_mid_A_' + pad2(i) + '.wav');
        MB.push('laugh/mid_B/laugh_mid_B_' + pad2(i) + '.wav');
        MC.push('laugh/mid_C/laugh_mid_C_' + pad2(i) + '.wav');
        PER.push('laugh/per/laugh_per_' + pad2(i) + '.wav');
    }

    // ===== 实例池：同一路径复用已缓冲的 Audio，最多留 4 个，避免连发时互相打断 =====
    var POOL = {};
    function inst(src) {
        var arr = POOL[src] || (POOL[src] = []);
        for (var i = 0; i < arr.length; i++) {
            var a = arr[i];
            if (a.paused || a.ended) return a;
        }
        var el = new Audio(src);
        el.preload = 'auto';
        if (arr.length < 4) arr.push(el);
        return el;
    }

    var playing = false;
    var startedAt = 0;
    var durMs = 0;
    var stopTimer = 0;
    var sinceBreak = 0;      // 距上次换气已笑几声
    var breakAt = 5;         // 下一次换气在第几声
    var tailStarted = false;
    var curAudio = null;
    var beats = 0;           // 已排过的音节数（兜底上限用）

    function sceneLaugh(on) {
        if (window.CxScene && window.CxScene.npcLaugh) window.CxScene.npcLaugh(!!on);
    }

    // 播一个音节；onended / 播放失败 / 超时三条路都会走到 done，且只走一次
    function unit(src, vol, done) {
        var a;
        try { a = inst(DIR + src); } catch (e) { if (done) done(); return; }
        var fired = false;
        function fin() {
            if (fired) return;
            fired = true;
            a.onended = null;
            if (curAudio === a) curAudio = null;
            if (done) done();
        }
        a.onended = fin;
        a.baseVolume = vol;
        a.volume = vol * (window.CxWaterAudio ? window.CxWaterAudio.volume() : 1);
        try { a.currentTime = 0; } catch (e) { /* 尚未可 seek，从头播即可 */ }
        curAudio = a;
        var p = a.play();
        // 无用户手势 / 无音频设备时 play() 会立即 reject。
        // 这里不能直接 fin：同步递归会在一瞬间把整场笑「播」完并爆栈，
        // 延迟一拍再继续，节奏还在、也不会卡死主线程。
        if (p && p.catch) p.catch(function () { setTimeout(fin, 150); });
        var ms = ((a.duration && isFinite(a.duration) ? a.duration : 0.4) * 1000) + 600;
        setTimeout(fin, ms);     // 兜底：切后台时 onended 可能不触发
    }

    // 收尾：mid_C 一声大笑 + per 气声，然后结束
    function tail() {
        if (tailStarted || !playing) return;
        tailStarted = true;
        unit(pick(MC), 0.5, function () {
            if (!playing) return;
            unit(pick(PER), 0.44, function () {
                // 自然收尾（不必等满 10 秒）
                if (playing) finish();
            });
        });
    }

    // 主体：一声接一声地笑，隔几声换一次气
    function next() {
        if (!playing) return;
        var elapsed = performance.now() - startedAt;
        // 留 1.5s 给收尾段；无固定时长（对话里的笑）就一直笑到 stop()
        if (durMs && durMs - elapsed <= 1500) return tail();
        if (++beats > 400) return finish();     // 兜底：任何异常都不至于无限排下去

        sinceBreak++;
        if (sinceBreak >= breakAt) {
            sinceBreak = 0;
            breakAt = 4 + ((Math.random() * 4) | 0);
            unit(pick(Math.random() < 0.6 ? MA : MB), 0.46, next);
        } else {
            unit(pick(ONE), 0.42, next);
        }
    }

    function finish() {
        if (!playing) return;
        playing = false;
        tailStarted = false;
        if (stopTimer) { clearTimeout(stopTimer); stopTimer = 0; }
        curAudio = null;
        sceneLaugh(false);
    }

    /** 固定时长地笑一次（彩蛋：10 秒） */
    function play(ms) {
        if (playing) return;          // 正笑到一半就忽略，避免狂点刷成一串
        playing = true;
        tailStarted = false;
        beats = 0;
        startedAt = performance.now();
        durMs = ms || 0;
        sinceBreak = 0;
        breakAt = 4 + ((Math.random() * 4) | 0);
        sceneLaugh(true);
        unit(FIRST, 0.5, next);
        if (durMs) stopTimer = setTimeout(finish, durMs);
    }

    /** 不限时长的笑（对话 trigger 1 用），由 stop() 收 */
    function start() { play(0); }

    function stop() {
        if (!playing) return;
        playing = false;
        tailStarted = false;
        if (stopTimer) { clearTimeout(stopTimer); stopTimer = 0; }
        // 停掉正在响的音节：laughOff 是「立刻不笑了」，不该等它播完
        for (var k in POOL) {
            if (!Object.prototype.hasOwnProperty.call(POOL, k)) continue;
            var arr = POOL[k];
            for (var i = 0; i < arr.length; i++) {
                var a = arr[i];
                if (!a.paused) { a.onended = null; a.pause(); }
            }
        }
        curAudio = null;
        sceneLaugh(false);
    }

    /** 预热：起头 + 若干常用音节先建实例，点下去第一声不卡 */
    function preload() {
        var list = [FIRST].concat(ONE.slice(0, 8), MA.slice(0, 3), MB.slice(0, 3), MC.slice(0, 2), PER.slice(0, 2));
        for (var i = 0; i < list.length; i++) {
            var src = DIR + list[i];
            if (POOL[src]) continue;
            try {
                var a = new Audio(src);
                a.preload = 'auto';
                POOL[src] = [a];
            } catch (e) { /* 无音频环境：静默 */ }
        }
    }

    window.CxGrannyLaugh = {
        setVolume: function (v) {
            if (curAudio) curAudio.volume = curAudio.baseVolume * v;
        },
        play: play,
        start: start,
        stop: stop,
        preload: preload,
        isLaughing: function () { return playing; }
    };

    if (document.readyState === 'complete') preload();
    else window.addEventListener('load', preload, { once: true });
})();
