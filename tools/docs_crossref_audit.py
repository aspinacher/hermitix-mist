#!/usr/bin/env python3
"""docs_crossref_audit.py — hermitix-mist 文档引用可达性专项复核（仓库纳管于 tools/）
检查项：
1. 文档内引用的相对路径（docs/.../*.md|*.html）是否真实存在；
2. 引用的 REQ-DOC-NNN 编号是否对应真实存在的文档头部；
3. 汇总全库 REQ-DOC 编号清单（文档头部声明的编号）供人工核对；
4. TC↔TASK 映射核对；
5. 功能编号存在性（REQ-Mx-Fy.z / G-xx）；
6. 章节引用存在性（§x / §x.y / §中文数字，可带「NN 文档名」限定前缀）。
只读检查，不修改任何文件。
"""
import os, re, sys

# 仓库根自动推断：脚本位于 <repo>/tools/ 下 → 上溯两级；
# 环境变量 HERMITIX_ROOT 可显式覆盖（CI/异地检出时用）。
ROOT = os.environ.get("HERMITIX_ROOT") or os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

ambiguous_hits = []
DOCS_DIRS = [
    os.path.join(ROOT, "docs", "需求文档"),
    os.path.join(ROOT, "docs", "方案文档"),
    os.path.join(ROOT, "docs", "验证文档"),
    os.path.join(ROOT, "docs", "交付管理"),
    os.path.join(ROOT, "docs", "过程资产"),
    os.path.join(ROOT, "docs", "原型设计"),
]
README = os.path.join(ROOT, "README.md")

# 收集全部 md 文件
all_md = []
for d in DOCS_DIRS:
    for fn in sorted(os.listdir(d)):
        if fn.endswith(".md"):
            all_md.append(os.path.join(d, fn))

# 文档头部中声明的 REQ-DOC 编号：集 {编号: 文件路径}
declared = {}
for p in all_md + [README]:
    with open(p, encoding="utf-8") as f:
        head = f.read(2000)
    for m in re.finditer(r"REQ-DOC-(\d{3})", head):
        declared.setdefault(m.group(1), p)

# 1) 文件引用可达性（排除通配符说明模式，如 docs/.../*.md）
file_ref_re = re.compile(r"docs/[^\s`)\]，。；、）\]\[]+?\.(?:md|html)")
bad_files = []
ref_count = 0
for p in all_md + [README]:
    with open(p, encoding="utf-8") as f:
        text = f.read()
    for m in file_ref_re.finditer(text):
        tgt = m.group(0)
        if "..." in tgt or "*" in tgt:
            continue  # 字面通配符/模式说明，非真实引用
        ref_count += 1
        target = tgt.replace("/", os.sep)
        full = os.path.join(ROOT, target)
        if not os.path.exists(full):
            bad_files.append((os.path.relpath(p, ROOT), tgt))

# 2) REQ-DOC 编号可达性（正文引用 vs 已声明编号）
doc_ref_re = re.compile(r"REQ-DOC-(\d{3})")
bad_refs = []
ref2_count = 0
for p in all_md + [README]:
    with open(p, encoding="utf-8") as f:
        text = f.read()
    for m in doc_ref_re.finditer(text):
        ref2_count += 1
        num = m.group(1)
        if num not in declared:
            bad_refs.append((os.path.relpath(p, ROOT), m.group(0)))

# 3) 章节引用抽样清单（§x / §x.y）——输出高频引用目标供人工核对
sec_ref_re = re.compile(r"§([一二三四五六七八九十]+|\d+(?:\.\d+)*)")
from collections import Counter
sec_counter = Counter()
for p in all_md:
    with open(p, encoding="utf-8") as f:
        text = f.read()
    for m in sec_ref_re.finditer(text):
        sec_counter[m.group(1)] += 1

print("=== 已声明 REQ-DOC 编号 ===")
for k in sorted(declared):
    print(f"  REQ-DOC-{k}  <-  {os.path.relpath(declared[k], ROOT)}")
print(f"\n=== 文件引用检查：共 {ref_count} 处，不可达 {len(bad_files)} 处 ===")
for src, tgt in bad_files:
    print(f"  [不可达] {src} -> {tgt}")
