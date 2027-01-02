"""第七阶段审计整改回归测试：真实 HTTP + 原始套接字畸形请求。

运行：cd server && python3 -m unittest discover -s tests -v
"""

import hashlib
import io
import json
import os
import socket
import sqlite3
import sys
import tarfile
import tempfile
import threading
import time
import unittest
from contextlib import redirect_stderr
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
sys.path.insert(0, str(Path(__file__).resolve().parent))

import daytrace_server as srv  # noqa: E402
from test_server import ADMIN_PW, USER_PW, Client, ServerTestBase  # noqa: E402


def raw_request(port, payload: bytes, timeout=5) -> bytes:
    with socket.create_connection(("127.0.0.1", port), timeout=timeout) as sock:
        sock.sendall(payload)
        sock.settimeout(timeout)
        chunks = []
        try:
            while True:
                chunk = sock.recv(65536)
                if not chunk:
                    break
                chunks.append(chunk)
                if b"\r\n\r\n" in b"".join(chunks):
                    # 读到响应头即可判定状态行；再多读一点正文。
                    sock.settimeout(0.3)
        except (socket.timeout, ConnectionResetError):
            pass
        return b"".join(chunks)


class TestProxyTrust(ServerTestBase):
    config_overrides = {"login_rate_limit_per_minute": 2,
                        "login_ip_rate_limit_per_minute": 100,
                        "login_user_rate_limit_per_minute": 100,
                        "login_global_rate_limit_per_minute": 100}

    def _fail_login(self, xff=None):
        headers = {"X-Forwarded-For": xff} if xff else None
        return self.client.request(
            "POST", "/v1/auth/login",
            {"username": "admin", "password": "wrong-password"},
            headers=headers)[0]

    def test_xff_ignored_when_peer_not_trusted(self):
        # 未配置可信代理：轮换伪造 XFF 不能绕过 IP+用户名限流。
        self.assertEqual(401, self._fail_login("1.1.1.1"))
        self.assertEqual(401, self._fail_login("2.2.2.2"))
        self.assertEqual(429, self._fail_login("3.3.3.3"))


class TestProxyTrustEnabled(ServerTestBase):
    config_overrides = {"login_rate_limit_per_minute": 2,
                        "login_ip_rate_limit_per_minute": 100,
                        "login_user_rate_limit_per_minute": 100,
                        "login_global_rate_limit_per_minute": 100,
                        "trusted_proxies": ("127.0.0.0/8",)}

    def _fail_login(self, xff):
        return self.client.request(
            "POST", "/v1/auth/login",
            {"username": "admin", "password": "wrong-password"},
            headers={"X-Forwarded-For": xff})[0]

    def test_xff_honored_only_from_trusted_proxy(self):
        # 可信代理后不同真实 IP 分别计数。
        self.assertEqual(401, self._fail_login("1.1.1.1"))
        self.assertEqual(401, self._fail_login("2.2.2.2"))
        self.assertEqual(401, self._fail_login("3.3.3.3"))
        # 同一真实 IP 失败满额后限流；伪造链左端条目不改变判定
        # （从右跳过可信代理，第一个不可信地址才是客户端）。
        self.assertEqual(401, self._fail_login("9.9.9.9, 1.1.1.1"))
        self.assertEqual(429, self._fail_login("8.8.8.8, 1.1.1.1"))
        # 畸形 XFF 忽略，回退到对端 IP 计数。
        self.assertEqual(401, self._fail_login("not-an-ip"))


