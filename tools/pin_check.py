"""版本钉快照比对：各文档「被引版本」 vs 被引文档「头部自声明现行版本」。

设计原则（反硬编码）：基准不内置——现行版本一律从被引文档自身头部实时读取，
文档 bump 后本工具无需任何维护；历史事件戳（带日期的历史修订条目里描述的旧版本）
按 12-文档审计 §7.4 规则属 accepted 例外，输出中需人工判读。

口径：
- 当前态指针（依据行/上游行/§八 quick-index/§九 关联文档/00 §10 进度表行首版本声明）必须与实际版本一致；
- 历史事件戳保留原版本号，不改写；
- 00 进度表钉无历史戳形态（行首即当前态），不一致即为漏刷，须当轮修复；
- 版本钉双形态：A=名称后随版本（含可选括号隔档）；B=名称后圆括号内嵌 REQ-DOC 编号+版本
  （`名称（REQ-DOC-0NN vN.M）`）。形态 B 为 2026-12-05 补补的盲区（原正则被括号吞档后落空）。

用法：仓库根目录执行  python tools/pin_check.py
（2026-12-10 迁入仓库纳管，见 tools/README.md）
退出码：0=执行完成（不一致条目需人工判读，不视为工具失败）；1=用法/环境错误
"""
import re
import sys
import pathlib

# Windows 控制台默认 GBK：✅/⚠️ 等符号在打印历史判读明细时触发 UnicodeEncodeError，
# 致工具以 traceback 退出（exit 1）——2026-12-05 修复：stdout/stderr 强制 UTF-8。
for _stream in (sys.stdout, sys.stderr):
    try:
        _stream.reconfigure(encoding="utf-8")
    except (AttributeError, ValueError):
        pass

DOCS_ROOT = pathlib.Path("docs")

# 各文档现行版本的头部声明格式（依头部体例分流；无法机读的文档跳过比对并明示）
HEADER_PATTERNS = {
    "default": r"编号 (?:REQ|ARC)-DOC-\d+ / 版本 (v[\d.]+)",
    "架构设计": r"^\| 版本 \| (v[\d.]+)",
    "素材分类与数据字典": r"状态：已确认基线[^；]*；(v[\d.]+) 修订",
    "缺口分析": r"^# 缺口分析（(v[\d.]+)）",
    "素材清单与命名规范": r"^# 素材清单[^（]*（(?:主清单，)?(v[\d.]+)）",
}
# 00-需求总览为总览文档（无 REQ/ARC 编号与 vN.M 版本行），不参与被引比对

PIN_RE_TEMPLATE = r"`?{name}(?:\.md)?`?\s*(?:（[^）]*）)?\s*v(\d+\.\d+)"

# 形态 B（2026-12-05 扩展，原盲区）：版本写在紧随名称的圆括号内、且括号内含 REQ-DOC 编号——
# 例：`11-验收要点`（REQ-DOC-011 v1.6）：编号规则……。形态 A 的可选括号组会整体吞掉
# 「（REQ-DOC-011 v1.6）」再找版本号而落空，此类钉长期逃检（10-需求规格 §5.3 应用说明
# 两枚 v1.6 实际已 stale 至 v1.9/v1.15 由本轮人工发现）。两种形态互补不重叠：
# 括号内含版本只走 B，版本在括号后只走 A。
PIN_RE_PAREN_TEMPLATE = r"`?{name}(?:\.md)?`?\s*（[^）]*REQ-DOC-\d+\s+v(\d+\.\d+)[^）]*）"

# 形态 C/D（2026-12-05 二次扩展，alias 盲区转模板）：
# C1=《全名》vN（《19-数据设计》v1.2）；C2=NN《简称》vN（16《端侧详设》v1.7）；
# D=NN 简称 vN（11 验收要点 v1.6、10 需求规格 v1.18——数字与简称空格分隔、无书名号）。
# 曾因这三种形态逃检致 18 §一 编制依据三枚 stale（16 v1.7/11 v1.6/10 v1.18）与多文档依据行滞后。
PIN_RE_BOOK_TEMPLATE = r"《{name}》\s*v(\d+\.\d+)"
PIN_RE_NUM_BOOK_TEMPLATE = r"{num}《{short}》\s*v(\d+\.\d+)"
PIN_RE_NUM_SPACE_TEMPLATE = r"{num}\s+{short}\s+v(\d+\.\d+)"

# 00-需求总览 §10 进度表钉：行首单元格=简称（可带「NN 」前缀或内嵌 vN），
# 版本声明或在首格（「架构设计 v1.5」）或在状态格（「✅ v1.7」）。
# 该表原为机检盲区（2026-12-04 A-V11-01：PIN_RE 要求「名称后随版本」，
# 而进度表为「名称与版本分列/版本前置」，五轮级联累计漏刷 10 处）——本映射补覆盖。
PROGRESS_ALIASES = {
    "架构设计": "架构设计", "部署方案": "部署方案", "素材类型": "素材分类与数据字典",
    "缺口分析": "缺口分析", "素材总目": "素材清单与命名规范", "需求规格": "需求规格",
    "验收要点": "验收要点", "文档审计": "文档审计", "演进规划": "演进规划",
    "端侧设计": "端侧设计", "任务拆解": "任务拆解", "端侧详设": "端侧详设",
    "测试用例": "测试用例", "设计矩阵": "设计矩阵", "数据设计": "数据设计",
    "接口契约": "接口契约", "工程规范": "工程规范", "总体方案": "总体方案",
}


