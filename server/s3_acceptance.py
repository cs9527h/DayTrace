#!/usr/bin/env python3
"""Exercise the server's actual storage path on the isolated CI S3 bucket."""
from dataclasses import replace
from pathlib import Path
from tempfile import TemporaryDirectory
import os
import secrets

import daytrace_server as srv


def require(value):
    if not value:
        raise RuntimeError("Server storage reconciliation failed")


def run():
    # No user-supplied URL. The protocol job provisions this disposable service.
    port = int(os.environ.get("CI_S3_PORT", "9000"))
    with TemporaryDirectory() as tmp:
        root = Path(tmp)
        local = srv.Config(data_dir=root / "local")
        remote = replace(
            local, attachment_store="s3",
            s3_endpoint=f"http://127.0.0.1:{port}", s3_bucket="daytrace-ci",
            s3_prefix="acceptance/" + secrets.token_hex(12),
            s3_access_key=os.environ["CI_S3_ACCESS_KEY"],
            s3_secret_key=os.environ["CI_S3_SECRET_KEY"])
        key = "blobs/fixture"
        data = secrets.token_bytes(1024 * 1024)
        original = srv.DayTraceServer(local)
        try:
            password = secrets.token_urlsafe(32)
            original.create_user("fixture", password)
            principal = original.authenticate(
                original.login("fixture", password, "A")["token"])
            space = original.create_space(principal, "Synthetic")["spaceId"]
            meta = original.put_object(space, key, data, None, "*")
            s3 = srv.make_object_store(remote)
            s3.ping()
            result = original.migrate_blobs(original.store, s3)
            require(result["migrated"] == 1 and result["sourceDeleted"] == 0)
            require(original.migrate_blobs(original.store, s3)["alreadyPresent"] == 1)
            require(original.get_object_bytes(space, key, meta) == data)
        finally:
            original.db.close()

        archive = root / "copy.tar.gz"
        server = srv.DayTraceServer(remote)
        try:
            require(server.get_object_bytes(space, key, meta) == data)
            server.put_object(space, "blobs/shared", data, None, "*")
            require(server.delete_object(space, "blobs/shared"))
            require(server.get_object_bytes(space, key, meta) == data)
            require(not server.check_integrity()["problems"])
            require(srv.backup_data_dir(remote.data_dir, archive, remote)["objectCount"] == 1)
            require(server.delete_object(space, key))
            require(server.store.head_blob(space, meta["etag"]) is None)
        finally:
            server.db.close()
        for target in (replace(local, data_dir=root / "restore-local"),
                       replace(remote, data_dir=root / "restore-remote")):
            srv.restore_backup(archive, target.data_dir, cfg=target)
            restored = srv.DayTraceServer(target)
            try:
                require(restored.get_object_bytes(space, key, meta) == data)
                report = restored.check_integrity()
                require(report["objectCount"] == 1 and not report["problems"])
                require(restored.delete_object(space, key))
                require(not restored.store.list_blobs())
            finally:
                restored.db.close()
        print("Server S3 verified: 1 MiB, migration + retry, shared reference, "
              "inspection, backup to both stores, readback, final deletion")


if __name__ == "__main__":
    run()