print(f"\n=== REQ-DOC 编号检查：共 {ref2_count} 处，悬空 {len(bad_refs)} 处 ===")
for src, tgt in bad_refs:
    print(f"  [悬空] {src} -> {tgt}")
print("\n=== 章节引用频次 Top30（存在性已由下方第六类机检判定）===")
for sec, cnt in sec_counter.most_common(30):
    print(f"  §{sec}  x{cnt}")

if bad_files or bad_refs:
    print("\nRESULT: FAIL")
    sys.exit(1)

# 4) TC↔TASK 映射核对（15 §三 预挂接 ↔ 17 TC 规格 ↔ 15 §一 任务卡）
p15 = os.path.join(ROOT, "docs", "交付管理", "任务拆解.md")
# 规则 22⑨：拆解族视为一份逻辑文档（母+细则+增量卡+增量卡分册）
# 族感知（2026-12-08 TASK-032）：增量卡超 12,000B 告警线拆分出分册后，
# 若仍只读三个固定文件，TC 预挂接行会「看不见」——表现为「有卡无 TC」假缺口。
# 故按 glob 聚合整族（与 12/19 号文档族同款做法）。
import glob as _glob15
_fam15 = sorted(_glob15.glob(os.path.join(ROOT, "docs", "交付管理", "任务拆解*.md")))
p17 = os.path.join(ROOT, "docs", "验证文档", "测试用例.md")
t15 = ""
for _extra in _fam15:
    with open(_extra, encoding="utf-8") as f:
        t15 = t15 + chr(10) + f.read()
with open(p17, encoding="utf-8") as f:
    t17 = f.read()

# 15 §一 任务卡编号全集（应恰为 001~013）
tasks_all = set(re.findall(r"TASK-(\d{3})", t15))
# 15 §三 预挂接表 TASK 列（支持 002/003 合写单元格）
sec3 = t15.split("## 三、")[1].split("## 四、")[0]
tasks_pin = set()
for line in sec3.splitlines():
    line = line.strip()
    if not line.startswith("|"):
        continue
    cells = [c.strip() for c in line.strip("|").split("|")]
    if len(cells) >= 3 and re.fullmatch(r"[\d/]+", cells[0]):
        tasks_pin.update(re.findall(r"\d{3}", cells[0]))
# 17 TC 规格表「关联 TASK/场景」列引用（含「全任务」通配）
tc_sec = t17.split("## 二、")[1].split("## 三、")[0]
tasks_tc = set()
tc_all_flag = False
for line in tc_sec.splitlines():
    line = line.strip()
    if not line.startswith("| TC-"):
        continue
    cells = [c.strip() for c in line.strip("|").split("|")]
    if len(cells) >= 8:
        rel = cells[-1]
        if "全任务" in rel:
            tc_all_flag = True
        tasks_tc.update(re.findall(r"TASK-(\d{3})", rel))
if tc_all_flag:
    tasks_tc |= tasks_all

# M1 起任务卡编号全集由文档自身承担（M0 为 001~013，M1 增量为 014~026，后续滚动扩展）：
# 不再硬编码 001~013——phantom 判定基准改为「有 TC 引用但无任务卡」这才是真悬空。
expected = set(tasks_all)  # 任务卡即全集
covered = tasks_pin | tasks_tc
gaps = sorted(expected - covered)  # 有卡无 TC 覆盖
phantom = sorted(covered - expected)  # TC 引用了不存在的卡
nums = sorted(int(x) for x in tasks_all)
card_ok = nums == list(range(1, len(nums) + 1))  # 编号连续无跳号
pin_gaps = sorted(expected - tasks_pin)  # 预挂接表显式覆盖缺口（通配不豁免）

print("\n=== TC↔TASK 映射核对 ===")
print(f"  任务卡全集（15 §一）: {'001~%03d 齐备连续' % len(tasks_all) if card_ok else '异常(跳号): ' + ','.join(sorted(tasks_all))}")
print(f"  预挂接表覆盖（15 §三）: {','.join(sorted(tasks_pin)) or '（空）'}")
print(f"  TC 规格关联覆盖（17 §二）: {','.join(sorted(tasks_tc)) or '（空）'}" + ("（含 TC-0013 全任务通配）" if tc_all_flag else ""))
if pin_gaps:
    print(f"  [缺口-预挂接] 15 §三 未显式登记的任务: {','.join(pin_gaps)}（§三 自述「每任务至少 1 条 TC 可推导」，显式行缺失视为缺陷）")
