"""DayTrace 自建服务端测试：真实起 HTTP 服务（127.0.0.1 随机端口）跑协议。

运行：cd server && python3 -m unittest discover -s tests -v
覆盖：未授权、越权串读、路径遍历/恶意键、条件竞争、超大、配额、
重复提交、分页/增量、Range、撤销、限流、重启恢复、备份恢复、日志脱敏。
"""

import hashlib
import http.client
import io
import json
import os
import sys
import tarfile
import tempfile
import threading
import unittest
from contextlib import redirect_stderr
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import daytrace_server as srv  # noqa: E402

ADMIN_PW = "admin-password-123"
USER_PW = "user-password-456"


class Client:
    def __init__(self, port):
        self.port = port

    def request(self, method, path, body=None, token=None, headers=None,
                raw_body=None):
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        hdrs = dict(headers or {})
        payload = raw_body
        if body is not None:
            payload = json.dumps(body).encode()
            hdrs.setdefault("Content-Type", "application/json")
        if token:
            hdrs["Authorization"] = f"Bearer {token}"
        if payload is not None:
            hdrs.setdefault("Content-Length", str(len(payload)))
        conn.request(method, path, body=payload, headers=hdrs)
        resp = conn.getresponse()
        data = resp.read()
        conn.close()
        parsed = None
        if data and resp.getheader("Content-Type", "").startswith("application/json"):
            parsed = json.loads(data.decode())
        return resp.status, dict(resp.getheaders()), data, parsed

    def login(self, username, password, device="测试设备"):
        status, _, _, body = self.request(
            "POST", "/v1/auth/login",
            {"username": username, "password": password, "deviceName": device})
        assert status == 200, f"登录失败: {status} {body}"
        return body


class ServerTestBase(unittest.TestCase):
    """每个用例独立数据目录 + 独立服务实例，互不污染。"""

    config_overrides: dict = {}

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.data_dir = Path(self.tmp.name) / "data"
        self.start_server()
        self.client = Client(self.port)
        admin = self.client.login("admin", ADMIN_PW)
        self.admin_token = admin["token"]
        status, _, _, space = self.client.request(
            "POST", "/v1/spaces", {"name": "主空间"}, token=self.admin_token)
        assert status == 201, space
        self.space_id = space["spaceId"]

    def start_server(self):
        cfg = srv.Config(
            data_dir=self.data_dir, host="127.0.0.1", port=0,
            pbkdf2_iterations=1_000,
            admin_username="admin", admin_password=ADMIN_PW,
            **self.config_overrides,
        )
        self.app = srv.DayTraceServer(cfg)
        self.httpd = srv.make_http_server(self.app)
        self.port = self.httpd.server_address[1]
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.start()

    def stop_server(self):
        self.httpd.shutdown()
        self.httpd.server_close()
        self.app.db.close()

    def tearDown(self):
        self.stop_server()
        self.tmp.cleanup()

    def obj_path(self, key, space_id=None):
        return f"/v1/spaces/{space_id or self.space_id}/objects/{key}"

    def put_absent(self, key, data, token=None, space_id=None):
        return self.client.request(
            "PUT", self.obj_path(key, space_id), token=token or self.admin_token,
            headers={"If-None-Match": "*"}, raw_body=data)


