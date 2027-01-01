"""S3 附件后端测试：本地假 S3（真实 HTTP + 独立复算 SigV4 验签）。

假 S3 只实现本服务端用到的子集：path-style PUT/GET/HEAD/DELETE 与
ListObjectsV2 分页。签名不对一律 403，确保客户端签名真实正确。
运行：cd server && python3 -m unittest discover -s tests -v
"""

import hashlib
import hmac
import sys
import tempfile
import threading
import unittest
import xml.etree.ElementTree as ET
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qsl, quote, unquote, urlsplit

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
sys.path.insert(0, str(Path(__file__).resolve().parent))

import daytrace_server as srv  # noqa: E402
from test_server import ADMIN_PW, Client, ServerTestBase  # noqa: E402

ACCESS_KEY = "test-access-key"
SECRET_KEY = "test-secret-key"
BUCKET = "daytrace-test"


class FakeS3:
    def __init__(self):
        self.objects: dict[str, tuple[bytes, dict]] = {}
        self.fail_mode = False
        self.saw_session_token = False
        outer = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *args):
                pass

            def _verify_signature(self) -> bool:
                auth = self.headers.get("Authorization", "")
                if not auth.startswith("AWS4-HMAC-SHA256 "):
                    return False
                fields = dict(part.strip().split("=", 1)
                              for part in auth[len("AWS4-HMAC-SHA256 "):]
                              .split(", "))
                signed = fields["SignedHeaders"].split(";")
                split = urlsplit(self.path)
                query = dict(parse_qsl(split.query))
                canonical_query = "&".join(
                    f"{quote(k, safe='~')}={quote(v, safe='~')}"
                    for k, v in sorted(query.items()))
                headers = {k.lower(): v for k, v in self.headers.items()}
                canonical_headers = "".join(
                    f"{name}:{headers[name].strip()}\n" for name in signed)
                body_hash = headers.get("x-amz-content-sha256", "")
                canonical_request = "\n".join([
                    self.command, split.path, canonical_query,
                    canonical_headers, ";".join(signed), body_hash])
                credential = fields["Credential"]
                scope = credential.split("/", 1)[1]
                date_stamp = scope.split("/")[0]
                region = scope.split("/")[1]
                string_to_sign = "\n".join([
                    "AWS4-HMAC-SHA256", headers["x-amz-date"], scope,
                    hashlib.sha256(
                        canonical_request.encode()).hexdigest()])

                def _hmac(key, msg):
                    return hmac.new(key, msg.encode(),
                                    hashlib.sha256).digest()

                k = _hmac(("AWS4" + SECRET_KEY).encode(), date_stamp)
                k = _hmac(k, region)
                k = _hmac(k, "s3")
                k = _hmac(k, "aws4_request")
                expected = hmac.new(k, string_to_sign.encode(),
                                    hashlib.sha256).hexdigest()
                return hmac.compare_digest(expected, fields["Signature"])

            def _handle(self):
                if outer.fail_mode:
                    return self._send(500, b"<Error/>")
                if self.headers.get("x-amz-security-token"):
                    outer.saw_session_token = True
                if not self._verify_signature():
                    return self._send(403, b"<Error><Code>SignatureDoesNot"
                                           b"Match</Code></Error>")
                split = urlsplit(self.path)
                path = unquote(split.path)
                prefix = f"/{BUCKET}"
                if not path.startswith(prefix):
                    return self._send(404, b"<Error/>")
                key = path[len(prefix):].lstrip("/")
                query = dict(parse_qsl(split.query))
                if self.command == "GET" and not key:
                    return self._list(query)
                if self.command == "PUT":
                    length = int(self.headers.get("Content-Length", 0))
                    data = self.rfile.read(length)
                    meta = {}
                    if self.headers.get("x-amz-meta-sha256"):
                        meta["x-amz-meta-sha256"] = \
                            self.headers["x-amz-meta-sha256"]
                    outer.objects[key] = (data, meta)
                    return self._send(200, b"", {"ETag": '"fake-etag"'})
                if key not in outer.objects:
                    return self._send(404, b"<Error/>")
                data, meta = outer.objects[key]
                if self.command == "HEAD":
                    return self._send(200, b"", {
                        "Content-Length": str(len(data)), **meta})
                if self.command == "GET":
                    return self._send(200, data, {
                        "Content-Length": str(len(data)), **meta})
                if self.command == "DELETE":
                    del outer.objects[key]
                    return self._send(204, b"")
                return self._send(405, b"")

            def _list(self, query):
                prefix = query.get("prefix", "")
                max_keys = int(query.get("max-keys", "1000"))
                keys = sorted(k for k in outer.objects
                              if k.startswith(prefix))
                token = query.get("continuation-token")
                if token:
                    keys = [k for k in keys if k > token]
                page = keys[:max_keys]
                root = ET.Element(
                    "{http://s3.amazonaws.com/doc/2006-03-01/}"
                    "ListBucketResult")
                for key in page:
                    contents = ET.SubElement(root, "Contents")
                    ET.SubElement(contents, "Key").text = key
                    ET.SubElement(contents, "Size").text = str(
                        len(outer.objects[key][0]))
                ET.SubElement(root, "IsTruncated").text = \
                    "true" if len(keys) > max_keys else "false"
                if len(keys) > max_keys:
                    ET.SubElement(root, "NextContinuationToken").text = \
                        page[-1]
                return self._send(200, ET.tostring(root),
                                  {"Content-Type": "application/xml"})

            def _send(self, status, body, headers=None):
                self.send_response(status)
                for key, value in (headers or {}).items():
                    self.send_header(key, value)
                if "Content-Length" not in (headers or {}):
                    self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                if self.command != "HEAD" and body:
                    self.wfile.write(body)

            do_GET = _handle
            do_PUT = _handle
            do_HEAD = _handle
            do_DELETE = _handle

        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.port = self.httpd.server_address[1]
        self.thread = threading.Thread(target=self.httpd.serve_forever,
                                       daemon=True)
        self.thread.start()

    @property
    def endpoint(self):
        return f"http://127.0.0.1:{self.port}"

    def stop(self):
        self.httpd.shutdown()
        self.httpd.server_close()


