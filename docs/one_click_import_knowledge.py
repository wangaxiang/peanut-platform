#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
花生精准服务平台 — 知识库一键批量导入工具（纯 Python 标准库，支持断点续传）

支持直接导入：
  - PDF / ZIP / DOCX / TXT / MD / XLSX / JSONL -> 调用 /api/knowledge/chunks/import/file
    （自动触发 RapidOCR 防方正乱码 + 自动切片 + 中英双语标签 + content_hash 去重 + 按文档归组）
  - CSV -> 调用 /api/knowledge/chunks/import（自动以文件名作为文档标题归组）

常用示例：
  # 1. 一键导入《中国油料作物学报》近10年全部 338 篇 PDF（默认 2026->2016 从新到旧，断点续传）
  python one_click_import_knowledge.py

  # 2. 仅导入《中国油料作物学报》近3年（2024-2026，124篇，含大面积单产提升专刊）
  python one_click_import_knowledge.py --pack oilcrops-recent

  # 3. 一键导入全部知识包（油料学报 + 河南农业科学 + 官方标准 + 中原实战 + 纯花生问答 + 基础包）
  python one_click_import_knowledge.py --pack all

  # 4. 导入任意自定义目录或单个文件（PDF/ZIP/CSV）
  python one_click_import_knowledge.py --path "D:\\Peanut\\peanut-platform\\docs\\knowledge-pack-oilcrops\\pdfs"