class TestAuthAndIsolation(ServerTestBase):
    def test_health_and_meta_public(self):
        status, _, _, body = self.client.request("GET", "/healthz")
        self.assertEqual(200, status)
        self.assertEqual("ok", body["status"])
        status, _, _, body = self.client.request("GET", "/v1/meta")
        self.assertEqual(200, status)
        self.assertEqual(1, body["apiVersion"])
        self.assertTrue(body["capabilities"]["conditionalWrite"])
        self.assertEqual("local", body["attachmentStore"])

    def test_unauthorized_rejected(self):
        for method, path in [("GET", "/v1/whoami"),
                             ("GET", self.obj_path("changes/a.sync")),
                             ("GET", f"/v1/spaces/{self.space_id}/objects")]:
            status, _, _, body = self.client.request(method, path)
            self.assertEqual(401, status, path)
            self.assertEqual("unauthorized", body["error"])
        status, _, _, _ = self.client.request(
            "GET", "/v1/whoami", token="forged-token-value")
        self.assertEqual(401, status)

    def test_wrong_password_and_unknown_user_same_error(self):
        for username, password in [("admin", "wrong-password"),
                                   ("nobody", ADMIN_PW)]:
            status, _, _, body = self.client.request(
                "POST", "/v1/auth/login",
                {"username": username, "password": password})
            self.assertEqual(401, status)
            self.assertEqual("invalid_credentials", body["error"])

    def test_cross_user_space_isolation(self):
        # 管理员建普通用户；普通用户读管理员空间一律 404（不泄露存在性）。
        status, _, _, _ = self.client.request(
            "POST", "/v1/admin/users",
            {"username": "alice", "password": USER_PW}, token=self.admin_token)
        self.assertEqual(201, status)
        alice = self.client.login("alice", USER_PW)
        self.put_absent("changes/secret.sync", b"ciphertext")
        for method, path, kwargs in [
            ("GET", self.obj_path("changes/secret.sync"), {}),
            ("GET", f"/v1/spaces/{self.space_id}/objects", {}),
            ("PUT", self.obj_path("changes/evil.sync"),
             {"headers": {"If-None-Match": "*"}, "raw_body": b"x"}),
            ("DELETE", self.obj_path("changes/secret.sync"), {}),
        ]:
            status, _, _, _ = self.client.request(
                method, path, token=alice["token"], **kwargs)
            self.assertEqual(404, status, f"{method} {path}")
        # alice 自己的空间可用，且看不到管理员空间。
        status, _, _, body = self.client.request(
            "GET", "/v1/spaces", token=alice["token"])
        self.assertEqual([], body["spaces"])
        # 非管理员不能建用户。
        status, _, _, _ = self.client.request(
            "POST", "/v1/admin/users",
            {"username": "mallory", "password": USER_PW}, token=alice["token"])
        self.assertEqual(403, status)

    def test_device_revocation_and_logout(self):
        second = self.client.login("admin", ADMIN_PW, device="第二台")
        status, _, _, body = self.client.request(
            "GET", "/v1/devices", token=self.admin_token)
        self.assertEqual(200, status)
        self.assertGreaterEqual(len(body["devices"]), 2)
        # 撤销第二台后其令牌立即失效，第一台不受影响。
        status, _, _, _ = self.client.request(
            "DELETE", f"/v1/devices/{second['deviceId']}", token=self.admin_token)
        self.assertEqual(200, status)
        status, _, _, _ = self.client.request(
            "GET", "/v1/whoami", token=second["token"])
        self.assertEqual(401, status)
        status, _, _, _ = self.client.request(
            "GET", "/v1/whoami", token=self.admin_token)
        self.assertEqual(200, status)
        # 重复撤销 404；logout 撤销当前令牌。
        status, _, _, _ = self.client.request(
            "DELETE", f"/v1/devices/{second['deviceId']}", token=self.admin_token)
        self.assertEqual(404, status)
        status, _, _, _ = self.client.request(
            "POST", "/v1/auth/logout", {}, token=self.admin_token)
        self.assertEqual(200, status)
        status, _, _, _ = self.client.request(
            "GET", "/v1/whoami", token=self.admin_token)
        self.assertEqual(401, status)

    def test_secrets_not_stored_plaintext(self):
        db_bytes = (self.data_dir / "daytrace.db").read_bytes()
        wal = self.data_dir / "daytrace.db-wal"
        if wal.exists():
            db_bytes += wal.read_bytes()
        self.assertNotIn(ADMIN_PW.encode(), db_bytes)
        self.assertNotIn(self.admin_token.encode(), db_bytes)


