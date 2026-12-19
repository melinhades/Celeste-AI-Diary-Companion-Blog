// Run with node --test blog-ui/tests/character-movement.test.js
const { test } = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const vm = require('node:vm');

// Exercise the shipped controller and sprite state machine without loading art.
const window = {};
vm.runInNewContext(readFileSync(require.resolve('../js/celeste-character.js'), 'utf8'), { window });
const { Character, ST, createFixedStep } = window.CelesteCharacter;
const dt = 1 / 60;
const grab = { grabHeld: true };
const jump = { jumpPressed: true, jumpHeld: true };
const dash = { dashPressed: true, dashHeld: true };

function player() {
    return new Character({}, { update() {}, setColor() {} }, { fidgets: false });
}

function step(m, n, input = {}) {
    for (let i = 0; i < n; i++) m.update(dt, input);
}

// A wall at x = ±4. Match the actual callbacks: body center vs leading edge.
function atWall(dir = 1, top = -200) {
    const m = player();
    m.y = -50;
    m.onGround = false;
    m.facing = dir;
    m.setWallAt((x, y, side) => side === dir && x * dir >= 0 && y > top ? 4 * dir : null);
    m.setWallCollideFn((edge, y, side) => side === dir && edge * dir > 4 && y > top ? 4 * dir : null);
    return m;
}

test('30/60/120/144 Hz and uneven rendering give the same per-tick trajectory', () => {
    function trace(deltas) {
        const m = player(), frames = [];
        const advance = createFixedStep(t => {
            const f = frames.length;
            m.update(t, { right: f < 35, left: f >= 35, jumpPressed: f === 8,
                jumpHeld: f >= 8 && f < 17, dashPressed: f === 21, up: f >= 21 && f < 27 });
            frames.push([m.x, m.y, m.vx, m.vy, m.state, m.dashes]);
        });
        deltas.forEach(advance);
        return frames;
    }
    const reference = trace(Array(60).fill(dt));
    assert.equal(reference.length, 60);
    for (const hz of [30, 120, 144]) assert.deepEqual(trace(Array(hz).fill(1 / hz)), reference);
    assert.deepEqual(trace(Array(20).fill([0.01, 0.04]).flat()), reference);
    let count = 0;
    createFixedStep(() => count++)(5);
    assert.equal(count, 3);
});

test('jump height depends on hold, not key repeat', () => {
    function height(held) {
        const m = player();
        step(m, 1, jump);
        let peak = -m.y;
        let landings = 0;
        for (let i = 0; i < 60; i++) {
            const airborne = !m.onGround;
            step(m, 1, { jumpHeld: held });
            peak = Math.max(peak, -m.y);
            if (airborne && m.onGround) landings++;
        }
        assert.equal(landings, 1);
        assert.equal(m.onGround, true);
        return peak;
    }
    const m = player();
    step(m, 1, jump);
    step(m, 10, { jumpHeld: true });
    assert.equal(m.vy, -105);
    assert.equal(height(false), 7);
    // Vanilla tutorial: the first jump rises 27 whole pixels.
    assert.equal(height(true), 27);
});

test('coyote time starts at the ledge and cannot grant a second jump', () => {
    for (const delay of [4, 7]) {
        const m = player();
        m.setGround(x => x <= 0 ? 0 : 100);
        step(m, 1, { right: true });
        assert.equal(m.x, 0);
        assert.equal(m.onGround, true);
        step(m, 1, { right: true });
        assert.equal(m.x, 1);
        assert.equal(m.onGround, false);
        step(m, delay);
        step(m, 1, jump);
        assert.equal(m.vy < 0, delay === 4);
        step(m, 1, { jumpHeld: false });
        const vy = m.vy;
        step(m, 1, jump);
        assert.ok(m.vy > vy);
    }
});

test('jump just before landing fires once, release cancels the pending press', () => {
    for (const held of [true, false]) {
        const m = player();
        m.y = -1; m.vy = 90; m.onGround = false;
        step(m, 1, jump);
        assert.equal(m.onGround, true);
        step(m, 1, { jumpHeld: held });
        assert.equal(m.vy, held ? -105 : 0);
        assert.equal(m.jumpBufferTimer, 0);
    }
});

test('dash waits for refill, expires after 80 ms, and never repeats on hold', () => {
    for (const delay of [4, 5]) {
        const m = player();
        m.onGround = false; m.y = -100; m.dashes = 0;
        step(m, 1, Object.freeze(dash));
        step(m, delay - 1, { dashHeld: true });
        m.dashes = 2;
        step(m, 1, { dashHeld: true });
        assert.equal(m.dashes, delay === 4 ? 1 : 2);
        step(m, 20, { dashHeld: true });
        assert.equal(m.dashes, delay === 4 ? 1 : 2);
    }
});

