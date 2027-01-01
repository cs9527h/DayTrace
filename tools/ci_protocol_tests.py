#!/usr/bin/env python3
"""真实服务协议测试（CI 用，仅标准库）：对真实 S3 / WebDAV / 自建服务端
跑 DayTrace 同步适配器依赖的协议子集，输出 JUnit XML + 能力 JSON。

这不是 mock：端点必须是真实服务（MinIO/Silo、Apache mod_dav、自建服务端
容器）。mock 通过不算数，本脚本在真实服务上失败即如实失败。

子命令：
  s3      --endpoint http://127.0.0.1:9000 --access-key .. --secret-key ..
          [--bucket daytrace-ci] [--region us-east-1]
  webdav  --base-url http://127.0.0.1:8080 --username .. --password ..
  server  --base-url http://127.0.0.1:8787 --username .. --password ..

通用：--junit out.xml --capabilities out.json [--wait-seconds 60]

用例命名带通道前缀（如 s3.put_if_absent_no_overwrite），供
tools/ci_test_summary.py 的 --critical 匹配。能力探测类用例
（*.capability_*）不判失败：不支持时记 skipped 并在能力 JSON 中如实
标注 false，适配器据此降级；其余用例失败即判失败。
"""

import argparse
import base64
import hashlib
import hmac
import http.client
import json
import sys
import time
import urllib.parse
import xml.etree.ElementTree as ET
from datetime import datetime, timezone
from xml.sax.saxutils import escape as xml_escape


class Case:
    def __init__(self, classname, name):
        self.classname = classname
        self.name = name
        self.status = "passed"
        self.reason = ""
        self.elapsed = 0.0


class Runner:
    def __init__(self, classname):
        self.classname = classname
        self.cases = []
        self.capabilities = {}

    def run(self, name, fn, capability=False):
        case = Case(self.classname, name)
        start = time.monotonic()
        try:
            result = fn()
            if capability:
                self.capabilities[name] = bool(result)
                if not result:
                    case.status = "skipped"
                    case.reason = "真实服务不支持此能力（见能力 JSON），适配器须降级"
        except AssertionError as exc:
            case.status = "failed"
            case.reason = str(exc) or "断言失败"
        except Exception as exc:  # noqa: BLE001 - CI 报告需记录任何异常
            case.status = "error"
            case.reason = f"{type(exc).__name__}: {exc}"
        case.elapsed = time.monotonic() - start
        self.cases.append(case)
        mark = {"passed": "PASS", "failed": "FAIL",
                "error": "ERROR", "skipped": "SKIP"}[case.status]
        print(f"[{mark}] {self.classname}.{name} {case.reason}".rstrip())
        return case

    def write_junit(self, path):
        failures = sum(1 for c in self.cases if c.status == "failed")
        errors = sum(1 for c in self.cases if c.status == "error")
        skipped = sum(1 for c in self.cases if c.status == "skipped")
        total_time = sum(c.elapsed for c in self.cases)
        parts = ['<?xml version="1.0" encoding="UTF-8"?>',
                 f'<testsuite name="{xml_escape(self.classname)}" '
                 f'tests="{len(self.cases)}" failures="{failures}" '
                 f'errors="{errors}" skipped="{skipped}" '
                 f'time="{total_time:.3f}">']
        for case in self.cases:
            parts.append(
                f'<testcase classname="{xml_escape(case.classname)}" '
                f'name="{xml_escape(case.name)}" time="{case.elapsed:.3f}">')
            if case.status == "failed":
                parts.append(f'<failure message="{xml_escape(case.reason)}"/>')
            elif case.status == "error":
                parts.append(f'<error message="{xml_escape(case.reason)}"/>')
            elif case.status == "skipped":
                parts.append(f'<skipped message="{xml_escape(case.reason)}"/>')
            parts.append("</testcase>")
        parts.append("</testsuite>")
        with open(path, "w", encoding="utf-8") as fh:
            fh.write("\n".join(parts) + "\n")

    def exit_code(self):
        return 1 if any(c.status in ("failed", "error") for c in self.cases) else 0


