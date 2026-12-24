#!/usr/bin/env python3
"""RAG 评测脚本：读取 eval_set.jsonl，逐条调用 /api/chat/knowledge，输出检索与生成指标。

eval_set.jsonl 每行一个用例：
    {"id": "arch-001", "question": "...", "history": [...可选...],
     "expected_files": ["AIDev-architecture.md"], "expected_keywords": ["8081"], "limit": 5(可选)}

指标：
    命中率 Hit@k  —— expected_files 是否出现在返回的 sources 中
    MRR           —— 首个命中来源排名的倒数均值
    关键词覆盖率   —— expected_keywords 在回答中出现的比例
    忠实度分布     —— 服务端 verification.faithfulness（HIGH/MEDIUM/LOW）统计

用法：
    python3 scripts/rag_eval/rag_eval.py
    python3 scripts/rag_eval/rag_eval.py --base-url http://localhost:8081 --out /tmp/rag_eval_report.md
"""

import argparse
import json
import time
import urllib.error
import urllib.request
from pathlib import Path


def call_rag(base_url: str, case: dict, timeout: int) -> dict:
    payload = {"question": case["question"], "limit": case.get("limit", 5)}
    if case.get("history"):
        payload["history"] = case["history"]
    request = urllib.request.Request(
        base_url.rstrip("/") + "/api/chat/knowledge",
        data=json.dumps(payload).encode("utf-8"),
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(request, timeout=timeout) as response:
        return json.loads(response.read().decode("utf-8"))


def file_matches(source_name: str, expected: str) -> bool:
    if not source_name:
        return False
    name = source_name.lower()
    target = expected.lower()
    return name == target or name.endswith("/" + target)


def evaluate(base_url: str, cases: list, timeout: int) -> list:
    rows = []
    for case in cases:
        row = {"id": case.get("id", ""), "question": case["question"]}
        start = time.time()
        try:
            result = call_rag(base_url, case, timeout)
        except (urllib.error.URLError, urllib.error.HTTPError, TimeoutError, OSError) as exc:
            row["error"] = str(exc)
            row["elapsed"] = round(time.time() - start, 2)
            rows.append(row)
            continue
        row["elapsed"] = round(time.time() - start, 2)

        sources = result.get("sources") or []
        expected_files = case.get("expected_files") or []
        hit_rank = 0
        for rank, source in enumerate(sources, start=1):
            name = source.get("file_name") or source.get("file_path") or ""
            if any(file_matches(name, expected) for expected in expected_files):
                hit_rank = rank
                break
        row["hit"] = (hit_rank > 0) if expected_files else None
        row["hit_rank"] = hit_rank
        row["mrr"] = (1.0 / hit_rank) if hit_rank else 0.0

        keywords = case.get("expected_keywords") or []
        reply = result.get("reply") or ""
        if keywords:
            matched = [kw for kw in keywords if kw.lower() in reply.lower()]
            row["keyword_coverage"] = len(matched) / len(keywords)
        else:
            row["keyword_coverage"] = None

        verification = result.get("verification") or {}
        row["faithfulness"] = verification.get("faithfulness")
        row["sources"] = [s.get("file_name") for s in sources]
        rows.append(row)
    return rows


def summarize(rows: list) -> str:
    ok = [r for r in rows if "error" not in r]
    failed = len(rows) - len(ok)
    lines = ["# RAG 评测报告", "", f"- 样本数: {len(rows)}（成功 {len(ok)}，失败 {failed}）"]

    hit_rows = [r for r in ok if r.get("hit") is not None]
    if hit_rows:
        hit_count = sum(1 for r in hit_rows if r["hit"])
        mrr = sum(r["mrr"] for r in hit_rows) / len(hit_rows)
        lines.append(f"- Hit@k: {hit_count / len(hit_rows):.2%} ({hit_count}/{len(hit_rows)})")
        lines.append(f"- MRR: {mrr:.3f}")

    kw_rows = [r for r in ok if r.get("keyword_coverage") is not None]
    if kw_rows:
        coverage = sum(r["keyword_coverage"] for r in kw_rows) / len(kw_rows)
        lines.append(f"- 关键词覆盖率: {coverage:.2%}")

    faith = [r["faithfulness"] for r in ok if r.get("faithfulness")]
    if faith:
        dist = {level: faith.count(level) for level in ("HIGH", "MEDIUM", "LOW")}
        lines.append(f"- 忠实度分布: {dist}")

    lines += ["", "| id | 问题 | 命中 | 排名 | MRR | 关键词覆盖 | 忠实度 | 耗时(s) |",
              "|---|---|---|---|---|---|---|---|"]
    for r in rows:
        if "error" in r:
            lines.append(f"| {r['id']} | {r['question']} | ERROR | - | - | - | - | {r['elapsed']} |")
            continue
        hit = "-" if r.get("hit") is None else ("是" if r["hit"] else "否")
        coverage = "-" if r["keyword_coverage"] is None else f"{r['keyword_coverage']:.0%}"
        lines.append(
            f"| {r['id']} | {r['question']} | {hit} | {r['hit_rank'] or '-'} | "
            f"{r['mrr']:.2f} | {coverage} | {r.get('faithfulness') or '-'} | {r['elapsed']} |")
    return "\n".join(lines)


def load_cases(path: str) -> list:
    cases = []
    with open(path, encoding="utf-8") as f:
        for line_no, line in enumerate(f, start=1):
            line = line.strip()
            if not line:
                continue
            try:
                cases.append(json.loads(line))
            except json.JSONDecodeError as exc:
                raise SystemExit(f"eval_set 第 {line_no} 行不是合法 JSON: {exc}")
    if not cases:
        raise SystemExit("eval_set 为空")
    return cases


def main() -> None:
    default_eval = Path(__file__).resolve().parent / "eval_set.jsonl"
    parser = argparse.ArgumentParser(description="RAG 评测脚本")
    parser.add_argument("--base-url", default="http://localhost:8081")
    parser.add_argument("--eval-set", default=str(default_eval))
    parser.add_argument("--out", default="", help="报告输出文件路径（默认仅打印到终端）")
    parser.add_argument("--timeout", type=int, default=120)
    args = parser.parse_args()

    cases = load_cases(args.eval_set)
    report = summarize(evaluate(args.base_url, cases, args.timeout))
    print(report)
    if args.out:
        Path(args.out).write_text(report + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
