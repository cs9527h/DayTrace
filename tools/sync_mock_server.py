#!/usr/bin/env python3
"""DayTrace 同步适配器本地 mock 服务（仅标准库，隔离协议测试用）。

实现两个协议子集，足够验证 S3SyncAdapter / WebDavSyncAdapter 的真实
HTTP 行为；它不是 MinIO/Nextcloud 的替代品，真实服务兼容性仍需实测。

- S3（path-style，挂在 /<bucket>/<key>）：
  SigV4 服务端校验、If-None-Match/If-Match 条件写、user metadata、
  ListObjectsV2（prefix/max-keys/start-after/continuation-token）、
  Range、multipart（initiate/part/complete/abort）、错误 XML。
- WebDAV（挂在 /dav/...）：
  Basic 认证、OPTIONS/PROPFIND(Depth 0/1)/GET/HEAD/PUT/DELETE/
  MKCOL/MOVE(Overwrite)/PROPPATCH 死属性、ETag 条件头、Range。

故障注入控制端点（测试专用，无认证，仅监听 127.0.0.1）：
  POST /__control__?action=reset
  POST /__control__?action=fail_next&count=2&status=503[&path_contains=changes]
  POST /__control__?action=drop_next_write   # 写已落盘后断开连接（响应丢失）
  POST /__control__?action=corrupt&store=s3|dav&key=<完整键>  # 翻转首字节
  POST /__control__?action=ignore_conditionals&value=1|0      # 模拟不支持条件写的服务
  POST /__control__?action=ignore_if_none_match&value=1|0     # 只忽略 If-None-Match（MOVE 仍可用）
  POST /__control__?action=ignore_range&value=1|0

用法：python3 tools/sync_mock_server.py [--port 0]
启动后向 stdout 打印一行 "PORT <n>"，测试据此连接。
凭据固定为测试值：S3 access=test-access secret=test-secret，
WebDAV user=test-user password=test-app-password。
"""

import argparse
import base64
import hashlib
import hmac
import sys
import threading
import urllib.parse
import uuid
import xml.etree.ElementTree as ET
from email.utils import formatdate
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

S3_ACCESS = "test-access"
S3_SECRET = "test-secret"
DAV_USER = "test-user"
DAV_PASSWORD = "test-app-password"
DAV_PREFIX = "/dav"


class Store:
    """内存对象存储：key -> {body, meta(dict), etag}。"""

    def __init__(self):
        self.lock = threading.Lock()
        self.objects = {}
        self.uploads = {}  # upload_id -> {key, meta, parts:{n:(etag,body)}}
        self.dirs = set()  # WebDAV 集合（逻辑路径，无首尾斜杠）
        self.buckets = {"testbucket"}  # S3 已存在的桶

    def reset(self):
        with self.lock:
            self.objects.clear()
            self.uploads.clear()
            self.dirs.clear()
            self.buckets = {"testbucket"}


S3 = Store()
DAV = Store()
FAULTS = {
    "fail_next": 0,
    "fail_status": 503,
    "fail_path_contains": "",
    "drop_next_write": False,
    "ignore_conditionals": False,
    "ignore_if_none_match": False,
    "ignore_range": False,
}
FAULT_LOCK = threading.Lock()


def md5_etag(body: bytes) -> str:
    return hashlib.md5(body).hexdigest()