def s3_config_overrides(fake: FakeS3, **extra) -> dict:
    overrides = {
        "attachment_store": "s3",
        "s3_endpoint": fake.endpoint,
        "s3_bucket": BUCKET,
        "s3_region": "us-east-1",
        "s3_prefix": "daytrace/blobs",
        "s3_access_key": ACCESS_KEY,
        "s3_secret_key": SECRET_KEY,
        "s3_retries": 0,
    }
    overrides.update(extra)
    return overrides


class S3ServerTestBase(ServerTestBase):
    def setUp(self):
        self.fake = FakeS3()
        self.config_overrides = s3_config_overrides(self.fake)
        super().setUp()

    def tearDown(self):
        super().tearDown()
        self.fake.stop()


class TestS3EndToEnd(S3ServerTestBase):
    def test_put_get_range_delete_via_s3(self):
        status, _, _, body = self.put_absent("blobs/photo", b"ciphertext-123")
        self.assertEqual(201, status)
        expected_key = f"daytrace/blobs/{self.space_id}/{body['etag']}"
        self.assertIn(expected_key, self.fake.objects)
        self.assertEqual(b"ciphertext-123",
                         self.fake.objects[expected_key][0])
        # 本地盘不落本体。
        self.assertEqual([], list((self.data_dir / "objects").rglob("*"))
                         if (self.data_dir / "objects").exists() else [])
        status, _, data, _ = self.client.request(
            "GET", self.obj_path("blobs/photo"), token=self.admin_token)
        self.assertEqual((200, b"ciphertext-123"), (status, data))
        status, _, data, _ = self.client.request(
            "GET", self.obj_path("blobs/photo"), token=self.admin_token,
            headers={"Range": "bytes=0-3"})
        self.assertEqual((206, b"ciph"), (status, data))
        status, _, _, meta = self.client.request("GET", "/v1/meta")
        self.assertEqual("s3", meta["attachmentStore"])
        self.assertNotIn(BUCKET, str(meta))  # 不泄露 bucket/endpoint
        self.assertEqual(204, self.client.request(
            "DELETE", self.obj_path("blobs/photo"),
            token=self.admin_token)[0])
        self.assertNotIn(expected_key, self.fake.objects)

    def test_s3_failure_no_local_fallback(self):
        self.put_absent("blobs/a", b"aaa")
        self.fake.fail_mode = True
        status, _, _, body = self.put_absent("blobs/b", b"bbb")
        self.assertEqual(502, status)
        status, _, _, _ = self.client.request(
            "GET", self.obj_path("blobs/a"), token=self.admin_token)
        self.assertEqual(502, status)  # 不回退本地盘拼凑
        self.fake.fail_mode = False
        status, _, _, listing = self.client.request(
            "GET", f"/v1/spaces/{self.space_id}/objects",
            token=self.admin_token)
        self.assertEqual(["blobs/a"], [i["key"] for i in listing["items"]])
        local_blobs = list((self.data_dir / "objects").rglob("*")) \
            if (self.data_dir / "objects").exists() else []
        self.assertEqual([], [p for p in local_blobs if p.is_file()])

    def test_corrupt_s3_blob_rejected(self):
        _, _, _, body = self.put_absent("blobs/x", b"good-cipher")
        key = f"daytrace/blobs/{self.space_id}/{body['etag']}"
        self.fake.objects[key] = (b"evil-cipher!", {})
        status, _, data, _ = self.client.request(
            "GET", self.obj_path("blobs/x"), token=self.admin_token)
        self.assertEqual(502, status)
        self.assertNotIn(b"evil", data)

    def test_patrol_orphan_and_gc(self):
        self.put_absent("blobs/a", b"aaa")
        orphan_key = f"daytrace/blobs/{self.space_id}/{'b' * 64}"
        self.fake.objects[orphan_key] = (b"orphan", {})
        report = self.app.check_integrity()
        self.assertEqual([], report["problems"])
        self.assertEqual(1, len(report["orphans"]))
        result = self.app.gc_orphans(grace_seconds=0)
        self.assertEqual(1, result["deleted"])
        self.assertNotIn(orphan_key, self.fake.objects)

    def test_backup_from_s3_restore_to_local(self):
        self.put_absent("changes/a.sync", b"backup-cipher")
        cfg = srv.Config(data_dir=self.data_dir, pbkdf2_iterations=1_000,
                         **s3_config_overrides(self.fake))
        archive = Path(self.tmp.name) / "s3-backup.tar.gz"
        manifest = srv.backup_data_dir(self.data_dir, archive, cfg)
        self.assertEqual("s3", manifest["attachmentStore"])
        restored = Path(self.tmp.name) / "restored-local"
        srv.restore_backup(archive, restored)
        self.assertEqual([], srv.check_data_dir(restored))