class TestHttpParsing(ServerTestBase):
    def test_json_type_confusion_and_duplicate_keys(self):
        # isAdmin 传字符串 "false" 绝不能被真值化成管理员。
        status, _, _, _ = self.client.request(
            "POST", "/v1/admin/users",
            {"username": "mallory", "password": USER_PW, "isAdmin": "false"},
            token=self.admin_token)
        self.assertEqual(400, status)
        status, _, _, _ = self.client.request(
            "POST", "/v1/auth/login", raw_body=b'{"username":"admin",'
            b'"username":"admin","password":"x"}',
            headers={"Content-Type": "application/json"})
        self.assertEqual(400, status)
        status, _, _, _ = self.client.request(
            "POST", "/v1/auth/login",
            {"username": ["admin"], "password": ADMIN_PW})
        self.assertEqual(400, status)

    def test_query_strictness(self):
        base = f"/v1/spaces/{self.space_id}/objects"
        for query in ("?limit=1&limit=2", "?unknown=1", "?limit=-1",
                      "?limit=9999999999", "?sinceSeq=1.5"):
            status, _, _, _ = self.client.request(
                "GET", base + query, token=self.admin_token)
            self.assertEqual(400, status, query)

    def test_duplicate_headers_and_methods_raw(self):
        resp = raw_request(self.port, (
            b"GET /v1/whoami HTTP/1.1\r\nHost: x\r\n"
            b"Authorization: Bearer aaaaaaaaaaaaaaaaaaaa\r\n"
            b"Authorization: Bearer bbbbbbbbbbbbbbbbbbbb\r\n\r\n"))
        self.assertIn(b" 400 ", resp.split(b"\r\n")[0])
        resp = raw_request(self.port, (
            b"POST /v1/auth/login HTTP/1.1\r\nHost: x\r\n"
            b"Content-Length: 2\r\nContent-Length: 2\r\n\r\n{}"))
        self.assertTrue(resp.split(b"\r\n")[0].split()[1] in (b"400", b"411"))
        resp = raw_request(self.port, (
            b"OPTIONS /v1/whoami HTTP/1.1\r\nHost: x\r\n\r\n"))
        self.assertIn(b" 405 ", resp.split(b"\r\n")[0])
        resp = raw_request(self.port, (
            b"TRACE /v1/whoami HTTP/1.1\r\nHost: x\r\n\r\n"))
        self.assertNotIn(b" 200 ", resp.split(b"\r\n")[0])
        self.assertNotIn(b"Python", resp)  # 不泄露实现版本

    def test_huge_path_and_range_digits(self):
        status, _, _, _ = self.client.request(
            "GET", "/" + "a" * 9000, token=self.admin_token)
        self.assertIn(status, (400, 404, 414))
        self.put_absent("blobs/r", b"0123456789")
        status, _, _, _ = self.client.request(
            "GET", self.obj_path("blobs/r"), token=self.admin_token,
            headers={"Range": "bytes=" + "9" * 100 + "-"})
        self.assertEqual(416, status)

    def test_conditional_get_304(self):
        _, _, _, body = self.put_absent("changes/c.sync", b"data")
        status, _, data, _ = self.client.request(
            "GET", self.obj_path("changes/c.sync"), token=self.admin_token,
            headers={"If-None-Match": f'"{body["etag"]}"'})
        self.assertEqual(304, status)
        self.assertEqual(b"", data)