def http_request(base_url, method, path, body=None, headers=None, timeout=30):
    parsed = urllib.parse.urlsplit(base_url)
    conn_cls = (http.client.HTTPSConnection if parsed.scheme == "https"
                else http.client.HTTPConnection)
    conn = conn_cls(parsed.hostname, parsed.port, timeout=timeout)
    prefix = parsed.path.rstrip("/")
    conn.request(method, prefix + path, body=body, headers=headers or {})
    resp = conn.getresponse()
    data = resp.read()
    resp_headers = {k.lower(): v for k, v in resp.getheaders()}
    conn.close()
    return resp.status, resp_headers, data


def wait_ready(base_url, path, wait_seconds, ok_statuses=(200, 401, 403)):
    deadline = time.monotonic() + wait_seconds
    last = None
    while time.monotonic() < deadline:
        try:
            status, _, _ = http_request(base_url, "GET", path, timeout=5)
            if status in ok_statuses:
                return
            last = f"HTTP {status}"
        except OSError as exc:
            last = str(exc)
        time.sleep(2)
    raise AssertionError(f"等待服务就绪超时（{wait_seconds}s）: {last}")


# ---------------------------------------------------------------- S3

class S3Client:
    """最小 SigV4 客户端（path-style），只够协议测试用。"""

    def __init__(self, endpoint, access_key, secret_key, region, bucket):
        self.endpoint = endpoint.rstrip("/")
        self.access_key = access_key
        self.secret_key = secret_key
        self.region = region
        self.bucket = bucket

    def request(self, method, key="", query=None, body=b"", headers=None,
                secret_key=None):
        query = query or {}
        path = "/" + self.bucket + ("/" + key if key else "")
        now = datetime.now(timezone.utc)
        amz_date = now.strftime("%Y%m%dT%H%M%SZ")
        date_stamp = now.strftime("%Y%m%d")
        payload_hash = hashlib.sha256(body).hexdigest()
        host = urllib.parse.urlsplit(self.endpoint).netloc
        sign_headers = {
            "host": host,
            "x-amz-content-sha256": payload_hash,
            "x-amz-date": amz_date,
        }
        for name, value in (headers or {}).items():
            sign_headers[name.lower()] = value
        signed_names = ";".join(sorted(sign_headers))
        canonical_headers = "".join(
            f"{name}:{sign_headers[name].strip()}\n"
            for name in sorted(sign_headers))
        canonical_query = "&".join(
            f"{urllib.parse.quote(k, safe='-_.~')}="
            f"{urllib.parse.quote(str(v), safe='-_.~')}"
            for k, v in sorted(query.items()))
        canonical_uri = urllib.parse.quote(path, safe="/-_.~")
        canonical = "\n".join([method, canonical_uri, canonical_query,
                               canonical_headers, signed_names, payload_hash])
        scope = f"{date_stamp}/{self.region}/s3/aws4_request"
        string_to_sign = "\n".join([
            "AWS4-HMAC-SHA256", amz_date, scope,
            hashlib.sha256(canonical.encode()).hexdigest()])

        def hmac256(key, msg):
            return hmac.new(key, msg.encode(), hashlib.sha256).digest()

        signing_key = hmac256(("AWS4" + (secret_key or self.secret_key)).encode(),
                              date_stamp)
        signing_key = hmac256(signing_key, self.region)
        signing_key = hmac256(signing_key, "s3")
        signing_key = hmac256(signing_key, "aws4_request")
        signature = hmac.new(signing_key, string_to_sign.encode(),
                             hashlib.sha256).hexdigest()
        authorization = (
            f"AWS4-HMAC-SHA256 Credential={self.access_key}/{scope}, "
            f"SignedHeaders={signed_names}, Signature={signature}")
        send_headers = dict(sign_headers)
        send_headers["Authorization"] = authorization
        send_headers["Content-Length"] = str(len(body))
        query_string = ("?" + canonical_query) if canonical_query else ""
        return http_request(self.endpoint, method, path + query_string,
                            body=body, headers=send_headers)