test('three complete freeze ticks, then diagonal aim without explicit aim axes', () => {
    const m = player();
    step(m, 1, dash);
    step(m, 3, { right: true });
    assert.deepEqual([m.x, m.y, m.vx, m.vy], [0, 0, 0, 0]);
    step(m, 1, { left: true, up: true });
    assert.ok(Math.abs(Math.hypot(m.vx, m.vy) - 240) < 1e-6);
    assert.ok(m.vx === m.vy && m.vx < 0);
});

test('jump during freeze survives into super and hyper', () => {
    for (const down of [false, true]) {
        const m = player();
        step(m, 1, dash);
        step(m, 2);
        step(m, 1, jump);
        step(m, 2, { jumpHeld: true, right: true, down });
        assert.equal(m.state, ST.Normal);
        assert.deepEqual([m.vx, m.vy], down ? [325, -52.5] : [260, -105]);
    }
});

test('grab brakes the fall, waits, holds still and can descend on both walls', () => {
    for (const dir of [-1, 1]) {
        const m = atWall(dir);
        m.vy = 100;
        step(m, 1, grab);
        assert.equal(m.vy, 20);
        step(m, 5, { ...grab, up: true });
        assert.equal(m.stamina, 110);
        step(m, 30, grab);
        assert.equal(m.state, ST.Climb);
        assert.equal(m.vy, 0);
        const before = m.stamina;
        step(m, 6, { ...grab, down: true });
        assert.equal(m.vy, 80);
        assert.equal(m.stamina, before);
        step(m, 45, { ...grab, down: true });
        assert.equal(m.y, 0);
        assert.equal(m.vy, 0);
    }
});

test('a tired player cannot regrab and holding up only hops at the lip', () => {
    const m = atWall(1, -64);
    m.stamina = 19;
    step(m, 1, grab);
    assert.equal(m.state, ST.Normal);
    m.stamina = 110;
    step(m, 1, grab);
    for (let i = 0; i < 40 && m.state === ST.Climb; i++) step(m, 1, { ...grab, up: true });
    assert.equal(m.vy, -120);
    assert.equal(m.vx, 0);
    step(m, 5);
    assert.ok(m.x > 0 && m.y < -64);
});

test('neutral climb jump is vertical, early reversal refunds stamina, late reversal does not', () => {
    for (const delay of [0, 14]) {
        const m = atWall();
        step(m, 1, grab);
        step(m, 1, { ...grab, ...jump });
        assert.deepEqual([m.vx, m.vy, m.stamina], [0, -105, 82.5]);
        step(m, delay, { jumpHeld: true });
        step(m, 2, { left: true, jumpHeld: true });
        assert.equal(m.stamina, delay ? 82.5 : 110);
        assert.equal(m.vx < -90, !delay);
    }
});

test('neutral and directional wall jumps have different steering locks', () => {
    for (const right of [true, false]) {
        const m = atWall();
        step(m, 1, { ...jump, right });
        assert.equal(m.vx, -130);
        step(m, 1, { right: true });
        assert.equal(m.facing, right ? -1 : 1);
    }
    const m = atWall();
    step(m, 1, grab);
    step(m, 1, { ...jump, left: true });
    assert.deepEqual([m.vx, m.stamina], [-130, 110]);
});

test('vertical dash can bounce off either wall, and a grab alone does not cancel it', () => {
    for (const side of [-1, 1]) {
        const m = atWall(side);
        step(m, 1, { ...dash, up: true });
        step(m, 5, { ...grab, up: true });
        assert.equal(m.state, ST.Dash);
        step(m, 1, jump);
        assert.deepEqual([m.state, m.vx, m.vy], [ST.Normal, -170 * side, -160]);
    }
});

test('floor snap makes a near-ground horizontal dash jumpable only within 3 px', () => {
    for (const gap of [3, 4]) {
        const m = player();
        m.y = -gap; m.onGround = false;
        step(m, 1, dash);
        assert.equal(m.onGround, false, 'aim is still undecided on the freeze trigger');
        assert.equal(m.y, -gap);
        step(m, 4, { right: true });
        assert.equal(m.onGround, gap === 3);
        step(m, 1, jump);
        assert.equal(m.vx, gap === 3 ? 260 : 240);
    }
});