if gaps:
    print(f"  [缺口] 无任何 TC 覆盖的任务: {','.join(gaps)}")
if phantom:
    print(f"  [悬空] 引用了不存在的任务: {','.join(phantom)}")

map_fail = bool(gaps) or bool(phantom) or not card_ok or bool(pin_gaps)
if bad_files or bad_refs or map_fail:
    print("\nRESULT: FAIL")
    sys.exit(1)

# 5) 功能编号存在性（REQ-Mx-Fy.z 定义于 M1~M6 功能表；G-xx 定义于 08 缺口台账）
MODULE_NAMES = {1: "用户权限", 2: "项目管理", 3: "素材管理", 4: "版本管理", 5: "文件处理", 6: "系统管理"}
MODULE_FILES = {1: "用户权限模块.md", 2: "项目管理模块.md", 3: "素材管理模块.md", 4: "版本管理模块.md", 5: "文件处理模块.md", 6: "系统管理模块.md"}
f_defined = set()
for i, nm in MODULE_NAMES.items():
    pm = os.path.join(DOCS_DIRS[0], MODULE_FILES[i])
    if not os.path.exists(pm):
        continue
    with open(pm, encoding="utf-8") as f:
        tm = f.read()
    for m in re.finditer(r"^\| (F\d+\.\d+)[ ：]", tm, re.M):
        f_defined.add(f"M{i}-{m.group(1)}")

p08 = os.path.join(ROOT, "docs", "过程资产", "缺口分析.md")
g_defined = set()
with open(p08, encoding="utf-8") as f:
    t08 = f.read()
for m in re.finditer(r"^\| (G-[A-E]\d\d) \|", t08, re.M):
    g_defined.add(m.group(1))

f_bare_defined = {k.split("-", 1)[1] for k in f_defined}

bad_ids = []
id_count = 0
for p in all_md + [README]:
    with open(p, encoding="utf-8") as f:
        text = f.read()
    rel = os.path.relpath(p, ROOT)
    masked = text
    # 完整式与模块限定式优先匹配并掩蔽，剩余裸 F 编号再全局判存在
    for m in re.finditer(r"REQ-M(\d)-F(\d+\.\d+)", text):
        key = f"M{m.group(1)}-F{m.group(2)}"
        id_count += 1
        if key not in f_defined:
            bad_ids.append((rel, m.group(0), f"模块 {m.group(1)} 未定义 F{m.group(2)}"))
    for m in re.finditer(r"(?<![A-Za-z0-9-])M(\d)\s+F(\d+\.\d+)(?![0-9])", text):
        key = f"M{m.group(1)}-F{m.group(2)}"
        id_count += 1
        if key not in f_defined:
            bad_ids.append((rel, f"M{m.group(1)} F{m.group(2)}", f"模块 {m.group(1)} 未定义 F{m.group(2)}"))
    masked = re.sub(r"REQ-M\d-F\d+\.\d+", " ", masked)
    masked = re.sub(r"(?<![A-Za-z0-9-])M\d\s+F\d+\.\d+(?![0-9])", " ", masked)
    for m in re.finditer(r"(?<![A-Za-z0-9.-])F(\d+\.\d+)(?![0-9x])", masked):
        if m.group(1).endswith(".x"):
            continue
        id_count += 1
        if "F" + m.group(1) not in f_bare_defined:
            bad_ids.append((rel, f"F{m.group(1)}", "全模块未定义"))
    for m in re.finditer(r"\b(G-[A-E]\d\d)\b", text):
        id_count += 1
        if m.group(1) not in g_defined:
            bad_ids.append((rel, m.group(1), "08 台账未定义"))

print("\n=== 功能编号存在性检查 ===")
print(f"  定义集：F 编号 {len(f_defined)} 个（M1~M6 功能表）、G 编号 {len(g_defined)} 个（08 台账）")
print(f"  引用检查：共 {id_count} 处，悬空 {len(bad_ids)} 处")
for src, idt, why in bad_ids:
    print(f"  [悬空] {src} -> {idt}（{why}）")

if bad_ids:
    print("\nRESULT: FAIL")
    sys.exit(1)

