# tools — 治理机检工具（仓库纳管）

> 2026-12-10 迁入仓库纳管。此前两个脚本只存于 `.workbuddy/tools/`（会话工作区资产、
> 被 .gitignore 排除），导致**新会话 / CI / 异地检出无法复现机检**——治理基础设施必须随仓库走。

| 脚本 | 用途 | 运行方式 | 退出码 |
|---|---|---|---|
| `docs_crossref_audit.py` | 文档引用可达性复核（相对路径存在性 / REQ-DOC 编号 / TC↔TASK 映射 / 功能编号 / 章节引用）；同时输出审计节编号连续性与任务卡全集 | `python tools/docs_crossref_audit.py` | 0=PASS；1=FAIL |
| `build_client.ps1` | **客户端构建/测试入口**（Windows）：自动探测并注入 cargo 所需三类环境（`CARGO_HOME`——必须是**与项目现有 target 指纹匹配**的那份依赖缓存；**MSVC linker**（VS 常在 `Program Files (x86)`）；**pkg-config + `PKG_CONFIG_PATH`**（GTK4 的 -sys crate 靠它定位系统库）），随后执行 `build`/`test`/`release`/`clippy`/`fmt`；退出码透传（可作门禁）。**实测**：开发者终端式环境下 `build` 与 `test` 均 OK（test 82 passed）。**已知边界**：本机**无 Windows SDK**（缺 kernel32.lib）且 Rust 无 self-contained 导入库 → 任何**依赖重编**都会链接失败，故 CARGO_HOME 必须选与现有 target 指纹匹配者 | `powershell -ExecutionPolicy Bypass -File tools\build_client.ps1 test` | 0=成功；非 0=cargo 退出码 |
| `api_envelope_check.py` | **服务端错误响应契约自检**（门禁用）：批量打 7 条错误路径（未命中路由/缺 Bearer/非法 token/缺参/不存在项目/不存在上传任务等），断言均为**标准信封**（content-type JSON + code/message/data 三键齐备）；任一不合规退出码 1。依据 20 §四 统一信封。**注**：`/api/v1/projects/{id}` 契约未定义 → 期望 4008（端点不存在），属**正确行为** | `python tools/api_envelope_check.py` | 0=全部合规；1=有不合规；2=连接失败 |
| `container_policy_check.py` | **dev01 容器重启策略巡检**（常设隐患项）：列出各容器 restart policy，`policy=no` 即报「主机重启后不会自动拉起」的隐患；退出码 1=有隐患（可作门禁）。判据：`unless-stopped`/`always` 覆盖**主机重启**与**真实进程崩溃**；**人工 `docker stop`/`docker kill` 不自愈**（Docker 语义：人工停止打手动标记，`always` 同样不自愈） | `python tools/container_policy_check.py` | 0=无隐患；1=有隐患；2=连接失败 |
| `doc_size_scan.py` | **文档与代码尺寸复扫**（规则 22 硬限的可复现机检）：docs ≤ 15,360 B（KB=1,024 B）、代码 ≤ 800 行；输出超限清单，退出码 1=有超限（可作 CI 门禁） | `python tools/doc_size_scan.py` | 0=无超限；1=存在超限 |
| `pin_check.py` | 版本钉快照比对（各文档「被引版本」vs 被引文档头部自声明现行版本；反硬编码，基准实时读取） | `python tools/pin_check.py` | 0=执行完成（不一致条目需人工判读）；1=用法/环境错误 |

## 环境变量（敏感配置不入库）

| 变量 | 用途 |
|---|---|
| `HERMITIX_DEV01_BASE` | dev01 测试机基址（如 `http://<host>:18760`）；默认 `http://127.0.0.1:18760` |
| `HERMITIX_SMOKE_USER` / `HERMITIX_SMOKE_PASSWORD` | smoke 测试账号与口令（**不设默认值**，缺失时相关用例跳过并提示） |

> **为什么**：本仓库在 GitHub 上**公开** → 内网地址与测试口令不写进代码/文档，改为运行时注入。

## 仓库根解析

两个脚本均**按脚本自身位置自动推断仓库根**（`<repo>/tools/` 上溯两级），无需硬编码路径；
环境变量 `HERMITIX_ROOT` 可显式覆盖（CI 或异地检出时使用）。

## 为什么要有尺寸扫描脚本

历轮「有 N 个文档超限」的结论靠**人工登记的快照**——文档一增长快照即过期
（2026-07-10 实测：登记「13 个超限」，同日写完审计母册即变 14 个）。
**结论应以本脚本的当前输出为准**，登记时须写明「口径 + 复扫命令 + 时点」。

## 使用纪律

- **只读**：两个脚本均不修改任何文件，仅输出检查结果与需人工判读的条目；
- **机检不能只看 PASS，必须看统计数字**——空集即 FAIL（规则 22 ⑨）；
- 迁移或修改脚本后，必须在新会话/新机器上至少跑通一次，确认真实可复现。
