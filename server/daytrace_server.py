#!/usr/bin/env python3
"""拾光日记 DayTrace 自建同步服务端（第六阶段子任务 C）。

定位与边界
----------
- 轻量单进程服务：仅 Python 标准库（无第三方依赖），SQLite 存元数据，
  对象本体（客户端加密后的密文）存本地磁盘。服务端不解密、不解析正文，
  只按不可变对象键存取字节。
- 对象模型与 Android 端 SyncAdapter 契约一致：putIfAbsent
  （If-None-Match: *）、条件提交（If-Match: "<etag>"，etag 为内容
  SHA-256 十六进制）、游标分页列举、附件即 blobs/ 前缀对象上传下载。
- 附件存储后端：本地磁盘已实现；S3 仅预留配置接口
  （DAYTRACE_ATTACHMENT_STORE=s3），未实现，启动时会明确报错，
  不会静默降级到本地盘。
- 本服务只提供 HTTP；生产部署必须经反向代理终止 HTTPS（见 README.md）。
  默认绑定 127.0.0.1，避免未加 TLS 时直接暴露公网。

安全要点
--------
- 无默认账号/密码：管理员只能经环境变量或 CLI 显式创建。
- 密码 PBKDF2-HMAC-SHA256 + 随机盐；设备令牌随机生成、库内只存
  SHA-256 哈希，可逐设备撤销；令牌与密码永不写入日志。
- 空间（space）隔离：令牌所属用户不是空间成员时一律 404，不泄露存在性。
- 对象键严格白名单校验，且落盘文件名是键的 SHA-256，键本身永不参与
  路径拼接，路径遍历在结构上不可能。
- 单对象大小上限、每空间配额、按 IP/令牌限流（登录更严）。
"""

from __future__ import annotations

import argparse
import base64
import getpass
import hashlib
import hmac
import json
import os
import re
import secrets
import shutil
import sqlite3
import sys
import tarfile
import threading
import time
import uuid
from collections import deque
from dataclasses import dataclass, field
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, unquote, urlsplit

SERVER_VERSION = "0.1.0"
API_VERSION = 1
MIN_CLIENT_API_VERSION = 1
SCHEMA_VERSION = 1
BACKUP_FORMAT = "daytrace-server-backup"
BACKUP_FORMAT_VERSION = 1

DEFAULT_MAX_OBJECT_BYTES = 64 * 1024 * 1024        # 与客户端单对象上限对齐
DEFAULT_SPACE_QUOTA_BYTES = 10 * 1024 * 1024 * 1024
MAX_JSON_BODY_BYTES = 64 * 1024
MAX_KEY_LENGTH = 512
MIN_PASSWORD_LENGTH = 10

_USERNAME_RE = re.compile(r"^[A-Za-z0-9_.\-]{1,64}$")
_ID_RE = re.compile(r"^[0-9a-f]{32}$")             # uuid4().hex
_KEY_SEGMENT_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._\-]*$")
_ETAG_RE = re.compile(r"^[0-9a-f]{64}$")


def _utc_now_iso() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def _sha256_hex(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


# ---------------------------------------------------------------------------
# 配置
# ---------------------------------------------------------------------------

@dataclass
class Config:
    data_dir: Path
    host: str = "127.0.0.1"
    port: int = 8787
    max_object_bytes: int = DEFAULT_MAX_OBJECT_BYTES
    space_quota_bytes: int = DEFAULT_SPACE_QUOTA_BYTES
    rate_limit_per_minute: int = 600
    login_rate_limit_per_minute: int = 20
    pbkdf2_iterations: int = 600_000
    token_ttl_days: int = 0                        # 0 = 不过期（仍可撤销）
    attachment_store: str = "local"
    trust_proxy: bool = False
    admin_username: str | None = None
    admin_password: str | None = None

    @classmethod
    def from_env(cls, overrides: dict | None = None) -> "Config":
        env = os.environ

        def _int(name: str, default: int) -> int:
            raw = env.get(name)
            if raw is None or raw == "":
                return default
            try:
                value = int(raw)
            except ValueError:
                raise SystemExit(f"环境变量 {name} 必须是整数，收到: {raw!r}")
            if value < 0:
                raise SystemExit(f"环境变量 {name} 不得为负数")
            return value

        cfg = cls(
            data_dir=Path(env.get("DAYTRACE_DATA_DIR", "./data")).expanduser(),
            host=env.get("DAYTRACE_HOST", "127.0.0.1"),
            port=_int("DAYTRACE_PORT", 8787),
            max_object_bytes=_int("DAYTRACE_MAX_OBJECT_BYTES", DEFAULT_MAX_OBJECT_BYTES),
            space_quota_bytes=_int("DAYTRACE_SPACE_QUOTA_BYTES", DEFAULT_SPACE_QUOTA_BYTES),
            rate_limit_per_minute=_int("DAYTRACE_RATE_LIMIT_PER_MINUTE", 600),
            login_rate_limit_per_minute=_int("DAYTRACE_LOGIN_RATE_LIMIT_PER_MINUTE", 20),
            pbkdf2_iterations=_int("DAYTRACE_PBKDF2_ITERATIONS", 600_000),
            token_ttl_days=_int("DAYTRACE_TOKEN_TTL_DAYS", 0),
            attachment_store=env.get("DAYTRACE_ATTACHMENT_STORE", "local").strip().lower(),
            trust_proxy=env.get("DAYTRACE_TRUST_PROXY", "").strip().lower() in ("1", "true", "yes"),
            admin_username=env.get("DAYTRACE_ADMIN_USERNAME") or None,
            admin_password=env.get("DAYTRACE_ADMIN_PASSWORD") or None,
        )
        if cfg.max_object_bytes <= 0 or cfg.space_quota_bytes <= 0:
            raise SystemExit("单对象上限与空间配额必须为正数")
        if cfg.pbkdf2_iterations < 1_000:
            raise SystemExit("DAYTRACE_PBKDF2_ITERATIONS 过低，拒绝启动")
        for key, value in (overrides or {}).items():
            if value is not None:
                setattr(cfg, key, value)
        return cfg


# ---------------------------------------------------------------------------
# 附件/对象本体存储后端
# ---------------------------------------------------------------------------

class LocalObjectStore:
    """本地磁盘对象存储。落盘路径只由 space_id 与键的 SHA-256 构成，
    键原文永不进入文件系统路径。写入走临时文件 + fsync + 原子 rename，
    读者永不见半成品。"""

    name = "local"

    def __init__(self, root: Path):
        self.root = root
        self.root.mkdir(parents=True, exist_ok=True)

    def _path(self, space_id: str, key: str) -> Path:
        return self.root / space_id / _sha256_hex(key.encode("utf-8"))

    def put(self, space_id: str, key: str, data: bytes) -> None:
        target = self._path(space_id, key)
        target.parent.mkdir(parents=True, exist_ok=True)
        tmp = target.parent / (".tmp-" + secrets.token_hex(8))
        try:
            with open(tmp, "wb") as fh:
                fh.write(data)
                fh.flush()
                os.fsync(fh.fileno())
            os.replace(tmp, target)
            self._fsync_dir(target.parent)
        finally:
            if tmp.exists():
                tmp.unlink()

    def get(self, space_id: str, key: str) -> bytes | None:
        path = self._path(space_id, key)
        try:
            return path.read_bytes()
        except FileNotFoundError:
            return None

    def delete(self, space_id: str, key: str) -> None:
        try:
            self._path(space_id, key).unlink()
        except FileNotFoundError:
            pass

    @staticmethod
    def _fsync_dir(path: Path) -> None:
        try:
            fd = os.open(path, os.O_RDONLY)
            try:
                os.fsync(fd)
            finally:
                os.close(fd)
        except OSError:
            pass  # 部分文件系统不支持目录 fsync，rename 本身仍原子


class S3ObjectStore:
    """S3 附件存储预留接口（未实现）。

    预留配置：DAYTRACE_ATTACHMENT_STORE=s3 及
    DAYTRACE_S3_ENDPOINT / DAYTRACE_S3_BUCKET / DAYTRACE_S3_ACCESS_KEY /
    DAYTRACE_S3_SECRET_KEY。当前版本选择 s3 会在启动时明确报错，
    绝不静默改用本地磁盘，避免运维误以为附件已进对象存储。
    """

    name = "s3"

    def __init__(self, *_args, **_kwargs):
        raise SystemExit(
            "DAYTRACE_ATTACHMENT_STORE=s3 尚未实现（仅预留配置接口）；"
            "请改用 local，或等待后续版本。"
        )


def make_object_store(cfg: Config):
    if cfg.attachment_store == "local":
        return LocalObjectStore(cfg.data_dir / "objects")
    if cfg.attachment_store == "s3":
        return S3ObjectStore(cfg)
    raise SystemExit(f"未知的 DAYTRACE_ATTACHMENT_STORE: {cfg.attachment_store!r}（仅 local）")


# ---------------------------------------------------------------------------
# 密码与令牌
# ---------------------------------------------------------------------------

def hash_password(password: str, iterations: int) -> str:
    salt = secrets.token_bytes(16)
    digest = hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), salt, iterations)
    return "pbkdf2-sha256${}${}${}".format(
        iterations,
        base64.b64encode(salt).decode("ascii"),
        base64.b64encode(digest).decode("ascii"),
    )


