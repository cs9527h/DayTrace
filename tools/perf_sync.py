#!/usr/bin/env python3
"""DayTrace 同步性能合成基准（仅标准库，全部合成数据）。

两种模式：
  synth   本地合成：生成 N 条合成日记变更对象 + 附件，测序列化、
          SHA-256、索引对象构建的耗时与体积。不联网、不依赖服务端，
          任何环境可跑；结果只代表本机 CPU，不代表手机或网络。
  server  对真实自建服务端测吞吐：登录、建空间、条件写变更对象与
          附件、分页列举、读回校验。需要 --base-url/--username/
          --password（CI 容器或本地实例；禁止对生产服务跑大档）。

规模档：--entries 1000 / 10000（可任意），--attachments 附件数，
--attachment-bytes 单附件字节。输出 JSON（--json）+ 人读摘要。
服务端内存：--server-pid 读 /proc/<pid>/status VmRSS（同机 Linux）；
容器场景用 `docker stats` 外部采集，本脚本不猜。

示例：
  python3 tools/perf_sync.py synth --entries 1000 --attachments 100
  python3 tools/perf_sync.py synth --entries 10000 --attachments 1000 \
      --attachment-bytes 262144 --json perf-10k.json
  python3 tools/perf_sync.py server --base-url http://127.0.0.1:8787 \
      --username admin --password '...' --entries 1000 --attachments 100

注意：服务端默认限流 600 次/分钟/令牌，大档须在 CI/本地实例调高
DAYTRACE_RATE_LIMIT_PER_MINUTE，否则测的是限流不是吞吐（脚本会报告
429 次数，不静默重试掩盖）。
"""

import argparse
import hashlib
import http.client
import json
import os
import statistics
import sys
import time
import urllib.parse
import uuid


def synth_entry(index):
    """一条合成日记变更对象（结构近似真实变更，内容全合成）。"""
    return {
        "changeId": str(uuid.UUID(int=index + 1)),
        "entityId": str(uuid.UUID(int=1_000_000 + index)),
        "parents": [],
        "op": "upsert",
        "time": 1_700_000_000_000 + index * 43_200_000,
        "zone": "Asia/Shanghai",
        "text": f"合成日记第 {index} 条。" + "性能基准填充文字。" * 8,
        "tags": "合成,基准",
        "mood": "平静",
        "weather": "晴",
        "favorite": index % 17 == 0,
        "photos": [],
    }


