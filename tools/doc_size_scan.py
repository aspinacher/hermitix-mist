#!/usr/bin/env python3
"""doc_size_scan.py — 文档与代码尺寸复扫（规则 22 硬限的可复现机检）

为什么需要这个脚本：历轮「有 N 个文档超限」的结论靠**人工登记的快照**——文档一增长，
快照即过期（2026-07-10 实测：登记「13 个超限」，同日写完审计母册即变 14 个）。
本脚本把结论变成**一条命令可复现的当前真值**。

口径（与规则 22 一致，2026-12-10 写死）：
- KB = 1,024 B（IEC）：2.5 KB = 2,560 B；4 KB = 4,096 B；8 KB = 8,192 B；15 KB = 15,360 B；
- 一般文档 `docs/**/*.md` ≤ 15,360 B；规则细则 `~/.dsh/rules/*.md` ≤ 8,192 B；
- 单个代码文件 ≤ 800 行（行数，非字节）。

用法：
  python tools/doc_size_scan.py            # 复扫仓库（docs + client/src + server/src）
  python tools/doc_size_scan.py --json     # 机器可读输出

退出码：0=无超限；1=存在超限（可作为 CI 门禁）。
"""

import json
import os
import sys

DOC_LIMIT = 15 * 1024          # 15 KB（IEC）
CODE_LINE_LIMIT = 800

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def _walk_md(root):
    out = []
    for dirpath, _dirs, files in os.walk(root):
        for name in files:
            if name.endswith(".md"):
                out.append(os.path.join(dirpath, name))
    return out


def scan_docs():
    rows = []
    docs_dir = os.path.join(REPO_ROOT, "docs")
    for path in _walk_md(docs_dir):
        rel = os.path.relpath(path, REPO_ROOT).replace(os.sep, "/")
        size = os.path.getsize(path)
        rows.append({"path": rel, "bytes": size, "limit": DOC_LIMIT, "over": size > DOC_LIMIT})
    rows.sort(key=lambda r: (-r["bytes"], r["path"]))
    return rows


def scan_code():
    rows = []
    for rel_dir in ("client/src", "server/src/main/java", "server/src/test/java"):
        base = os.path.join(REPO_ROOT, rel_dir)
        if not os.path.isdir(base):
            continue
        for dirpath, _dirs, files in os.walk(base):
            for name in files:
                if not name.endswith((".rs", ".java")):
                    continue
                path = os.path.join(dirpath, name)
                rel = os.path.relpath(path, REPO_ROOT).replace(os.sep, "/")
                with open(path, "r", encoding="utf-8", errors="replace") as fh:
                    lines = sum(1 for _ in fh)
                rows.append({"path": rel, "lines": lines, "limit": CODE_LINE_LIMIT,
                             "over": lines > CODE_LINE_LIMIT})
    rows.sort(key=lambda r: (-r["lines"], r["path"]))
    return rows


def main():
    as_json = "--json" in sys.argv
    docs = scan_docs()
    code = scan_code()
    over_docs = [r for r in docs if r["over"]]
    over_code = [r for r in code if r["over"]]
    if as_json:
        print(json.dumps({
            "caliber": "KB=1024B; doc_limit=15360B; code_limit=800 lines",
            "docs_total": len(docs), "docs_over": len(over_docs),
            "code_total": len(code), "code_over": len(over_code),
            "over_docs": over_docs, "over_code": over_code,
        }, ensure_ascii=False, indent=2))
    else:
        print("口径：KB=1024B；文档上限 15360 B；代码上限 800 行")
        print("docs：共 {} 个，超限 {} 个".format(len(docs), len(over_docs)))
        for r in over_docs:
            print("  OVER {:>6} B  {}".format(r["bytes"], r["path"]))
        print("code：共 {} 个，超限 {} 个".format(len(code), len(over_code)))
        for r in over_code:
            print("  OVER {:>6} 行  {}".format(r["lines"], r["path"]))
    return 1 if (over_docs or over_code) else 0


if __name__ == "__main__":
    sys.exit(main())
