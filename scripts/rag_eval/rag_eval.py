#!/usr/bin/env python3
"""RAG 评测：失败样本计入分母，输出检索、生成、校验覆盖与延迟。"""
import argparse
import json
import re
import time
import urllib.request
from pathlib import Path


def call_rag(base_url: str, case: dict, timeout: int) -> dict:
    payload = {"question": case["question"], "limit": case.get("limit", 5)}
    if case.get("history"):
        payload["history"] = case["history"]
    request = urllib.request.Request(base_url.rstrip("/") + "/api/chat/knowledge",
                                     data=json.dumps(payload).encode(), headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=timeout) as response:
        result = json.load(response)
    if not isinstance(result, dict) or not isinstance(result.get("reply"), str):
        raise ValueError("问答响应缺少 reply")
    return result


def file_matches(source_name: str, expected: str) -> bool:
    source = source_name.lower()
    target = expected.lower()
    return source == target or source.endswith("/" + target)


def evaluate(base_url: str, cases: list, timeout: int) -> list:
    rows = []
    for case in cases:
        expected_files = case.get("expected_files", [])
        keywords = case.get("expected_keywords", [])
        expected_refusal = bool(case.get("expected_refusal"))
        row = {"id": case["id"], "question": case["question"],
               "hit": False if expected_files else None,
               "keyword_coverage": 0.0 if keywords else None,
               "mrr": 0.0, "faithfulness": None, "verified": False, "citation_valid": None,
               "refusal_pass": False if expected_refusal else None}
        start = time.monotonic()
        try:
            result = call_rag(base_url, case, timeout)
            sources = result.get("sources") or []
            rank = next((i for i, source in enumerate(sources, 1)
                         if any(file_matches(source.get("file_name") or source.get("file_path") or "", f) for f in expected_files)), 0)
            row["hit_rank"] = rank
            if expected_files:
                row["hit"] = rank > 0
                row["mrr"] = 1.0 / rank if rank else 0.0
            reply = result["reply"]
            if keywords:
                lower_reply = reply.lower()
                row["keyword_coverage"] = sum(k.lower() in lower_reply for k in keywords) / len(keywords)
            verification = result.get("verification") or {}
            row["faithfulness"] = verification.get("faithfulness")
            row["verified"] = row["faithfulness"] in {"HIGH", "MEDIUM", "LOW"}
            row["retrieval"] = (result.get("retrieval") or {}).get("status", "UNKNOWN")
            cited = {int(n) for n in re.findall(r"\[(\d+)\]", reply)}
            available = {s.get("index") for s in sources}
            if expected_files:
                row["citation_valid"] = bool(cited) and cited.issubset(available)
            if expected_refusal:
                row["refusal_pass"] = row["retrieval"] == "EMPTY" or any(word in reply for word in ("无法回答", "无法基于", "参考内容不足", "资料不足"))
            row["sources"] = [s.get("file_name") for s in sources]
        except (OSError, ValueError, TimeoutError) as exc:
            row["error"] = str(exc)
            if expected_files:
                row["citation_valid"] = False
        row["elapsed"] = round(time.monotonic() - start, 3)
        rows.append(row)
    return rows


