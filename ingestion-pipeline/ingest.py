#!/usr/bin/env python3
"""目录摄入与监听；分块、向量化、双索引发布统一由 Java 后端执行。"""
from __future__ import annotations

import argparse
import hashlib
import json
import logging
import signal
import threading
import time
import urllib.request
from pathlib import Path
from typing import Any

log = logging.getLogger("ingest")
TEXT_EXTS = frozenset({".md", ".markdown", ".txt", ".html", ".htm", ".py", ".js", ".ts", ".tsx", ".jsx",
                      ".go", ".rs", ".java", ".c", ".cpp", ".h", ".hpp", ".rb", ".php", ".swift", ".kt",
                      ".yaml", ".yml", ".toml", ".json", ".xml", ".csv", ".properties", ".css"})
OFFICE_EXTS = frozenset({".docx", ".pdf", ".pptx", ".xlsx", ".xls", ".epub"})
IMAGE_EXTS = frozenset({".png", ".jpg", ".jpeg", ".gif", ".webp"})
SUPPORTED_EXTENSIONS = TEXT_EXTS | OFFICE_EXTS | IMAGE_EXTS
SKIP_DIRS = frozenset({"node_modules", "__pycache__"})
_HTML_SKIP_TAGS = frozenset({"script", "style", "nav", "footer", "header"})
_HANDLED_ERRORS = (OSError, RuntimeError, ValueError)


def file_hash(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(65536), b""):
            digest.update(block)
    return digest.hexdigest()


def discover_files(root: Path) -> dict[Path, str]:
    result = {}
    for path in root.rglob("*"):
        relative = path.relative_to(root)
        if not path.is_file() or path.suffix.lower() not in SUPPORTED_EXTENSIONS:
            continue
        if any(p in SKIP_DIRS or p.startswith(".") for p in relative.parts):
            continue
        result[path] = file_hash(path)
    return result