class TestAccountLifecycle(ServerTestBase):
    def _make_alice(self):
        status, _, _, _ = self.client.request(
            "POST", "/v1/admin/users",
            {"username": "alice", "password": USER_PW},
            token=self.admin_token)
        assert status == 201
        return self.client.login("alice", USER_PW)

    def test_change_password_revokes_other_devices(self):
        alice = self._make_alice()
        second = self.client.login("alice", USER_PW, device="第二台")
        status, _, _, _ = self.client.request(
            "POST", "/v1/auth/password",
            {"currentPassword": "wrong-password",
             "newPassword": "new-password-789"}, token=alice["token"])
        self.assertEqual(401, status)
        status, _, _, _ = self.client.request(
            "POST", "/v1/auth/password",
            {"currentPassword": USER_PW, "newPassword": "new-password-789"},
            token=alice["token"])
        self.assertEqual(200, status)
        # 其他设备令牌被撤销，当前设备保留，旧密码失效。
        self.assertEqual(401, self.client.request(
            "GET", "/v1/whoami", token=second["token"])[0])
        self.assertEqual(200, self.client.request(
            "GET", "/v1/whoami", token=alice["token"])[0])
        self.assertEqual(401, self.client.request(
            "POST", "/v1/auth/login",
            {"username": "alice", "password": USER_PW})[0])
        self.client.login("alice", "new-password-789")

    def test_admin_disable_reset_and_guards(self):
        alice = self._make_alice()
        # 非管理员不能列用户/禁用。
        self.assertEqual(403, self.client.request(
            "GET", "/v1/admin/users", token=alice["token"])[0])
        # 管理员不能禁用自己（也是最后一个管理员）。
        self.assertEqual(400, self.client.request(
            "POST", "/v1/admin/users/admin/disable", {},
            token=self.admin_token)[0])
        # 禁用后令牌与登录立即失效；启用后需重新登录。
        self.assertEqual(200, self.client.request(
            "POST", "/v1/admin/users/alice/disable", {},
            token=self.admin_token)[0])
        self.assertEqual(401, self.client.request(
            "GET", "/v1/whoami", token=alice["token"])[0])
        self.assertEqual(401, self.client.request(
            "POST", "/v1/auth/login",
            {"username": "alice", "password": USER_PW})[0])
        self.assertEqual(200, self.client.request(
            "POST", "/v1/admin/users/alice/enable", {},
            token=self.admin_token)[0])
        alice2 = self.client.login("alice", USER_PW)
        # 管理员重置密码撤销全部令牌。
        self.assertEqual(200, self.client.request(
            "POST", "/v1/admin/users/alice/reset-password",
            {"password": "reset-password-000"}, token=self.admin_token)[0])
        self.assertEqual(401, self.client.request(
            "GET", "/v1/whoami", token=alice2["token"])[0])
        self.client.login("alice", "reset-password-000")
        # 用户列表不含哈希。
        status, _, _, body = self.client.request(
            "GET", "/v1/admin/users", token=self.admin_token)
        self.assertEqual(200, status)
        self.assertNotIn("password", json.dumps(body).lower().replace(
            "passwordchanged", ""))

    def test_admin_has_no_space_bypass(self):
        alice = self._make_alice()
        status, _, _, space = self.client.request(
            "POST", "/v1/spaces", {"name": "alice空间"}, token=alice["token"])
        self.assertEqual(201, status)
        self.client.request(
            "PUT", f"/v1/spaces/{space['spaceId']}/objects/changes/a.sync",
            token=alice["token"], headers={"If-None-Match": "*"},
            raw_body=b"cipher")
        status, _, _, _ = self.client.request(
            "GET",
            f"/v1/spaces/{space['spaceId']}/objects/changes/a.sync",
            token=self.admin_token)
        self.assertEqual(404, status)

    def test_token_expiry_enforced(self):
        alice = self._make_alice()
        self.assertIsNotNone(alice["expiresAt"])  # 默认 90 天过期
        with self.app.db.lock, self.app.db.write_txn():
            self.app.db.conn.execute(
                "UPDATE devices SET expires_at='2000-01-01T00:00:00+00:00'"
                " WHERE id=?", (alice["deviceId"],))
        self.assertEqual(401, self.client.request(
            "GET", "/v1/whoami", token=alice["token"])[0])