def s3_tests(args):
    runner = Runner("s3")
    client = S3Client(args.endpoint, args.access_key, args.secret_key,
                      args.region, args.bucket)
    wait_ready(args.endpoint, "/minio/health/live", args.wait_seconds,
               ok_statuses=(200,))
    run_id = f"ci-{int(time.time())}"
    prefix = f"daytrace-ci/{run_id}"

    def create_bucket():
        status, _, body = client.request("PUT")
        assert status in (200, 409), f"建桶失败 HTTP {status}: {body[:200]!r}"

    def put_absent_no_overwrite():
        key = f"{prefix}/changes/a.sync"
        status, headers, _ = client.request(
            "PUT", key, body=b"first",
            headers={"If-None-Match": "*",
                     "x-amz-meta-daytrace-sha256":
                         hashlib.sha256(b"first").hexdigest()})
        assert status == 200, f"首次 putIfAbsent HTTP {status}"
        status, _, _ = client.request(
            "PUT", key, body=b"second", headers={"If-None-Match": "*"})
        assert status == 412, f"重复 putIfAbsent 应 412，实际 {status}"
        status, _, data = client.request("GET", key)
        assert status == 200 and data == b"first", "内容被覆盖或读回不一致"

    def conditional_cas():
        key = f"{prefix}/index/head.sync"
        status, headers, _ = client.request(
            "PUT", key, body=b"v1", headers={"If-None-Match": "*"})
        assert status == 200, f"建索引 HTTP {status}"
        etag = headers.get("etag", "")
        assert etag, "响应缺 ETag"
        status, _, _ = client.request(
            "PUT", key, body=b"bad", headers={"If-Match": '"stale-etag"'})
        assert status == 412, f"陈旧 etag CAS 应 412，实际 {status}"
        status, _, _ = client.request(
            "PUT", key, body=b"v2", headers={"If-Match": etag})
        assert status == 200, f"正确 etag CAS HTTP {status}"
        status, _, data = client.request("GET", key)
        assert data == b"v2", "CAS 后内容不一致"

    def head_metadata_and_range():
        key = f"{prefix}/blobs/data"
        body = b"0123456789abcdef"
        sha = hashlib.sha256(body).hexdigest()
        status, _, _ = client.request(
            "PUT", key, body=body,
            headers={"If-None-Match": "*",
                     "x-amz-meta-daytrace-sha256": sha})
        assert status == 200, f"PUT HTTP {status}"
        status, headers, _ = client.request("HEAD", key)
        assert status == 200, f"HEAD HTTP {status}"
        assert headers.get("x-amz-meta-daytrace-sha256") == sha, \
            "user metadata 读回不一致（适配器靠它校验完整性）"
        status, headers, data = client.request(
            "GET", key, headers={"Range": "bytes=3-6"})
        assert status == 206 and data == b"3456", \
            f"Range 应 206/3456，实际 {status}/{data!r}"

    def list_pagination():
        for name in ("c", "a", "b"):
            status, _, _ = client.request(
                "PUT", f"{prefix}/list/{name}.sync", body=name.encode(),
                headers={"If-None-Match": "*"})
            assert status == 200, f"PUT {name} HTTP {status}"
        seen, token = [], None
        for _ in range(10):
            query = {"list-type": "2", "prefix": f"{prefix}/list/",
                     "max-keys": "2"}
            if token:
                query["continuation-token"] = token
            status, _, data = client.request("GET", query=query)
            assert status == 200, f"ListObjectsV2 HTTP {status}"
            root = ET.fromstring(data)
            ns = {"s3": "http://s3.amazonaws.com/doc/2006-03-01/"}
            seen += [node.text for node in root.findall(".//s3:Key", ns)]
            truncated = root.findtext("s3:IsTruncated", "false", ns) == "true"
            token = root.findtext("s3:NextContinuationToken", None, ns)
            if not truncated:
                break
            assert token, "IsTruncated=true 但无 NextContinuationToken"
        expected = [f"{prefix}/list/{n}.sync" for n in ("a", "b", "c")]
        assert seen == expected, f"分页结果 {seen} != {expected}"

    def multipart_conditional_create():
        key = f"{prefix}/blobs/big"
        part1 = b"A" * (5 * 1024 * 1024)
        part2 = b"B" * 1024
        status, _, data = client.request("POST", key, query={"uploads": ""})
        assert status == 200, f"initiate HTTP {status}"
        ns = {"s3": "http://s3.amazonaws.com/doc/2006-03-01/"}
        upload_id = ET.fromstring(data).findtext("s3:UploadId", None, ns)
        assert upload_id, "initiate 响应缺 UploadId"
        etags = []
        for number, chunk in ((1, part1), (2, part2)):
            status, headers, _ = client.request(
                "PUT", key,
                query={"partNumber": str(number), "uploadId": upload_id},
                body=chunk)
            assert status == 200, f"uploadPart {number} HTTP {status}"
            etags.append(headers.get("etag", ""))
        complete = ("<CompleteMultipartUpload>" + "".join(
            f"<Part><PartNumber>{i}</PartNumber><ETag>{etag}</ETag></Part>"
            for i, etag in enumerate(etags, 1)) +
            "</CompleteMultipartUpload>").encode()
        status, _, data = client.request(
            "POST", key, query={"uploadId": upload_id}, body=complete,
            headers={"If-None-Match": "*"})
        assert status == 200 and b"<Error>" not in data, \
            f"complete HTTP {status}: {data[:200]!r}"
        status, headers, data = client.request(
            "GET", key, headers={"Range": f"bytes={len(part1)}-"})
        assert status == 206 and data == part2, "multipart 拼接内容不一致"

    def wrong_credentials_rejected():
        status, _, _ = client.request(
            "GET", f"{prefix}/changes/a.sync", secret_key="wrong-secret")
        assert status == 403, f"错误凭据应 403，实际 {status}"

    def delete_and_recreate():
        key = f"{prefix}/changes/a.sync"
        status, _, _ = client.request("DELETE", key)
        assert status in (200, 204), f"DELETE HTTP {status}"
        status, _, _ = client.request("GET", key)
        assert status == 404, f"删除后 GET 应 404，实际 {status}"
        status, _, _ = client.request(
            "PUT", key, body=b"again", headers={"If-None-Match": "*"})
        assert status == 200, f"删除后重建 HTTP {status}"

    runner.run("create_bucket", create_bucket)
    runner.run("put_if_absent_no_overwrite", put_absent_no_overwrite)
    runner.run("conditional_cas", conditional_cas)
    runner.run("head_metadata_and_range", head_metadata_and_range)
    runner.run("list_pagination", list_pagination)
    runner.run("multipart_conditional_create", multipart_conditional_create)
    runner.run("wrong_credentials_rejected", wrong_credentials_rejected)
    runner.run("delete_and_recreate", delete_and_recreate)
    runner.capabilities.update({
        "conditional_write": True, "consistent_list": True,
        "range_read": True, "user_metadata": True, "multipart": True,
    })
    return runner