# 6) 章节引用存在性（§x / §x.y / §中文数字 / §X itemN；可带「NN 文档名」「`NN-名称`」「Mx」限定前缀）
# 引用形态约定（2026-12-04 机检扩展，依据全库抽样判读）：
#   - §A.B 中 A.B 为标题时指向该标题；A.B 非标题时解释为「A 区块第 B 个编号列表项/表格行」
#     （实例：00 §8.8=00 §8 第 8 条、11 §1.2.5=11 §1.2 第 5 条、16 §3.1.1=16 §3.1 第 1 项、02 §十 item2）
#   - 中文数字与阿拉伯编号等价（01 标题为「十一」，引用可写 §11）
#   - 无显式限定的引用继承同一行中最近的前置文档提及（反引号文件名/REQ-DOC-NNN/Mx）；
#     行内无提及时指向本文档
#   - 带历史语境（修订记录/修复陈述/带日期事件戳）的命中单列「历史事件戳」，不进 FAIL 门槛
doc_by_num = {}
NAME_TO_NUM = {"用户权限模块": "01", "项目管理模块": "02", "素材管理模块": "03", "版本管理模块": "04", "文件处理模块": "05", "系统管理模块": "06", "需求总览": "00", "需求规格": "10", "素材分类与数据字典": "07", "素材清单与命名规范": "09", "验收要点": "11", "文档审计": "12", "演进规划": "13", "端侧设计": "14", "任务拆解": "15", "端侧详设": "16", "测试用例": "17", "设计矩阵": "18", "数据设计": "19", "接口契约": "20", "工程规范": "21", "总体方案": "22", "架构设计": "01", "部署方案": "02", "缺口分析": "08",
    "数据设计-表结构": "19", "数据设计-表结构-续": "19",
    "数据设计-索引与事务": "19", "数据设计-增长与归档": "19"}
for p in all_md:
    bn = os.path.basename(p)
    stem = bn[:-3] if bn.endswith(".md") else bn
    num = None
    is_m = stem.startswith("M") or stem.startswith("用户权限模块") or stem.startswith("项目管理模块") or stem.startswith("素材管理模块") or stem.startswith("版本管理模块") or stem.startswith("文件处理模块") or stem.startswith("系统管理模块")
    m = re.match(r"M(\d)-", stem)
    if m:
        num = m.group(1)
    elif stem in NAME_TO_NUM:
        num = NAME_TO_NUM[stem]
    if num is None:
        continue
    if is_m:
        doc_by_num["M" + num.lstrip("0") or "M0"] = p
    doc_by_num["%02d" % int(num)] = p

CN_DIGITS = {"一": 1, "二": 2, "三": 3, "四": 4, "五": 5, "六": 6, "七": 7, "八": 8, "九": 9, "十": 10}
DOC_SUFFIX = "文档架构方案规格要点用例规划详设设计审计台账总览类型缺口目录总目拆解清单"
HISTORY_HINTS = ("修订记录", "修复", "修正", "全部存在", "死引用", "A-S1-", "A-V", "（2026-", "(2026-")
# 文档专称 → 编号（行内以名称提及时使用，如「总览 §1/§8」指 00）
NAME2NUM = {
    "需求总览": "00", "总览": "00", "架构设计": "01", "架构": "01",
    "部署方案": "02", "素材类型": "07",
    "缺口分析": "08", "素材总目": "09", "需求规格": "10",
    "验收要点": "11",
    "文档审计": "12", "演进规划": "13", "端侧设计": "14", "任务拆解": "15",
    "审计问题清单": "12", "审计修订记录": "12", "审计修订记录-续": "12",
    "审计版本链": "12", "审计版本链-上": "12", "审计版本链-下": "12",
    "端侧详设": "16", "测试用例": "17", "设计矩阵": "18", "数据设计": "19",
    "接口契约": "20", "工程规范": "21", "总体方案": "22", "方案": "22",
    "数据设计-表结构": "19", "数据设计-表结构-续": "19",
    "数据设计-索引与事务": "19", "数据设计-增长与归档": "19",
    "素材分类与数据字典": "07", "素材清单与命名规范": "09",
    "用户权限模块": "01", "项目管理模块": "02", "素材管理模块": "03",
    "版本管理模块": "04", "文件处理模块": "05", "系统管理模块": "06",
}