"""
import argparse
import glob
import json
import mimetypes
import os
import re
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

DOCS_DIR = os.path.dirname(os.path.abspath(__file__))
STATE_FILE = os.path.join(DOCS_DIR, ".one_click_import_progress.json")

SUPPORTED_DOC_EXTS = {".pdf", ".zip", ".docx", ".txt", ".md", ".json", ".jsonl", ".xlsx", ".xls"}
SUPPORTED_ALL_EXTS = SUPPORTED_DOC_EXTS | {".csv"}


def make_opener():
    return urllib.request.build_opener()


def login(base_url: str, username: str, password: str) -> str:
    url = base_url.rstrip("/") + "/api/auth/login"
    payload = json.dumps({"username": username, "password": password}).encode("utf-8")
    req = urllib.request.Request(
        url,
        data=payload,
        headers={"Content-Type": "application/json", "Origin": base_url.rstrip("/")},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=30) as resp:
        body = json.loads(resp.read().decode("utf-8"))
    if body.get("code") != 200 or not body.get("data", {}).get("accessToken"):
        raise RuntimeError(f"登录失败：{body}")
    return body["data"]["accessToken"]


def get_kb_stats(base_url: str, headers: dict) -> tuple[int, int]:
    def fetch_total(path: str) -> int:
        req = urllib.request.Request(base_url.rstrip("/") + path, headers=headers, method="GET")
        with urllib.request.urlopen(req, timeout=15) as resp:
            data = json.loads(resp.read().decode("utf-8"))
            return int(data.get("data", {}).get("totalElements", 0))

    return fetch_total("/api/knowledge/documents?size=1"), fetch_total("/api/knowledge/chunks?size=1")


def clean_pdf_doc_title(filename: str) -> str:
    stem = os.path.splitext(filename)[0].strip()
    m = re.match(r"^(\d{4})_\d+_(.+)$", stem)
    if m:
        return f"{m.group(1)} {m.group(2)}"[:180]
    return stem[:180]


def maybe_rename_latest_pdf_doc(base_url: str, headers: dict, filename: str) -> None:
    """If the backend used a generic journal masthead as document title, rename it to the clean paper title."""
    try:
        req = urllib.request.Request(base_url.rstrip("/") + "/api/knowledge/documents?size=3", headers=headers, method="GET")
        with urllib.request.urlopen(req, timeout=10) as resp:
            docs = (json.loads(resp.read().decode("utf-8")).get("data") or {}).get("content") or []
        desired = clean_pdf_doc_title(filename)
        for doc in docs:
            title = str(doc.get("title") or "").strip()
            if doc.get("format") == "pdf" and (
                title in {"中国油料作物学报", "河南农业科学"}
                or title.startswith("河南农业科学，")
                or title.startswith("中国油料作物学报，")
                or title.startswith("中国油料作物学报 ")
            ):
                # Confirm this doc actually belongs to this uploaded file by checking its first chunk's sourceFile
                did = doc["id"]
                creq = urllib.request.Request(
                    f"{base_url.rstrip('/')}/api/knowledge/documents/{did}/chunks?size=1", headers=headers, method="GET"
                )
                with urllib.request.urlopen(creq, timeout=10) as cresp:
                    chunks = (json.loads(cresp.read().decode("utf-8")).get("data") or {}).get("content") or []
                src = (chunks[0].get("metadata") or {}).get("sourceFile", "") if chunks else ""
                if src == filename:
                    payload = json.dumps({"title": desired}).encode("utf-8")
                    rheaders = dict(headers)
                    rheaders["Content-Type"] = "application/json"
                    rheaders["Origin"] = base_url.rstrip("/")
                    rreq = urllib.request.Request(
                        f"{base_url.rstrip('/')}/api/knowledge/documents/{did}",
                        data=payload,
                        headers=rheaders,
                        method="PUT",
                    )
                    urllib.request.urlopen(rreq, timeout=60).read()
                    break
    except Exception:
        pass


def build_multipart(fields: list[tuple[str, str]], file_field: str, filepath: str) -> tuple[bytes, str]:
    boundary = f"----PeanutImport{uuid.uuid4().hex}"
    filename = os.path.basename(filepath).replace('"', "'").replace("\r", "").replace("\n", "")
    mime_type, _ = mimetypes.guess_type(filename)
    if not mime_type:
        ext = os.path.splitext(filename)[1].lower()
        mime_type = "application/pdf" if ext == ".pdf" else ("application/zip" if ext == ".zip" else "application/octet-stream")

    with open(filepath, "rb") as f:
        file_bytes = f.read()

    parts = []
    for name, val in fields:
        parts.extend([
            f"--{boundary}\r\n".encode("utf-8"),
            f'Content-Disposition: form-data; name="{name}"\r\n'.encode("utf-8"),
            b"Content-Type: text/plain; charset=utf-8\r\n\r\n",
            val.encode("utf-8"),
            b"\r\n",
        ])

    parts.extend([
        f"--{boundary}\r\n".encode("utf-8"),
        f'Content-Disposition: form-data; name="{file_field}"; filename="{filename}"\r\n'.encode("utf-8"),
        f"Content-Type: {mime_type}\r\n\r\n".encode("utf-8"),
        file_bytes,
        f"\r\n--{boundary}--\r\n".encode("utf-8"),
    ])
    return b"".join(parts), boundary


def upload_one(base_url: str, filepath: str, headers: dict, timeout: int) -> tuple[int, int, str]:
    """Upload a single CSV or document/PDF/ZIP file. Returns (imported_chunks, failed_count, message)."""
    ext = os.path.splitext(filepath)[1].lower()
    if ext == ".csv":
        url = base_url.rstrip("/") + "/api/knowledge/chunks/import"
        doc_title = os.path.splitext(os.path.basename(filepath))[0]
        body, boundary = build_multipart([("documentTitle", doc_title)], "file", filepath)
    else:
        url = base_url.rstrip("/") + "/api/knowledge/chunks/import/file"
        body, boundary = build_multipart([], "file", filepath)

    req_headers = dict(headers)
    req_headers["Content-Type"] = f"multipart/form-data; boundary={boundary}"
    req_headers["Content-Length"] = str(len(body))
    req = urllib.request.Request(url, data=body, headers=req_headers, method="POST")

    with urllib.request.urlopen(req, timeout=timeout) as resp:
        res = json.loads(resp.read().decode("utf-8"))

    if res.get("code") != 200:
        raise RuntimeError(res.get("message") or str(res))

    data = res.get("data") or {}
    if ext == ".csv":
        imported = int(data.get("successCount", 0))
        failed = int(data.get("failedCount", 0))
        errs = data.get("errors") or []
        msg = "; ".join(str(e) for e in errs[:2]) if errs else ""
        return imported, failed, msg
    else:
        imported = int(data.get("successCount", 0))
        failed = int(data.get("failedFiles", 0))
        files_info = data.get("files") or []
        msgs = [f"{fi.get('name', '')}: {fi.get('message')}" for fi in files_info if fi.get("message")]
        return imported, failed, "; ".join(msgs[:2])


def sort_pdfs_newest_first(paths: list[str]) -> list[str]:
    def key(p: str):
        base = os.path.basename(p)
        m = re.match(r"^(\d{4})_(\d+)_", base)
        if m:
            return (-int(m.group(1)), -int(m.group(2)), base)
        return (0, 0, base)

    return sorted(paths, key=key)


def collect_pack_files(pack: str, custom_path: str, min_year: int) -> list[str]:
    if custom_path:
        p = os.path.abspath(custom_path)
        if os.path.isfile(p):
            return [p]
        if os.path.isdir(p):
            found = []
            for root, _, names in os.walk(p):
                for n in sorted(names):
                    if os.path.splitext(n)[1].lower() in SUPPORTED_ALL_EXTS:
                        found.append(os.path.join(root, n))
            return sort_pdfs_newest_first(found) if all(f.lower().endswith(".pdf") for f in found) else found
        raise FileNotFoundError(f"路径不存在：{p}")

    def pdfs_in(rel_dir: str, yr_min: int = 0) -> list[str]:
        d = os.path.join(DOCS_DIR, rel_dir)
        if not os.path.isdir(d):
            return []
        files = glob.glob(os.path.join(d, "*.pdf"))
        if yr_min > 0:
            filtered = []
            for fp in files:
                m = re.match(r"^(\d{4})_", os.path.basename(fp))
                if m and int(m.group(1)) >= yr_min:
                    filtered.append(fp)
            files = filtered
        return sort_pdfs_newest_first(files)

    def csvs_in(rel_dir: str) -> list[str]:
        d = os.path.join(DOCS_DIR, rel_dir)
        if not os.path.isdir(d):
            return []
        return sorted(glob.glob(os.path.join(d, "*.csv")))

    if pack == "oilcrops":
        return pdfs_in(os.path.join("knowledge-pack-oilcrops", "pdfs"), min_year)
    if pack == "oilcrops-recent":
        return pdfs_in(os.path.join("knowledge-pack-oilcrops", "pdfs"), max(min_year, 2024))
    if pack == "hnnykx":
        return pdfs_in(os.path.join("knowledge-pack-hnnykx", "pdfs"), min_year)
    if pack == "official":
        return csvs_in(os.path.join("knowledge-pack-official", "csv"))
    if pack == "central":
        return csvs_in("knowledge-pack-central")
    if pack == "hf":
        return csvs_in(os.path.join("knowledge-pack-hf", "csv"))
    if pack == "base":
        return csvs_in("knowledge-pack")
    if pack == "csv-all":
        return (
            csvs_in("knowledge-pack")
            + csvs_in("knowledge-pack-central")
            + csvs_in(os.path.join("knowledge-pack-official", "csv"))
            + csvs_in(os.path.join("knowledge-pack-hf", "csv"))
        )
    if pack == "all":
        return (
            csvs_in("knowledge-pack")
            + csvs_in("knowledge-pack-central")
            + csvs_in(os.path.join("knowledge-pack-official", "csv"))
            + csvs_in(os.path.join("knowledge-pack-hf", "csv"))
            + pdfs_in(os.path.join("knowledge-pack-hnnykx", "pdfs"), min_year)
            + pdfs_in(os.path.join("knowledge-pack-oilcrops", "pdfs"), min_year)
        )
    raise ValueError(f"未知知识包名称：{pack}")


def load_progress() -> set[str]:
    if not os.path.exists(STATE_FILE):
        return set()
    try:
        with open(STATE_FILE, "r", encoding="utf-8") as f:
            return set(json.load(f).get("completed", []))
    except Exception:
        return set()


def save_progress(completed: set[str]) -> None:
    tmp = STATE_FILE + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump({"completed": sorted(completed)}, f, ensure_ascii=False, indent=2)
    os.replace(tmp, STATE_FILE)


def file_key(filepath: str) -> str:
    try:
        rel = os.path.relpath(filepath, DOCS_DIR)
        if not rel.startswith(".."):
            return rel.replace("\\", "/")
    except ValueError:
        pass
    return os.path.abspath(filepath).replace("\\", "/")


def fmt_duration(sec: float) -> str:
    sec = max(0, int(sec))
    h, rem = divmod(sec, 3600)
    m, s = divmod(rem, 60)
    if h > 0:
        return f"{h}h{m:02d}m{s:02d}s"
    if m > 0:
        return f"{m}m{s:02d}s"
    return f"{s}s"


def main() -> int:
    parser = argparse.ArgumentParser(description="花生精准服务平台 — 知识库一键批量导入工具")
    parser.add_argument(
        "--pack",
        default="oilcrops",
        choices=["oilcrops", "oilcrops-recent", "hnnykx", "official", "central", "hf", "base", "csv-all", "all"],
        help="要导入的预置知识包（默认 oilcrops = 《中国油料作物学报》近10年全部 338 篇）",
    )
    parser.add_argument("--path", default="", help="指定任意自定义目录或单个文件（PDF/ZIP/CSV），设置后忽略 --pack")
    parser.add_argument("--min-year", type=int, default=0, help="仅导入该年份及之后的论文 PDF（如 2022；0 表示不限）")
    parser.add_argument("--limit", type=int, default=0, help="本次最多导入文件数（0 表示全部；可用于先小批量试导）")
    parser.add_argument("--base-url", default="http://127.0.0.1:8080", help="后端地址，默认 http://127.0.0.1:8080")
    parser.add_argument("--username", default="", help="可选：管理员用户名")
    parser.add_argument("--password", default="", help="可选：管理员密码")
    parser.add_argument("--admin-token", default="", help="可选：X-Knowledge-Admin-Token")
    parser.add_argument("--timeout", type=int, default=900, help="单文件导入超时秒数（默认 900 秒，兼容 OCR+向量化）")
    parser.add_argument("--pause", type=float, default=0.3, help="每个文件之间的短暂间隔秒数（默认 0.3 秒）")
    parser.add_argument("--reset", action="store_true", help="忽略本地断点记录，从头重新导入")
    parser.add_argument("--menu", action="store_true", help="启动交互式中文菜单（供双击 .bat 使用）")
    args = parser.parse_args()

    if args.menu:
        print("=" * 68)
        print("  花生精准服务平台 - 知识库一键批量导入（支持断点续传与自动去重）")
        print("=" * 68)
        print("  [1] 《中国油料作物学报》近10年全部论文（2016-2026，338 篇，从新到旧） [默认]")
        print("  [2] 《中国油料作物学报》近3年最新论文（2024-2026，124 篇，含单产提升专刊）")
        print("  [3] 《河南农业科学》近10年花生论文（2016-2026，32 篇）")
        print("  [4] 官方标准 + 中原实战 + 纯花生问答 CSV 知识包")
        print("  [5] 全部知识包一键导入（以上所有论文与 CSV，已导过的自动去重）")
        print("  [6] 导入自定义目录或单个文件（PDF / ZIP / CSV）")
        print("  [0] 退出")
        print("=" * 68)
        try:
            choice = input("请输入序号（直接回车默认选 1）：").strip() or "1"
        except EOFError:
            choice = "0"
        if choice == "0":
            return 0
        elif choice == "1":
            args.pack = "oilcrops"
        elif choice == "2":
            args.pack = "oilcrops-recent"
        elif choice == "3":
            args.pack = "hnnykx"
        elif choice == "4":
            args.pack = "csv-all"
        elif choice == "5":
            args.pack = "all"
        elif choice == "6":
            raw_path = input("请拖入文件夹或文件，或粘贴路径后回车：").strip().strip('"').strip("'")
            if not raw_path:
                print("未输入路径，已取消。")
                return 0
            args.path = raw_path
        else:
            print(f"无效序号：{choice}")
            return 1

    headers: dict[str, str] = {}
    if args.username and args.password:
        print(f"正在登录 {args.base_url} ...")
        token = login(args.base_url, args.username, args.password)
        headers["Authorization"] = f"Bearer {token}"
    elif args.admin_token:
        headers["X-Knowledge-Admin-Token"] = args.admin_token

    try:
        docs_before, chunks_before = get_kb_stats(args.base_url, headers)
    except Exception as err:
        print(f"无法连接后端服务 {args.base_url}：{err}")
        print("请确认后端与 ai-service 容器已启动（如 docker compose ps）。")
        return 2

    files = collect_pack_files(args.pack, args.path, args.min_year)
    if not files:
        print("未找到可导入的文件，请检查路径或 --pack 参数。")
        return 1

    completed = set() if args.reset else load_progress()
    pending = [f for f in files if file_key(f) not in completed]
    skipped_count = len(files) - len(pending)
    if args.limit > 0:
        pending = pending[: args.limit]

    label = args.path if args.path else args.pack
    print("=" * 72)
    print(f"花生知识库一键导入 | 目标：{label}")
    print(f"当前知识库状态：{docs_before} 篇文档 / {chunks_before} 条切片")
    limit_note = f"，本次限额 {args.limit} 个" if args.limit > 0 else ""
    print(f"待处理文件：{len(pending)} 个（总计 {len(files)} 个，断点跳过 {skipped_count} 个{limit_note}）")
    print("=" * 72, flush=True)

    if not pending:
        print("所有文件均已在断点记录中完成导入！如需重导可加 --reset。")
        return 0

    t0 = time.time()
    ok_files = 0
    fail_files = 0
    added_chunks = 0
    failures: list[tuple[str, str]] = []

    try:
        for idx, fp in enumerate(pending, start=1):
            name = os.path.basename(fp)
            sz_mb = os.path.getsize(fp) / 1024 / 1024
            st = time.time()
            print(f"[{idx:03d}/{len(pending):03d}] ⏳ 正在上传并解析/向量化 ({sz_mb:.1f}MB): {name[:48]} ...", flush=True)
            stop_tick = threading.Event()

            def heartbeat(start_ts=st):
                while not stop_tick.wait(10.0):
                    elapsed = int(time.time() - start_ts)
                    print(f"          ... 后端提取与向量入库中，已耗时 {elapsed}s（正常处理中，请勿关闭或点击选中窗口）", flush=True)

            ticker = threading.Thread(target=heartbeat, daemon=True)
            ticker.start()
            try:
                imported, failed, msg = upload_one(args.base_url, fp, headers, args.timeout)
                stop_tick.set()
                ticker.join(timeout=0.5)
                cost = time.time() - st
                if failed > 0 and imported == 0:
                    fail_files += 1
                    failures.append((name, msg or "解析/入库失败"))
                    print(f"[{idx:03d}/{len(pending):03d}] ✗ 失败 ({sz_mb:.1f}MB, {cost:.1f}s): {name[:48]} -> {msg}", flush=True)
                else:
                    ok_files += 1
                    added_chunks += imported
                    if fp.lower().endswith(".pdf") and imported > 0:
                        maybe_rename_latest_pdf_doc(args.base_url, headers, name)
                    completed.add(file_key(fp))
                    save_progress(completed)
                    avg = (time.time() - t0) / idx
                    eta = fmt_duration(avg * (len(pending) - idx))
                    note = f" | 备注: {msg}" if msg else ""
                    dedup_tag = "（全部重复已自动去重）" if imported == 0 else f"新增 {imported} 条切片"
                    print(
                        f"[{idx:03d}/{len(pending):03d}] ✓ {dedup_tag} ({sz_mb:.1f}MB, {cost:.1f}s, 预计剩余 {eta}): {name[:45]}{note}",
                        flush=True,
                    )
            except urllib.error.HTTPError as err:
                stop_tick.set()
                ticker.join(timeout=0.5)
                cost = time.time() - st
                detail = err.read().decode("utf-8", errors="replace")[:160]
                fail_files += 1
                failures.append((name, f"HTTP {err.code}: {detail}"))
                print(f"[{idx:03d}/{len(pending):03d}] ✗ HTTP {err.code} ({cost:.1f}s): {name[:45]} -> {detail}", flush=True)
            except Exception as err:
                stop_tick.set()
                ticker.join(timeout=0.5)
                cost = time.time() - st
                fail_files += 1
                failures.append((name, str(err)))
                print(f"[{idx:03d}/{len(pending):03d}] ✗ 异常 ({cost:.1f}s): {name[:45]} -> {err}", flush=True)

            if args.pause > 0 and idx < len(pending):
                time.sleep(args.pause)
    except KeyboardInterrupt:
        print("\n已手动中断，当前已完成进度已保存，下次直接重新运行即可无缝续传！")

    try:
        docs_after, chunks_after = get_kb_stats(args.base_url, headers)
    except Exception:
        docs_after, chunks_after = docs_before, chunks_before + added_chunks

    print("\n" + "=" * 72)
    print(f"本次导入结束 | 用时：{fmt_duration(time.time() - t0)}")
    print(f"成功文件：{ok_files} 个 | 失败文件：{fail_files} 个 | 本次新增切片：{added_chunks} 条")
    print(f"知识库最新规模：{docs_after} 篇文档（+{docs_after - docs_before}） / {chunks_after} 条切片（+{chunks_after - chunks_before}）")
    if failures:
        print("失败清单（可直接重跑脚本自动补导）：")
        for fn, reason in failures[:20]:
            print(f"  - {fn}: {reason}")
    print("=" * 72)
    return 0 if fail_files == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
