#!/usr/bin/env python3
"""container_policy_check.py — dev01 容器重启策略巡检（常设隐患项）

为什么需要这个脚本：dev01 是一台**会周期性自行重启**的共享主机（2026-07-10 实测：08:10:05
整机重启，容器同毫秒批量停止）。此时 `restart policy = no` 的容器**必然停在 Exited**，需人工
start —— 即「机器重启 = 全员停摆」的隐患。

判据（2026-12-10 与另一工作区会话的对照实验互证）：
- 本项依据规则 28 细则的 **OF-5（权威行是哪一行？）**：policy 取 docker inspect 的 `RestartPolicy.Name` 原文，
  不按换算值或直觉推断；
- 本项依据 **OF-6（触发手段与被测对象同构？）**：人工 stop/kill 不自愈属**设计如此**，不可用其否定崩溃自愈。
- `unless-stopped` / `always`：**主机重启** ✅ 自愈、**真实进程崩溃** ✅ 自愈；
- **操作员 `docker stop` / `docker kill`** ❌ 不自愈（Docker 语义：人工停止打手动标记，
  `always` 同样不自愈）——这是设计如此，不是策略失效。

用法：
  python tools/container_policy_check.py                 # 默认查 dev01（root@<DEV01_HOST>）
  python tools/container_policy_check.py --host user@h     # 指定主机
  python tools/container_policy_check.py --json           # 机器可读输出

退出码：0=无 policy=no 容器；1=存在隐患容器（可作 CI/巡检门禁）。
"""

import json
import subprocess
import sys

DEFAULT_HOST = "root@<DEV01_HOST>"


def _ssh(host: str, remote_cmd: str) -> str:
    proc = subprocess.run(
        ["ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=10", host, remote_cmd],
        capture_output=True,
        text=True,
        timeout=60,
    )
    if proc.returncode != 0:
        raise RuntimeError((proc.stderr or proc.stdout or "ssh failed").strip())
    return proc.stdout


def list_containers(host: str):
    """列出容器名 + restart policy（用 inspect 取权威字段，不解析 ps 文本）。"""
    out = _ssh(host, "docker ps -a --format {{.Names}}")
    names = [line.strip() for line in out.splitlines() if line.strip()]
    rows = []
    for name in names:
        policy = _ssh(host, "docker inspect -f {{.HostConfig.RestartPolicy.Name}} " + name).strip()
        status = _ssh(host, "docker inspect -f {{.State.Status}} " + name).strip()
        rows.append({"name": name, "policy": policy, "status": status})
    return rows


def main() -> int:
    as_json = "--json" in sys.argv
    host = DEFAULT_HOST
    if "--host" in sys.argv:
        host = sys.argv[sys.argv.index("--host") + 1]
    try:
        rows = list_containers(host)
    except Exception as exc:  # noqa: BLE001 — 巡检需把连接失败显式报出
        print("巡检失败：{}".format(exc), file=sys.stderr)
        return 2
    risky = [r for r in rows if r["policy"] == "no"]
    if as_json:
        print(json.dumps({
            "host": host,
            "total": len(rows),
            "risky_count": len(risky),
            "risky": risky,
            "rows": rows,
        }, ensure_ascii=False, indent=2))
    else:
        print("主机：{}（容器 {} 个）".format(host, len(rows)))
        for r in rows:
            flag = "  <-- 隐患：policy=no（主机重启后不会自动拉起；依据 OF-5/OF-6）" if r["policy"] == "no" else ""
            print("  {:<34} policy={:<16} status={}{}".format(
                r["name"], r["policy"], r["status"], flag))
        print("隐患容器数：{}（判据依据：规则 28 细则 OF-5 权威行 + OF-6 触发手段同构）".format(len(risky)))
    return 1 if risky else 0


if __name__ == "__main__":
    sys.exit(main())