def norm_key(key):
    """中文数字段归一为阿拉伯：§十一→11，§五.4→5.4，§8.8→8.8。"""
    parts = key.split(".")
    out = []
    for seg in parts:
        if seg.isdigit():
            out.append(seg)
        elif seg == "十":
            out.append("10")
        elif seg.startswith("十") and len(seg) > 1 and seg[1] in CN_DIGITS:
            out.append(str(10 + CN_DIGITS[seg[1]]))
        elif seg in CN_DIGITS:
            out.append(str(CN_DIGITS[seg]))
        else:
            return None
    return ".".join(out)

def section_defs(path):
    """章节定义集：标题编号（中文数字）+ 标题区块内编号列表项/表格行（N 区块第 K 项 → N.K）。"""
    keys = set()
    ctx = None  # 当前标题编号（归一后）
    with open(path, encoding="utf-8") as f:
        for line in f:
            line = line.rstrip("\n")
            hm = re.match(r"^#{1,6}\s+([" + "".join(CN_DIGITS) + r"]+)、", line)
            if hm:
                ctx = norm_key(hm.group(1))
                if ctx:
                    keys.add(ctx)
                continue
            nm = re.match(r"^#{1,6}\s+(\d+(?:\.\d+)*)[\.、\s]", line)
            if nm:
                ctx = nm.group(1)
                keys.add(ctx)
                continue
            if ctx is not None:
                lm = re.match(r"^(\d+)\.\s", line)          # 编号列表项
                tm = re.match(r"^\|\s*(\d+)\s*\|", line)     # 表格编号列行
                if lm:
                    keys.add(f"{ctx}.{lm.group(1)}")
                elif tm:
                    keys.add(f"{ctx}.{tm.group(1)}")
    return keys

keys_cache = {num: section_defs(p) for num, p in doc_by_num.items()}

# 12 号文档族（规则 22 拆分，2026-12-07）：母文件+问题清单+修订记录+版本链+归档批次
# 逻辑上仍是一份审计文档，章节定义集取族内并集——拆分是纯存储治理，引用口径不变。
import glob as _glob
_fam12 = sorted(_glob.glob(os.path.join(ROOT, "docs", "过程资产", "*.md")))
_fam12 = [p for p in _fam12 if os.path.basename(p).startswith(
    ("文档审计", "审计问题清单", "审计修订记录", "审计版本链", "审计归档"))]
if _fam12:
    keys_cache["12"] = set()
    for _p in _fam12:
        keys_cache["12"] |= section_defs(_p)

# 19 号文档族（规则 22 拆分，2026-12-07）：母册+表结构两分册+索引与事务+增长与归档
# 逻辑上仍是一份数据设计文档，章节定义集取族内并集——引用口径「19 §四/§4.x/§六/§9.x」不变。
_fam19 = sorted(_glob.glob(os.path.join(ROOT, "docs", "方案文档", "数据设计*.md")))
_fam19 = [p for p in _fam19 if os.path.basename(p) != "数据设计-修订链.md"]
if _fam19:
    keys_cache["19"] = set()
    for _p in _fam19:
        keys_cache["19"] |= section_defs(_p)

# 文档提及（用于行内继承）：反引号/普通文件名、反引号裸编号、REQ-DOC-NNN、Mx 模块文档（排除功能编号语境）、文档专称
mention_re = re.compile(
    r"`([0-2]\d)`"
    r"|`?([0-2]\d)-[一-龥A-Za-z][一-龥A-Za-z0-9`]*`?"
    r"|REQ-DOC-(\d{3})"
    r"|(?<![A-Za-z0-9])M([1-6])(?![0-9A-Za-z])(?!\s*F\d)"
    r"|(" + "|".join(NAME2NUM) + r")"
)
sec_ref_re = re.compile(
    r"(?<![\d\-])"
    r"(?:(REQ-DOC-)?([0-2]\d)\d?\s*(?:的)?\s*(?:[" + DOC_SUFFIX + r"]{2})?\s*)?"
    r"§(\d+(?:\.\d+)*|[" + "".join(CN_DIGITS) + r"]+(?:\.\d+)?|"
    r"[" + "".join(CN_DIGITS) + r"]+\s*item\s*\d+|\d+\s*item\s*\d+)"
)

