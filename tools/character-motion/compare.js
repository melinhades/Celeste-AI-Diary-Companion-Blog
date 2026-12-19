// node tools/character-motion/compare.js <trusted local Celeste install directory>
// Streams measurements through a pipe. No game binaries or replay files are copied.
const assert = require('node:assert/strict');
const { execFileSync } = require('node:child_process');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const vm = require('node:vm');

if (process.platform !== 'win32' || !process.argv[2]) {
    throw new Error('Windows .NET Framework required. Pass the game folder containing orig and Content.');
}
const root = path.resolve(process.argv[2]);
const compiler = path.join(process.env.SystemRoot, 'Microsoft.NET', 'Framework64', 'v4.0.30319', 'csc.exe');
const window = {};
vm.runInNewContext(fs.readFileSync(path.join(__dirname, '../../blog-ui/js/celeste-character.js'), 'utf8'), { window });
const makePlayer = () => new window.CelesteCharacter.Character({}, { update() {}, setColor() {} }, { fidgets: false });

// Independent input distances. Include exact ties, direction changes, wall
// contact on just one axis, and large moves crossing one-pixel blockers.
const moves = [[0.5, -0.5], [1, -1], [-1, 1], [-0.5, 0.5], [40, 0.25], [-40, 40], [0.125, -42]];
for (let i = 0; i < 240; i++) {
    moves.push([Math.sin(i / 8) * 4.5, Math.cos(i / 13) * 3.75].map(Math.fround));
}

function reference() {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'blog-motion-'));
    const exe = path.join(dir, 'Reference.exe');
    try {
        execFileSync(compiler, ['/nologo', '/out:' + exe,
            '/r:' + path.join(root, 'orig', 'FNA.dll'), '/r:' + path.join(root, 'orig', 'Celeste.exe'),
            path.join(__dirname, 'Reference.cs')], { cwd: dir, stdio: 'inherit', windowsHide: true });
        return execFileSync(exe, [root], { cwd: dir, windowsHide: true, encoding: 'utf8',
            input: moves.map(pair => pair.join(' ')).join('\n'), stdio: ['pipe', 'pipe', 'inherit'] });
    } finally {
        if (fs.existsSync(exe)) fs.unlinkSync(exe);
        fs.rmdirSync(dir);
    }
}

const actor = makePlayer();
actor.y = -15;
actor.setWallCollideFn((edge, y, dir) => edge * dir > 16 && edge * dir <= 17 ? dir * 16 : null);
actor.setCeiling((x, y) => y - 11 < -40 && y - 11 >= -41 ? -40 : null);
actor.setGround(() => 0);
const player = makePlayer();
let count = 0, clip = 0, exact = 0, maxX = 0, maxY = 0;
for (const line of reference().trim().split(/\r?\n/)) {
    const [kind, ...fields] = line.split(' ');
    const values = fields.map(Number);
    if (kind === 'actor') {
        const [dx, dy] = moves[count];
        const hx = actor.moveH(dx), hy = actor.moveV(dy);
        const actual = [actor.x, actor.y, actor.remainder.x, actor.remainder.y, +hx, +hy];
        assert.deepEqual(actual, values.map(Math.fround), 'actor mismatch at step ' + count);
        count++;
    } else if (kind === 'clip') {
        // The tutorial records positions but no inputs. This is a hypothesis,
        // starting at rest with zero subpixel remainder, not a captured key log.
        const [i, x, y] = values;
        const input = { jumpPressed: i === 28 || i === 67, jumpHeld: i < 58 || i >= 67,
            right: i >= 51, down: i >= 58 && i < 67, dashPressed: i === 58 };
        player.update(1 / 60, input);
        // No new replay record is written on the three frozen ticks.
        if (i === 58) for (let j = 0; j < 3; j++) player.update(1 / 60, { right: true, down: true });
        maxX = Math.max(maxX, Math.abs(player.x - x));
        maxY = Math.max(maxY, Math.abs(player.y - y));
        if (player.x === x && player.y === y) exact++;
        clip++;
    }
}
assert.equal(count, moves.length);
assert.equal(clip, 58);
console.log('Actor.MoveH/V exact steps:', count);
console.log('Tutorial positions (inferred inputs):', { clip, exact, maxX, maxY });
assert.ok(maxX <= 1 && maxY <= 1, 'tutorial drift exceeds one pixel');