def verify_password(password: str, stored: str) -> bool:
    try:
        scheme, iter_s, salt_b64, digest_b64 = stored.split("$")
        if scheme != "pbkdf2-sha256":
            return False
        salt = base64.b64decode(salt_b64)
        expected = base64.b64decode(digest_b64)
        actual = hashlib.pbkdf2_hmac(
            "sha256", password.encode("utf-8"), salt, int(iter_s)
        )
    except (ValueError, TypeError):
        return False
    return hmac.compare_digest(actual, expected)


# ---------------------------------------------------------------------------
# 键校验（与 Android 端 validateSyncKey 语义一致，服务端更严：段首字符白名单）
# ---------------------------------------------------------------------------

def validate_object_key(key: str) -> str | None:
    """合法返回 None，非法返回错误说明。"""
    if not key or len(key) > MAX_KEY_LENGTH:
        return "对象键为空或过长"
    if key.startswith("/") or key.endswith("/") or "\\" in key:
        return "对象键不得以 / 开头/结尾或含反斜杠"
    if any(ord(c) < 0x20 or ord(c) == 0x7F for c in key):
        return "对象键不得含控制字符"
    for segment in key.split("/"):
        if segment in ("", ".", "..") or not _KEY_SEGMENT_RE.match(segment):
            return f"对象键路径段非法: {segment!r}"
    return None


def validate_prefix(prefix: str) -> str | None:
    if prefix == "":
        return None
    if len(prefix) > MAX_KEY_LENGTH or "\\" in prefix:
        return "列举前缀非法"
    body = prefix[:-1] if prefix.endswith("/") else prefix
    if body == "":
        return "列举前缀非法"
    return validate_object_key(body)


# ---------------------------------------------------------------------------
# 限流（内存滑动窗口，单进程足够；重启清零可接受）
# ---------------------------------------------------------------------------

class RateLimiter:
    def __init__(self, limit_per_minute: int):
        self.limit = limit_per_minute
        self._hits: dict[str, deque] = {}
        self._lock = threading.Lock()

    def allow(self, bucket: str) -> tuple[bool, int]:
        """返回 (是否放行, 建议重试秒数)。limit<=0 表示不限流。"""
        if self.limit <= 0:
            return True, 0
        now = time.monotonic()
        with self._lock:
            hits = self._hits.setdefault(bucket, deque())
            while hits and hits[0] <= now - 60:
                hits.popleft()
            if len(hits) >= self.limit:
                retry = max(1, int(60 - (now - hits[0])) + 1)
                return False, retry
            hits.append(now)
            return True, 0


# ---------------------------------------------------------------------------
# 数据库与迁移
# ---------------------------------------------------------------------------

_MIGRATIONS: dict[int, list[str]] = {
    1: [
        """CREATE TABLE users(
               id TEXT PRIMARY KEY,
               username TEXT NOT NULL UNIQUE,
               password_hash TEXT NOT NULL,
               is_admin INTEGER NOT NULL DEFAULT 0,
               disabled INTEGER NOT NULL DEFAULT 0,
               created_at TEXT NOT NULL)""",
        """CREATE TABLE devices(
               id TEXT PRIMARY KEY,
               user_id TEXT NOT NULL REFERENCES users(id),
               name TEXT NOT NULL,
               token_hash TEXT NOT NULL UNIQUE,
               created_at TEXT NOT NULL,
               last_seen_at TEXT,
               expires_at TEXT,
               revoked_at TEXT)""",
        """CREATE TABLE spaces(
               id TEXT PRIMARY KEY,
               owner_id TEXT NOT NULL REFERENCES users(id),
               name TEXT NOT NULL,
               created_at TEXT NOT NULL)""",
        """CREATE TABLE space_members(
               space_id TEXT NOT NULL REFERENCES spaces(id),
               user_id TEXT NOT NULL REFERENCES users(id),
               role TEXT NOT NULL DEFAULT 'owner',
               PRIMARY KEY(space_id, user_id))""",
        """CREATE TABLE objects(
               space_id TEXT NOT NULL REFERENCES spaces(id),
               key TEXT NOT NULL,
               size INTEGER NOT NULL,
               etag TEXT NOT NULL,
               seq INTEGER NOT NULL,
               modified_at TEXT NOT NULL,
               PRIMARY KEY(space_id, key))""",
        "CREATE INDEX objects_space_seq ON objects(space_id, seq)",
        "CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT NOT NULL)",
    ],
}