class TestLimitsAndConsistency(ServerTestBase):
    def test_shared_etag_delete_keeps_other_key(self):
        self.put_absent("blobs/one", b"same-content")
        self.put_absent("blobs/two", b"same-content")
        self.assertEqual(204, self.client.request(
            "DELETE", self.obj_path("blobs/one"), token=self.admin_token)[0])
        status, _, data, _ = self.client.request(
            "GET", self.obj_path("blobs/two"), token=self.admin_token)
        self.assertEqual((200, b"same-content"), (status, data))
        self.assertEqual(204, self.client.request(
            "DELETE", self.obj_path("blobs/two"), token=self.admin_token)[0])
        etag = hashlib.sha256(b"same-content").hexdigest()
        blob = self.data_dir / "objects" / self.space_id / etag
        self.assertFalse(blob.exists())

    def test_concurrent_cas_exactly_one_wins(self):
        _, _, _, body = self.put_absent("index/head.sync", b"v1")
        results = []

        def worker(i):
            status, _, _, _ = self.client.request(
                "PUT", self.obj_path("index/head.sync"),
                token=self.admin_token,
                headers={"If-Match": f'"{body["etag"]}"'},
                raw_body=f"v2-{i}".encode())
            results.append(status)

        threads = [threading.Thread(target=worker, args=(i,))
                   for i in range(8)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        self.assertEqual(1, results.count(200))
        self.assertEqual(7, results.count(412))
        status, headers, data, _ = self.client.request(
            "GET", self.obj_path("index/head.sync"), token=self.admin_token)
        self.assertEqual(hashlib.sha256(data).hexdigest(),
                         headers["ETag"].strip('"'))

    def test_corrupt_or_missing_blob_is_502_not_data(self):
        _, _, _, body = self.put_absent("blobs/x", b"ciphertext")
        blob = self.data_dir / "objects" / self.space_id / body["etag"]
        blob.write_bytes(b"tampered!!")
        status, _, data, parsed = self.client.request(
            "GET", self.obj_path("blobs/x"), token=self.admin_token)
        self.assertEqual(502, status)
        self.assertNotIn(b"tampered", data)
        self.assertTrue(self.app.check_integrity()["problems"])
        blob.unlink()
        status, _, _, _ = self.client.request(
            "HEAD", self.obj_path("blobs/x"), token=self.admin_token)
        self.assertEqual(502, status)

    def test_legacy_layout_read_and_migrated(self):
        _, _, _, body = self.put_absent("changes/old.sync", b"legacy")
        etag_path = self.data_dir / "objects" / self.space_id / body["etag"]
        legacy_path = (self.data_dir / "objects" / self.space_id
                       / hashlib.sha256(b"changes/old.sync").hexdigest())
        etag_path.rename(legacy_path)
        status, _, data, _ = self.client.request(
            "GET", self.obj_path("changes/old.sync"), token=self.admin_token)
        self.assertEqual((200, b"legacy"), (status, data))
        self.assertTrue(etag_path.exists())  # 读时顺手迁移

    def test_orphan_gc_grace(self):
        orphan_dir = self.data_dir / "objects" / self.space_id
        orphan_dir.mkdir(parents=True, exist_ok=True)
        orphan = orphan_dir / ("a" * 64)
        orphan.write_bytes(b"orphan")
        result = self.app.gc_orphans(grace_seconds=3600)
        self.assertEqual(0, result["deleted"])
        self.assertTrue(orphan.exists())
        old = time.time() - 7200
        os.utime(orphan, (old, old))
        result = self.app.gc_orphans(grace_seconds=3600)
        self.assertEqual(1, result["deleted"])
        self.assertFalse(orphan.exists())

    def test_tmp_cleanup_on_restart(self):
        tmp_file = (self.data_dir / "objects" / self.space_id
                    / ".tmp-deadbeef")
        tmp_file.parent.mkdir(parents=True, exist_ok=True)
        tmp_file.write_bytes(b"partial")
        self.stop_server()
        self.start_server()
        self.client = Client(self.port)
        self.assertFalse(tmp_file.exists())


class TestDiskFull(ServerTestBase):
    config_overrides = {"min_free_bytes": 10 ** 15}

    def test_disk_full_507_and_no_metadata(self):
        status, _, _, body = self.put_absent("blobs/x", b"data")
        self.assertEqual(507, status)
        self.assertEqual("disk_full", body["error"])
        status, _, _, listing = self.client.request(
            "GET", f"/v1/spaces/{self.space_id}/objects",
            token=self.admin_token)
        self.assertEqual([], listing["items"])


class TestDeviceAndSpaceLimits(ServerTestBase):
    config_overrides = {"max_devices_per_user": 2, "max_spaces_per_user": 2}

    def test_limits_enforced(self):
        # setUp 已登录 1 台 + 建 1 空间。
        self.client.login("admin", ADMIN_PW, device="第二台")
        status, _, _, body = self.client.request(
            "POST", "/v1/auth/login",
            {"username": "admin", "password": ADMIN_PW})
        self.assertEqual(507, status)
        self.assertEqual(201, self.client.request(
            "POST", "/v1/spaces", {"name": "二号"}, token=self.admin_token)[0])
        self.assertEqual(507, self.client.request(
            "POST", "/v1/spaces", {"name": "三号"}, token=self.admin_token)[0])


class TestConcurrencyAndSlowClients(ServerTestBase):
    config_overrides = {"max_concurrent_requests": 2,
                        "max_concurrent_transfers": 1,
                        "request_timeout_seconds": 2,
                        "body_timeout_seconds": 3}

    def test_concurrency_cap_503(self):
        # A completed setup response can arrive before the server thread frees
        # its slot. In that case the second slow client itself receives 503.
        def wait_for_clients(expected):
            deadline = time.monotonic() + 1
            while time.monotonic() < deadline:
                with self.httpd._per_ip_lock:
                    active = self.httpd._per_ip.get("127.0.0.1", 0)
                if active == expected:
                    return
                time.sleep(0.01)
            self.fail(f"Expected {expected} active clients, found {active}")

        wait_for_clients(0)
        sockets = []
        try:
            for _ in range(2):
                sock = socket.create_connection(("127.0.0.1", self.port),
                                                timeout=5)
                sock.sendall(b"GET /healthz HTTP/1.1\r\nHost: x\r\n")
                sockets.append(sock)
            wait_for_clients(2)
            status, _, _, _ = self.client.request("GET", "/healthz")
            self.assertEqual(503, status)
        finally:
            for sock in sockets:
                sock.close()

    def test_slow_body_disconnected(self):
        with socket.create_connection(("127.0.0.1", self.port),
                                      timeout=5) as sock:
            sock.sendall(
                f"PUT /v1/spaces/{self.space_id}/objects/blobs/slow "
                "HTTP/1.1\r\nHost: x\r\n"
                f"Authorization: Bearer {self.admin_token}\r\n"
                "If-None-Match: *\r\nContent-Length: 100\r\n\r\nx"
                .encode())
            sock.settimeout(6)
            started = time.time()
            try:
                data = sock.recv(65536)
            except (socket.timeout, ConnectionResetError):
                data = b""
            self.assertLess(time.time() - started, 6)
            self.assertNotIn(b" 201 ", data)
        status, _, _, _ = self.client.request(
            "GET", self.obj_path("blobs/slow"), token=self.admin_token)
        self.assertEqual(404, status)


class TestLogPrivacy(ServerTestBase):
    def test_no_ip_username_or_token_in_logs(self):
        captured = io.StringIO()
        with redirect_stderr(captured):
            self.client.request(
                "POST", "/v1/auth/login",
                {"username": "admin", "password": "wrong-password"})
            raw_request(self.port, (
                b"GET /v1/whoami?token=supersecrettokenvalue HTTP/1.1\r\n"
                b"Host: x\r\nAuthorization: Bearer "
                + self.admin_token.encode() + b"\r\n\r\n"))
            time.sleep(0.3)
        log = captured.getvalue()
        self.assertNotIn(self.admin_token, log)
        self.assertNotIn("supersecrettokenvalue", log)
        self.assertNotIn("127.0.0.1", log)
        self.assertNotIn("admin", log)


class TestBackupHardening(ServerTestBase):
    def test_v1_backup_restores_and_materializes(self):
        self.put_absent("changes/a.sync", b"v1-content")
        archive = Path(self.tmp.name) / "v1.tar.gz"
        # 手工构造旧版 v1 备份：objects/<space>/<key哈希>。
        db_bytes = None
        with sqlite3.connect(self.data_dir / "daytrace.db") as conn:
            conn.execute("PRAGMA wal_checkpoint(TRUNCATE)")
        db_bytes = (self.data_dir / "daytrace.db").read_bytes()
        legacy_name = (f"objects/{self.space_id}/"
                       + hashlib.sha256(b"changes/a.sync").hexdigest())
        files = {
            "daytrace.db": {"sha256": hashlib.sha256(db_bytes).hexdigest(),
                            "size": len(db_bytes)},
            legacy_name: {"sha256": hashlib.sha256(b"v1-content").hexdigest(),
                          "size": len(b"v1-content")},
        }
        manifest = {"format": srv.BACKUP_FORMAT, "formatVersion": 1,
                    "schemaVersion": srv.SCHEMA_VERSION,
                    "createdAt": srv._utc_now_iso(), "files": files}
        with tarfile.open(archive, "w:gz") as tar:
            for name, data in [
                    ("manifest.json",
                     json.dumps(manifest).encode()),
                    ("daytrace.db", db_bytes),
                    (legacy_name, b"v1-content")]:
                info = tarfile.TarInfo(name)
                info.size = len(data)
                tar.addfile(info, io.BytesIO(data))
        restored = Path(self.tmp.name) / "restored-v1"
        srv.restore_backup(archive, restored)
        self.assertEqual([], srv.check_data_dir(restored))
        etag = hashlib.sha256(b"v1-content").hexdigest()
        self.assertTrue((restored / "objects" / self.space_id
                         / etag).exists())

    def test_tar_attacks_rejected(self):
        self.put_absent("changes/a.sync", b"data")
        archive = Path(self.tmp.name) / "ok.tar.gz"
        srv.backup_data_dir(self.data_dir, archive)

        def rewrite(name, mutate):
            out = Path(self.tmp.name) / name
            with tarfile.open(archive, "r:gz") as src, \
                    tarfile.open(out, "w:gz") as dst:
                for member in src.getmembers():
                    data = src.extractfile(member).read()
                    mutate(member, data, dst)
            return out

        def add_traversal(member, data, dst):
            dst.addfile(member, io.BytesIO(data))
            if member.name == "manifest.json":
                evil = tarfile.TarInfo("../evil")
                evil.size = 4
                dst.addfile(evil, io.BytesIO(b"evil"))

        def add_symlink(member, data, dst):
            dst.addfile(member, io.BytesIO(data))
            if member.name == "manifest.json":
                link = tarfile.TarInfo("blobs/link")
                link.type = tarfile.SYMTYPE
                link.linkname = "/etc/passwd"
                dst.addfile(link)

        def add_duplicate(member, data, dst):
            dst.addfile(member, io.BytesIO(data))
            if member.name == "daytrace.db":
                dst.addfile(member, io.BytesIO(data))

        for name, mutate in [("trav.tar.gz", add_traversal),
                             ("link.tar.gz", add_symlink),
                             ("dupe.tar.gz", add_duplicate)]:
            bad = rewrite(name, mutate)
            with self.assertRaises(SystemExit, msg=name):
                srv.restore_backup(bad, Path(self.tmp.name) / f"r-{name}")
        self.assertFalse((Path(self.tmp.name) / "evil").exists())

        # 成员数/总大小上限（解压炸弹防护）。
        with mock.patch.object(srv, "_MAX_BACKUP_MEMBERS", 1):
            with self.assertRaises(SystemExit):
                srv.restore_backup(archive, Path(self.tmp.name) / "r-cap")
        with mock.patch.object(srv, "_MAX_BACKUP_TOTAL_BYTES", 10):
            with self.assertRaises(SystemExit):
                srv.restore_backup(archive, Path(self.tmp.name) / "r-cap2")

    def test_ops_lock_and_restore_when_parent_unwritable(self):
        # 容器卷挂 /data：父目录不可写时锁与恢复暂存退到 data_dir 内，
        # 不得 PermissionError（CI 双实例回归）。
        self.put_absent("changes/a.sync", b"data")
        archive = Path(self.tmp.name) / "ok2.tar.gz"
        srv.backup_data_dir(self.data_dir, archive)
        parent = Path(self.tmp.name) / "ro-parent"
        target = parent / "data"
        target.mkdir(parents=True)
        os.chmod(parent, 0o555)
        try:
            self.assertEqual(srv._ops_lock_path(target),
                             target / ".daytrace-ops.lock")
            srv.restore_backup(archive, target)
            self.assertTrue((target / "daytrace.db").is_file())
            # force 原地恢复：旧数据进 .pre-restore-* 旁路保留。
            srv.restore_backup(archive, target, force=True)
            self.assertTrue((target / "daytrace.db").is_file())
            self.assertTrue(any(p.name.startswith(".pre-restore-")
                                for p in target.iterdir()))
        finally:
            os.chmod(parent, 0o755)

    def test_restore_blocked_while_locked(self):
        self.put_absent("changes/a.sync", b"data")
        archive = Path(self.tmp.name) / "ok.tar.gz"
        srv.backup_data_dir(self.data_dir, archive)
        target = Path(self.tmp.name) / "locked-target"
        with srv._file_lock(srv._ops_lock_path(target), exclusive=True,
                            what="test"):
            with self.assertRaises(SystemExit):
                srv.restore_backup(archive, target)


class TestConfigAndCryptoGuards(unittest.TestCase):
    def test_config_validation(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = dict(data_dir=Path(tmp), pbkdf2_iterations=1_000)
            with self.assertRaises(ValueError):
                srv.Config(**base, max_object_bytes=10 ** 12)
            with self.assertRaises(ValueError):
                srv.Config(**base, trusted_proxies=("not-a-cidr",))
            with self.assertRaises(ValueError):
                srv.Config(**base, attachment_store="s3",
                           s3_bucket="ok-bucket", s3_access_key="ak",
                           s3_secret_key="sk", s3_prefix="../escape")
            cfg = srv.Config(**base, attachment_store="s3",
                             s3_bucket="ok-bucket", s3_access_key="ak",
                             s3_secret_key="sk",
                             s3_endpoint="http://example.com:9000")
            with self.assertRaises(SystemExit):
                srv.S3ObjectStore(cfg)  # 公网明文 endpoint 拒绝

    def test_password_hash_tamper_guards(self):
        stored = srv.hash_password("correct-password", 1_000)
        self.assertTrue(srv.verify_password("correct-password", stored))
        parts = stored.split("$")
        parts[1] = "999999999"  # 篡改迭代数不得造成 CPU DoS
        started = time.time()
        self.assertFalse(srv.verify_password("correct-password",
                                             "$".join(parts)))
        self.assertLess(time.time() - started, 1)
        self.assertFalse(srv.verify_password("x" * 1000, stored))

    def test_rate_limiter_buckets_bounded(self):
        limiter = srv.RateLimiter()
        for i in range(srv.RateLimiter.MAX_BUCKETS + 500):
            limiter.record(f"bucket-{i}")
        self.assertLessEqual(len(limiter._hits),
                             srv.RateLimiter.MAX_BUCKETS)

    def test_secret_file_env(self):
        with tempfile.TemporaryDirectory() as tmp:
            secret = Path(tmp) / "admin_pw"
            secret.write_text(ADMIN_PW + "\n")
            env = {"DAYTRACE_DATA_DIR": tmp,
                   "DAYTRACE_ADMIN_USERNAME": "admin",
                   "DAYTRACE_ADMIN_PASSWORD_FILE": str(secret),
                   "DAYTRACE_PBKDF2_ITERATIONS": "100000"}
            with mock.patch.dict(os.environ, env, clear=True):
                cfg = srv.Config.from_env()
            self.assertEqual(ADMIN_PW, cfg.admin_password)
            env["DAYTRACE_ADMIN_PASSWORD"] = "both-set-password"
            with mock.patch.dict(os.environ, env, clear=True):
                with self.assertRaises(SystemExit):
                    srv.Config.from_env()


class TestSchemaMigration(unittest.TestCase):
    def test_v1_db_migrates_with_backup(self):
        with tempfile.TemporaryDirectory() as tmp:
            data_dir = Path(tmp) / "data"
            data_dir.mkdir(parents=True)
            conn = sqlite3.connect(data_dir / "daytrace.db")
            for stmt in srv._MIGRATIONS[1]:
                conn.execute(stmt)
            conn.execute("PRAGMA user_version=1")
            conn.commit()
            conn.close()
            cfg = srv.Config(data_dir=data_dir, pbkdf2_iterations=1_000)
            app = srv.DayTraceServer(cfg)
            try:
                version = app.db.conn.execute(
                    "PRAGMA user_version").fetchone()[0]
                self.assertEqual(2, version)
            finally:
                app.db.close()
            backups = list(data_dir.glob("daytrace.db.pre-migration-v1-*"))
            self.assertEqual(1, len(backups))


if __name__ == "__main__":
    unittest.main()