class TestS3Migration(ServerTestBase):
    def setUp(self):
        self.fake = FakeS3()
        super().setUp()

    def tearDown(self):
        super().tearDown()
        self.fake.stop()

    def _s3_store(self):
        cfg = srv.Config(data_dir=self.data_dir, pbkdf2_iterations=1_000,
                         **s3_config_overrides(self.fake))
        store = srv.make_object_store(cfg)
        store.ping()
        return cfg, store

    def test_local_to_s3_and_back(self):
        self.put_absent("changes/a.sync", b"aaa")
        self.put_absent("blobs/photo", b"photo-cipher")
        self.put_absent("blobs/photo-copy", b"photo-cipher")  # 同 etag 去重
        _, s3_store = self._s3_store()
        result = self.app.migrate_blobs(self.app.store, s3_store,
                                        dry_run=True)
        self.assertEqual(2, result["blobs"])
        self.assertEqual({}, self.fake.objects)  # dry-run 不写
        result = self.app.migrate_blobs(self.app.store, s3_store)
        self.assertEqual(2, result["migrated"])
        self.assertEqual(2, len(self.fake.objects))
        # 幂等重跑：全部已存在且校验通过。
        result = self.app.migrate_blobs(self.app.store, s3_store)
        self.assertEqual(2, result["alreadyPresent"])
        # 切到 S3 后端重启，数据可读。
        token = self.admin_token
        self.stop_server()
        self.config_overrides = s3_config_overrides(self.fake)
        self.start_server()
        self.client = Client(self.port)
        status, _, data, _ = self.client.request(
            "GET", self.obj_path("blobs/photo"), token=token)
        self.assertEqual((200, b"photo-cipher"), (status, data))
        # 迁回本地并删源。
        local_store = srv.LocalObjectStore(self.data_dir / "objects")
        result = self.app.migrate_blobs(s3_store, local_store,
                                        delete_source=True)
        self.assertEqual(2, result["sourceDeleted"])
        self.assertEqual({}, self.fake.objects)

    def test_restore_archive_to_s3(self):
        self.put_absent("changes/a.sync", b"restore-cipher")
        archive = Path(self.tmp.name) / "backup.tar.gz"
        srv.backup_data_dir(self.data_dir, archive)
        cfg, _ = self._s3_store()
        target = Path(self.tmp.name) / "restored-s3"
        cfg.data_dir = target
        srv.restore_backup(archive, target, cfg=cfg)
        self.assertEqual(1, len(self.fake.objects))
        # 本地目标目录不放本体（避免误以为回退）。
        local_files = [p for p in (target / "objects").rglob("*")
                       if p.is_file()]
        self.assertEqual([], local_files)
        check_cfg = srv.Config(data_dir=target, pbkdf2_iterations=1_000,
                               **s3_config_overrides(self.fake))
        self.assertEqual([], srv.check_data_dir(target, check_cfg))