def xml_escape(text: str) -> str:
    return (text.replace("&", "&amp;").replace("<", "&lt;")
            .replace(">", "&gt;").replace('"', "&quot;"))


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    # ---- 基础 ----

    def log_message(self, *args):  # 静默，避免测试输出噪音与凭据入日志
        pass

    def _send(self, status, body=b"", headers=None, content_type=None):
        self.send_response(status)
        if content_type:
            self.send_header("Content-Type", content_type)
        for name, value in (headers or {}).items():
            self.send_header(name, value)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if self.command != "HEAD" and body:
            self.wfile.write(body)

    def _read_body(self) -> bytes:
        length = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(length) if length else b""

    def _maybe_fail(self, path: str) -> bool:
        """故障注入：接下来 N 次匹配请求直接返回指定状态。"""
        with FAULT_LOCK:
            if (FAULTS["fail_next"] > 0
                    and FAULTS["fail_path_contains"] in path):
                FAULTS["fail_next"] -= 1
                status = FAULTS["fail_status"]
            else:
                return False
        self._read_body()
        if path.startswith(DAV_PREFIX):
            self._send(status, b"injected failure")
        else:
            self._s3_error(status, "SlowDown" if status == 429 else "InternalError")
        return True

    def _maybe_drop_response(self) -> bool:
        """故障注入：写已执行后断开连接，模拟响应丢失。"""
        with FAULT_LOCK:
            if not FAULTS["drop_next_write"]:
                return False
            FAULTS["drop_next_write"] = False
        self.close_connection = True
        try:
            self.connection.shutdown(2)
        except OSError:
            pass
        self.connection.close()
        return True

    def _ignore_conditionals(self) -> bool:
        with FAULT_LOCK:
            return FAULTS["ignore_conditionals"]

    def _ignore_range(self) -> bool:
        with FAULT_LOCK:
            return FAULTS["ignore_range"]

    def _dispatch(self):
        parsed = urllib.parse.urlsplit(self.path)
        path = urllib.parse.unquote(parsed.path)
        query = dict(urllib.parse.parse_qsl(parsed.query, keep_blank_values=True))
        if path == "/__control__":
            return self._control(query)
        if self._maybe_fail(path):
            return
        if path == DAV_PREFIX or path.startswith(DAV_PREFIX + "/"):
            return self._dav(path, query)
        return self._s3(path, query)

    do_GET = _dispatch
    do_PUT = _dispatch
    do_POST = _dispatch
    do_HEAD = _dispatch
    do_DELETE = _dispatch
    do_OPTIONS = _dispatch
    do_PROPFIND = _dispatch
    do_PROPPATCH = _dispatch
    do_MKCOL = _dispatch
    do_MOVE = _dispatch

    # ---- 控制端点 ----

    def _control(self, query):
        self._read_body()
        action = query.get("action", "")
        with FAULT_LOCK:
            if action == "reset":
                S3.reset()
                DAV.reset()
                FAULTS.update(fail_next=0, drop_next_write=False,
                              ignore_conditionals=False, ignore_range=False,
                              ignore_if_none_match=False,
                              fail_path_contains="")
            elif action == "fail_next":
                FAULTS["fail_next"] = int(query.get("count", "1"))
                FAULTS["fail_status"] = int(query.get("status", "503"))
                FAULTS["fail_path_contains"] = query.get("path_contains", "")
            elif action == "drop_next_write":
                FAULTS["drop_next_write"] = True
            elif action == "ignore_conditionals":
                FAULTS["ignore_conditionals"] = query.get("value") == "1"
            elif action == "ignore_if_none_match":
                FAULTS["ignore_if_none_match"] = query.get("value") == "1"
            elif action == "ignore_range":
                FAULTS["ignore_range"] = query.get("value") == "1"
            elif action == "corrupt":
                store = S3 if query.get("store") == "s3" else DAV
                key = query.get("key", "")
                with store.lock:
                    obj = store.objects.get(key)
                    if obj is not None and obj["body"]:
                        body = bytearray(obj["body"])
                        body[0] ^= 0xFF
                        obj["body"] = bytes(body)
            else:
                return self._send(400, b"unknown action")
        self._send(200, b"ok")

    # ---- S3 ----

    def _s3_error(self, status, code):
        body = (f'<?xml version="1.0" encoding="UTF-8"?>'
                f"<Error><Code>{code}</Code><Message>{code}</Message></Error>"
                ).encode()
        self._send(status, body, content_type="application/xml")

    def _verify_sigv4(self, parsed_path: str, query: dict, body: bytes) -> bool:
        auth = self.headers.get("Authorization", "")
        if not auth.startswith("AWS4-HMAC-SHA256 "):
            return False
        fields = {}
        for part in auth[len("AWS4-HMAC-SHA256 "):].split(", "):
            if "=" in part:
                name, value = part.split("=", 1)
                fields[name] = value
        credential = fields.get("Credential", "")
        signed_headers = fields.get("SignedHeaders", "").split(";")
        signature = fields.get("Signature", "")
        cred_parts = credential.split("/")
        if len(cred_parts) != 5 or cred_parts[0] != S3_ACCESS:
            return False
        _, date_stamp, region, service, _ = cred_parts
        amz_date = self.headers.get("x-amz-date", "")
        payload_hash = self.headers.get("x-amz-content-sha256", "")
        if payload_hash != hashlib.sha256(body).hexdigest():
            return False
        canonical_uri = urllib.parse.quote(parsed_path, safe="/-_.~")
        canonical_query = "&".join(
            f"{k}={v}" for k, v in sorted(
                (urllib.parse.quote(k, safe="-_.~"),
                 urllib.parse.quote(v, safe="-_.~")) for k, v in query.items()))
        header_lines = []
        for name in signed_headers:
            if name == "host":
                value = self.headers.get("Host", "")
            else:
                value = self.headers.get(name, "")
            header_lines.append(f"{name}:{' '.join(value.strip().split())}\n")
        canonical = "\n".join([
            self.command, canonical_uri, canonical_query,
            "".join(header_lines), ";".join(signed_headers), payload_hash,
        ])
        scope = f"{date_stamp}/{region}/{service}/aws4_request"
        string_to_sign = "\n".join([
            "AWS4-HMAC-SHA256", amz_date, scope,
            hashlib.sha256(canonical.encode()).hexdigest(),
        ])

        def hmac256(key, msg):
            return hmac.new(key, msg.encode(), hashlib.sha256).digest()

        key = hmac256(("AWS4" + S3_SECRET).encode(), date_stamp)
        key = hmac256(key, region)
        key = hmac256(key, service)
        key = hmac256(key, "aws4_request")
        expected = hmac.new(key, string_to_sign.encode(), hashlib.sha256).hexdigest()
        return hmac.compare_digest(expected, signature)

    def _s3(self, path: str, query: dict):
        body = self._read_body() if self.command in ("PUT", "POST") else b""
        if not self._verify_sigv4(path, query, body):
            return self._s3_error(403, "SignatureDoesNotMatch")
        parts = path.lstrip("/").split("/", 1)
        bucket = parts[0]
        key = parts[1] if len(parts) > 1 else ""
        if not bucket:
            return self._s3_error(400, "InvalidBucketName")
        full_key = f"{bucket}/{key}" if key else bucket

        # 桶级操作：HEAD 查桶、PUT 建桶；桶不存在时对象操作 NoSuchBucket。
        if not key and self.command == "HEAD":
            with S3.lock:
                exists = bucket in S3.buckets
            if exists:
                return self._send(200, b"")
            return self._s3_error(404, "NoSuchBucket")
        if not key and self.command == "PUT":
            with S3.lock:
                S3.buckets.add(bucket)
            return self._send(200, b"")
        with S3.lock:
            bucket_exists = bucket in S3.buckets
        if not bucket_exists:
            return self._s3_error(404, "NoSuchBucket")
        if self.command == "GET" and not key:
            return self._s3_list(bucket, query)
        if self.command == "POST" and "uploads" in query:
            return self._s3_initiate(full_key)
        if self.command == "POST" and "uploadId" in query:
            return self._s3_complete(full_key, query["uploadId"], body)
        if self.command == "DELETE" and "uploadId" in query:
            with S3.lock:
                S3.uploads.pop(query["uploadId"], None)
            return self._send(204)
        if self.command == "PUT" and "partNumber" in query:
            return self._s3_upload_part(query, body)
        if self.command == "PUT":
            return self._s3_put(full_key, body)
        if self.command in ("GET", "HEAD"):
            return self._s3_get(full_key, head_only=self.command == "HEAD")
        if self.command == "DELETE":
            with S3.lock:
                S3.objects.pop(full_key, None)
            if self._maybe_drop_response():
                return
            return self._send(204)
        return self._s3_error(405, "MethodNotAllowed")

    def _check_conditionals(self, store: Store, full_key: str):
        """返回 None 表示可写；否则返回应答状态码（412）。"""
        if self._ignore_conditionals():
            return None
        with store.lock:
            current = store.objects.get(full_key)
        if_none = self.headers.get("If-None-Match")
        if_match = self.headers.get("If-Match")
        with FAULT_LOCK:
            ignore_inm = FAULTS["ignore_if_none_match"]
        if if_none == "*" and current is not None and not ignore_inm:
            return 412
        if if_match is not None:
            wanted = if_match.strip().strip('"')
            if current is None or current["etag"] != wanted:
                return 412
        return None

    def _s3_put(self, full_key: str, body: bytes):
        conflict = self._check_conditionals(S3, full_key)
        if conflict:
            return self._s3_error(conflict, "PreconditionFailed")
        meta = {}
        for name, value in self.headers.items():
            if name.lower().startswith("x-amz-meta-"):
                meta[name.lower()] = value
        etag = md5_etag(body)
        with S3.lock:
            S3.objects[full_key] = {"body": body, "meta": meta, "etag": etag}
        if self._maybe_drop_response():
            return
        self._send(200, b"", {"ETag": f'"{etag}"'})

    def _not_modified(self, etag: str) -> bool:
        """条件 GET：If-None-Match 命中当前 ETag（弱比较）回 304。"""
        if_none = self.headers.get("If-None-Match")
        if not if_none:
            return False
        for candidate in if_none.split(","):
            value = candidate.strip()
            if value == "*":
                return True
            if value.startswith("W/"):
                value = value[2:]
            if value.strip('"') == etag:
                return True
        return False

    def _s3_get(self, full_key: str, head_only: bool):
        with S3.lock:
            obj = S3.objects.get(full_key)
            snapshot = None if obj is None else (
                obj["body"], dict(obj["meta"]), obj["etag"])
        if snapshot is None:
            return self._s3_error(404, "NoSuchKey")
        body, meta, etag = snapshot
        if self._not_modified(etag):
            return self._send(304, b"", {"ETag": f'"{etag}"'})
        headers = {"ETag": f'"{etag}"', "Last-Modified": formatdate(usegmt=True)}
        headers.update(meta)
        range_header = self.headers.get("Range")
        if range_header and not head_only and not self._ignore_range():
            return self._send_range(body, range_header, headers)
        self._send(200, body, headers, "application/octet-stream")

    def _send_range(self, body: bytes, range_header: str, headers: dict):
        try:
            spec = range_header.split("=", 1)[1]
            start_text, end_text = spec.split("-", 1)
            start = int(start_text)
            end = int(end_text) if end_text else len(body) - 1
        except (ValueError, IndexError):
            return self._send(416, b"")
        if start >= len(body):
            return self._send(416, b"",
                              {"Content-Range": f"bytes */{len(body)}"})
        end = min(end, len(body) - 1)
        chunk = body[start:end + 1]
        headers = dict(headers)
        headers["Content-Range"] = f"bytes {start}-{end}/{len(body)}"
        self._send(206, chunk, headers, "application/octet-stream")

    def _s3_list(self, bucket: str, query: dict):
        prefix = query.get("prefix", "")
        max_keys = int(query.get("max-keys", "1000"))
        start_after = query.get("start-after", "")
        token = query.get("continuation-token", "")
        if token:
            start_after = base64.urlsafe_b64decode(token.encode()).decode()
        with S3.lock:
            keys = sorted(
                k[len(bucket) + 1:] for k in S3.objects
                if k.startswith(bucket + "/"))
            snapshot = {k: (len(S3.objects[f"{bucket}/{k}"]["body"]),
                            S3.objects[f"{bucket}/{k}"]["etag"]) for k in keys}
        matched = [k for k in keys
                   if k.startswith(prefix) and k > start_after]
        page = matched[:max_keys]
        truncated = len(matched) > max_keys
        contents = "".join(
            f"<Contents><Key>{xml_escape(k)}</Key>"
            f"<Size>{snapshot[k][0]}</Size>"
            f"<ETag>\"{snapshot[k][1]}\"</ETag>"
            f"<LastModified>2026-01-01T00:00:00.000Z</LastModified></Contents>"
            for k in page)
        token_xml = ""
        if truncated and page:
            token = base64.urlsafe_b64encode(page[-1].encode()).decode()
            token_xml = (f"<NextContinuationToken>{token}</NextContinuationToken>")
        body = (f'<?xml version="1.0" encoding="UTF-8"?>'
                f'<ListBucketResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/">'
                f"<Name>{xml_escape(bucket)}</Name>"
                f"<Prefix>{xml_escape(prefix)}</Prefix>"
                f"<KeyCount>{len(page)}</KeyCount><MaxKeys>{max_keys}</MaxKeys>"
                f"<IsTruncated>{str(truncated).lower()}</IsTruncated>"
                f"{contents}{token_xml}</ListBucketResult>").encode()
        self._send(200, body, content_type="application/xml")

    def _s3_initiate(self, full_key: str):
        upload_id = uuid.uuid4().hex
        meta = {name.lower(): value for name, value in self.headers.items()
                if name.lower().startswith("x-amz-meta-")}
        with S3.lock:
            S3.uploads[upload_id] = {"key": full_key, "meta": meta, "parts": {}}
        bucket, _, key = full_key.partition("/")
        body = (f'<?xml version="1.0" encoding="UTF-8"?>'
                f'<InitiateMultipartUploadResult '
                f'xmlns="http://s3.amazonaws.com/doc/2006-03-01/">'
                f"<Bucket>{xml_escape(bucket)}</Bucket>"
                f"<Key>{xml_escape(key)}</Key>"
                f"<UploadId>{upload_id}</UploadId>"
                f"</InitiateMultipartUploadResult>").encode()
        self._send(200, body, content_type="application/xml")

    def _s3_upload_part(self, query: dict, body: bytes):
        upload_id = query.get("uploadId", "")
        part_number = int(query.get("partNumber", "0"))
        etag = md5_etag(body)
        with S3.lock:
            upload = S3.uploads.get(upload_id)
            if upload is None:
                return self._s3_error(404, "NoSuchUpload")
            upload["parts"][part_number] = (etag, body)
        self._send(200, b"", {"ETag": f'"{etag}"'})

    def _s3_complete(self, full_key: str, upload_id: str, body: bytes):
        conflict = self._check_conditionals(S3, full_key)
        if conflict:
            return self._s3_error(conflict, "PreconditionFailed")
        with S3.lock:
            upload = S3.uploads.pop(upload_id, None)
            if upload is None:
                return self._s3_error(404, "NoSuchUpload")
            ordered = [upload["parts"][n] for n in sorted(upload["parts"])]
            assembled = b"".join(part_body for _, part_body in ordered)
            etag = md5_etag(b"".join(
                bytes.fromhex(part_etag) for part_etag, _ in ordered)
            ) + f"-{len(ordered)}"
            S3.objects[full_key] = {
                "body": assembled, "meta": upload["meta"], "etag": etag}
        if self._maybe_drop_response():
            return
        bucket, _, key = full_key.partition("/")
        result = (f'<?xml version="1.0" encoding="UTF-8"?>'
                  f'<CompleteMultipartUploadResult '
                  f'xmlns="http://s3.amazonaws.com/doc/2006-03-01/">'
                  f"<Bucket>{xml_escape(bucket)}</Bucket>"
                  f"<Key>{xml_escape(key)}</Key>"
                  f"<ETag>\"{etag}\"</ETag>"
                  f"</CompleteMultipartUploadResult>").encode()
        self._send(200, result, content_type="application/xml")

    # ---- WebDAV ----

    def _dav_auth_ok(self) -> bool:
        expected = "Basic " + base64.b64encode(
            f"{DAV_USER}:{DAV_PASSWORD}".encode()).decode()
        return hmac.compare_digest(self.headers.get("Authorization", ""), expected)

    def _dav(self, path: str, query: dict):
        body = self._read_body() if self.command in (
            "PUT", "POST", "PROPFIND", "PROPPATCH") else b""
        if not self._dav_auth_ok():
            return self._send(401, b"unauthorized",
                              {"WWW-Authenticate": 'Basic realm="dav"'})
        # 逻辑路径：去掉 /dav 前缀，无首尾斜杠；空表示根集合。
        logical = path[len(DAV_PREFIX):].strip("/")
        method = self.command
        if method == "OPTIONS":
            return self._send(200, b"", {
                "DAV": "1, 2",
                "Allow": "OPTIONS, PROPFIND, PROPPATCH, GET, HEAD, PUT, "
                         "DELETE, MKCOL, MOVE",
            })
        if method == "MKCOL":
            return self._dav_mkcol(logical)
        if method == "PUT":
            return self._dav_put(logical, body)
        if method in ("GET", "HEAD"):
            return self._dav_get(logical, head_only=method == "HEAD")
        if method == "DELETE":
            return self._dav_delete(logical)
        if method == "MOVE":
            return self._dav_move(logical)
        if method == "PROPFIND":
            return self._dav_propfind(logical)
        if method == "PROPPATCH":
            return self._dav_proppatch(logical, body)
        return self._send(405, b"method not allowed")

    def _dav_parent(self, logical: str) -> str:
        return logical.rsplit("/", 1)[0] if "/" in logical else ""

    def _dav_mkcol(self, logical: str):
        with DAV.lock:
            if logical in DAV.dirs or logical in DAV.objects:
                return self._send(405, b"already exists")
            parent = self._dav_parent(logical)
            if parent and parent not in DAV.dirs:
                return self._send(409, b"parent missing")
            DAV.dirs.add(logical)
        self._send(201, b"")

    def _dav_put(self, logical: str, body: bytes):
        parent = self._dav_parent(logical)
        with DAV.lock:
            if parent and parent not in DAV.dirs:
                return self._send(409, b"parent missing")
            existed = logical in DAV.objects
        conflict = self._check_conditionals(DAV, logical)
        if conflict:
            return self._send(conflict, b"precondition failed")
        etag = md5_etag(body)
        with DAV.lock:
            previous = DAV.objects.get(logical, {})
            DAV.objects[logical] = {
                "body": body, "etag": etag,
                "meta": previous.get("meta", {})}
        if self._maybe_drop_response():
            return
        self._send(204 if existed else 201, b"", {"ETag": f'"{etag}"'})

    def _dav_get(self, logical: str, head_only: bool):
        with DAV.lock:
            obj = DAV.objects.get(logical)
            snapshot = None if obj is None else (obj["body"], obj["etag"])
            is_dir = logical in DAV.dirs or logical == ""
        if snapshot is None:
            return self._send(404, b"not found")
        body, etag = snapshot
        if self._not_modified(etag):
            return self._send(304, b"", {"ETag": f'"{etag}"'})
        headers = {"ETag": f'"{etag}"', "Last-Modified": formatdate(usegmt=True)}
        range_header = self.headers.get("Range")
        if range_header and not head_only and not self._ignore_range():
            return self._send_range(body, range_header, headers)
        self._send(200, body, headers, "application/octet-stream")

    def _dav_delete(self, logical: str):
        with DAV.lock:
            existed = DAV.objects.pop(logical, None) is not None
            if not existed and logical in DAV.dirs:
                DAV.dirs.discard(logical)
                existed = True
        if not existed:
            return self._send(404, b"not found")
        if self._maybe_drop_response():
            return
        self._send(204, b"")

    def _dav_move(self, logical: str):
        destination = self.headers.get("Destination", "")
        dest_path = urllib.parse.unquote(urllib.parse.urlsplit(destination).path)
        if not dest_path.startswith(DAV_PREFIX):
            return self._send(400, b"bad destination")
        dest = dest_path[len(DAV_PREFIX):].strip("/")
        overwrite = self.headers.get("Overwrite", "T").upper() != "F"
        with DAV.lock:
            source = DAV.objects.get(logical)
            if source is None:
                return self._send(404, b"source not found")
            dest_existed = dest in DAV.objects
            if dest_existed and not overwrite and not self._ignore_conditionals():
                return self._send(412, b"destination exists")
            parent = self._dav_parent(dest)
            if parent and parent not in DAV.dirs:
                return self._send(409, b"parent missing")
            DAV.objects[dest] = source
            del DAV.objects[logical]
        if self._maybe_drop_response():
            return
        self._send(204 if dest_existed else 201, b"")

    def _dav_propfind(self, logical: str):
        depth = self.headers.get("Depth", "1")
        with DAV.lock:
            is_dir = logical == "" or logical in DAV.dirs
            is_file = logical in DAV.objects
            if not is_dir and not is_file:
                return self._send(404, b"not found")
            entries = [(logical, is_dir)]
            if depth != "0" and is_dir:
                prefix = logical + "/" if logical else ""
                children = set()
                for key in list(DAV.objects) + list(DAV.dirs):
                    if key.startswith(prefix) and key != logical:
                        rest = key[len(prefix):]
                        children.add(prefix + rest.split("/", 1)[0])
                for child in sorted(children):
                    entries.append((child, child in DAV.dirs))
            snapshot = {}
            for key, _ in entries:
                obj = DAV.objects.get(key)
                if obj is not None:
                    snapshot[key] = (len(obj["body"]), obj["etag"],
                                     dict(obj.get("meta", {})))
        responses = []
        for key, entry_is_dir in entries:
            href = DAV_PREFIX + ("/" + urllib.parse.quote(key, safe="/") if key else "")
            if entry_is_dir:
                href += "/"
            size, etag, meta = snapshot.get(key, (0, "", {}))
            sha = meta.get("daytrace-sha256", "")
            sha_xml = (f"<daytrace:sha256>{xml_escape(sha)}</daytrace:sha256>"
                       if sha else "")
            resource_type = "<D:collection/>" if entry_is_dir else ""
            responses.append(
                f"<D:response><D:href>{xml_escape(href)}</D:href>"
                f"<D:propstat><D:prop>"
                f"<D:resourcetype>{resource_type}</D:resourcetype>"
                f"<D:getcontentlength>{size}</D:getcontentlength>"
                f"<D:getetag>\"{etag}\"</D:getetag>"
                f"<D:getlastmodified>{formatdate(usegmt=True)}</D:getlastmodified>"
                f"{sha_xml}"
                f"</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>"
                f"</D:response>")
        body = ('<?xml version="1.0" encoding="utf-8"?>'
                '<D:multistatus xmlns:D="DAV:" '
                'xmlns:daytrace="urn:daytrace:sync">'
                + "".join(responses) + "</D:multistatus>").encode()
        self._send(207, body, content_type="application/xml; charset=utf-8")

    def _dav_proppatch(self, logical: str, body: bytes):
        sha = ""
        try:
            root = ET.fromstring(body)
            for element in root.iter():
                if element.tag.endswith("}sha256") or element.tag == "sha256":
                    sha = (element.text or "").strip()
        except ET.ParseError:
            return self._send(400, b"bad xml")
        with DAV.lock:
            obj = DAV.objects.get(logical)
            if obj is None:
                return self._send(404, b"not found")
            obj.setdefault("meta", {})["daytrace-sha256"] = sha
        href = DAV_PREFIX + "/" + urllib.parse.quote(logical, safe="/")
        result = ('<?xml version="1.0" encoding="utf-8"?>'
                  '<D:multistatus xmlns:D="DAV:">'
                  f"<D:response><D:href>{xml_escape(href)}</D:href>"
                  "<D:propstat><D:prop/>"
                  "<D:status>HTTP/1.1 200 OK</D:status></D:propstat>"
                  "</D:response></D:multistatus>").encode()
        self._send(207, result, content_type="application/xml; charset=utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=0)
    args = parser.parse_args()
    server = ThreadingHTTPServer(("127.0.0.1", args.port), Handler)
    print(f"PORT {server.server_address[1]}", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