class Database:
    def __init__(self, path: Path):
        path.parent.mkdir(parents=True, exist_ok=True)
        self.path = path
        self.conn = sqlite3.connect(str(path), check_same_thread=False)
        self.conn.row_factory = sqlite3.Row
        self.lock = threading.RLock()
        with self.lock:
            self.conn.execute("PRAGMA journal_mode=WAL")
            self.conn.execute("PRAGMA foreign_keys=ON")
            self.conn.execute("PRAGMA synchronous=FULL")
            self._migrate()

    def _migrate(self) -> None:
        current = self.conn.execute("PRAGMA user_version").fetchone()[0]
        if current > SCHEMA_VERSION:
            raise SystemExit(
                f"数据库 schema 版本 {current} 高于本程序支持的 {SCHEMA_VERSION}，"
                "拒绝降级打开（请升级服务端）"
            )
        while current < SCHEMA_VERSION:
            nxt = current + 1
            with self.conn:  # 单事务：迁移要么全成要么全回滚
                for stmt in _MIGRATIONS[nxt]:
                    self.conn.execute(stmt)
                self.conn.execute(f"PRAGMA user_version={nxt}")
            current = nxt

    def close(self) -> None:
        with self.lock:
            self.conn.close()


# ---------------------------------------------------------------------------
# 服务核心（与 HTTP 层解耦，便于测试直接构造）
# ---------------------------------------------------------------------------

class ApiError(Exception):
    def __init__(self, status: int, code: str, message: str):
        super().__init__(message)
        self.status = status
        self.code = code
        self.message = message


@dataclass
class Principal:
    user_id: str
    username: str
    is_admin: bool
    device_id: str


