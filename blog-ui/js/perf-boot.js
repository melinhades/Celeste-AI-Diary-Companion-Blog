/**
 * 首屏守卫（perf-boot）
 *
 * 问题：各页 <audio autoplay> 或 DOM 就绪即 play()，浏览器会在首屏绘制阶段
 *       就拉取 2~5MB 的 BGM，和 HTML/CSS/字体抢同一条带宽。
 *
 * 做法：在业务脚本之前同步执行，把音频播放「扣押」到首屏完成之后。
 *   - 劫持 HTMLMediaElement.prototype.play：首屏未完成时排队，不真正拉流
 *   - 起播改由 data-autoplay 声明（HTML 里不再留 autoplay，避免解析期预载）
 *   - load 事件 + 两次 rAF（确保首屏已绘制）后统一放行，6s 超时兜底
 *   - 用户切到后台时立即放行，避免排队任务永远不执行
 *
 * 两个必须守住的细节：
 *   1) 排队期间返回的是「真实结果」的 Promise。业务代码常用 play().then() 判断
 *      是否播成功再决定移除兜底的手势监听，返回假成功会造成永久静音。
 *   2) 原本靠 autoplay 属性起播的页面，属性没了必须有人补播，否则再也没有声音。
 *      所以元素在放行时被统一 play 一次（已在播的重复调用无害）。
 */
(function () {
    'use strict';
    if (window.PerfBoot && window.PerfBoot.version) return;

    var QUEUE = [];
    var LAZY_AUTOPLAY = [];
    var released = false;
    var origPlay = window.HTMLMediaElement && window.HTMLMediaElement.prototype.play;

    function release() {
        if (released) return;
        released = true;

        var list = QUEUE.splice(0);
        for (var i = 0; i < list.length; i++) {
            try { list[i](); } catch (e) { /* 单个失败不影响其余 */ }
        }

        for (var j = 0; j < LAZY_AUTOPLAY.length; j++) {
            (function (el) {
                if (!el || !el.isConnected) return;
                try {
                    var p = origPlay.call(el);
                    // 首次访问站点时自动播放常被策略拦截，挂一次性手势监听续上，
                    // 否则「静音进入、之后再也不响」，用户会以为页面坏了。
                    if (p && p.catch) p.catch(function () {
                        var retry = function () {
                            document.removeEventListener('pointerdown', retry, true);
                            document.removeEventListener('keydown', retry, true);
                            try {
                                var q = origPlay.call(el);
                                if (q && q.catch) q.catch(function () { /* 再次失败就交给页面自己的逻辑 */ });
                            } catch (e) { /* 元素已失效 */ }
                        };
                        document.addEventListener('pointerdown', retry, true);
                        document.addEventListener('keydown', retry, true);
                    });
                } catch (e) { /* 元素状态异常，忽略 */ }
            })(LAZY_AUTOPLAY[j]);
        }
        LAZY_AUTOPLAY.length = 0;
    }

    // 首屏判定：load 之后连续两帧，确保样式与首屏内容都已提交绘制
    function armRelease() {
        if (document.readyState === 'complete') {
            requestAnimationFrame(function () { requestAnimationFrame(release); });
        } else {
            window.addEventListener('load', function () {
                requestAnimationFrame(function () { requestAnimationFrame(release); });
            }, { once: true });
        }
        setTimeout(release, 6000);          // 兜底：资源卡住时别把声音永久扣住
        document.addEventListener('visibilitychange', function () {
            if (document.hidden) release();  // 切后台立刻放行，回来时音乐已就位
        });
    }

    if (origPlay) {
        window.HTMLMediaElement.prototype.play = function () {
            var el = this;
            if (released) return origPlay.apply(el, arguments);
            return new Promise(function (resolve, reject) {
                QUEUE.push(function () {
                    var p = origPlay.apply(el, []);
                    if (p && p.then) p.then(resolve, reject);
                    else resolve();
                });
            });
        };
    }

    function remember(el) {
        if (LAZY_AUTOPLAY.indexOf(el) === -1) LAZY_AUTOPLAY.push(el);
        el.removeAttribute('autoplay');
    }

    // 收集 data-autoplay（HTML 里已把 autoplay 改成它，解析期不会触发预载）
    function collect(root) {
        var list = (root || document).querySelectorAll('[data-autoplay]');
        for (var i = 0; i < list.length; i++) remember(list[i]);
    }
    collect(document);

    // 动态插入的媒体：解析期摘不掉 autoplay 的情况在这里兜底
    if (window.MutationObserver) {
        var mo = new MutationObserver(function (records) {
            for (var i = 0; i < records.length; i++) {
                var added = records[i].addedNodes;
                for (var j = 0; j < added.length; j++) {
                    var n = added[j];
                    if (n.nodeType !== 1) continue;
                    if (n.hasAttribute && n.hasAttribute('autoplay')) remember(n);
                    else if (n.querySelectorAll) collect(n);
                }
            }
        });
        mo.observe(document.documentElement, { childList: true, subtree: true });
    }

    // 省流 / 弱网：给 <html> 挂标记，样式层可据此关掉装饰性动画
    try {
        var conn = navigator.connection || navigator.mozConnection || navigator.webkitConnection;
        if (conn) {
            var slow = conn.saveData || /(^|-)2g$/.test(conn.effectiveType || '');
            if (slow) document.documentElement.classList.add('saver-mode');
        }
    } catch (e) { /* 老浏览器没有 Network Information API */ }

    armRelease();

    window.PerfBoot = {
        version: '20261128a',
        flush: release,
        isReleased: function () { return released; },
        collect: collect
    };
})();