def request(base_url: str, path: str, body: dict | None = None, timeout: int = 120) -> Any:
    data = None if body is None else json.dumps(body, ensure_ascii=False).encode()
    req = urllib.request.Request(base_url.rstrip("/") + "/api/knowledge" + path,
                                 data=data, headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as response:
        return json.load(response)


def wait_task(base_url: str, task: dict, timeout: int = 600) -> dict:
    deadline = time.monotonic() + timeout
    while task["status"] not in {"SUCCEEDED", "FAILED"}:
        if time.monotonic() >= deadline:
            raise TimeoutError("入库任务等待超时，任务仍在后台执行")
        time.sleep(0.25)
        task = request(base_url, "/ingest/tasks/" + task["taskId"])
    if task["status"] == "FAILED":
        raise RuntimeError(task.get("error", "入库失败"))
    return task


def upload_file(base_url: str, path: Path, doc_id: str | None) -> dict:
    import uuid
    boundary = "aidev-" + uuid.uuid4().hex
    name = path.name.replace('"', "_").replace("\r", "_").replace("\n", "_")
    body = bytearray()
    body.extend(f'--{boundary}\r\nContent-Disposition: form-data; name="filePath"\r\n\r\n{path.resolve()}\r\n'.encode())
    if doc_id:
        body.extend(f'--{boundary}\r\nContent-Disposition: form-data; name="docId"\r\n\r\n{doc_id}\r\n'.encode())
    body.extend(f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{name}"\r\nContent-Type: application/octet-stream\r\n\r\n'.encode())
    body.extend(path.read_bytes())
    body.extend(f"\r\n--{boundary}--\r\n".encode())
    req = urllib.request.Request(base_url.rstrip("/") + "/api/knowledge/ingest/upload", data=bytes(body),
                                 headers={"Content-Type": "multipart/form-data; boundary=" + boundary})
    with urllib.request.urlopen(req, timeout=120) as response:
        return json.load(response)


def _html_to_text(html: str) -> str:
    from html.parser import HTMLParser

    class TextParser(HTMLParser):
        def __init__(self):
            super().__init__()
            self.blocked = 0
            self.parts = []

        def handle_starttag(self, tag, attrs):
            if tag in _HTML_SKIP_TAGS:
                self.blocked += 1

        def handle_endtag(self, tag):
            if tag in _HTML_SKIP_TAGS:
                self.blocked = max(0, self.blocked - 1)

        def handle_data(self, data):
            if not self.blocked and data.strip():
                self.parts.append(data.strip())

    parser = TextParser()
    parser.feed(html)
    return "\n".join(parser.parts)


def process_file(path: Path, args: argparse.Namespace) -> dict:
    ext = path.suffix.lower()
    if ext in IMAGE_EXTS:
        from ollama import Client
        reply = Client().chat(model=args.vision_model, messages=[{"role": "user", "content":
                             "Describe this image in detail, including objects, text and layout. Return only the description.",
                             "images": [str(path)]}])
        text = reply["message"]["content"]
    else:
        text = path.read_text(encoding="utf-8")
        if ext in {".html", ".htm"}:
            text = _html_to_text(text)
    return {"fileName": path.name, "filePath": str(path.resolve()), "fileHash": file_hash(path),
            "fileType": ext, "sections": [{"text": text, "location": ""}]}


def sync_one(path: Path, args: argparse.Namespace, doc_id: str | None) -> str:
    if path.suffix.lower() in OFFICE_EXTS:
        task = upload_file(args.base_url, path, doc_id)
    else:
        payload = process_file(path, args)
        if doc_id:
            payload["docId"] = doc_id
        task = request(args.base_url, "/ingest/text", payload)
    completed = wait_task(args.base_url, task)
    log.info("入库完成: %s docId=%s chunks=%s", path, completed["docId"], completed.get("chunks", 0))
    return completed["docId"]


def load_manifest(root: Path, base_url: str) -> tuple[Path, dict]:
    scope = hashlib.sha256(base_url.rstrip("/").encode()).hexdigest()[:12]
    path = root / (".aidev-ingestion-" + scope + ".json")
    return path, json.loads(path.read_text()) if path.exists() else {}


def save_manifest(path: Path, records: dict) -> None:
    temporary = path.with_suffix(".tmp")
    temporary.write_text(json.dumps(records, ensure_ascii=False, indent=2), encoding="utf-8")
    temporary.replace(path)


def cmd_sync(root: Path, args: argparse.Namespace) -> None:
    manifest, records = load_manifest(root, args.base_url)
    files = discover_files(root)
    disk_paths = {str(p.resolve()) for p in files}
    failures = []
    for path, digest in files.items():
        key = str(path.resolve())
        old = records.get(key)
        if old and old["hash"] == digest and not args.recreate:
            continue
        if args.dry_run:
            print("INDEX", path)
            continue
        try:
            doc_id = sync_one(path, args, old["docId"] if old else None)
            records[key] = {"docId": doc_id, "hash": digest}
            save_manifest(manifest, records)
        except _HANDLED_ERRORS as exc:
            log.error("入库失败，保留原记录: %s — %s", path, exc)
            failures.append(key)
    # 仅删除本目录清单管理的文档，不把知识库中的其他来源当成已删除文件。
    for key in set(records) - disk_paths:
        if args.dry_run:
            print("DELETE", key)
            continue
        try:
            request(args.base_url, "/docs/delete", {"docId": records[key]["docId"]})
            del records[key]
            save_manifest(manifest, records)
        except _HANDLED_ERRORS as exc:
            log.error("删除失败，保留原记录: %s — %s", key, exc)
            failures.append(key)
    if failures:
        raise RuntimeError(f"{len(failures)} 个文件处理失败")


def cmd_watch(root: Path, args: argparse.Namespace) -> None:
    try:
        from watchdog.events import FileSystemEventHandler
        from watchdog.observers import Observer
    except ImportError as exc:
        raise RuntimeError("watch 模式缺少 watchdog，请先执行 pip install -r ingestion-pipeline/requirements.txt") from exc
    changed = threading.Event()
    stopped = threading.Event()

    class Handler(FileSystemEventHandler):
        def on_any_event(self, event: Any) -> None:
            if event.event_type not in {"created", "modified", "deleted", "moved"}:
                return
            if Path(event.src_path).name.startswith(".aidev-ingestion-"):
                return
            changed.set()

    cmd_sync(root, args)
    observer = Observer()
    observer.schedule(Handler(), str(root), recursive=True)
    observer.start()
    signal.signal(signal.SIGINT, lambda *_: stopped.set())
    signal.signal(signal.SIGTERM, lambda *_: stopped.set())
    try:
        while not stopped.is_set():
            if not changed.wait(0.5):
                continue
            if stopped.wait(2):
                break
            changed.clear()
            try:
                cmd_sync(root, args)
            except RuntimeError as exc:
                log.error("监听同步失败: %s", exc)
    finally:
        observer.stop()
        observer.join()


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="目录同步到 AIDev 知识库（后端统一发布）")
    parser.add_argument("directory", nargs="?")
    parser.add_argument("--base-url", default="http://localhost:8081")
    parser.add_argument("--vision-model", default="qwen3-vl:8b")
    parser.add_argument("--recreate", action="store_true", help="重新处理当前目录，不清空知识库")
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--watch", action="store_true")
    parser.add_argument("--list", action="store_true")
    parser.add_argument("--verbose", "-v", action="store_true")
    return parser


def main() -> None:
    args = build_parser().parse_args()
    logging.basicConfig(level=logging.DEBUG if args.verbose else logging.INFO)
    if args.list:
        print(json.dumps(request(args.base_url, "/docs"), ensure_ascii=False, indent=2))
        return
    if not args.directory:
        raise SystemExit("directory 必填")
    root = Path(args.directory).expanduser().resolve()
    if not root.is_dir():
        raise SystemExit("directory 必须是目录")
    try:
        if args.watch:
            cmd_watch(root, args)
        else:
            cmd_sync(root, args)
    except _HANDLED_ERRORS as exc:
        raise SystemExit(str(exc)) from exc


if __name__ == "__main__":
    main()