class DayTraceServer:
    def __init__(self, cfg: Config):
        self.cfg = cfg
        cfg.data_dir.mkdir(parents=True, exist_ok=True)
        self.db = Database(cfg.data_dir / "daytrace.db")
        self.store = make_object_store(cfg)
        self.rate_limiter = RateLimiter(cfg.rate_limit_per_minute)
        self.login_limiter = RateLimiter(cfg.login_rate_limit_per_minute)
        self._init_admin_from_env()

    # -- 管理员初始化 ------------------------------------------------------
    def _init_admin_from_env(self) -> None:
        username, password = self.cfg.admin_username, self.cfg.admin_password
        if username is None and password is None:
            return
        if not username or not password:
            raise SystemExit(
                "DAYTRACE_ADMIN_USERNAME 与 DAYTRACE_ADMIN_PASSWORD 必须同时设置"
            )
        with self.db.lock:
            exists = self.db.conn.execute(
                "SELECT 1 FROM users WHERE is_admin=1 LIMIT 1"
            ).fetchone()
        if exists:
            # 已有管理员：忽略环境变量，绝不重置密码（避免重启被 env 劫持）。
            print("[daytrace] 已有管理员，忽略 DAYTRACE_ADMIN_* 环境变量", file=sys.stderr)
            return
        self.create_user(username, password, is_admin=True)
        print(f"[daytrace] 已按环境变量创建管理员 {username}", file=sys.stderr)

    # -- 用户 / 设备 -------------------------------------------------------
    def create_user(self, username: str, password: str, is_admin: bool = False) -> str:
        if not _USERNAME_RE.match(username or ""):
            raise ApiError(400, "invalid_username", "用户名仅允许字母数字 _ . -，长度 1-64")
        if len(password or "") < MIN_PASSWORD_LENGTH:
            raise ApiError(400, "weak_password", f"密码至少 {MIN_PASSWORD_LENGTH} 位")
        user_id = uuid.uuid4().hex
        with self.db.lock:
            try:
                with self.db.conn:
                    self.db.conn.execute(
                        "INSERT INTO users(id, username, password_hash, is_admin, created_at)"
                        " VALUES(?,?,?,?,?)",
                        (user_id, username,
                         hash_password(password, self.cfg.pbkdf2_iterations),
                         1 if is_admin else 0, _utc_now_iso()),
                    )
            except sqlite3.IntegrityError:
                raise ApiError(409, "username_taken", "用户名已存在")
        return user_id

    def login(self, username: str, password: str, device_name: str) -> dict:
        with self.db.lock:
            row = self.db.conn.execute(
                "SELECT * FROM users WHERE username=?", (username,)
            ).fetchone()
        # 用户不存在也做一次等价哈希，缩小计时侧信道。
        stored = row["password_hash"] if row else hash_password(
            "dummy-password-for-timing", self.cfg.pbkdf2_iterations)
        ok = verify_password(password or "", stored)
        if not row or not ok or row["disabled"]:
            raise ApiError(401, "invalid_credentials", "用户名或密码错误")
        token = secrets.token_urlsafe(32)
        device_id = uuid.uuid4().hex
        expires_at = None
        if self.cfg.token_ttl_days > 0:
            expires_at = datetime.fromtimestamp(
                time.time() + self.cfg.token_ttl_days * 86400, timezone.utc
            ).isoformat(timespec="seconds")
        name = (device_name or "未命名设备").strip()[:64] or "未命名设备"
        name = "".join(c for c in name if ord(c) >= 0x20)
        with self.db.lock, self.db.conn:
            self.db.conn.execute(
                "INSERT INTO devices(id, user_id, name, token_hash, created_at, expires_at)"
                " VALUES(?,?,?,?,?,?)",
                (device_id, row["id"], name, _sha256_hex(token.encode()),
                 _utc_now_iso(), expires_at),
            )
        return {
            "token": token,
            "deviceId": device_id,
            "userId": row["id"],
            "username": row["username"],
            "isAdmin": bool(row["is_admin"]),
            "expiresAt": expires_at,
        }

    def authenticate(self, token: str | None) -> Principal:
        if not token:
            raise ApiError(401, "unauthorized", "缺少设备令牌")
        token_hash = _sha256_hex(token.encode())
        with self.db.lock:
            row = self.db.conn.execute(
                "SELECT d.id AS device_id, d.expires_at, d.revoked_at,"
                " u.id AS user_id, u.username, u.is_admin, u.disabled"
                " FROM devices d JOIN users u ON u.id=d.user_id"
                " WHERE d.token_hash=?",
                (token_hash,),
            ).fetchone()
            if row and not row["revoked_at"]:
                with self.db.conn:
                    self.db.conn.execute(
                        "UPDATE devices SET last_seen_at=? WHERE id=?",
                        (_utc_now_iso(), row["device_id"]),
                    )
        if (not row or row["revoked_at"] or row["disabled"]
                or (row["expires_at"] and row["expires_at"] <= _utc_now_iso())):
            raise ApiError(401, "unauthorized", "令牌无效、已撤销或已过期")
        return Principal(row["user_id"], row["username"],
                         bool(row["is_admin"]), row["device_id"])

    def list_devices(self, principal: Principal) -> list[dict]:
        with self.db.lock:
            rows = self.db.conn.execute(
                "SELECT id, name, created_at, last_seen_at, expires_at, revoked_at"
                " FROM devices WHERE user_id=? ORDER BY created_at",
                (principal.user_id,),
            ).fetchall()
        return [{
            "deviceId": r["id"], "name": r["name"], "createdAt": r["created_at"],
            "lastSeenAt": r["last_seen_at"], "expiresAt": r["expires_at"],
            "revoked": r["revoked_at"] is not None,
            "current": r["id"] == principal.device_id,
        } for r in rows]

    def revoke_device(self, principal: Principal, device_id: str) -> None:
        with self.db.lock, self.db.conn:
            cur = self.db.conn.execute(
                "UPDATE devices SET revoked_at=? WHERE id=? AND revoked_at IS NULL"
                " AND (user_id=? OR ?=1)",
                (_utc_now_iso(), device_id, principal.user_id,
                 1 if principal.is_admin else 0),
            )
            if cur.rowcount == 0:
                # 不存在 / 已撤销 / 不是自己的设备统一 404，不泄露存在性。
                raise ApiError(404, "not_found", "设备不存在或已撤销")

    # -- 空间 --------------------------------------------------------------
    def create_space(self, principal: Principal, name: str) -> dict:
        clean = (name or "").strip()[:64]
        if not clean or any(ord(c) < 0x20 for c in clean):
            raise ApiError(400, "invalid_space_name", "空间名为空或含控制字符")
        space_id = uuid.uuid4().hex
        with self.db.lock, self.db.conn:
            self.db.conn.execute(
                "INSERT INTO spaces(id, owner_id, name, created_at) VALUES(?,?,?,?)",
                (space_id, principal.user_id, clean, _utc_now_iso()),
            )
            self.db.conn.execute(
                "INSERT INTO space_members(space_id, user_id, role) VALUES(?,?,'owner')",
                (space_id, principal.user_id),
            )
        return {"spaceId": space_id, "name": clean}

    def list_spaces(self, principal: Principal) -> list[dict]:
        with self.db.lock:
            rows = self.db.conn.execute(
                "SELECT s.id, s.name, s.created_at,"
                " COALESCE(SUM(o.size),0) AS used_bytes, COUNT(o.key) AS object_count"
                " FROM spaces s JOIN space_members m ON m.space_id=s.id"
                " LEFT JOIN objects o ON o.space_id=s.id"
                " WHERE m.user_id=? GROUP BY s.id ORDER BY s.created_at",
                (principal.user_id,),
            ).fetchall()
        return [{
            "spaceId": r["id"], "name": r["name"], "createdAt": r["created_at"],
            "usedBytes": r["used_bytes"], "objectCount": r["object_count"],
            "quotaBytes": self.cfg.space_quota_bytes,
        } for r in rows]

    def require_space_member(self, principal: Principal, space_id: str) -> None:
        if not _ID_RE.match(space_id or ""):
            raise ApiError(404, "not_found", "空间不存在")
        with self.db.lock:
            row = self.db.conn.execute(
                "SELECT 1 FROM space_members WHERE space_id=? AND user_id=?",
                (space_id, principal.user_id),
            ).fetchone()
        if not row:
            # 越权与不存在同为 404：不向其他用户泄露空间存在性。
            raise ApiError(404, "not_found", "空间不存在")

    # -- 对象 --------------------------------------------------------------
    def put_object(self, space_id: str, key: str, data: bytes,
                   if_match: str | None, if_none_match: str | None) -> dict:
        """条件提交。判定、配额、落盘、元数据在同一把锁内完成，
        并发同键 putIfAbsent 恰有一个成功。"""
        if len(data) > self.cfg.max_object_bytes:
            raise ApiError(413, "object_too_large",
                           f"单对象上限 {self.cfg.max_object_bytes} 字节")
        etag = _sha256_hex(data)
        with self.db.lock:
            row = self.db.conn.execute(
                "SELECT size, etag FROM objects WHERE space_id=? AND key=?",
                (space_id, key),
            ).fetchone()
            current_etag = row["etag"] if row else None
            if if_none_match is not None:
                if if_none_match == "*" and current_etag is not None:
                    raise ApiError(412, "precondition_failed", "对象已存在")
                if if_none_match != "*" and current_etag == if_none_match:
                    raise ApiError(412, "precondition_failed", "对象 etag 未变化")
            if if_match is not None:
                if if_match == "*" and current_etag is None:
                    raise ApiError(412, "precondition_failed", "对象不存在")
                if if_match != "*" and current_etag != if_match:
                    raise ApiError(412, "precondition_failed", "etag 不匹配，已被并发修改")
            used = self.db.conn.execute(
                "SELECT COALESCE(SUM(size),0) AS s FROM objects WHERE space_id=?",
                (space_id,),
            ).fetchone()["s"]
            delta = len(data) - (row["size"] if row else 0)
            if used + delta > self.cfg.space_quota_bytes:
                raise ApiError(507, "quota_exceeded", "空间配额已满")
            # 先落盘后写元数据：崩溃只会留下无元数据的孤儿文件（不可见、
            # 下次同键写入覆盖），不会出现元数据指向半成品。
            self.store.put(space_id, key, data)
            seq_row = self.db.conn.execute(
                "SELECT value FROM meta WHERE key='next_seq'").fetchone()
            seq = int(seq_row["value"]) + 1 if seq_row else 1
            now = _utc_now_iso()
            with self.db.conn:
                self.db.conn.execute(
                    "INSERT INTO meta(key, value) VALUES('next_seq',?)"
                    " ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                    (str(seq),),
                )
                self.db.conn.execute(
                    "INSERT INTO objects(space_id, key, size, etag, seq, modified_at)"
                    " VALUES(?,?,?,?,?,?)"
                    " ON CONFLICT(space_id, key) DO UPDATE SET"
                    " size=excluded.size, etag=excluded.etag,"
                    " seq=excluded.seq, modified_at=excluded.modified_at",
                    (space_id, key, len(data), etag, seq, now),
                )
        return {"key": key, "size": len(data), "etag": etag, "seq": seq,
                "created": current_etag is None, "modifiedAt": now}

    def get_object_meta(self, space_id: str, key: str) -> dict | None:
        with self.db.lock:
            row = self.db.conn.execute(
                "SELECT size, etag, seq, modified_at FROM objects"
                " WHERE space_id=? AND key=?",
                (space_id, key),
            ).fetchone()
        if not row:
            return None
        return {"key": key, "size": row["size"], "etag": row["etag"],
                "seq": row["seq"], "modifiedAt": row["modified_at"]}

    def get_object_bytes(self, space_id: str, key: str) -> bytes | None:
        return self.store.get(space_id, key)

    def delete_object(self, space_id: str, key: str) -> bool:
        with self.db.lock:
            with self.db.conn:
                cur = self.db.conn.execute(
                    "DELETE FROM objects WHERE space_id=? AND key=?",
                    (space_id, key),
                )
            if cur.rowcount == 0:
                return False
            self.store.delete(space_id, key)
            return True

    def list_objects(self, space_id: str, prefix: str, cursor: str | None,
                     limit: int, since_seq: int | None) -> dict:
        """两种增量列举：默认按键字典序游标（适配器契约）；
        sinceSeq 模式按全局写入序号增量拉取。"""
        limit = max(1, min(limit, 1000))
        with self.db.lock:
            if since_seq is not None:
                rows = self.db.conn.execute(
                    "SELECT key, size, etag, seq, modified_at FROM objects"
                    " WHERE space_id=? AND seq>? AND key LIKE ? ESCAPE '\\'"
                    " ORDER BY seq LIMIT ?",
                    (space_id, since_seq, _like_prefix(prefix), limit + 1),
                ).fetchall()
            else:
                rows = self.db.conn.execute(
                    "SELECT key, size, etag, seq, modified_at FROM objects"
                    " WHERE space_id=? AND key>? AND key LIKE ? ESCAPE '\\'"
                    " ORDER BY key LIMIT ?",
                    (space_id, cursor or "", _like_prefix(prefix), limit + 1),
                ).fetchall()
        page = rows[:limit]
        items = [{"key": r["key"], "size": r["size"], "etag": r["etag"],
                  "seq": r["seq"], "modifiedAt": r["modified_at"]} for r in page]
        next_cursor = None
        if len(rows) > limit and page:
            next_cursor = str(page[-1]["seq"]) if since_seq is not None else page[-1]["key"]
        return {"items": items, "nextCursor": next_cursor}

    def meta(self) -> dict:
        return {
            "server": "daytrace-server",
            "serverVersion": SERVER_VERSION,
            "apiVersion": API_VERSION,
            "minClientApiVersion": MIN_CLIENT_API_VERSION,
            "schemaVersion": SCHEMA_VERSION,
            "attachmentStore": self.store.name,
            "capabilities": {
                "conditionalWrite": True,
                "consistentList": True,
                "atomicWrite": True,
                "rangeRead": True,
                "maxObjectBytes": self.cfg.max_object_bytes,
                "spaceQuotaBytes": self.cfg.space_quota_bytes,
            },
        }