def synth_attachment(index, size):
    """确定性伪随机附件字节（可复现，不存真实图片）。"""
    seed = hashlib.sha256(f"daytrace-perf-attachment-{index}".encode()).digest()
    repeats = (size // len(seed)) + 1
    return (seed * repeats)[:size]


def percentile(values, pct):
    if not values:
        return 0.0
    ordered = sorted(values)
    rank = max(0, min(len(ordered) - 1,
                      int(round(pct / 100 * (len(ordered) - 1)))))
    return ordered[rank]


def summarize_latency(values_ms):
    if not values_ms:
        return {}
    return {
        "count": len(values_ms),
        "mean_ms": round(statistics.fmean(values_ms), 3),
        "p50_ms": round(percentile(values_ms, 50), 3),
        "p95_ms": round(percentile(values_ms, 95), 3),
        "max_ms": round(max(values_ms), 3),
    }


def run_synth(args):
    phases = {}

    start = time.perf_counter()
    entries = [synth_entry(i) for i in range(args.entries)]
    phases["generate_entries_s"] = time.perf_counter() - start

    start = time.perf_counter()
    change_objects = []
    for entry in entries:
        payload = json.dumps(entry, ensure_ascii=False,
                             separators=(",", ":")).encode()
        change_objects.append((entry["changeId"], payload,
                               hashlib.sha256(payload).hexdigest()))
    phases["serialize_and_hash_changes_s"] = time.perf_counter() - start

    start = time.perf_counter()
    index_entries = [
        {"seq": i + 1, "changeId": change_id, "sha256": digest,
         "size": len(payload)}
        for i, (change_id, payload, digest) in enumerate(change_objects)
    ]
    index_payload = json.dumps(
        {"generation": 1, "entries": index_entries},
        separators=(",", ":")).encode()
    index_digest = hashlib.sha256(index_payload).hexdigest()
    phases["build_index_s"] = time.perf_counter() - start

    start = time.perf_counter()
    attachment_bytes = 0
    for i in range(args.attachments):
        blob = synth_attachment(i, args.attachment_bytes)
        hashlib.sha256(blob).hexdigest()
        attachment_bytes += len(blob)
    phases["generate_and_hash_attachments_s"] = time.perf_counter() - start

    change_bytes = sum(len(payload) for _, payload, _ in change_objects)
    total_bytes = change_bytes + len(index_payload) + attachment_bytes
    total_s = sum(phases.values())
    return {
        "mode": "synth",
        "entries": args.entries,
        "attachments": args.attachments,
        "attachment_bytes_each": args.attachment_bytes,
        "change_objects_bytes": change_bytes,
        "index_object_bytes": len(index_payload),
        "index_sha256": index_digest,
        "attachment_total_bytes": attachment_bytes,
        "total_bytes": total_bytes,
        "phases_s": {k: round(v, 4) for k, v in phases.items()},
        "total_s": round(total_s, 4),
        "entries_per_s": round(args.entries / total_s, 1) if total_s else None,
        "mib_per_s": round(total_bytes / total_s / 1048576, 2) if total_s else None,
        "note": "本地合成只测序列化/哈希/索引构建，不含网络、加密、"
                "SQLite 与手机性能；索引为单对象全量条目，体积随条目线性增长",
    }


class ServerClient:
    def __init__(self, base_url):
        self.base_url = base_url.rstrip("/")
        self.token = None
        self.rate_limited = 0

    def request(self, method, path, body=None, headers=None, raw=None):
        parsed = urllib.parse.urlsplit(self.base_url)
        conn_cls = (http.client.HTTPSConnection if parsed.scheme == "https"
                    else http.client.HTTPConnection)
        conn = conn_cls(parsed.hostname, parsed.port, timeout=60)
        send = dict(headers or {})
        payload = raw
        if body is not None:
            payload = json.dumps(body).encode()
            send["Content-Type"] = "application/json"
        if self.token:
            send["Authorization"] = f"Bearer {self.token}"
        if payload is not None:
            send["Content-Length"] = str(len(payload))
        start = time.perf_counter()
        conn.request(method, path, body=payload, headers=send)
        resp = conn.getresponse()
        data = resp.read()
        elapsed_ms = (time.perf_counter() - start) * 1000
        conn.close()
        if resp.status == 429:
            self.rate_limited += 1
        parsed_body = None
        if data and "application/json" in (resp.getheader("Content-Type") or ""):
            parsed_body = json.loads(data.decode())
        return resp.status, data, parsed_body, elapsed_ms


def read_rss_kib(pid):
    try:
        with open(f"/proc/{pid}/status", encoding="utf-8") as fh:
            for line in fh:
                if line.startswith("VmRSS:"):
                    return int(line.split()[1])
    except (OSError, ValueError, IndexError):
        return None
    return None


def run_server(args):
    client = ServerClient(args.base_url)
    rss_before = read_rss_kib(args.server_pid) if args.server_pid else None

    status, _, body, _ = client.request("POST", "/v1/auth/login", {
        "username": args.username, "password": args.password,
        "deviceName": "perf-sync"})
    assert status == 200, f"登录失败 HTTP {status}: {body}"
    client.token = body["token"]
    status, _, body, _ = client.request(
        "POST", "/v1/spaces", {"name": f"perf-{int(time.time())}"})
    assert status == 201, f"建空间失败 HTTP {status}: {body}"
    space = body["spaceId"]
    base = f"/v1/spaces/{space}/objects"

    put_latency, get_latency = [], []
    errors = 0
    total_bytes = 0

    start = time.perf_counter()
    for i in range(args.entries):
        entry = synth_entry(i)
        payload = json.dumps(entry, ensure_ascii=False,
                             separators=(",", ":")).encode()
        status, _, _, elapsed = client.request(
            "PUT", f"{base}/changes/{entry['changeId']}.sync",
            headers={"If-None-Match": "*"}, raw=payload)
        put_latency.append(elapsed)
        total_bytes += len(payload)
        if status != 201:
            errors += 1
    changes_s = time.perf_counter() - start

    start = time.perf_counter()
    for i in range(args.attachments):
        blob = synth_attachment(i, args.attachment_bytes)
        blob_id = hashlib.sha256(blob).hexdigest()
        status, _, _, elapsed = client.request(
            "PUT", f"{base}/blobs/{blob_id}",
            headers={"If-None-Match": "*"}, raw=blob)
        put_latency.append(elapsed)
        total_bytes += len(blob)
        if status != 201:
            errors += 1
    attachments_s = time.perf_counter() - start

    start = time.perf_counter()
    listed, cursor = 0, None
    while True:
        query = "?limit=500" + (f"&cursor={cursor}" if cursor else "")
        status, _, body, elapsed = client.request("GET", base + query)
        assert status == 200, f"列举失败 HTTP {status}"
        get_latency.append(elapsed)
        listed += len(body["items"])
        cursor = body.get("nextCursor")
        if not cursor:
            break
    list_s = time.perf_counter() - start

    start = time.perf_counter()
    verified = 0
    for i in range(min(args.entries, args.verify_sample)):
        entry = synth_entry(i)
        status, data, _, elapsed = client.request(
            "GET", f"{base}/changes/{entry['changeId']}.sync")
        get_latency.append(elapsed)
        if status == 200 and json.loads(data.decode())["changeId"] == \
                entry["changeId"]:
            verified += 1
    verify_s = time.perf_counter() - start

    rss_after = read_rss_kib(args.server_pid) if args.server_pid else None
    upload_s = changes_s + attachments_s
    return {
        "mode": "server",
        "base_url": args.base_url,
        "entries": args.entries,
        "attachments": args.attachments,
        "attachment_bytes_each": args.attachment_bytes,
        "uploaded_bytes": total_bytes,
        "upload_changes_s": round(changes_s, 4),
        "upload_attachments_s": round(attachments_s, 4),
        "upload_mib_per_s": round(total_bytes / upload_s / 1048576, 2)
        if upload_s else None,
        "put_latency": summarize_latency(put_latency),
        "list_objects": listed,
        "list_s": round(list_s, 4),
        "verify_sample_ok": verified,
        "verify_s": round(verify_s, 4),
        "get_latency": summarize_latency(get_latency),
        "errors": errors,
        "rate_limited_429": client.rate_limited,
        "server_rss_kib_before": rss_before,
        "server_rss_kib_after": rss_after,
        "note": "单连接顺序请求；429>0 说明测到限流，须调高服务端"
                "DAYTRACE_RATE_LIMIT_PER_MINUTE 后重跑；内存仅同机 "
                "--server-pid 可测，容器用 docker stats 外部采集",
    }


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="mode", required=True)
    for name in ("synth", "server"):
        p = sub.add_parser(name)
        p.add_argument("--entries", type=int, default=1000)
        p.add_argument("--attachments", type=int, default=100)
        p.add_argument("--attachment-bytes", type=int, default=262144)
        p.add_argument("--json", dest="json_out")
        if name == "server":
            p.add_argument("--base-url", required=True)
            p.add_argument("--username", required=True)
            p.add_argument("--password",
                           default=os.environ.get("DAYTRACE_PERF_PASSWORD"))
            p.add_argument("--verify-sample", type=int, default=50)
            p.add_argument("--server-pid", type=int)
    args = parser.parse_args(argv)
    if args.mode == "server" and not args.password:
        parser.error("server 模式需要 --password 或环境变量 "
                     "DAYTRACE_PERF_PASSWORD")
    result = run_synth(args) if args.mode == "synth" else run_server(args)
    print(json.dumps(result, ensure_ascii=False, indent=2))
    if args.json_out:
        with open(args.json_out, "w", encoding="utf-8") as fh:
            json.dump(result, fh, ensure_ascii=False, indent=2)
    if result.get("errors"):
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