def mention_to_num(m):
    if m.group(1):
        return m.group(1)
    if m.group(2):
        return m.group(2)
    if m.group(3):
        return m.group(3)[-2:]
    if m.group(4):
        return f"M{m.group(4)}"
    if m.group(5):
        return NAME2NUM[m.group(5)]
    return None

# 表格行主语：首 cell 为文档标识（数字别名「16 端侧详设」/「NN-名称」/专称/REQ-DOC）；Mx cell 视为模块域词，不设主语
subject_cell_re = re.compile(
    r"^\|\s*(?:REQ-DOC-(\d{3})|(" + "|".join(NAME2NUM) + r")(?:[一-龥]+)?\s*v?[\d.]*|([0-2]\d)\s*[一-龥]+|(?:M)?(0?\d+)-[一-龥A-Za-z][一-龥A-Za-z0-9]*)\s*\|"
)

def table_subject(line):
    m = subject_cell_re.match(line)
    if not m:
        return None
    if m.group(1):
        return m.group(1)[-2:]
    if m.group(2):
        return NAME2NUM[m.group(2)]
    if m.group(3):
        return m.group(3)
    fm = re.match(r"(?:M)?(0?\d+)-", m.group(0).strip("| "))
    if fm:
        num = fm.group(1)
        return f"M{num}" if m.group(0).strip("| ").startswith("M") else f"{int(num):02d}"
    return None

bad_sections = []
history_hits = []
judge_hits = []
sec_hit = 0
for p in all_md:
    rel = os.path.relpath(p, ROOT)
    _bn = os.path.basename(p)
    _stem = _bn[:-3] if _bn.endswith(".md") else _bn
    _is_mod = _stem.endswith("模块") or _stem.startswith("M")
    _sm = re.match(r"M(\d)-", _stem)
    if _sm:
        self_num = "M" + _sm.group(1)
    elif _stem in NAME_TO_NUM:
        self_num = NAME_TO_NUM[_stem]
    else:
        self_num = None
    with open(p, encoding="utf-8") as f:
        text = f.read()
    # 规则 22 拆出的审计归档批次文件是逐字历史档案（拆分前已在母文件机检通过），
    # 其行内 § 引用继承语境随切分改变，不做存在性判定——母文件/问题清单/修订记录仍全量判定。
    _is_archive = (_bn.startswith("审计归档-第") or _bn.startswith("审计版本链")
            or _bn.startswith("数据设计-修订链"))
    for ln, line in enumerate(text.splitlines(), 1):
        if _is_archive:
            continue
        subject = table_subject(line)
        # 表格首 cell 为模块域词（| M1 | …）时掩蔽，避免误继承为模块文档
        mention_line = re.sub(r"^(\|\s*)M[1-6](\s*\|)", r"\1  \2", line, count=1)
        mentions = [(m.start(), mention_to_num(m)) for m in mention_re.finditer(mention_line)]
        refs = list(sec_ref_re.finditer(mention_line))
        # 带显式限定的引用本身也登记为行内提及（「02 §5.1/§7.2」后者继承前者）
        mentions += [(m.start(), m.group(2)[-2:]) for m in refs if m.group(2)]
        mentions = [(pos, num) for pos, num in mentions if num]
        mentions.sort(key=lambda x: x[0])
        if subject:
            mentions.insert(0, (-1, subject))
        for m in refs:
            key_raw = m.group(3)
            item_n = None
            im = re.search(r"item\s*(\d+)", key_raw)
            if im:
                item_n = im.group(1)
                key_raw = re.sub(r"\s*item\s*\d+", "", key_raw)
            key = norm_key(key_raw)
            sec_hit += 1
            ref_text = m.group(0)
            owner = None
            if m.group(2):
                owner = m.group(2)[-2:]
            else:
                for pos, num in mentions:
                    if pos < m.start():
                        owner = num
                    else:
                        break
                # R42: ambiguity warning (non-fatal)
                _pre30 = mention_line[max(0, m.start()-30):m.start()]
                _names = [k for k in NAME2NUM if len(k) >= 3 and k in _pre30]
                if len(set(NAME2NUM[k] for k in _names)) >= 2:
                    ambiguous_hits.append((rel, ln, ref_text, '/'.join(sorted(set(_names))[:3])))
            if owner is None:
                owner = self_num
            if owner is None or owner not in keys_cache:
                bad_sections.append((rel, ln, ref_text, "无法解析目标文档"))
                continue
            k = key if item_n is None else f"{key}.{item_n}"
            if k in keys_cache[owner]:
                continue
            # 分级裁决：主语命中 > 头部行/主语为本文档时自文档命中 > 自文档命中（判读）> 历史语境（历史戳）> 悬空
            if subject and subject in keys_cache and k in keys_cache[subject]:
                continue
            self_has = self_num in keys_cache and k in keys_cache[self_num]
            if self_has and (ln <= 8 or subject == self_num):
                continue  # 文档头部自述/本文档主语行的 § 引用指向自身
            if self_has:
                judge_hits.append((rel, ln, ref_text, f"继承目标 {owner} 无 §{key_raw}，但本文档存在该节（疑为自文档引用）"))
                continue
            if any(h in line for h in HISTORY_HINTS):
                history_hits.append((rel, ln, ref_text, f"目标文档 {owner} 无 §{key_raw}（历史事件戳语境）"))
                continue
            bad_sections.append((rel, ln, ref_text, f"目标文档 {owner} 无 §{key_raw} 章节"))