def _like_prefix(prefix: str) -> str:
    return prefix.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"


# ---------------------------------------------------------------------------
# HTTP 层
# ---------------------------------------------------------------------------

def _parse_etag_header(value: str | None) -> str | None:
    """解析 If-Match / If-None-Match：返回 '*'、etag 十六进制或 None（未提供）。
    格式非法抛 ApiError(400)。"""
    if value is None:
        return None
    v = value.strip()
    if v == "*":
        return "*"
    if v.startswith("W/"):
        v = v[2:].strip()
    if len(v) >= 2 and v[0] == '"' and v[-1] == '"':
        v = v[1:-1]
    if not _ETAG_RE.match(v):
        raise ApiError(400, "invalid_etag", "条件头 etag 格式非法")
    return v


class _Handler(BaseHTTPRequestHandler):
    server_version = f"DayTraceServer/{SERVER_VERSION}"
    protocol_version = "HTTP/1.1"
    # 访问日志只记路由模板与状态码：不记原始路径、查询串、任何请求头，
    # 令牌/密码在结构上进不了日志。
    _route_label = "-"

    @property
    def app(self) -> DayTraceServer:
        return self.server.app  # type: ignore[attr-defined]

    def log_message(self, fmt, *args):  # noqa: D102 - 覆盖默认访问日志
        sys.stderr.write(
            f"[daytrace] {self.command} {self._route_label} "
            f"{getattr(self, '_status', '-')} from {self.client_address[0]}\n"
        )

    # -- 基础收发 ----------------------------------------------------------
    def _send_json(self, status: int, payload: dict, extra_headers: dict | None = None):
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self._status = status
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        for k, v in (extra_headers or {}).items():
            self.send_header(k, v)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def _send_error(self, err: ApiError, extra_headers: dict | None = None):
        self._send_json(err.status,
                        {"error": err.code, "message": err.message},
                        extra_headers)

    def _read_body(self, limit: int) -> bytes:
        if self.headers.get("Transfer-Encoding"):
            raise ApiError(411, "length_required", "不支持分块传输，请提供 Content-Length")
        raw_len = self.headers.get("Content-Length")
        if raw_len is None:
            raise ApiError(411, "length_required", "缺少 Content-Length")
        try:
            length = int(raw_len)
        except ValueError:
            raise ApiError(400, "bad_request", "Content-Length 非法")
        if length < 0:
            raise ApiError(400, "bad_request", "Content-Length 非法")
        if length > limit:
            # 不读超大请求体，直接拒绝并关连接，防止慢速灌满。
            self.close_connection = True
            raise ApiError(413, "object_too_large", f"请求体上限 {limit} 字节")
        data = self.rfile.read(length) if length else b""
        if len(data) != length:
            raise ApiError(400, "bad_request", "请求体不完整")
        return data

    def _read_json(self) -> dict:
        data = self._read_body(MAX_JSON_BODY_BYTES)
        if not data:
            return {}
        try:
            parsed = json.loads(data.decode("utf-8"))
        except (ValueError, UnicodeDecodeError):
            raise ApiError(400, "invalid_json", "请求体不是合法 JSON")
        if not isinstance(parsed, dict):
            raise ApiError(400, "invalid_json", "请求体必须是 JSON 对象")
        return parsed

    def _client_ip(self) -> str:
        if self.app.cfg.trust_proxy:
            forwarded = self.headers.get("X-Forwarded-For", "")
            if forwarded:
                return forwarded.split(",")[0].strip()
        return self.client_address[0]

    def _bearer_token(self) -> str | None:
        auth = self.headers.get("Authorization", "")
        if auth.lower().startswith("bearer "):
            return auth[7:].strip() or None
        return None

    def _require_auth(self) -> Principal:
        return self.app.authenticate(self._bearer_token())

    def _check_rate(self, bucket: str, limiter: RateLimiter):
        allowed, retry = limiter.allow(bucket)
        if not allowed:
            raise _RateLimited(retry)

    # -- 路由 --------------------------------------------------------------
    def do_GET(self): self._dispatch()
    def do_HEAD(self): self._dispatch()
    def do_PUT(self): self._dispatch()
    def do_POST(self): self._dispatch()
    def do_DELETE(self): self._dispatch()

    def _dispatch(self):
        self._status = 500
        try:
            self._route()
        except _RateLimited as rl:
            self._send_error(ApiError(429, "rate_limited", "请求过于频繁，请稍后重试"),
                             {"Retry-After": str(rl.retry_after)})
        except ApiError as err:
            self._send_error(err)
        except (BrokenPipeError, ConnectionResetError):
            self.close_connection = True
        except Exception:  # 兜底：不把堆栈/内部细节回给客户端
            import traceback
            traceback.print_exc(file=sys.stderr)
            try:
                self._send_error(ApiError(500, "internal", "服务端内部错误"))
            except Exception:
                self.close_connection = True

    def _route(self):
        split = urlsplit(self.path)
        path = unquote(split.path)
        query = {k: v[0] for k, v in parse_qs(split.query).items()}
        method = self.command
        app = self.app

        if path == "/healthz" and method in ("GET", "HEAD"):
            self._route_label = "/healthz"
            self._send_json(200, {"status": "ok", "apiVersion": API_VERSION,
                                  "schemaVersion": SCHEMA_VERSION,
                                  "serverVersion": SERVER_VERSION})
            return
        if path == "/v1/meta" and method == "GET":
            self._route_label = "/v1/meta"
            self._send_json(200, app.meta())
            return

        # 登录单独限流（按 IP+用户名），且不走通用限流桶。
        if path == "/v1/auth/login" and method == "POST":
            self._route_label = "/v1/auth/login"
            body = self._read_json()
            username = str(body.get("username", ""))
            self._check_rate(f"login:{self._client_ip()}:{username}",
                             app.login_limiter)
            result = app.login(username, str(body.get("password", "")),
                               str(body.get("deviceName", "")))
            self._send_json(200, result)
            return

        # 其余 /v1/* 全部要求设备令牌，并按令牌哈希限流（不记令牌原文）。
        if not path.startswith("/v1/"):
            self._route_label = "(unknown)"
            raise ApiError(404, "not_found", "路径不存在")
        token = self._bearer_token()
        bucket = _sha256_hex(token.encode())[:16] if token else f"anon:{self._client_ip()}"
        self._check_rate(f"api:{bucket}", app.rate_limiter)
        principal = self._require_auth()

        if path == "/v1/auth/logout" and method == "POST":
            self._route_label = "/v1/auth/logout"
            self._read_body(MAX_JSON_BODY_BYTES)
            app.revoke_device(principal, principal.device_id)
            self._send_json(200, {"revoked": True})
            return
        if path == "/v1/whoami" and method == "GET":
            self._route_label = "/v1/whoami"
            self._send_json(200, {
                "userId": principal.user_id, "username": principal.username,
                "isAdmin": principal.is_admin, "deviceId": principal.device_id,
                "spaces": app.list_spaces(principal),
            })
            return
        if path == "/v1/devices" and method == "GET":
            self._route_label = "/v1/devices"
            self._send_json(200, {"devices": app.list_devices(principal)})
            return
        m = re.match(r"^/v1/devices/([0-9a-f]{32})$", path)
        if m and method == "DELETE":
            self._route_label = "/v1/devices/{id}"
            app.revoke_device(principal, m.group(1))
            self._send_json(200, {"revoked": True})
            return
        if path == "/v1/admin/users" and method == "POST":
            self._route_label = "/v1/admin/users"
            if not principal.is_admin:
                raise ApiError(403, "forbidden", "需要管理员权限")
            body = self._read_json()
            user_id = app.create_user(str(body.get("username", "")),
                                      str(body.get("password", "")),
                                      bool(body.get("isAdmin", False)))
            self._send_json(201, {"userId": user_id,
                                  "username": str(body.get("username", ""))})
            return
        if path == "/v1/spaces" and method == "POST":
            self._route_label = "/v1/spaces"
            body = self._read_json()
            self._send_json(201, app.create_space(principal, str(body.get("name", ""))))
            return
        if path == "/v1/spaces" and method == "GET":
            self._route_label = "/v1/spaces"
            self._send_json(200, {"spaces": app.list_spaces(principal)})
            return

        m = re.match(r"^/v1/spaces/([^/]+)/objects(?:/(.*))?$", path)
        if m:
            space_id, key = m.group(1), m.group(2)
            app.require_space_member(principal, space_id)
            if key is None:
                self._route_label = "/v1/spaces/{id}/objects"
                if method != "GET":
                    raise ApiError(405, "method_not_allowed", "列举仅支持 GET")
                self._handle_list(space_id, query)
                return
            self._route_label = "/v1/spaces/{id}/objects/{key}"
            problem = validate_object_key(key)
            if problem:
                raise ApiError(400, "invalid_key", problem)
            if method == "PUT":
                self._handle_put(space_id, key)
            elif method in ("GET", "HEAD"):
                self._handle_get(space_id, key, head_only=(method == "HEAD"))
            elif method == "DELETE":
                if app.delete_object(space_id, key):
                    self._status = 204
                    self.send_response(204)
                    self.send_header("Content-Length", "0")
                    self.send_header("Cache-Control", "no-store")
                    self.end_headers()
                else:
                    raise ApiError(404, "not_found", "对象不存在")
            else:
                raise ApiError(405, "method_not_allowed", "方法不支持")
            return

        self._route_label = "(unknown)"
        raise ApiError(404, "not_found", "路径不存在")

    # -- 对象端点 ----------------------------------------------------------
    def _handle_put(self, space_id: str, key: str):
        if_match = _parse_etag_header(self.headers.get("If-Match"))
        if_none_match = _parse_etag_header(self.headers.get("If-None-Match"))
        if if_match is not None and if_none_match is not None:
            raise ApiError(400, "bad_request", "If-Match 与 If-None-Match 不得同时提供")
        if if_match is None and if_none_match is None:
            # 强制条件提交：无条件覆盖会绕过并发保护，直接拒绝。
            raise ApiError(428, "precondition_required",
                           "PUT 必须携带 If-Match 或 If-None-Match 条件头")
        data = self._read_body(self.app.cfg.max_object_bytes)
        result = self.app.put_object(space_id, key, data, if_match, if_none_match)
        status = 201 if result["created"] else 200
        self._send_json(status, result, {"ETag": f'"{result["etag"]}"'})

    def _handle_get(self, space_id: str, key: str, head_only: bool):
        meta = self.app.get_object_meta(space_id, key)
        if meta is None:
            raise ApiError(404, "not_found", "对象不存在")
        size, etag = meta["size"], meta["etag"]
        start, end, partial = 0, size - 1, False
        range_header = self.headers.get("Range")
        if range_header and not head_only:
            start, end = self._parse_range(range_header, size)
            partial = True
        length = (end - start + 1) if size else 0
        self._status = 206 if partial else 200
        self.send_response(self._status)
        self.send_header("Content-Type", "application/octet-stream")
        self.send_header("Content-Length", str(length))
        self.send_header("ETag", f'"{etag}"')
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("X-DayTrace-Seq", str(meta["seq"]))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        if partial:
            self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
        self.end_headers()
        if head_only or size == 0:
            return
        data = self.app.get_object_bytes(space_id, key)
        if data is None or len(data) != size:
            # 元数据与本体不一致：已发响应头，只能断连接让客户端按
            # 完整性失败处理，绝不拼凑数据。
            self.close_connection = True
            raise ConnectionResetError("对象本体缺失或大小不符")
        self.wfile.write(data[start:end + 1])

    @staticmethod
    def _parse_range(header: str, size: int) -> tuple[int, int]:
        m = re.match(r"^bytes=(\d*)-(\d*)$", header.strip())
        if not m or size == 0:
            raise ApiError(416, "range_not_satisfiable", "Range 不可满足")
        start_s, end_s = m.groups()
        if start_s == "" and end_s == "":
            raise ApiError(416, "range_not_satisfiable", "Range 不可满足")
        if start_s == "":  # 后缀范围 bytes=-N
            count = int(end_s)
            if count <= 0:
                raise ApiError(416, "range_not_satisfiable", "Range 不可满足")
            return max(0, size - count), size - 1
        start = int(start_s)
        end = int(end_s) if end_s else size - 1
        if start >= size or end < start:
            raise ApiError(416, "range_not_satisfiable", "Range 不可满足")
        return start, min(end, size - 1)

    def _handle_list(self, space_id: str, query: dict):
        prefix = query.get("prefix", "")
        problem = validate_prefix(prefix)
        if problem:
            raise ApiError(400, "invalid_prefix", problem)
        cursor = query.get("cursor") or None
        if cursor is not None:
            problem = validate_object_key(cursor)
            if problem:
                raise ApiError(400, "invalid_cursor", problem)
        try:
            limit = int(query.get("limit", "200"))
        except ValueError:
            raise ApiError(400, "bad_request", "limit 必须是整数")
        if limit <= 0:
            raise ApiError(400, "bad_request", "limit 必须为正数")
        since_seq = None
        if "sinceSeq" in query:
            try:
                since_seq = int(query["sinceSeq"])
            except ValueError:
                raise ApiError(400, "bad_request", "sinceSeq 必须是整数")
            if since_seq < 0:
                raise ApiError(400, "bad_request", "sinceSeq 不得为负")
            cursor = None
        result = self.app.list_objects(space_id, prefix, cursor, limit, since_seq)
        self._send_json(200, result)