def metrics(rows: list) -> dict:
    def mean(field: str):
        values = [float(r[field]) for r in rows if r.get(field) is not None]
        return sum(values) / len(values) if values else None
    delays = sorted(r["elapsed"] for r in rows)
    hit_rows = [r for r in rows if r.get("hit") is not None]
    failures = sum("error" in r for r in rows)
    return {"samples": len(rows), "failures": failures,
            "failure_rate": failures / len(rows) if rows else None,
            "hit_at_k": mean("hit"), "mrr": sum(r["mrr"] for r in hit_rows) / len(hit_rows) if hit_rows else None,
            "keyword_coverage": mean("keyword_coverage"), "citation_valid": mean("citation_valid"),
            "refusal_pass": mean("refusal_pass"), "verification_coverage": mean("verified"),
            "latency_p50": delays[(len(delays) - 1) // 2] if delays else None,
            "latency_p95": delays[max(0, (95 * len(delays) + 99) // 100 - 1)] if delays else None}


def summarize(rows: list, baseline: dict | None = None) -> str:
    result = metrics(rows)
    lines = ["# RAG 评测报告", "", "失败请求按零分计入适用指标；关键词与引用编号检查不等于语义正确性。", ""]
    for key, value in result.items():
        lines.append(f"- {key}: {value if value is not None else '不适用'}")
    faith = [r["faithfulness"] for r in rows if r.get("faithfulness")]
    lines.append(f"- 忠实度分布: {dict((level, faith.count(level)) for level in ('HIGH', 'MEDIUM', 'LOW'))}")
    if baseline:
        lines += ["", "## 基线对比", ""]
        old = baseline.get("metrics", {})
        for key in ("failure_rate", "hit_at_k", "mrr", "keyword_coverage", "citation_valid", "refusal_pass", "verification_coverage", "latency_p95"):
            if result.get(key) is not None and old.get(key) is not None:
                lines.append(f"- {key}: {old[key]:.4f} → {result[key]:.4f}，差值 {result[key] - old[key]:+.4f}")
    lines += ["", "| id | 命中 | MRR | 关键词覆盖 | 忠实度 | 检索状态 | 耗时(s) | 错误 |",
              "|---|---|---|---|---|---|---|---|"]
    for row in rows:
        error = str(row.get("error", "")).replace("|", "\\|").replace("\n", " ")
        lines.append(f"| {row['id']} | {row['hit']} | {row['mrr']:.3f} | {row['keyword_coverage']} | {row['faithfulness']} | {row.get('retrieval', '-')} | {row['elapsed']} | {error} |")
    return "\n".join(lines)


def load_cases(path: str) -> list:
    cases = []
    seen = set()
    for number, line in enumerate(Path(path).read_text(encoding="utf-8").splitlines(), 1):
        if not line.strip():
            continue
        try:
            case = json.loads(line)
        except ValueError as exc:
            raise ValueError(f"第 {number} 行不是合法 JSON") from exc
        if not isinstance(case, dict) or not isinstance(case.get("id"), str) or not isinstance(case.get("question"), str):
            raise ValueError(f"第 {number} 行缺少 id/question")
        if case["id"] in seen:
            raise ValueError(f"重复 id: {case['id']}")
        seen.add(case["id"])
        cases.append(case)
    if not cases:
        raise ValueError("评测集为空")
    return cases


def main() -> None:
    parser = argparse.ArgumentParser(description="RAG 评测")
    parser.add_argument("--base-url", default="http://localhost:8081")
    parser.add_argument("--eval-set", default=str(Path(__file__).with_name("eval_set.jsonl")))
    parser.add_argument("--out", default="")
    parser.add_argument("--json-out", default="")
    parser.add_argument("--baseline", default="", help="同语料与同模型配置的旧版 JSON 报告")
    parser.add_argument("--timeout", type=int, default=120)
    parser.add_argument("--validate-only", action="store_true")
    args = parser.parse_args()
    cases = load_cases(args.eval_set)
    if args.validate_only:
        print(f"样本 {len(cases)}，多轮 {sum(bool(c.get('history')) for c in cases)}，拒答 {sum(bool(c.get('expected_refusal')) for c in cases)}")
        return
    rows = evaluate(args.base_url, cases, args.timeout)
    baseline = json.loads(Path(args.baseline).read_text()) if args.baseline else None
    report = summarize(rows, baseline)
    print(report)
    if args.out:
        Path(args.out).write_text(report + "\n", encoding="utf-8")
    if args.json_out:
        Path(args.json_out).write_text(json.dumps({"base_url": args.base_url, "metrics": metrics(rows), "rows": rows}, ensure_ascii=False, indent=2), encoding="utf-8")
    if any("error" in row for row in rows):
        raise SystemExit(1)


if __name__ == "__main__":
    main()