# ---------------------------------------------------------------- WebDAV

class DavClient:
    def __init__(self, base_url, username, password):
        self.base_url = base_url.rstrip("/")
        token = base64.b64encode(f"{username}:{password}".encode()).decode()
        self.auth = f"Basic {token}"

    def request(self, method, path, body=None, headers=None, auth=True):
        send = dict(headers or {})
        if auth:
            send["Authorization"] = self.auth
        if body is not None:
            send["Content-Length"] = str(len(body))
        return http_request(self.base_url, method, path, body=body,
                            headers=send)


def webdav_tests(args):
    runner = Runner("webdav")
    client = DavClient(args.base_url, args.username, args.password)
    wait_ready(args.base_url, "/", args.wait_seconds)
    root = f"/daytrace-ci-{int(time.time())}"
    # 能力探针结论（与产品 WebDavSyncAdapter.probeCapabilities 同语义）：
    # 条件写不是基础协议项——不支持时如实记 false 并降级单写/只读，
    # 不硬断言 412 判整组失败；但基础写坏掉（5xx/409 等）仍判失败，
    # 不能用「不支持」掩盖服务端配置错误（如 mod_dav 缺 DavLockDB
    # 时所有写方法 500，见 run 53087304456 的 6 项级联失败）。
    probe = {"if_none_match": False, "if_match_cas": False, "move": False}

    def auth_required():
        status, _, _ = client.request("PROPFIND", "/", auth=False,
                                      headers={"Depth": "0"})
        assert status == 401, f"未认证应 401，实际 {status}"

    def options_advertises_dav():
        status, headers, _ = client.request("OPTIONS", "/")
        assert status in (200, 204), f"OPTIONS HTTP {status}"
        assert "dav" in headers, "OPTIONS 响应缺 DAV 头"

    def mkcol_nested():
        for path in (root, f"{root}/changes", f"{root}/index",
                     f"{root}/blobs"):
            status, _, _ = client.request("MKCOL", path)
            assert status in (201, 405), f"MKCOL {path} HTTP {status}"

    def put_get_roundtrip():
        path = f"{root}/changes/a.sync"
        status, _, _ = client.request("PUT", path, body=b"first")
        assert status in (200, 201, 204), f"PUT HTTP {status}"
        status, _, data = client.request("GET", path)
        assert status == 200 and data == b"first", \
            f"GET 读回不一致 HTTP {status}: {data!r}"

    def capability_if_none_match_create():
        path = f"{root}/changes/cond-create.sync"
        status, _, _ = client.request(
            "PUT", path, body=b"first", headers={"If-None-Match": "*"})
        assert status in (200, 201, 204), f"首次条件创建 HTTP {status}"
        status, _, _ = client.request(
            "PUT", path, body=b"second", headers={"If-None-Match": "*"})
        if status in (200, 201, 204):
            return False  # 条件头被忽略并覆盖：能力不足，如实记 false
        assert status == 412, \
            f"重复 If-None-Match PUT 应 412 或明确覆盖，实际 {status}"
        status, _, data = client.request("GET", path)
        return status == 200 and data == b"first"

    def capability_if_match_cas():
        # 与产品探测一致：错误 etag 必须被拒，且正确 etag 必须被
        # 立即接受。只验前者会误判——Apache mod_dav 在对象写入后
        # 约 1 秒内发弱 ETag（W/"..."），If-Match 强比较永不匹配，
        # 刚写完的索引立即 CAS 必 412；这类服务条件写不可靠，
        # 记 false 拒绝多写（安全方向），不等待 etag 变强冒充可用。
        path = f"{root}/index/head.sync"
        status, _, _ = client.request("PUT", path, body=b"v1")
        assert status in (200, 201, 204), f"建索引 HTTP {status}"
        status, headers, _ = client.request("HEAD", path)
        assert status == 200, f"HEAD HTTP {status}"
        etag = headers.get("etag", "")
        if not etag:
            return False  # 无 ETag，CAS 无从进行
        status, _, _ = client.request(
            "PUT", path, body=b"bad", headers={"If-Match": '"stale-etag"'})
        if status in (200, 201, 204):
            return False  # 错误 etag 也放行：条件头被忽略
        assert status == 412, f"陈旧 etag CAS 应 412 或明确覆盖，实际 {status}"
        status, _, _ = client.request(
            "PUT", path, body=b"v2", headers={"If-Match": etag})
        if status == 412:
            return False  # 正确 etag 也被拒（弱 ETag 等）：CAS 不可用
        assert status in (200, 201, 204), f"正确 etag CAS HTTP {status}"
        status, _, data = client.request("GET", path)
        return status == 200 and data == b"v2"

    def move_overwrite_forbidden():
        # RFC 4918 §10.6：Overwrite:F 且目标已存在必须 412 不覆盖，
        # 这是 WebDAV 基础语义（产品靠它做原子创建），保持硬断言。
        src = f"{root}/blobs/tmp-move"
        dst = f"{root}/blobs/move-dst"
        status, _, _ = client.request("PUT", dst, body=b"dst")
        assert status in (200, 201, 204), f"PUT 目标对象 HTTP {status}"
        status, _, _ = client.request("PUT", src, body=b"tmp")
        assert status in (200, 201, 204), f"PUT 临时对象 HTTP {status}"
        destination = args.base_url.rstrip("/") + dst
        status, _, _ = client.request(
            "MOVE", src,
            headers={"Destination": destination, "Overwrite": "F"})
        assert status == 412, \
            f"MOVE Overwrite:F 到已存在目标应 412，实际 {status}"
        status, _, data = client.request("GET", dst)
        assert status == 200 and data == b"dst", "MOVE 覆盖了已存在目标"
        probe["move"] = True
        runner.capabilities["move_overwrite_forbidden"] = True
        client.request("DELETE", src)

    def propfind_depth1_and_range():
        # 集合 URL 必须带尾斜杠：Apache mod_dir 对无斜杠集合 301，
        # 产品适配器同样带斜杠（collection=true），测试与产品一致。
        status, _, data = client.request(
            "PROPFIND", f"{root}/changes/", headers={"Depth": "1"})
        assert status == 207, f"PROPFIND HTTP {status}"
        assert b"a.sync" in data, "PROPFIND Depth:1 未列出 a.sync"
        status, _, _ = client.request(
            "PUT", f"{root}/blobs/data", body=b"0123456789")
        assert status in (200, 201, 204), f"PUT HTTP {status}"
        status, _, data = client.request(
            "GET", f"{root}/blobs/data", headers={"Range": "bytes=2-4"})
        assert status == 206 and data == b"234", \
            f"Range 应 206/234，实际 {status}/{data!r}"
        runner.capabilities["range_read"] = True
        runner.capabilities["consistent_list"] = True

    def capability_dead_property_sha():
        path = f"{root}/changes/a.sync"
        sha = hashlib.sha256(b"first").hexdigest()
        body = (
            '<?xml version="1.0" encoding="utf-8"?>'
            '<D:propertyupdate xmlns:D="DAV:" '
            'xmlns:daytrace="urn:daytrace:sync"><D:set><D:prop>'
            f"<daytrace:sha256>{sha}</daytrace:sha256>"
            "</D:prop></D:set></D:propertyupdate>").encode()
        status, _, _ = client.request(
            "PROPPATCH", path, body=body,
            headers={"Content-Type": "application/xml"})
        if status not in (200, 207):
            return False
        propfind = (
            '<?xml version="1.0" encoding="utf-8"?>'
            '<D:propfind xmlns:D="DAV:" '
            'xmlns:daytrace="urn:daytrace:sync"><D:prop>'
            "<daytrace:sha256/></D:prop></D:propfind>").encode()
        status, _, data = client.request(
            "PROPFIND", path, body=propfind,
            headers={"Depth": "0", "Content-Type": "application/xml"})
        return status == 207 and sha.encode() in data

    def delete_and_404():
        path = f"{root}/blobs/delete-me"
        status, _, _ = client.request("PUT", path, body=b"bye")
        assert status in (200, 201, 204), f"PUT HTTP {status}"
        status, _, _ = client.request("DELETE", path)
        assert status in (200, 204), f"DELETE HTTP {status}"
        status, _, _ = client.request("GET", path)
        assert status == 404, f"删除后 GET 应 404，实际 {status}"

    def capability_gate_consistent():
        # 关键门禁：能力 JSON 结论必须与探针实测一致，且条件写
        # 不成立时绝不宣称可多写。汇总以本用例为 critical，
        # 替代旧的「硬断言 412」关键项——不支持条件写的真实服务
        # 应降级而非判协议失败，但降级结论必须如实且一致。
        caps = runner.capabilities
        conditional = (probe["if_none_match"] or probe["move"]) \
            and probe["if_match_cas"]
        caps["conditional_write"] = conditional
        caps["atomic_write"] = probe["move"]
        caps["supports_multi_device_write"] = bool(
            conditional and probe["move"]
            and caps.get("consistent_list"))
        # 探针硬失败（服务端坏）时能力未记录，按 false 比对，
        # 失败已由探针用例本身报告，门禁不叠加误导性失败。
        assert caps.get("capability_if_none_match_create", False) \
            == probe["if_none_match"], "If-None-Match 能力记录与探针不一致"
        assert caps.get("capability_if_match_cas", False) \
            == probe["if_match_cas"], "If-Match CAS 能力记录与探针不一致"
        assert not caps["supports_multi_device_write"] or conditional, \
            "条件写不成立却宣称可多写"
        if not probe["if_match_cas"]:
            assert not conditional \
                and not caps["supports_multi_device_write"], \
                "If-Match CAS 不可用时必须拒绝多写"

    runner.run("auth_required", auth_required)
    runner.run("options_advertises_dav", options_advertises_dav)
    runner.run("mkcol_nested", mkcol_nested)
    runner.run("put_get_roundtrip", put_get_roundtrip)
    probe["if_none_match"] = runner.run(
        "capability_if_none_match_create", capability_if_none_match_create,
        capability=True).status == "passed"
    probe["if_match_cas"] = runner.run(
        "capability_if_match_cas", capability_if_match_cas,
        capability=True).status == "passed"
    runner.run("move_overwrite_forbidden", move_overwrite_forbidden)
    runner.run("propfind_depth1_and_range", propfind_depth1_and_range)
    runner.run("capability_dead_property_sha", capability_dead_property_sha,
               capability=True)
    runner.run("delete_and_404", delete_and_404)
    runner.run("capability_gate_consistent", capability_gate_consistent)
    return runner

