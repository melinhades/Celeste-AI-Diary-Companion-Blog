#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
提示词评测差分：比对两次运行的 jsonl，回答「这次改动到底改了什么」。

为什么需要它
------------
PromptEvalRecorder 会为每次模型调用写一行 JSONL，但一行 JSONL 本身没有意义——
「这次 latencyMs 是 3200」既不说明好坏，也不说明有没有变化。要判断一次提示词改动
是好是坏，必须把两次运行按用例对齐，逐例看四件事：

1. promptHash 变没变  —— 变了才说明改动真的作用到了这条用例上（没变就别指望输出会变）
2. status 变没变      —— OK 变 EMPTY/ERROR 是硬回归，权重最高
3. output 变没变      —— 同一个 hash 下输出还不同，那是模型自带的抖动，不是改动的功劳
4. latency / token    —— 提示词变长最直接的代价，p50/p95 一起看，均值会被长尾带偏

第 3 条是这里最容易被忽略、也最关键的一点：
**先用同一份提示词跑两遍，量出噪声底**。之后任何改动带来的差异，只有明显超过
这个底噪才值得相信；没超过的，就是模型自己在抖。没有这个底，所有「改完好像更好了」
都是印象。

用法
----
    # 两次运行都在同一个目录（PromptEvalRecorder 的输出目录）
    python3 scripts/prompt-eval-diff.py --dir logs/prompt-eval --before before --after after

    # 也可以直接给两个文件
    python3 scripts/prompt-eval-diff.py --before a.jsonl --after b.jsonl

    # 自检：用内置夹具验证判定逻辑本身没坏
    python3 scripts/prompt-eval-diff.py --selftest