test('simple scenes distinguish a flat floor, a wall slide and a distant wall', () => {
    const m = player();
    step(m, 1);
    assert.equal(m.anim, 'idle');
    const slider = atWall();
    step(slider, 5, { right: true });
    assert.equal(slider.wallSlideDir, 1);
    assert.ok(slider.vy < 30);
    const far = player();
    far.setWallAt(() => 9);
    assert.equal(far.wallCheck(1), false);
    step(far, 1, grab);
    assert.equal(far.state, ST.Normal);
});

test('dash into a wall from a gap stops, clears a lip or enters a dream block', () => {
    for (const kind of ['solid', 'lip', 'dream']) {
        const m = atWall(1, kind === 'lip' ? -52 : -200);
        m.x = -3;
        m.dreamDashEnabled = kind === 'dream';
        m.setDreamBlockFn(x => x > 0 ? {} : null);
        step(m, 1, dash);
        step(m, 4, { right: true });
        if (kind === 'dream') assert.equal(m.state, ST.DreamDash);
        if (kind === 'solid') assert.deepEqual([m.x, m.y, m.vx], [0, -50, 0]);
        if (kind === 'lip') assert.deepEqual([m.x, m.y, m.vx], [1, -52, 240]);
    }
});

test('reset discards pending inputs and steering locks', () => {
    const m = player();
    m.freezeTimer = 0.05;
    m.forceMoveXTimer = 0.16;
    step(m, 1, { ...jump, ...dash });
    m.resetMovementInput();
    step(m, 2, { jumpHeld: true, dashHeld: true });
    assert.deepEqual([m.state, m.vy, m.dashes, m.forceMoveXTimer], [ST.Normal, 0, 1, 0]);
});

test('subpixels round ties to even on both axes, remain independent and reset on respawn', () => {
    const m = player();
    m.y = -10;
    m.moveH(0.5);
    m.moveV(-0.5);
    assert.deepEqual([m.x, m.y, m.remainder.x, m.remainder.y], [0, -10, 0.5, -0.5]);
    m.moveH(1);
    m.moveV(-1);
    assert.deepEqual([m.x, m.y, m.remainder.x, m.remainder.y], [2, -12, -0.5, 0.5]);
    m.resetMovementInput();
    assert.deepEqual([m.remainder.x, m.remainder.y], [0, 0]);
});

test('fast movement cannot skip a 1px wall or ceiling, even on a fractional reversal', () => {
    for (const dir of [-1, 1]) {
        const m = player();
        m.y = -5;
        m.setWallCollideFn(edge => edge * dir === 9 ? dir * 8 : null);
        m.setCeiling((x, y) => y === -10 ? -20 : null);
        m.moveV(0.375);
        assert.equal(m.moveH(15.25 * dir), true);
        assert.deepEqual([m.x, m.remainder.x, m.remainder.y], [4 * dir, 0, 0.375]);
        assert.equal(m.moveV(-20), true);
        assert.deepEqual([m.y, m.remainder.y], [-9, 0]);
        m.moveH(-dir * 0.625);
        assert.equal(m.x, 3 * dir);
    }
});

test('both hand and head probes support the grip, and a low ceiling blocks the hop', () => {
    for (const dir of [-1, 1]) {
        const m = atWall(dir);
        for (const height of [-57, -61]) {
            m.setSolidPoint((x, y) => x === (dir > 0 ? 4 : -5) && y === height);
            assert.equal(m.slipCheck(dir), false);
        }
        m.setSolidPoint(() => false);
        // Start with 2px clearance. Slipping during the grab adds another 2px.
        m.setCeiling((x, y) => y - 11 < -63 ? -63 : null);
        step(m, 1, grab);
        step(m, 6, { ...grab, up: true });
        assert.equal(m.state, ST.Climb);
        assert.ok(m.vy >= 0);
    }
});

test('a low ceiling prevents a horizontal dash from slipping over a corner', () => {
    const m = atWall(1, -52);
    m.x = -3;
    m.setCeiling((x, y) => y < -51 ? -62 : null);
    step(m, 1, dash);
    step(m, 4, { right: true });
    assert.deepEqual([m.x, m.y, m.vx], [0, -50, 0]);
});

test('jump inherits platform momentum with a cap and a short grace window', () => {
    for (const [dx, dy, wait, vx, vy] of [
        [40, -60, 5, 40, -165], [-400, -300, 0, -250, -235],
        [0, 80, 0, 0, -105], [80, -50, 10, 0, -105]
    ]) {
        const m = player();
        m.setLiftSpeed(dx, dy);
        step(m, wait);
        step(m, 1, jump);
        assert.deepEqual([m.vx, m.vy, m.varJumpSpeed], [vx, vy, vy]);
    }
});