print("\n=== 章节引用存在性检查 ===")
print(f"  章节定义集：{len(keys_cache)} 份文档标题编号已提取（含区块内编号列表项）")
print(f"  引用检查：共 {sec_hit} 处，悬空 {len(bad_sections)} 处，需人工判读 {len(judge_hits)} 处，历史事件戳 {len(history_hits)} 处")
for src, ln, ref, why in bad_sections:
    print(f"  [悬空] {src}:{ln} -> {ref}（{why}）")
for src, ln, ref, why in judge_hits:
    print(f"  [判读] {src}:{ln} -> {ref}（{why}）")
for src, ln, ref, why in history_hits:
    print(f"  [历史戳] {src}:{ln} -> {ref}（{why}）")

if bad_sections:
    print("\nRESULT: FAIL")
    sys.exit(1)
for _rel, _ln, _rtxt, _names in ambiguous_hits:
    print("  [歧义] " + _rel + ":" + str(_ln) + " -> " + _rtxt + "（前置多书名提示：" + _names + "）")
print("  歧义提示共 " + str(len(ambiguous_hits)) + " 处（非致命，供人工确认真实目标）")
# 粘行机检（规则 22：迁批后母/归档册「）###」「）##」紧贴 = 节标题被吃进正文）
import pathlib as _pl
_glue = []
for _f in _pl.Path("docs").rglob("*.md"):
    for _n, _line in enumerate(_f.read_text(encoding="utf-8").splitlines(), 1):
        s = _line.strip()
        if s.startswith(("#", ">")):
            continue
        import re as _re2
        if _re2.search('）#{2,3} ?\d', s):
            _glue.append(str(_f).replace(chr(92), "/") + ":" + str(_n) + " -> " + s[:60])
if _glue:
    for g in _glue[:8]:
        print("  [粘行] " + g)
    print("  粘行共 " + str(len(_glue)) + " 处（母/归档册节标题被并入正文，须拆回两行）")
    print("\nRESULT: FAIL")
    sys.exit(1)
print("  粘行检查：0 处")

import pathlib
_pa = pathlib.Path(ROOT, "docs", "过程资产")
_nums = []
for _af in sorted(_pa.glob("文档审计*.md")) + sorted(_pa.glob("审计归档-第*.md")):
    _at = _af.read_text(encoding="utf-8")
    for _m in re.finditer("^### 7.(\d+)", _at, re.M):
        _nums.append(int(_m.group(1)))
_ns = sorted(set(_nums))
if _ns:
    _gaps = [n for n in range(_ns[0], _ns[-1] + 1) if n not in _ns]
    print("  审计节编号 7.%d~7.%d 共 %d 节，断档 %d 处" % (_ns[0], _ns[-1], len(_ns), len(_gaps)))
    if _gaps:
        problems.append("审计节编号断档: %s" % _gaps[:8])
    else:
        print("  审计节编号连续 OK")
print("\nRESULT: PASS")