退出码：0 = 无回归；1 = 发现回归（OK→非 OK，或协议合格→不合格）；2 = 输入有问题
（脚本坏了和提示词坏了必须能分开，否则 CI 上分不清该修哪儿）。
"""

import argparse
import json
import sys
import tempfile
from pathlib import Path

# 终端里对比度足够、又不依赖颜色库的写法：直接用人能读的箭头
ARROW = "->"


# ============================ 读取 ============================

def load_jsonl(path):
    """读 JSONL。坏行不静默跳过——跳过就等于把「记录写坏了」伪装成「这条用例消失了」。"""
    path = Path(path)
    if not path.is_file():
        raise SystemExit("找不到文件: %s" % path)
    records = []
    bad = 0
    # utf-8-sig：Windows 上被记事本碰过的文件会带 BOM，json.loads 会直接炸
    with path.open("r", encoding="utf-8-sig") as f:
        for lineno, line in enumerate(f, 1):
            line = line.strip()
            if not line:
                continue
            try:
                records.append(json.loads(line))
            except json.JSONDecodeError as e:
                bad += 1
                print("  ! %s 第 %d 行不是合法 JSON: %s" % (path.name, lineno, e), file=sys.stderr)
    if bad:
        print("  ! %s 共 %d 行解析失败，这些记录不参与比对" % (path.name, bad), file=sys.stderr)
    return records


def load_verdict(path):
    """verdict.json 是可选输入：老格式的 run 没有它，没有就跳过协议通过率对比。"""
    path = Path(path)
    if not path.is_file():
        return None
    with path.open("r", encoding="utf-8-sig") as f:
        return json.load(f)


def resolve(name, directory):
    """--before 既可以是 runId 也可以是文件路径，这里统一成 (jsonl 路径, verdict 路径)。"""
    p = Path(name)
    if p.suffix == ".jsonl" or p.is_file():
        jsonl = p
        # 同目录下的 <stem>.verdict.json 视为它的判分结果
        verdict = p.with_name(p.name[: -len(".jsonl")] + ".verdict.json")
        return jsonl, verdict
    if directory:
        base = Path(directory) / name
        return base.with_name(name + ".jsonl"), base.with_name(name + ".verdict.json")
    raise SystemExit("给的是 runId 但没给 --dir，或者直接给 .jsonl 路径: %s" % name)


# ============================ 配对 ============================

def key_of(records):
    """
    给每条记录算配对键。
    caseId 为空说明这次调用不在任何评测用例上下文里（比如生产流量），
    此时只能用出现顺序做位置配对——脆弱，所以单独标出来并告警，
    不能假装它和带 caseId 的记录一样可靠。
    """
    keyed = []
    positional = {}
    weak = 0
    for rec in records:
        cid = (rec.get("caseId") or "").strip()
        step = rec.get("step") or 0
        if cid:
            keyed.append(((cid, step), rec))
        else:
            n = positional.get(step, 0) + 1
            positional[step] = n
            keyed.append((("__positional__", "%d#%d" % (step, n)), rec))
            weak += 1
    return keyed, weak


def by_key(records):
    keyed, weak = key_of(records)
    out = {}
    dup = []
    for k, rec in keyed:
        if k in out:
            dup.append(k)
            # 同一键出现多次：保留第一条，重复的单独报出来
            continue
        out[k] = rec
    return out, dup, weak


# ============================ 比较 ============================

def pct(values, p):
    """nearest-rank 百分位。样本少时也能给一个确定值，不会因为插值算出没出现过的延迟。"""
    if not values:
        return None
    s = sorted(values)
    if len(s) == 1:
        return s[0]
    idx = max(0, min(len(s) - 1, int(round(p / 100.0 * (len(s) - 1)))))
    return s[idx]


def first_diff(a, b, window=40):
    """定位第一处不同的字符位置并给出两侧片段——输出差异动辄几千字，全贴没人看。"""
    a = a or ""
    b = b or ""
    limit = min(len(a), len(b))
    i = 0
    while i < limit and a[i] == b[i]:
        i += 1
    start = max(0, i - window // 2)
    return i, a[start:start + window], b[start:start + window]


def classify(before, after):
    """
    把一对记录的变化归类。这一步是脚本的价值所在：
    同样是「输出变了」，promptHash 没变和变了是完全不同的结论。
    """
    sb = before.get("status")
    sa = after.get("status")
    hb = before.get("promptHash")
    ha = after.get("promptHash")
    ob = before.get("output")
    oa = after.get("output")

    if sb == "OK" and sa != "OK":
        return "REGRESS_STATUS"
    if sb != "OK" and sa == "OK":
        return "FIXED_STATUS"
    if hb != ha:
        return "PROMPT_CHANGED"
    if sb == "OK" and sa == "OK" and ob != oa:
        # 同一份提示词、两次都成功、输出还不一样 —— 这是模型抖动，是噪声底
        return "OUTPUT_NOISE"
    return "SAME"


def analyze(before_recs, after_recs, before_verd, after_verd):
    bmap, bdup, bweak = by_key(before_recs)
    amap, adup, aweak = by_key(after_recs)

    only_before = [k for k in bmap if k not in amap]
    only_after = [k for k in amap if k not in bmap]
    common = [k for k in bmap if k in amap]

    buckets = {"REGRESS_STATUS": [], "FIXED_STATUS": [], "PROMPT_CHANGED": [],
               "OUTPUT_NOISE": [], "SAME": []}
    pair_status = {}
    pair_chars = {}
    for k in common:
        buckets[classify(bmap[k], amap[k])].append(k)
        pair_status[k] = (bmap[k].get("status"), amap[k].get("status"))
        pair_chars[k] = (bmap[k].get("promptChars") or 0, amap[k].get("promptChars") or 0)

    # 模型抖动的幅度：同 hash 下有多少条输出不同、字符差异多大
    noise = []
    for k in buckets["OUTPUT_NOISE"]:
        i, fa, fb = first_diff(bmap[k].get("output"), amap[k].get("output"))
        noise.append((k, i, len(bmap[k].get("output") or ""), len(amap[k].get("output") or "")))

    lat_before = [r.get("latencyMs") for r in bmap.values() if r.get("latencyMs") is not None]
    lat_after = [r.get("latencyMs") for r in amap.values() if r.get("latencyMs") is not None]

    def token_sum(mp):
        known = 0
        unknown = 0
        for r in mp.values():
            v = r.get("promptTokens")
            if v is None:
                unknown += 1
            else:
                known += v
        return known, unknown

    tb, ub = token_sum(bmap)
    ta, ua = token_sum(amap)

    # 提示词长度变化：hash 变了但字数没变，说明是改了措辞而不是加内容
    char_before = sum((r.get("promptChars") or 0) for r in bmap.values())
    char_after = sum((r.get("promptChars") or 0) for r in amap.values())

    return {
        "counts": {
            "before_records": len(before_recs),
            "after_records": len(after_recs),
            "paired": len(common),
            "only_before": len(only_before),
            "only_after": len(only_after),
            "weak_pairing": bweak + aweak,
            "duplicate_keys": len(bdup) + len(adup),
        },
        "buckets": buckets,
        "pair_status": pair_status,
        "pair_chars": pair_chars,
        # 提示词一字没动时，"输出变了"才等于噪声；动了就不是。这个标志决定 [6] 能不能下结论
        "prompts_identical": not buckets["PROMPT_CHANGED"],
        "only_before": only_before,
        "only_after": only_after,
        "noise": noise,
        "latency": (lat_before, lat_after),
        "tokens": (tb, ub, ta, ua),
        "chars": (char_before, char_after),
        "dup": (bdup, adup),
        "verdict": verdict_delta(before_verd, after_verd),
    }


def verdict_delta(before_verd, after_verd):
    if not before_verd or not after_verd:
        return None
    b = {c["caseId"]: c for c in before_verd.get("cases", [])}
    a = {c["caseId"]: c for c in after_verd.get("cases", [])}
    lost, gained, changed = [], [], []
    for cid, bc in b.items():
        ac = a.get(cid)
        if ac is None:
            continue
        if bc.get("ok") and not ac.get("ok"):
            lost.append((cid, ac.get("reason")))
        elif not bc.get("ok") and ac.get("ok"):
            gained.append((cid, bc.get("reason")))
        elif bc.get("ok") == ac.get("ok") and bc.get("reason") != ac.get("reason"):
            changed.append((cid, bc.get("reason"), ac.get("reason")))
    return {
        "before": (before_verd.get("ok"), before_verd.get("total")),
        "after": (after_verd.get("ok"), after_verd.get("total")),
        "lost": lost,
        "gained": gained,
        "changed": changed,
    }


# ============================ 输出 ============================

def fmt_ms(v):
    return "-" if v is None else "%dms" % v


def render(result, before_name, after_name):
    c = result["counts"]
    lines = []
    add = lines.append

    add("=" * 78)
    add("提示词评测差分   before=%s   after=%s" % (before_name, after_name))
    add("=" * 78)

    add("")
    add("[1] 规模")
    pairs = "配对 %d 对" % c["paired"]
    if c["only_before"]:
        pairs += "，只在 before 出现 %d 条" % c["only_before"]
    if c["only_after"]:
        pairs += "，只在 after 出现 %d 条" % c["only_after"]
    add("    记录数 before=%d after=%d；%s" % (c["before_records"], c["after_records"], pairs))
    if c["weak_pairing"]:
        add("    ! %d 条记录没有 caseId，按出现顺序做位置配对——顺序一变配对就错，只作参考"
            % c["weak_pairing"])
    if c["duplicate_keys"]:
        add("    ! %d 个配对键重复（同一 caseId+step 出现多次，通常是同一个 runId 被追加写了两次）"
            % c["duplicate_keys"])

    v = result["verdict"]
    add("")
    add("[2] 协议遵守率（只看模型有没有守住输出格式，不看内容好坏）")
    if v is None:
        add("    缺 verdict.json，本次不比这一项（记录是老的，或者没跑判分）")
    else:
        b_ok, b_total = v["before"]
        a_ok, a_total = v["after"]
        add("    before %s/%s   ->   after %s/%s" % (b_ok, b_total, a_ok, a_total))
        if v["gained"]:
            add("    修好 %d 条：" % len(v["gained"]))
            for cid, reason in v["gained"]:
                add("      + %-28s 原判分原因: %s" % (cid, reason))
        if v["lost"]:
            add("    ! 变差 %d 条（这是硬回归）：" % len(v["lost"]))
            for cid, reason in v["lost"]:
                add("      - %-28s 现判分原因: %s" % (cid, reason))
        if v["changed"]:
            add("    判分原因变了但仍合格 %d 条（可能是换了种不听话的方式）：" % len(v["changed"]))
            for cid, rb, ra in v["changed"]:
                add("      ~ %-28s %s -> %s" % (cid, rb, ra))

    b = result["buckets"]
    add("")
    add("[3] 逐例归类")
    add("    提示词变了           %3d 条  <- 改动真的作用到了这些用例上" % len(b["PROMPT_CHANGED"]))
    add("    状态 OK->非OK        %3d 条  <- 硬回归" % len(b["REGRESS_STATUS"]))
    add("    状态 非OK->OK        %3d 条  <- 修复" % len(b["FIXED_STATUS"]))
    add("    同提示词但输出变了   %3d 条  <- 模型自带抖动，不是改动的功劳" % len(b["OUTPUT_NOISE"]))
    add("    完全一致             %3d 条" % len(b["SAME"]))

    if b["REGRESS_STATUS"]:
        add("")
        add("    回归明细（OK 变非 OK，这条最需要解释）：")
        for k in b["REGRESS_STATUS"]:
            sb, sa = result["pair_status"][k]
            add("      - %-30s status %s -> %s" % ("%s#%s" % k, sb, sa))

    if b["PROMPT_CHANGED"]:
        add("")
        add("    提示词变化明细（hash 变更即证明这条用例发出去的输入真的变了）：")
        for k in b["PROMPT_CHANGED"]:
            add("      ~ %-30s 字符数 %d -> %d" % ("%s#%s" % k, result["pair_chars"][k][0],
                                               result["pair_chars"][k][1]))

    if b["FIXED_STATUS"]:
        add("")
        add("    修复明细（非 OK 变 OK）：")
        for k in b["FIXED_STATUS"]:
            add("      + %s#%s" % k)

    add("")
    add("[4] 延迟（每次调用的墙钟，含限流退避等待）")
    lb, la = result["latency"]
    add("    %-8s %10s %10s" % ("", "before", "after"))
    for label, fn in (("p50", lambda xs: pct(xs, 50)), ("p95", lambda xs: pct(xs, 95)),
                      ("max", lambda xs: max(xs) if xs else None), ("n", lambda xs: len(xs) if xs else None)):
        vb, va = fn(lb), fn(la)
        add("    %-8s %10s %10s" % (label, "-" if vb is None else vb, "-" if va is None else va))

    add("")
    add("[5] 成本")
    tb, ub, ta, ua = result["tokens"]
    add("    prompt tokens 合计  before=%d（未知 %d 条）   after=%d（未知 %d 条）" % (tb, ub, ta, ua))
    add("    prompt 字符数合计   before=%d   after=%d   (%+d)" % (
        result["chars"][0], result["chars"][1], result["chars"][1] - result["chars"][0]))

    add("")
    add("[6] 噪声与归因——只有这一节能告诉你「多大差异才算差异」")
    if not result["prompts_identical"]:
        # 这一节最容易出错的地方：提示词变了的对照里，输出不同是预期结果，
        # 不能拿它当噪声证据，也不能反过来说"模型很稳"。必须直说这次测不出噪声。
        add("    本次 %d/%d 条用例的提示词变了，所以「输出变了」是改动的预期结果，不是噪声。"
            % (len(b["PROMPT_CHANGED"]), result["counts"]["paired"]))
        if result["noise"]:
            add("    其中 %d 条提示词没变、输出仍不同——这些才是本次能采到的噪声样本：" % len(result["noise"]))
            for k, idx, lb_, la_ in result["noise"]:
                add("      ~ %-30s 首个差异在第 %d 字，长度 %d -> %d" % ("%s#%s" % k, idx, lb_, la_))
        add("    要量噪声底，得拿同一份提示词跑两遍再比（例如 base-a vs base-b），")
        add("    那次对照里 100% 的差异都只能归因于模型抖动。没有那一步，本次的差异无法归因。")
    elif result["noise"]:
        add("    提示词完全没变，却有 %d 条输出不同——这是纯噪声底：" % len(result["noise"]))
        for k, idx, lb_, la_ in result["noise"]:
            add("      ~ %-30s 首个差异在第 %d 字，长度 %d -> %d" % ("%s#%s" % k, idx, lb_, la_))
        add("    之后的提示词改动，输出层面至少要比它明显才算有效。")
    else:
        add("    提示词和输出都逐字一致——这批用例上模型很稳，之后任何输出变化都能归因到改动。")

    add("")
    if result["only_after"]:
        add("    新增用例 %d 条（before 没有基线，无法判断好坏）：" % len(result["only_after"]))
        for k in result["only_after"]:
            add("      + %s#%s" % k)
    if result["only_before"]:
        add("    消失用例 %d 条（after 没跑，可能是删了用例，也可能是这次跑挂了）："
            % len(result["only_before"]))
        for k in result["only_before"]:
            add("      - %s#%s" % k)
    return "\n".join(lines)


def has_regression(result):
    if result["buckets"]["REGRESS_STATUS"]:
        return True
    v = result["verdict"]
    if v and v["lost"]:
        return True
    return False


# ============================ 自检 ============================

def selftest():
    """
    夹具是手写的，覆盖五种归类各至少一条，外加一个「只在 after 出现」的用例。
    自检存在的理由：这个脚本的结论会被拿来决定要不要保留一次提示词改动，
    它自己坏掉却输出一份看起来正常的报告，比没有报告更危险。
    """
    b = [
        # 提示词变了
        {"caseId": "c-changed", "step": 1, "status": "OK", "promptHash": "h1", "promptChars": 100,
         "latencyMs": 1000, "promptTokens": 500, "output": "{\"action\":\"reply\"}"},
        # 同 hash 输出不同 = 噪声
        {"caseId": "c-noise", "step": 1, "status": "OK", "promptHash": "h2", "promptChars": 100,
         "latencyMs": 1200, "promptTokens": 500, "output": "{\"action\":\"reply\",\"mood\":\"默认\"}"},
        # 完全一致
        {"caseId": "c-same", "step": 1, "status": "OK", "promptHash": "h3", "promptChars": 100,
         "latencyMs": 800, "promptTokens": 500, "output": "{\"action\":\"reply\"}"},
        # 回归：OK -> EMPTY
        {"caseId": "c-regress", "step": 1, "status": "OK", "promptHash": "h4", "promptChars": 100,
         "latencyMs": 900, "promptTokens": 500, "output": "{\"action\":\"reply\"}"},
        # 修复：ERROR -> OK
        {"caseId": "c-fixed", "step": 1, "status": "ERROR", "promptHash": "h5", "promptChars": 100,
         "latencyMs": 300, "promptTokens": None, "output": None},
        # 只存在于 before
        {"caseId": "c-gone", "step": 1, "status": "OK", "promptHash": "h6", "promptChars": 100,
         "latencyMs": 700, "promptTokens": 500, "output": "{}"},
    ]
    a = [
        {"caseId": "c-changed", "step": 1, "status": "OK", "promptHash": "h1x", "promptChars": 120,
         "latencyMs": 1400, "promptTokens": 620, "output": "{\"action\":\"reply\"}"},
        {"caseId": "c-noise", "step": 1, "status": "OK", "promptHash": "h2", "promptChars": 100,
         "latencyMs": 1100, "promptTokens": 500, "output": "{\"action\":\"reply\",\"mood\":\"可爱\"}"},
        {"caseId": "c-same", "step": 1, "status": "OK", "promptHash": "h3", "promptChars": 100,
         "latencyMs": 850, "promptTokens": 500, "output": "{\"action\":\"reply\"}"},
        {"caseId": "c-regress", "step": 1, "status": "EMPTY", "promptHash": "h4", "promptChars": 100,
         "latencyMs": 50, "promptTokens": None, "output": None},
        {"caseId": "c-fixed", "step": 1, "status": "OK", "promptHash": "h5", "promptChars": 100,
         "latencyMs": 900, "promptTokens": 480, "output": "{}"},
        # 只存在于 after
        {"caseId": "c-new", "step": 1, "status": "OK", "promptHash": "h7", "promptChars": 100,
         "latencyMs": 600, "promptTokens": 400, "output": "{}"},
    ]
    vb = {"ok": 2, "total": 6, "cases": [
        {"caseId": "c-changed", "ok": True, "reason": "OK"},
        {"caseId": "c-noise", "ok": True, "reason": "OK"},
        {"caseId": "c-regress", "ok": True, "reason": "OK"},
        {"caseId": "c-fixed", "ok": False, "reason": "EMPTY"},
    ]}
    va = {"ok": 3, "total": 6, "cases": [
        {"caseId": "c-changed", "ok": True, "reason": "OK"},
        {"caseId": "c-noise", "ok": True, "reason": "OK"},
        {"caseId": "c-regress", "ok": False, "reason": "mood 不在白名单"},
        {"caseId": "c-fixed", "ok": True, "reason": "OK"},
    ]}

    with tempfile.TemporaryDirectory() as td:
        td = Path(td)
        for name, recs in (("before.jsonl", b), ("after.jsonl", a)):
            with (td / name).open("w", encoding="utf-8") as f:
                for r in recs:
                    f.write(json.dumps(r, ensure_ascii=False) + "\n")
        (td / "before.verdict.json").write_text(json.dumps(vb, ensure_ascii=False), encoding="utf-8")
        (td / "after.verdict.json").write_text(json.dumps(va, ensure_ascii=False), encoding="utf-8")

        res = analyze(load_jsonl(td / "before.jsonl"), load_jsonl(td / "after.jsonl"),
                      load_verdict(td / "before.verdict.json"),
                      load_verdict(td / "after.verdict.json"))
        report = render(res, "before", "after")

    checks = [
        ("配对 5 对", res["counts"]["paired"] == 5),
        ("只在 before 1 条", res["counts"]["only_before"] == 1),
        ("只在 after 1 条", res["counts"]["only_after"] == 1),
        ("提示词变更 1 条", len(res["buckets"]["PROMPT_CHANGED"]) == 1),
        ("噪声 1 条", len(res["buckets"]["OUTPUT_NOISE"]) == 1),
        ("状态回归 1 条", len(res["buckets"]["REGRESS_STATUS"]) == 1),
        ("状态修复 1 条", len(res["buckets"]["FIXED_STATUS"]) == 1),
        ("完全一致 1 条", len(res["buckets"]["SAME"]) == 1),
        ("协议通过 2/4 -> 3/4", res["verdict"]["before"][0] == 2 and res["verdict"]["after"][0] == 3),
        ("判为有回归", has_regression(res)),
        ("报告含噪声字数定位", "首个差异在第" in report),
        ("提示词变了就不宣称噪声底", "要量噪声底，得拿同一份提示词跑两遍" in report),
        ("token 未知条数被单独统计", res["tokens"][1] == 1),
    ]
    # 反向夹具：同一份记录比它自己 → 提示词没变、输出没变，才允许说"逐字一致"
    same = analyze(b, b, None, None)
    same_report = render(same, "base-a", "base-a")
    checks.append(("同提示词两次一致时结论成立", "逐字一致" in same_report))
    checks.append(("自比不误判为回归", not has_regression(same)))
    failed = [name for name, ok in checks if not ok]
    for name, ok in checks:
        print(("  PASS  " if ok else "  FAIL  ") + name)
    print("selftest: pass=%d fail=%d" % (len(checks) - len(failed), len(failed)))
    return 0 if not failed else 1


# ============================ 入口 ============================

def main(argv=None):
    ap = argparse.ArgumentParser(description="提示词评测两次 run 的逐例差分")
    ap.add_argument("--dir", help="PromptEvalRecorder 的输出目录（配合 runId 使用）")
    ap.add_argument("--before", help="基线 runId 或 .jsonl 路径")
    ap.add_argument("--after", help="对照 runId 或 .jsonl 路径")
    ap.add_argument("--selftest", action="store_true", help="用内置夹具自检")
    args = ap.parse_args(argv)

    if args.selftest:
        return selftest()

    if not args.before or not args.after:
        ap.error("需要 --before 和 --after（或用 --selftest）")

    bj, bv = resolve(args.before, args.dir)
    aj, av = resolve(args.after, args.dir)

    res = analyze(load_jsonl(bj), load_jsonl(aj), load_verdict(bv), load_verdict(av))
    print(render(res, args.before, args.after))

    if has_regression(res):
        print("\n结果：发现回归（见 [2] / [3]），先解释清楚再决定要不要保留这次改动。")
        return 1
    print("\n结果：未见回归。注意「未见回归」不等于「变好了」——好坏还要看 [2] 的通过率是否提升。")
    return 0


if __name__ == "__main__":
    sys.exit(main())
