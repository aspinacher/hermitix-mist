#!/usr/bin/env python3
"""api_envelope_check.py — 服务端错误响应**契约自检**（门禁用）

为什么需要这个脚本：契约（20 §四 统一信封 `{code,message,data}`）要求**所有错误路径**都返回信封，
但业务错误（各 Handler 的 writeJson）往往合规，**兜底路径**（路由未命中、缺参、非法 token、
未知项目）最容易裸奔——历史上未命中路由返回的是**纯文本** 404（客户端因此解析不出错误码）。

本工具对**多条错误路径**批量断言：HTTP 状态与 body 必须是标准信封（含 code/message/data 三个键），
任一不合规即退出码 1（可作 CI/巡检门禁）。

用法：
  python tools/api_envelope_check.py                       # 默认查 dev01
  python tools/api_envelope_check.py --base http://host:port
  python tools/api_envelope_check.py --json                # 机器可读输出

退出码：0=全部合规；1=存在不合规响应；2=无法连接。
"""

import argparse
import json
import os
import sys
import urllib.error
import urllib.request

# dev01 测试机地址与 smoke 账号从环境变量读取（不硬编码：公开仓会暴露内网地址与口令）。
DEFAULT_BASE = os.environ.get("HERMITIX_DEV01_BASE", "http://127.0.0.1:18760")
SMOKE_USER = os.environ.get("HERMITIX_SMOKE_USER", "")
SMOKE_PASSWORD = os.environ.get("HERMITIX_SMOKE_PASSWORD", "")


def _request(base, path, method="GET", body=None, headers=None):
    """返回 (http_status, body_text, content_type)；网络异常由调用方处理。"""
    url = base.rstrip("/") + path
    data = None
    hdrs = dict(headers or {})
    if body is not None:
        data = json.dumps(body).encode("utf-8")
        hdrs.setdefault("Content-Type", "application/json")
    req = urllib.request.Request(url, data=data, headers=hdrs, method=method)
    try:
        with urllib.request.urlopen(req, timeout=20) as resp:
            return resp.status, resp.read().decode("utf-8", "replace"), resp.headers.get("Content-Type", "")
    except urllib.error.HTTPError as exc:
        raw = exc.read().decode("utf-8", "replace")
        return exc.code, raw, exc.headers.get("Content-Type", "")


def _check_envelope(case, status, body, content_type):
    """断言该响应是标准错误信封；返回 (ok, detail)。"""
    problems = []
    if "application/json" not in (content_type or "").lower():
        problems.append("content-type 非 JSON: {}".format(content_type))
    try:
        payload = json.loads(body)
    except Exception as exc:  # noqa: BLE001
        return False, "body 非 JSON（{}）：{}".format(exc, body[:120])
    if not isinstance(payload, dict):
        return False, "body 非对象：{}".format(body[:120])
    for key in ("code", "message", "data"):
        if key not in payload:
            problems.append("信封缺字段 {}".format(key))
    if "code" in payload and not isinstance(payload["code"], str):
        problems.append("code 应为字符串，实际 {}".format(type(payload["code"]).__name__))
    detail = "HTTP {} code={} body={}".format(status, payload.get("code"), body[:120])
    return (not problems), detail + ("｜问题：" + "；".join(problems) if problems else "")


def _login(base):
    """登录取 token（smoke 账号）；失败返回 None。"""
    payload = {"username": SMOKE_USER, "password": SMOKE_PASSWORD, "client_info": "envelope-check"}
    try:
        status, body, _ = _request(base, "/api/v1/auth/login", "POST", payload)
        if status != 200:
            return None
        return json.loads(body)["data"]["token"]
    except Exception:  # noqa: BLE001
        return None


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", default=DEFAULT_BASE)
    ap.add_argument("--json", action="store_true")
    args = ap.parse_args()
    base = args.base
    token = _login(base)
    auth = {"Authorization": "Bearer " + token, "X-Project-Id": "58"} if token else {}

    cases = [
        ("未命中路由", "/api/v1/definitely-not-exist", "GET", None, {}),
        ("未命中路由（带尾斜杠）", "/api/v1/uploads/", "GET", None, auth),
        ("缺 Bearer 的鉴权端点", "/api/v1/projects", "GET", None, {"X-Project-Id": "58"}),
        ("非法 token", "/api/v1/projects", "GET", None, {"Authorization": "Bearer invalid-token", "X-Project-Id": "58"}),
        ("缺参的 POST", "/api/v1/categories", "POST", {}, auth),
        ("不存在的项目", "/api/v1/projects/999999999", "GET", None, auth),
        ("不存在的上传任务", "/api/v1/uploads/999999999", "GET", None, auth),
    ]

    results = []
    failures = 0
    for name, path, method, body, headers in cases:
        try:
            status, text, ctype = _request(base, path, method, body, headers)
        except Exception as exc:  # noqa: BLE001
            results.append({"case": name, "ok": False, "detail": "请求失败：{}".format(exc)})
            failures += 1
            continue
        ok, detail = _check_envelope(name, status, text, ctype)
        results.append({"case": name, "ok": ok, "status": status, "detail": detail})
        if not ok:
            failures += 1

    if args.json:
        print(json.dumps({"base": base, "total": len(results), "failures": failures, "results": results},
                     ensure_ascii=False, indent=2))
    else:
        print("主机：{}（错误路径 {} 条）".format(base, len(results)))
        for r in results:
            print("  [{}] {} — {}".format("OK" if r["ok"] else "!!", r["case"], r.get("detail", "")))
        print("不合规：{} 条".format(failures))
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