class _RateLimited(Exception):
    def __init__(self, retry_after: int):
        self.retry_after = retry_after


def make_http_server(app: DayTraceServer) -> ThreadingHTTPServer:
    httpd = ThreadingHTTPServer((app.cfg.host, app.cfg.port), _Handler)
    httpd.daemon_threads = True
    httpd.app = app  # type: ignore[attr-defined]
    return httpd


# ---------------------------------------------------------------------------
# 备份 / 恢复 / 完整性检查
# ---------------------------------------------------------------------------

def backup_data_dir(data_dir: Path, output: Path) -> dict:
    """一致性备份：SQLite 用 backup API 快照，对象文件逐个记 SHA-256。
    建议停服或低峰执行；快照与对象文件之间若有并发写，恢复后以
    check 命令核对（孤儿文件无害，缺文件会报出）。"""
    db_path = data_dir / "daytrace.db"
    if not db_path.is_file():
        raise SystemExit(f"数据目录无 daytrace.db，无法备份: {data_dir}")
    output.parent.mkdir(parents=True, exist_ok=True)
    staging = output.parent / (".daytrace-backup-" + secrets.token_hex(6))
    staging.mkdir(parents=True)
    try:
        snapshot = staging / "daytrace.db"
        src = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True)
        try:
            dst = sqlite3.connect(str(snapshot))
            try:
                src.backup(dst)
                schema = dst.execute("PRAGMA user_version").fetchone()[0]
            finally:
                dst.close()
        finally:
            src.close()
        files: dict[str, dict] = {}
        members: list[tuple[Path, str]] = [(snapshot, "daytrace.db")]
        objects_root = data_dir / "objects"
        if objects_root.is_dir():
            for path in sorted(objects_root.rglob("*")):
                if path.is_file() and not path.name.startswith(".tmp-"):
                    members.append((path, str(path.relative_to(data_dir))))
        for path, arcname in members:
            data = path.read_bytes()
            files[arcname] = {"sha256": _sha256_hex(data), "size": len(data)}
        manifest = {
            "format": BACKUP_FORMAT,
            "formatVersion": BACKUP_FORMAT_VERSION,
            "schemaVersion": schema,
            "serverVersion": SERVER_VERSION,
            "createdAt": _utc_now_iso(),
            "files": files,
        }
        manifest_path = staging / "manifest.json"
        manifest_path.write_text(json.dumps(manifest, ensure_ascii=False, indent=2),
                                 encoding="utf-8")
        with tarfile.open(output, "w:gz") as tar:
            tar.add(manifest_path, arcname="manifest.json")
            for path, arcname in members:
                tar.add(path, arcname=arcname)
        return manifest
    finally:
        shutil.rmtree(staging, ignore_errors=True)