class TestObjectProtocol(ServerTestBase):
    def test_put_if_absent_duplicate_not_overwritten(self):
        status, headers, _, body = self.put_absent("changes/a.sync", b"first")
        self.assertEqual(201, status)
        self.assertEqual(hashlib.sha256(b"first").hexdigest(), body["etag"])
        self.assertEqual(f'"{body["etag"]}"', headers["ETag"])
        status, _, _, body = self.put_absent("changes/a.sync", b"second")
        self.assertEqual(412, status)
        status, _, data, _ = self.client.request(
            "GET", self.obj_path("changes/a.sync"), token=self.admin_token)
        self.assertEqual(b"first", data)

    def test_conditional_put_cas(self):
        _, _, _, body = self.put_absent("index/head.sync", b"v1")
        etag_v1 = body["etag"]
        # 陈旧 etag 条件写失败且不改内容。
        status, _, _, _ = self.client.request(
            "PUT", self.obj_path("index/head.sync"), token=self.admin_token,
            headers={"If-Match": f'"{hashlib.sha256(b"stale").hexdigest()}"'},
            raw_body=b"bad")
        self.assertEqual(412, status)
        # 正确 etag 推进成功。
        status, _, _, body = self.client.request(
            "PUT", self.obj_path("index/head.sync"), token=self.admin_token,
            headers={"If-Match": f'"{etag_v1}"'}, raw_body=b"v2")
        self.assertEqual(200, status)
        self.assertFalse(body["created"])
        # 旧 etag 再写必须失败（防并发覆盖）。
        status, _, _, _ = self.client.request(
            "PUT", self.obj_path("index/head.sync"), token=self.admin_token,
            headers={"If-Match": f'"{etag_v1}"'}, raw_body=b"v1-again")
        self.assertEqual(412, status)
        # If-Match: * 要求存在；不存在对象 412。If-Match null 语义走 If-None-Match。
        status, _, _, _ = self.client.request(
            "PUT", self.obj_path("index/missing.sync"), token=self.admin_token,
            headers={"If-Match": "*"}, raw_body=b"x")
        self.assertEqual(412, status)

    def test_unconditional_put_rejected(self):
        status, _, _, body = self.client.request(
            "PUT", self.obj_path("changes/x.sync"), token=self.admin_token,
            raw_body=b"data")
        self.assertEqual(428, status)
        self.assertEqual("precondition_required", body["error"])

    def test_concurrent_put_if_absent_exactly_one_wins(self):
        results = []

        def worker(i):
            status, _, _, _ = self.put_absent(
                "changes/race.sync", f"writer-{i}".encode())
            results.append(status)

        threads = [threading.Thread(target=worker, args=(i,)) for i in range(10)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        self.assertEqual(1, results.count(201))
        self.assertEqual(9, results.count(412))

    def test_head_get_delete_and_empty_object(self):
        self.put_absent("blobs/empty", b"")
        status, headers, data, _ = self.client.request(
            "HEAD", self.obj_path("blobs/empty"), token=self.admin_token)
        self.assertEqual(200, status)
        self.assertEqual("0", headers["Content-Length"])
        self.assertEqual(b"", data)
        status, _, _, _ = self.client.request(
            "GET", self.obj_path("blobs/missing"), token=self.admin_token)
        self.assertEqual(404, status)
        status, _, _, _ = self.client.request(
            "DELETE", self.obj_path("blobs/empty"), token=self.admin_token)
        self.assertEqual(204, status)
        status, _, _, _ = self.client.request(
            "DELETE", self.obj_path("blobs/empty"), token=self.admin_token)
        self.assertEqual(404, status)
        # 删除后可重新 putIfAbsent。
        status, _, _, _ = self.put_absent("blobs/empty", b"again")
        self.assertEqual(201, status)

    def test_range_read(self):
        self.put_absent("blobs/big", b"0123456789")
        status, headers, data, _ = self.client.request(
            "GET", self.obj_path("blobs/big"), token=self.admin_token,
            headers={"Range": "bytes=2-5"})
        self.assertEqual(206, status)
        self.assertEqual(b"2345", data)
        self.assertEqual("bytes 2-5/10", headers["Content-Range"])
        status, _, data, _ = self.client.request(
            "GET", self.obj_path("blobs/big"), token=self.admin_token,
            headers={"Range": "bytes=-3"})
        self.assertEqual(b"789", data)
        status, _, _, _ = self.client.request(
            "GET", self.obj_path("blobs/big"), token=self.admin_token,
            headers={"Range": "bytes=99-100"})
        self.assertEqual(416, status)

    def test_list_pagination_and_since_seq(self):
        for name in ["c", "a", "b"]:
            self.put_absent(f"changes/{name}.sync", name.encode())
        self.put_absent("index/head.sync", b"idx")
        base = f"/v1/spaces/{self.space_id}/objects"
        status, _, _, page1 = self.client.request(
            "GET", f"{base}?prefix=changes/&limit=2", token=self.admin_token)
        self.assertEqual(["changes/a.sync", "changes/b.sync"],
                         [i["key"] for i in page1["items"]])
        self.assertEqual("changes/b.sync", page1["nextCursor"])
        status, _, _, page2 = self.client.request(
            "GET", f"{base}?prefix=changes/&limit=2&cursor=changes/b.sync",
            token=self.admin_token)
        self.assertEqual(["changes/c.sync"], [i["key"] for i in page2["items"]])
        self.assertIsNone(page2["nextCursor"])
        # sinceSeq 增量：先记当前最大 seq，再写新对象，只拉到新的。
        _, _, _, all_items = self.client.request(
            "GET", f"{base}?limit=100", token=self.admin_token)
        max_seq = max(i["seq"] for i in all_items["items"])
        self.put_absent("changes/d.sync", b"d")
        _, _, _, inc = self.client.request(
            "GET", f"{base}?sinceSeq={max_seq}", token=self.admin_token)
        self.assertEqual(["changes/d.sync"], [i["key"] for i in inc["items"]])


class TestKeySafety(ServerTestBase):
    def test_traversal_and_malicious_keys_rejected(self):
        bad_keys = [
            "..%2Fescape", "changes/%2e%2e/escape", "changes/../escape",
            "changes//a.sync", "changes%5Ca.sync", "%2Fabsolute",
            "changes/.hidden", "changes/a%01.sync", "changes/a%20b.sync",
            "changes/%252e%252e/escape",
        ]
        for key in bad_keys:
            status, _, _, _ = self.client.request(
                "PUT", self.obj_path(key), token=self.admin_token,
                headers={"If-None-Match": "*"}, raw_body=b"x")
            self.assertIn(status, (400, 404), f"恶意键未被拒绝: {key} -> {status}")
        # 数据目录外不得出现逃逸文件。
        escaped = list(Path(self.tmp.name).rglob("escape*"))
        self.assertEqual([], escaped)
        # 合法键不受影响。
        status, _, _, _ = self.put_absent("changes/ok-1.sync", b"ok")
        self.assertEqual(201, status)


class TestLimits(ServerTestBase):
    config_overrides = {"max_object_bytes": 1024, "space_quota_bytes": 2048}

    def test_oversize_rejected(self):
        status, _, _, body = self.put_absent("blobs/huge", b"x" * 1025)
        self.assertEqual(413, status)
        status, _, _, _ = self.put_absent("blobs/fits", b"x" * 1024)
        self.assertEqual(201, status)

    def test_quota_exceeded(self):
        self.assertEqual(201, self.put_absent("blobs/1", b"x" * 1024)[0])
        self.assertEqual(201, self.put_absent("blobs/2", b"x" * 1024)[0])
        status, _, _, body = self.put_absent("blobs/3", b"y")
        self.assertEqual(507, status)
        self.assertEqual("quota_exceeded", body["error"])
        # 覆盖已有对象按增量计：同大小替换不超配额。
        _, _, _, meta = self.client.request(
            "GET", f"/v1/spaces/{self.space_id}/objects?prefix=blobs/",
            token=self.admin_token)
        etag = [i for i in meta["items"] if i["key"] == "blobs/1"][0]["etag"]
        status, _, _, _ = self.client.request(
            "PUT", self.obj_path("blobs/1"), token=self.admin_token,
            headers={"If-Match": f'"{etag}"'}, raw_body=b"z" * 1024)
        self.assertEqual(200, status)


class TestRateLimit(ServerTestBase):
    config_overrides = {"login_rate_limit_per_minute": 3}

    def test_login_rate_limited(self):
        # 登录限流只计失败（成功登录不占额度）：失败满 3 次后触发限流。
        for _ in range(3):
            status, _, _, _ = self.client.request(
                "POST", "/v1/auth/login",
                {"username": "admin", "password": "wrong-password"})
            self.assertEqual(401, status)
        status, headers, _, body = self.client.request(
            "POST", "/v1/auth/login",
            {"username": "admin", "password": "wrong-password"})
        self.assertEqual(429, status)
        self.assertIn("Retry-After", headers)


class TestRestartAndBackup(ServerTestBase):
    def test_restart_recovers_data_and_tokens(self):
        self.put_absent("changes/keep.sync", b"persist-me")
        token = self.admin_token
        self.stop_server()
        self.start_server()
        self.client = Client(self.port)
        # 旧令牌仍有效（哈希存库），对象仍在。
        status, _, data, _ = self.client.request(
            "GET", self.obj_path("changes/keep.sync"), token=token)
        self.assertEqual(200, status)
        self.assertEqual(b"persist-me", data)
        # 重启后 env 管理员不重置密码：原密码仍可登录。
        self.client.login("admin", ADMIN_PW)

    def test_backup_restore_roundtrip_and_tamper_rejected(self):
        self.put_absent("changes/a.sync", b"backup-me")
        self.put_absent("blobs/photo", b"\x89PNG-ciphertext")
        archive = Path(self.tmp.name) / "backup.tar.gz"
        manifest = srv.backup_data_dir(self.data_dir, archive)
        self.assertEqual(srv.SCHEMA_VERSION, manifest["schemaVersion"])

        restored_dir = Path(self.tmp.name) / "restored"
        srv.restore_backup(archive, restored_dir)
        self.assertEqual([], srv.check_data_dir(restored_dir))

        # 篡改备份内对象字节 -> 校验失败拒绝恢复。
        tampered = Path(self.tmp.name) / "tampered.tar.gz"
        with tarfile.open(archive, "r:gz") as src, \
                tarfile.open(tampered, "w:gz") as dst:
            for member in src.getmembers():
                data = src.extractfile(member).read()
                if member.name.startswith("blobs/"):
                    data = b"tampered!"
                    member.size = len(data)
                dst.addfile(member, io.BytesIO(data))
        with self.assertRaises(SystemExit):
            srv.restore_backup(tampered, Path(self.tmp.name) / "restored2")

        # 目标为已存在的空目录（CI 新卷挂载点）也须恢复可见，
        # 不得把暂存目录嵌进目标子目录。
        empty_dir = Path(self.tmp.name) / "empty-volume"
        empty_dir.mkdir()
        srv.restore_backup(archive, empty_dir)
        self.assertTrue((empty_dir / "daytrace.db").is_file())
        self.assertEqual([], srv.check_data_dir(empty_dir))
        self.assertEqual([], list(empty_dir.glob(".daytrace-restore-*")))

        # 目标已有数据默认拒绝，--force 保留旧数据旁路目录。
        with self.assertRaises(SystemExit):
            srv.restore_backup(archive, restored_dir)
        srv.restore_backup(archive, restored_dir, force=True)
        asides = list(restored_dir.glob(".pre-restore-*"))
        self.assertEqual(1, len(asides))
        self.assertEqual([], srv.check_data_dir(restored_dir))

    def test_large_backup_restore_1102_objects(self):
        # CI server-docker 规模：1000 条变更 + 100 个 256KiB 附件
        # + 2 个协议对象 = 1102。备份档写在数据目录内（容器 /data），
        # 恢复到已存在的空目录（新卷挂载点），全量校验须通过。
        for i in range(1000):
            self.app.put_object(
                self.space_id, f"changes/entry-{i:05d}.sync",
                f"entry-{i}-".encode() * 50, None, "*")
        for i in range(100):
            seed = hashlib.sha256(f"att-{i}".encode()).digest()
            self.app.put_object(
                self.space_id, f"blobs/att-{i:03d}",
                (seed * (262144 // len(seed) + 1))[:262144], None, "*")
        self.app.put_object(self.space_id, "changes/a.sync",
                            b"backup-me", None, "*")
        self.app.put_object(self.space_id, "blobs/photo",
                            b"\x89PNG-ciphertext", None, "*")
        archive = self.data_dir / "backup.tar.gz"
        manifest = srv.backup_data_dir(self.data_dir, archive)
        self.assertEqual(1102, manifest["objectCount"])
        restored = Path(self.tmp.name) / "restored-volume"
        restored.mkdir()
        restored_manifest = srv.restore_backup(archive, restored)
        self.assertEqual(1102, restored_manifest["objectCount"])
        self.assertTrue((restored / "daytrace.db").is_file())
        self.assertEqual([], srv.check_data_dir(restored))


class TestLoggingHygiene(ServerTestBase):
    def test_token_and_password_never_logged(self):
        captured = io.StringIO()
        with redirect_stderr(captured):
            session = self.client.login("admin", ADMIN_PW)
            self.client.request("GET", "/v1/whoami", token=session["token"])
            self.put_absent("changes/log.sync", b"data", token=session["token"])
            # 给服务端线程一点时间写访问日志。
            import time
            time.sleep(0.2)
        log = captured.getvalue()
        self.assertNotIn(session["token"], log)
        self.assertNotIn(ADMIN_PW, log)
        self.assertNotIn("Authorization", log)


class TestConfigGuards(unittest.TestCase):
    def test_s3_store_not_silently_downgraded(self):
        with tempfile.TemporaryDirectory() as tmp:
            # S3 配置不全在配置阶段即明确报错，绝不静默降级本地盘。
            with self.assertRaises(ValueError):
                srv.Config(data_dir=Path(tmp), attachment_store="s3",
                           pbkdf2_iterations=1_000)

    def test_no_default_admin(self):
        with tempfile.TemporaryDirectory() as tmp:
            cfg = srv.Config(data_dir=Path(tmp), host="127.0.0.1", port=0,
                             pbkdf2_iterations=1_000)
            app = srv.DayTraceServer(cfg)
            httpd = srv.make_http_server(app)
            thread = threading.Thread(target=httpd.serve_forever, daemon=True)
            thread.start()
            try:
                client = Client(httpd.server_address[1])
                status, _, _, _ = client.request(
                    "POST", "/v1/auth/login",
                    {"username": "admin", "password": "admin"})
                self.assertEqual(401, status)
            finally:
                httpd.shutdown()
                app.db.close()


if __name__ == "__main__":
    unittest.main()