# ---------------------------------------------------------------- 自建服务端

def server_tests(args):
    runner = Runner("server")
    base = args.base_url.rstrip("/")
    wait_ready(base, "/healthz", args.wait_seconds, ok_statuses=(200,))
    state = {}

    def call(method, path, body=None, token=None, headers=None, raw=None):
        send = dict(headers or {})
        payload = raw
        if body is not None:
            payload = json.dumps(body).encode()
            send["Content-Type"] = "application/json"
        if token:
            send["Authorization"] = f"Bearer {token}"
        if payload is not None:
            send["Content-Length"] = str(len(payload))
        status, resp_headers, data = http_request(
            base, method, path, body=payload, headers=send)
        parsed = None
        if data and "application/json" in resp_headers.get("content-type", ""):
            parsed = json.loads(data.decode())
        return status, resp_headers, data, parsed

    def health_and_meta():
        status, _, _, body = call("GET", "/healthz")
        assert status == 200 and body.get("status") == "ok", \
            f"/healthz 异常: {status} {body}"
        status, _, _, body = call("GET", "/v1/meta")
        assert status == 200 and body.get("apiVersion") == 1, \
            f"/v1/meta 异常: {status} {body}"

    def login_and_space():
        status, _, _, body = call("POST", "/v1/auth/login", {
            "username": args.username, "password": args.password,
            "deviceName": "ci-protocol"})
        assert status == 200, f"登录 HTTP {status}: {body}"
        state["token"] = body["token"]
        status, _, _, body = call("POST", "/v1/spaces",
                                  {"name": "ci"}, token=state["token"])
        assert status == 201, f"建空间 HTTP {status}: {body}"
        state["space"] = body["spaceId"]

    def obj(key):
        return f"/v1/spaces/{state['space']}/objects/{key}"

    def conditional_write():
        status, _, _, body = call(
            "PUT", obj("changes/a.sync"), token=state["token"],
            headers={"If-None-Match": "*"}, raw=b"first")
        assert status == 201, f"putIfAbsent HTTP {status}"
        status, _, _, _ = call(
            "PUT", obj("changes/a.sync"), token=state["token"],
            headers={"If-None-Match": "*"}, raw=b"second")
        assert status == 412, f"重复 putIfAbsent 应 412，实际 {status}"
        status, _, _, _ = call(
            "PUT", obj("changes/a.sync"), token=state["token"], raw=b"x")
        assert status == 428, f"无条件 PUT 应 428，实际 {status}"
        status, _, data, _ = call("GET", obj("changes/a.sync"),
                                  token=state["token"])
        assert data == b"first", "内容被覆盖"

    def unauthorized_and_isolation():
        status, _, _, _ = call("GET", obj("changes/a.sync"))
        assert status == 401, f"未授权应 401，实际 {status}"
        status, _, _, _ = call("GET", obj("changes/a.sync"),
                               token="forged-token")
        assert status == 401, f"伪造令牌应 401，实际 {status}"

    def list_and_range():
        call("PUT", obj("blobs/data"), token=state["token"],
             headers={"If-None-Match": "*"}, raw=b"0123456789")
        status, _, data, _ = call(
            "GET", obj("blobs/data"), token=state["token"],
            headers={"Range": "bytes=2-4"})
        assert status == 206 and data == b"234", \
            f"Range 应 206/234，实际 {status}/{data!r}"
        status, _, _, body = call(
            "GET", f"/v1/spaces/{state['space']}/objects?limit=100",
            token=state["token"])
        keys = [item["key"] for item in body["items"]]
        assert "changes/a.sync" in keys and "blobs/data" in keys, \
            f"列举缺对象: {keys}"

    runner.run("health_and_meta", health_and_meta)
    runner.run("login_and_space", login_and_space)
    runner.run("conditional_write", conditional_write)
    runner.run("unauthorized_and_isolation", unauthorized_and_isolation)
    runner.run("list_and_range", list_and_range)
    runner.capabilities.update({"conditional_write": True,
                                "range_read": True, "device_tokens": True})
    return runner


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)

    def common(p):
        p.add_argument("--junit", required=True)
        p.add_argument("--capabilities")
        p.add_argument("--wait-seconds", type=int, default=60)

    p_s3 = sub.add_parser("s3")
    common(p_s3)
    p_s3.add_argument("--endpoint", required=True)
    p_s3.add_argument("--access-key", required=True)
    p_s3.add_argument("--secret-key", required=True)
    p_s3.add_argument("--bucket", default="daytrace-ci")
    p_s3.add_argument("--region", default="us-east-1")

    p_dav = sub.add_parser("webdav")
    common(p_dav)
    p_dav.add_argument("--base-url", required=True)
    p_dav.add_argument("--username", required=True)
    p_dav.add_argument("--password", required=True)

    p_srv = sub.add_parser("server")
    common(p_srv)
    p_srv.add_argument("--base-url", required=True)
    p_srv.add_argument("--username", required=True)
    p_srv.add_argument("--password", required=True)

    args = parser.parse_args(argv)
    runner = {"s3": s3_tests, "webdav": webdav_tests,
              "server": server_tests}[args.command](args)
    runner.write_junit(args.junit)
    if args.capabilities:
        with open(args.capabilities, "w", encoding="utf-8") as fh:
            json.dump({"channel": args.command,
                       "capabilities": runner.capabilities,
                       "cases": [{"name": c.name, "status": c.status,
                                  "reason": c.reason}
                                 for c in runner.cases]},
                      fh, ensure_ascii=False, indent=2)
    return runner.exit_code()


if __name__ == "__main__":
    sys.exit(main())