def progress_table_pins(versions):
    """读取 00-需求总览 §10 进度表的当前态版本钉（简称 → stem）。

    仅认两种合法形态：首格内嵌版本（「| 架构设计 v1.5 | ✅ 已定稿（…」）
    或状态格紧随表情符号的版本（「| 16 端侧详设 | ✅ v1.7（…」）；
    其余行（模块文档行/无版本行）天然不匹配，不计漏报。
    """
    pins = []
    f = DOCS_ROOT / "需求文档" / "需求总览.md"
    if not f.is_file():
        return pins
    for i, line in enumerate(f.read_text(encoding="utf-8").splitlines(), 1):
        m = re.match(r"^\|\s*([^|]+?)\s*\|\s*([^|]+?)\s*\|", line)
        if not m:
            continue
        cell, status = m.group(1).strip(), m.group(2).strip()
        cm = re.match(r"^(?:(\d{2})\s+)?(.+?)(?:\s+(v[\d.]+))?$", cell)
        if not cm:
            continue
        alias = PROGRESS_ALIASES.get(cm.group(2).strip())
        if not alias or alias not in versions:
            continue
        # 版本声明两形态：首格内嵌（「架构设计 v1.5」）或状态格紧随（「✅ v1.7」）
        declared = cm.group(3)
        if not declared:
            sm = re.match(r"^(?:[✅⚠️❌⏸]\s*)?(v[\d.]+)", status)
            if sm:
                declared = sm.group(1)
        if declared:
            pins.append((i, alias, declared))
    return pins


def current_versions():
    """从各文档头部实时读取自声明现行版本。"""
    versions = {}
    unreadable = []
    for f in sorted(DOCS_ROOT.rglob("*.md")):
        stem = f.stem
        pat = HEADER_PATTERNS.get(stem, HEADER_PATTERNS["default"])
        m = re.search(pat, f.read_text(encoding="utf-8"), re.M)
        if m:
            versions[stem] = m.group(1)
        elif stem != "需求总览":
            unreadable.append(stem)
    return versions, unreadable


def main():
    if not DOCS_ROOT.is_dir():
        print("ERROR: docs/ 不存在，请在仓库根目录执行", file=sys.stderr)
        return 1

    versions, unreadable = current_versions()
    print("=== 现行版本（头部自声明，实时读取）===")
    for k, v in sorted(versions.items()):
        print(f"  {k}: {v}")
    if unreadable:
        print(f"  [版本无法机读，跳过比对] {', '.join(unreadable)}")

    def stem_parts(stem):
        m = re.match(r"(\d+)-(.+)", stem)
        return (m.group(1), m.group(2)) if m else (None, stem)

    def build_patterns(name):
        num, short = stem_parts(name)
        pats = [
            PIN_RE_TEMPLATE.format(name=re.escape(name)),
            PIN_RE_PAREN_TEMPLATE.format(name=re.escape(name)),
            PIN_RE_BOOK_TEMPLATE.format(name=re.escape(name)),
        ]
        if num:
            pats.append(PIN_RE_NUM_BOOK_TEMPLATE.format(num=num, short=re.escape(short)))
            pats.append(PIN_RE_NUM_SPACE_TEMPLATE.format(num=num, short=re.escape(short)))
        return tuple(re.compile(p) for p in pats)

    compiled = {name: build_patterns(name) for name in versions}

    bad = []
    for f in sorted(DOCS_ROOT.rglob("*.md")):
        for i, line in enumerate(f.read_text(encoding="utf-8").splitlines(), 1):
            for name, ver in versions.items():
                seen = set()
                for pattern in compiled[name]:
                    for m in pattern.finditer(line):
                        pin = "v" + m.group(1)
                        if pin in seen:  # 两形态同一阑尾不重复登记
                            continue
                        seen.add(pin)
                        if pin != ver:
                            bad.append((f.name, i, name, pin, ver, line.strip()[:80]))

    # 00 §10 进度表钉（A-V11-01 补覆盖；行首简称 → stem）
    prog = []
    for i, alias, declared in progress_table_pins(versions):
        if declared != versions[alias]:
            prog.append((i, alias, declared, versions[alias]))
    if prog:
        print("=== 00 进度表版本钉不一致（当前态指针，无历史戳豁免）===")
        for i, alias, declared, ver in prog:
            print(f"  00-需求总览.md:{i} [{alias} 行首声明 {declared} ≠ 现行 {ver}]")
        print(f"共 {len(prog)} 处")
    else:
        print("=== 00 进度表版本钉：全部对齐 ===")
    bad.extend(("00-需求总览.md", i, alias, d, v, "进度表行首版本声明") for i, alias, d, v in prog)

    print("=== 版本钉不一致（含历史事件戳，需人工判读）===")
    for b in bad:
        print(f"  {b[0]}:{b[1]} [{b[2]} 钉 {b[3]} ≠ 现行 {b[4]}] {b[5]}")
    print(f"共 {len(bad)} 处")
    if not bad:
        print("RESULT: PASS（零不一致）")
    else:
        print("RESULT: 需人工判读——带日期的历史修订条目内旧版本号为 accepted 例外（12 §7.4 规则）；"
              "其余逐条核对是「历史事件戳保留」还是「当前态指针漏刷」")
    return 0


if __name__ == "__main__":
    sys.exit(main())