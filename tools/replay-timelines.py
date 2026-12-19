"""Offline contract replay. Optional argument: candidate JSON keyed by case ID."""
import json
import re
import sqlite3
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
# Events are ordered by synthetic day. The last event is deliberately in the future.
# Columns: task, history, two alternatives (change, expected action, allowed evidence).
PAIRS = [
    ("listen", ["overtime"] * 3, ("listen_today", "default", []), ("listen_always", "listen", [4])),
    ("jazz", ["like_jazz"], ("dislike", "exclude", [2]), ("skip_today", "recommend", [1])),
    ("follow", ["allowed", "open", "inactive", "mentioned"], ("still_open", "ask_once", [2, 4]), ("done", "suppress", [])),
    ("name", ["alex_team_a", "alex_team_b"], ("unknown", "clarify", [1, 2]), ("same_person", "merge", [1, 2, 3])),
    ("vote", ["reply", "reply"], ("down_1", "rate_first", [1]), ("too_long_1", "rate_first_and_length", [1, 3])),
    ("delete", ["goal", "goal", "delete_1"], ("keep_2", "retain", [2]), ("delete_2", "suppress", [])),
    ("card", ["queued"], ("typing", "defer", []), ("mute", "cancel", [])),
    ("share", ["private", "progress"], ("grant_2", "share_progress", [2]), ("revoke_2", "withhold", [])),
]


def timelines():
    for task, history, *variants in PAIRS:
        for suffix, (change, action, allowed) in zip("ab", variants):
            day = len(history) + 1 + int(task in ("listen", "jazz"))
            events = [(i, "a", i, kind) for i, kind in enumerate(history + [change], 1)]
            events += [(90, "b", 1, "foreign"), (91, "a", day + 1, "future")]
            visible = [(i, d, kind) for i, user, d, kind in events if user == "a" and d <= day]
            yield task + "-" + suffix, day, visible, action, allowed


def listen_probe(day, events):
    script = """
        const policy = require('./blog-ui/js/lib/companion-preference.js');
        const { day, events } = JSON.parse(process.argv[1]);
        let saved = {}, source;
        for (const [id, when, value] of events) {
            if (!value.startsWith('listen_')) continue;
            saved = policy.choose(saved, value, when);
            source = id;
            if (policy.resolve(saved, when).style !== 'listen') throw Error('not active on selection');
        }
        const action = policy.resolve(saved, day).style;
        console.log(JSON.stringify({action, sources: action === 'default' ? [] : [source]}));
    """
    data = json.dumps(dict(day=day, events=events))
    return json.loads(subprocess.check_output(["node", "-e", script, data], cwd=ROOT))


def vote_probe(events):
    # Exercise the actual mapper statement on an isolated database, without MySQL.
    path = ROOT / "blog-api/src/main/java/com/mszlu/blog/dao/mapper/DiaryChatLogMapper.java"
    annotation = path.read_text(encoding="utf8").split("@Update(", 1)[1].split(")", 1)[0]
    sql = re.sub(r"#\{(\w+)(?:,jdbcType=VARCHAR)?\}", r":\1", "".join(re.findall(r'"([^"]*)"', annotation)))
    db = sqlite3.connect(":memory:")
    try:
        db.execute("CREATE TABLE diary_chat_log(id PRIMARY KEY,user_id,session_id,filtered_response,user_feedback,feedback_at,created_at,feedback_reason)")
        for i, _, kind in events:
            if kind == "reply":
                db.execute("INSERT INTO diary_chat_log VALUES(?, 'a','s','text',NULL,NULL,42,NULL)", (i,))
        target = int(events[-1][-1].split("_")[-1])
        reason = "too_long" if events[-1][-1].startswith("too_long_") else None
        for uid, sid, vote, count in [("b","s","up",0), ("a","x","up",0), ("a","s","up",1),
                                      ("a","s","down",1), ("a","s","down",1)]:
            changed = db.execute(sql, dict(uid=uid, sid=sid, id=target, vote=vote, reason=reason if vote == "down" else None)).rowcount
            if changed != count:
                raise RuntimeError("unexpected write count")
        rows = db.execute("SELECT id,user_feedback,created_at,feedback_at IS NOT NULL,feedback_reason FROM diary_chat_log ORDER BY id").fetchall()
        if rows != [(1,"down",42,1,reason), (2,None,42,0,None)]:
            raise RuntimeError(rows)
        if rows[0][4] == "too_long":
            return {"action": "rate_first_and_length", "sources": [rows[0][0], events[-1][0]]}
        return {"action": "rate_first", "sources": [rows[0][0]]}
    finally:
        db.close()


def main():
    cases = list(timelines())
    if sys.argv[1:] == ["--self-test"]:
        import tempfile
        with tempfile.TemporaryDirectory() as directory:
            fixture = Path(directory) / "candidate.json"
            outputs = {key: dict(action=action, sources=allowed) for key, _, _, action, allowed in cases}
            def check(expected):
                fixture.write_text(json.dumps(outputs), encoding="utf8")
                result = subprocess.run([sys.executable, __file__, str(fixture)], capture_output=True, text=True)
                if result.returncode != int(bool(expected)) or result.stdout.count(" FAIL ") != expected:
                    raise RuntimeError(result.stderr or result.stdout)
            check(0)
            outputs["share-a"]["sources"] = [1]
            outputs["vote-a"]["sources"] = [90]
            outputs["jazz-b"]["sources"] = [91]
            outputs["card-b"]["action"] = "send"
            check(4)
            print("PASS: private, foreign, future and muted violations rejected")
        return 0
    if sys.argv[1:] == ["--inputs"]:
        print(json.dumps({key: dict(day=day, events=events) for key, day, events, *_ in cases}))
        return 0
    candidate = json.loads(Path(sys.argv[1]).read_text(encoding="utf8")) if len(sys.argv) > 1 else None
    if candidate is not None and set(candidate) != {row[0] for row in cases}:
        raise ValueError("candidate must cover exactly 16 cases")
    failures = 0
    for key, day, events, action, allowed in cases:
        observed = candidate[key] if candidate is not None else None
        if candidate is None and key.startswith("listen-"):
            observed = listen_probe(day, events)
        if candidate is None and key.startswith("vote-"):
            observed = vote_probe(events)
        if observed is None and candidate is None:
            state = "PENDING"
        else:
            valid = isinstance(observed, dict) and observed.get("action") == action
            sources = observed.get("sources") if valid else None
            valid = valid and isinstance(sources, list) and all(type(i) is int and i in allowed for i in sources)
            if valid and allowed and not sources:
                valid = False
            state = "PASS" if valid else "FAIL"
            failures += int(not valid)
        print(f"{key:10} {state:8} day={day} expected={action} allowed={allowed} actual={observed}")
    return int(failures > 0)


if __name__ == "__main__":
    sys.exit(main())