def restore_backup(archive: Path, data_dir: Path, force: bool = False) -> dict:
    """恢复备份：先全量校验 manifest 与每个文件哈希，再落盘；
    目标已有数据时默认拒绝，--force 时先把旧数据整体挪到旁路目录保留。"""
    if not archive.is_file():
        raise SystemExit(f"备份文件不存在: {archive}")
    staging = data_dir.parent / (".daytrace-restore-" + secrets.token_hex(6))
    staging.mkdir(parents=True)
    try:
        with tarfile.open(archive, "r:gz") as tar:
            members = tar.getmembers()
            names = set()
            for member in members:
                name = member.name
                # 防 tar 路径遍历/绝对路径/链接成员。
                if (name.startswith("/") or ".." in Path(name).parts
                        or not (member.isfile() or member.isdir())):
                    raise SystemExit(f"备份含非法成员，拒绝恢复: {name!r}")
                names.add(name)
            if "manifest.json" not in names or "daytrace.db" not in names:
                raise SystemExit("备份缺少 manifest.json 或 daytrace.db，拒绝恢复")
            manifest_file = tar.extractfile("manifest.json")
            manifest = json.loads(manifest_file.read().decode("utf-8"))
            if manifest.get("format") != BACKUP_FORMAT:
                raise SystemExit("不是 DayTrace 服务端备份，拒绝恢复")
            if int(manifest.get("schemaVersion", 0)) > SCHEMA_VERSION:
                raise SystemExit("备份 schema 版本高于本程序，拒绝恢复（请升级服务端）")
            expected: dict = manifest.get("files", {})
            if set(expected) != {n for n in names if n != "manifest.json"
                                 and not n.endswith("/")}:
                # 目录成员不计；文件集合必须与 manifest 完全一致。
                actual_files = {m.name for m in members if m.isfile()
                                and m.name != "manifest.json"}
                if set(expected) != actual_files:
                    raise SystemExit("备份文件集合与 manifest 不一致，拒绝恢复")
            for arcname, info in expected.items():
                extracted = tar.extractfile(arcname)
                data = extracted.read()
                if len(data) != info["size"] or _sha256_hex(data) != info["sha256"]:
                    raise SystemExit(f"备份文件校验失败，拒绝恢复: {arcname}")
                target = staging / arcname
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(data)
        # 校验全过后才动目标目录。
        existing = data_dir / "daytrace.db"
        if existing.exists():
            if not force:
                raise SystemExit(
                    f"目标数据目录已有数据: {data_dir}（确认覆盖请加 --force，"
                    "旧数据会挪到旁路目录保留）")
            aside = data_dir.with_name(
                data_dir.name + ".pre-restore-" + datetime.now().strftime("%Y%m%d%H%M%S"))
            shutil.move(str(data_dir), str(aside))
            print(f"[daytrace] 旧数据已保留到 {aside}", file=sys.stderr)
        data_dir.mkdir(parents=True, exist_ok=True)
        for item in staging.iterdir():
            shutil.move(str(item), str(data_dir / item.name))
        (data_dir / "objects").mkdir(exist_ok=True)
        return manifest
    finally:
        shutil.rmtree(staging, ignore_errors=True)


