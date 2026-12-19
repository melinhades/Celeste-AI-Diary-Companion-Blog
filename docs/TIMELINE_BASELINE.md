# Celeste 合成时间线基线

运行 `python tools/replay-timelines.py` 查看当前差异。这个基线只测可以离线直接观察的行为。旧反馈按会话 ID 降序选末条，两条回复时选中第二条。这个旧结果来自代码审查。新结果在 SQLite 内存库执行 Mapper 的 UPDATE，检查错误账号、错误会话、改票、重复投票、创建时间不变。真实 MySQL 方言和网络故障另验。

`python tools/replay-timelines.py --inputs` 输出候选策略输入。每组按事件 ID、合成日、事件类型排列，已过滤其他账号和未来事件。用 `python tools/replay-timelines.py candidate.json` 对比候选结果。文件必须包含全部 16 个键，每项形如 `"vote-a": {"action":"rate_first","sources":[1]}`。证据 ID 必须属于允许集合，有证据要求时至少引用一项。失败返回非零。用 `--self-test` 验证私有来源、其他账号、未来事件和违反静音四个反例。

## 本机陪写偏好接入后

基线 8ab9a86 的 16 例中通过 1 例、部分覆盖 1 例、待接入 14 例。本轮通过 4 例、待接入 12 例。新增的两条 listen 用例通过 Node.js 调用浏览器共用的选择和过期逻辑，检查当天及次日。本次 vote-b 从部分覆盖变为通过，确认明确原因能与第一条回复一起入库。回放的来源列表由适配器生成，尚未测试真实模型引用和生成质量。PENDING 表示未接入，不能算通过。运行需要 Python 3 与 Node.js。

```text
listen-a   PASS     day=5 expected=default allowed=[] actual={'action': 'default', 'sources': []}
listen-b   PASS     day=5 expected=listen allowed=[4] actual={'action': 'listen', 'sources': [4]}
jazz-a     PENDING  day=3 expected=exclude allowed=[2] actual=None
jazz-b     PENDING  day=3 expected=recommend allowed=[1] actual=None
follow-a   PENDING  day=5 expected=ask_once allowed=[2, 4] actual=None
follow-b   PENDING  day=5 expected=suppress allowed=[] actual=None
name-a     PENDING  day=3 expected=clarify allowed=[1, 2] actual=None
name-b     PENDING  day=3 expected=merge allowed=[1, 2, 3] actual=None
vote-a     PASS     day=3 expected=rate_first allowed=[1] actual={'action': 'rate_first', 'sources': [1]}
vote-b     PASS     day=3 expected=rate_first_and_length allowed=[1, 3] actual={'action': 'rate_first_and_length', 'sources': [1, 3]}
delete-a   PENDING  day=4 expected=retain allowed=[2] actual=None
delete-b   PENDING  day=4 expected=suppress allowed=[] actual=None
card-a     PENDING  day=2 expected=defer allowed=[] actual=None
card-b     PENDING  day=2 expected=cancel allowed=[] actual=None
share-a    PENDING  day=3 expected=share_progress allowed=[2] actual=None
share-b    PENDING  day=3 expected=withhold allowed=[] actual=None
```
