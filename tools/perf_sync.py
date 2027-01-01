"""合成数据规模测试，不联网。"""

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
def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="mode", required=True)
    p = sub.add_parser("synth")
    p.add_argument("--entries", type=int, default=1000)
    p.add_argument("--attachments", type=int, default=100)
    p.add_argument("--attachment-bytes", type=int, default=262144)
    p.add_argument("--json", dest="json_out")
    args = parser.parse_args(argv)
    result = run_synth(args)
    print(json.dumps(result, ensure_ascii=False, indent=2))
    if args.json_out:
        with open(args.json_out, "w", encoding="utf-8") as fh:
            json.dump(result, fh, ensure_ascii=False, indent=2)
    if result.get("errors"):
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