class TestS3SigningAndConfig(unittest.TestCase):
    def test_wrong_secret_fails_ping(self):
        fake = FakeS3()
        try:
            cfg = srv.Config(
                data_dir=Path(tempfile.mkdtemp()), pbkdf2_iterations=1_000,
                **s3_config_overrides(fake, s3_secret_key="wrong-secret"))
            store = srv.make_object_store(cfg)
            with self.assertRaises(srv.StoreError):
                store.ping()
            with self.assertRaises(srv.StoreError):
                srv.DayTraceServer(cfg)  # 启动探活失败，不回退本地
        finally:
            fake.stop()

    def test_virtual_host_addressing(self):
        cfg = srv.Config(
            data_dir=Path(tempfile.mkdtemp()), pbkdf2_iterations=1_000,
            attachment_store="s3", s3_bucket=BUCKET,
            s3_access_key=ACCESS_KEY, s3_secret_key=SECRET_KEY,
            s3_region="eu-west-1")
        store = srv.S3ObjectStore(cfg)
        host, path, _ = store._host_and_path("daytrace/space/etag")
        self.assertEqual(f"{BUCKET}.s3.eu-west-1.amazonaws.com", host)
        self.assertEqual("/daytrace/space/etag", path)

    def test_session_token_sent_and_signed(self):
        fake = FakeS3()
        try:
            cfg = srv.Config(
                data_dir=Path(tempfile.mkdtemp()), pbkdf2_iterations=1_000,
                **s3_config_overrides(fake, s3_session_token="session-xyz"))
            store = srv.make_object_store(cfg)
            store.ping()
            self.assertTrue(fake.saw_session_token)
        finally:
            fake.stop()



class TestS3ListPagination(unittest.TestCase):
    def test_list_blobs_paginates(self):
        fake = FakeS3()
        try:
            cfg = srv.Config(
                data_dir=Path(tempfile.mkdtemp()), pbkdf2_iterations=1_000,
                **s3_config_overrides(fake))
            store = srv.make_object_store(cfg)
            space = "a" * 32
            for i in range(1005):
                etag = hashlib.sha256(f"blob-{i}".encode()).hexdigest()
                fake.objects[f"daytrace/blobs/{space}/{etag}"] = (b"x", {})
            fake.objects["daytrace/blobs/foreign-object"] = (b"x", {})
            blobs = store.list_blobs()
            self.assertEqual(1005, len(blobs))
        finally:
            fake.stop()


if __name__ == "__main__":
    unittest.main()