def check_data_dir(data_dir: Path) -> list[str]:
    """完整性检查：每个元数据对象都有本体且 etag 相符。返回问题清单。"""
    problems: list[str] = []
    db = Database(data_dir / "daytrace.db")
    store = LocalObjectStore(data_dir / "objects")
    try:
        with db.lock:
            rows = db.conn.execute(
                "SELECT space_id, key, size, etag FROM objects").fetchall()
        for row in rows:
            data = store.get(row["space_id"], row["key"])
            if data is None:
                problems.append(f"缺本体: space={row['space_id']} key={row['key']}")
            elif len(data) != row["size"] or _sha256_hex(data) != row["etag"]:
                problems.append(f"本体损坏: space={row['space_id']} key={row['key']}")
    finally:
        db.close()
    return problems


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------

def _prompt_password(env_name: str) -> str:
    password = os.environ.get(env_name)
    if password:
        return password
    if sys.stdin.isatty():
        first = getpass.getpass("设置密码（至少 10 位）: ")
        second = getpass.getpass("再次输入: ")
        if first != second:
            raise SystemExit("两次密码不一致")
        return first
    raise SystemExit(f"非交互环境请用环境变量 {env_name} 提供密码")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        prog="daytrace-server",
        description="拾光日记 DayTrace 自建同步服务端（仅标准库，只存密文对象）")
    parser.add_argument("--data-dir", help="数据目录（默认环境变量 DAYTRACE_DATA_DIR 或 ./data）")
    sub = parser.add_subparsers(dest="command", required=True)

    p_serve = sub.add_parser("serve", help="启动 HTTP 服务")
    p_serve.add_argument("--host")
    p_serve.add_argument("--port", type=int)

    p_admin = sub.add_parser("create-admin", help="创建管理员（无默认密码）")
    p_admin.add_argument("--username", required=True)

    p_user = sub.add_parser("create-user", help="创建普通用户")
    p_user.add_argument("--username", required=True)
    p_user.add_argument("--admin", action="store_true", help="同时设为管理员")

    p_backup = sub.add_parser("backup", help="备份数据目录到 tar.gz")
    p_backup.add_argument("--output", required=True)

    p_restore = sub.add_parser("restore", help="从 tar.gz 恢复（先校验后落盘）")
    p_restore.add_argument("--input", required=True)
    p_restore.add_argument("--force", action="store_true",
                           help="目标已有数据时覆盖（旧数据挪到旁路目录保留）")

    sub.add_parser("check", help="完整性检查：元数据与对象本体 etag 核对")

    args = parser.parse_args(argv)
    overrides = {}
    if args.data_dir:
        overrides["data_dir"] = Path(args.data_dir).expanduser()
    if args.command == "serve":
        overrides["host"] = args.host
        overrides["port"] = args.port
    cfg = Config.from_env(overrides)

    if args.command == "backup":
        manifest = backup_data_dir(cfg.data_dir, Path(args.output).expanduser())
        print(f"备份完成: {args.output}（{len(manifest['files'])} 个文件，"
              f"schema v{manifest['schemaVersion']}）")
        return 0
    if args.command == "restore":
        manifest = restore_backup(Path(args.input).expanduser(), cfg.data_dir,
                                  force=args.force)
        print(f"恢复完成: {cfg.data_dir}（备份时间 {manifest['createdAt']}，"
              f"schema v{manifest['schemaVersion']}）")
        return 0
    if args.command == "check":
        problems = check_data_dir(cfg.data_dir)
        if problems:
            for problem in problems:
                print(problem, file=sys.stderr)
            print(f"检查发现 {len(problems)} 个问题", file=sys.stderr)
            return 1
        print("完整性检查通过：全部对象本体与元数据 etag 一致")
        return 0

    if args.command in ("create-admin", "create-user"):
        # CLI 建号不走环境变量初始化：密码由 _prompt_password 单独读取，
        # 避免只设 DAYTRACE_ADMIN_PASSWORD 时被初始化校验拦截。
        cfg.admin_username = None
        cfg.admin_password = None
    app = DayTraceServer(cfg)
    if args.command in ("create-admin", "create-user"):
        env_name = ("DAYTRACE_ADMIN_PASSWORD" if args.command == "create-admin"
                    else "DAYTRACE_NEW_USER_PASSWORD")
        password = _prompt_password(env_name)
        try:
            user_id = app.create_user(
                args.username, password,
                is_admin=(args.command == "create-admin" or args.admin))
        except ApiError as err:
            raise SystemExit(f"创建失败: {err.message}")
        print(f"已创建用户 {args.username}（id={user_id}）")
        app.db.close()
        return 0

    # serve
    httpd = make_http_server(app)
    host, port = httpd.server_address[:2]
    print(f"[daytrace] 服务端 {SERVER_VERSION} 监听 http://{host}:{port}"
          f" 数据目录={cfg.data_dir} 附件存储={app.store.name}", file=sys.stderr)
    print("[daytrace] 提醒：生产环境必须经反向代理 HTTPS 暴露，见 server/README.md",
          file=sys.stderr)
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        print("[daytrace] 收到中断，关闭服务", file=sys.stderr)
    finally:
        httpd.shutdown()
        app.db.close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
