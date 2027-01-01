#!/usr/bin/env python3
"""拾光日记 DayTrace 自建同步服务端（第七阶段：审计整改 + S3 附件后端）。

定位与边界
----------
- 轻量单进程服务：仅 Python 标准库（无第三方依赖），SQLite 存元数据，
  对象本体（客户端加密后的密文）存本地磁盘或 S3 兼容对象存储。
  服务端不解密、不解析正文，只按不可变对象键存取字节。
- 对象模型与 Android 端 SyncAdapter 契约一致：putIfAbsent
  （If-None-Match: *）、条件提交（If-Match: "<etag>"，etag 为内容
  SHA-256 十六进制）、游标分页列举、附件即 blobs/ 前缀对象上传下载。
- 本体按内容寻址存储（本地 objects/<space>/<etag>，S3
  <prefix>/<space>/<etag>）：本体不可变，先写本体并校验、再在
  SQLite 事务内复核条件/配额后提交元数据。崩溃只留孤儿本体
  （巡检/GC 清理），永不出现元数据指向半成品或被覆盖的旧内容。
  旧版按 key 哈希落盘的本体仍可读，并可经 migrate-attachments 迁移。
- 附件后端二选一且失败不回退：DAYTRACE_ATTACHMENT_STORE=local|s3。
  s3 配置不全、不可达或凭据错误时启动/请求明确报错，绝不静默改用本地盘。
- 本服务只提供 HTTP；生产部署必须经反向代理终止 HTTPS（见 README.md）。
  默认绑定 127.0.0.1。X-Forwarded-For 仅当直连对端在
  DAYTRACE_TRUSTED_PROXIES 可信代理网段内时才采信。

安全要点
--------
- 无默认账号/密码：管理员只能经环境变量/密钥文件或 CLI 显式创建；
  已有管理员后环境变量被忽略，绝不重置密码。
- 密码 PBKDF2-HMAC-SHA256 + 随机盐（迭代数有上下限，防篡改库 DoS）；
  设备令牌随机生成、库内只存 SHA-256 哈希，可逐设备撤销，默认 90 天过期；
  改密码撤销其他设备，管理员可禁用账号/重置密码并撤销全部令牌。
- 空间（space）隔离：令牌所属用户不是空间成员时一律 404，不泄露存在性；
  管理员同样无权读他人空间。
- 对象键严格白名单校验；键原文永不参与文件系统/S3 路径拼接。
- 登录限流多维（IP / 用户名 / IP+用户名 / 全局，只计失败）；
  API 按令牌+IP 限流；限流桶有上限防内存耗尽。
- 请求大小/头数量/路径/查询/JSON 深度上限、并发与传输并发上限、
  慢连接超时、磁盘余量预检、临时文件清理、配额与数量上限。
- 日志只记方法/路由模板/状态码/耗时/随机请求 ID：不记 IP、路径原文、
  查询串、用户名、令牌、密码或任何请求头。
"""

from __future__ import annotations

import argparse
import base64
import errno
import getpass
import hashlib
import hmac
import http.client
import ipaddress
import json
import os
import re
import secrets
import shutil
import signal
import socket
import sqlite3
import ssl
import sys
import tarfile
import threading
import time
import uuid
import xml.etree.ElementTree as ET
from collections import deque
from contextlib import contextmanager
from dataclasses import dataclass, field
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qsl, quote, unquote_to_bytes, urlsplit

try:
    import fcntl
except ImportError:  # 非 POSIX 平台降级为无文件锁（生产为 Linux/Docker）
    fcntl = None  # type: ignore[assignment]

SERVER_VERSION = "0.2.0"
API_VERSION = 1
MIN_CLIENT_API_VERSION = 1
SCHEMA_VERSION = 2
BACKUP_FORMAT = "daytrace-server-backup"
BACKUP_FORMAT_VERSION = 2

DEFAULT_MAX_OBJECT_BYTES = 64 * 1024 * 1024        # 与客户端单对象上限对齐
HARD_MAX_OBJECT_BYTES = 256 * 1024 * 1024
DEFAULT_SPACE_QUOTA_BYTES = 10 * 1024 * 1024 * 1024
MAX_JSON_BODY_BYTES = 64 * 1024
MAX_KEY_LENGTH = 512
MAX_KEY_SEGMENTS = 32
MAX_PATH_BYTES = 8192
MAX_QUERY_BYTES = 8192
MAX_HEADER_COUNT = 64
MAX_HEADER_BYTES = 32 * 1024
MIN_PASSWORD_LENGTH = 10
MAX_PASSWORD_LENGTH = 256
MAX_PBKDF2_ITERATIONS = 2_000_000

_USERNAME_RE = re.compile(r"^[A-Za-z0-9_.\-]{1,64}$")
_ID_RE = re.compile(r"^[0-9a-f]{32}$")             # uuid4().hex
_KEY_SEGMENT_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._\-]*$")
_ETAG_RE = re.compile(r"^[0-9a-f]{64}$")
_TOKEN_RE = re.compile(r"^[A-Za-z0-9_\-]{20,128}$")
_BUCKET_RE = re.compile(r"^[a-z0-9][a-z0-9.\-]{1,61}[a-z0-9]$")
_PREFIX_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._\-]*(/[A-Za-z0-9][A-Za-z0-9._\-]*)*$")


def _utc_now_iso() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def _sha256_hex(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _log(event: str, **fields) -> None:
    """结构化脱敏日志：只允许调用方传入非敏感字段。"""
    parts = [f"[daytrace] {event}"]
    for key in sorted(fields):
        value = fields[key]
        if value is not None:
            parts.append(f"{key}={value}")
    sys.stderr.write(" ".join(parts) + "\n")


class ApiError(Exception):
    def __init__(self, status: int, code: str, message: str):
        super().__init__(message)
        self.status = status
        self.code = code
        self.message = message


class StoreError(ApiError):
    """附件后端错误：明确上报，永不回退到另一后端。"""


# ---------------------------------------------------------------------------
# 配置
# ---------------------------------------------------------------------------

def _read_secret_file(path: str, env_name: str) -> str:
    p = Path(path).expanduser()
    try:
        raw = p.read_bytes()
    except OSError as exc:
        raise SystemExit(f"{env_name} 指向的密钥文件不可读: {exc.strerror or exc}")
    if len(raw) > 64 * 1024:
        raise SystemExit(f"{env_name} 密钥文件过大")
    try:
        return raw.decode("utf-8").rstrip("\r\n")
    except UnicodeDecodeError:
        raise SystemExit(f"{env_name} 密钥文件不是 UTF-8 文本")


def _env_secret(env, name: str) -> str | None:
    """凭据只经环境变量或密钥文件（*_FILE，如 Docker secrets）注入。"""
    direct = env.get(name) or None
    file_path = env.get(name + "_FILE") or None
    if direct and file_path:
        raise SystemExit(f"{name} 与 {name}_FILE 不得同时设置")
    if file_path:
        return _read_secret_file(file_path, name + "_FILE") or None
    return direct


@dataclass
class Config:
    data_dir: Path
    host: str = "127.0.0.1"
    port: int = 8787
    max_object_bytes: int = DEFAULT_MAX_OBJECT_BYTES
    space_quota_bytes: int = DEFAULT_SPACE_QUOTA_BYTES
    rate_limit_per_minute: int = 600
    login_rate_limit_per_minute: int = 20          # IP+用户名维度（只计失败）
    login_ip_rate_limit_per_minute: int = 60       # 单 IP 维度
    login_user_rate_limit_per_minute: int = 30     # 单用户名维度（防分布式撞库）
    login_global_rate_limit_per_minute: int = 300  # 全局维度
    pbkdf2_iterations: int = 600_000
    token_ttl_days: int = 90                       # 0 = 不过期（仍可撤销）
    attachment_store: str = "local"
    trust_proxy: bool = False                      # 兼容旧开关：仅信任回环代理
    trusted_proxies: tuple = ()                    # CIDR 元组，XFF 唯一采信依据
    admin_username: str | None = None
    admin_password: str | None = None
    # 资源与滥用上限
    max_concurrent_requests: int = 32
    max_concurrent_transfers: int = 8
    request_timeout_seconds: int = 15              # 单次收发空闲超时（慢连接）
    body_timeout_seconds: int = 180                # 请求体总时长上限
    max_spaces_per_user: int = 20
    max_devices_per_user: int = 20
    max_objects_per_space: int = 100_000
    max_users: int = 1_000
    min_free_bytes: int = 64 * 1024 * 1024         # 磁盘余量预检（本地后端）
    orphan_grace_seconds: int = 3600               # 孤儿本体 GC 宽限期
    debug_log: bool = False
    # S3 后端（凭据只经环境/密钥文件，永不落盘/入日志）
    s3_endpoint: str | None = None
    s3_bucket: str | None = None
    s3_region: str = "us-east-1"
    s3_prefix: str = "daytrace"
    s3_access_key: str | None = field(default=None, repr=False)
    s3_secret_key: str | None = field(default=None, repr=False)
    s3_session_token: str | None = field(default=None, repr=False)
    s3_addressing_style: str = "auto"              # auto|path|virtual
    s3_allow_insecure_http: bool = False           # 仅内网 MinIO 等显式开启
    s3_ca_file: str | None = None
    s3_timeout_seconds: int = 30
    s3_retries: int = 2

    def __post_init__(self):
        def bad(msg):
            raise ValueError(msg)
        if not (0 <= self.port <= 65535):
            bad("port 超出范围")
        if not (0 < self.max_object_bytes <= HARD_MAX_OBJECT_BYTES):
            bad(f"max_object_bytes 须在 1..{HARD_MAX_OBJECT_BYTES}")
        if not (0 < self.space_quota_bytes <= 1024 ** 4):
            bad("space_quota_bytes 超出合理范围")
        if self.max_object_bytes > self.space_quota_bytes:
            bad("单对象上限不得大于空间配额")
        for name in ("rate_limit_per_minute", "login_rate_limit_per_minute",
                     "login_ip_rate_limit_per_minute",
                     "login_user_rate_limit_per_minute",
                     "login_global_rate_limit_per_minute"):
            if not (0 <= getattr(self, name) <= 100_000):
                bad(f"{name} 超出范围")
        if not (1_000 <= self.pbkdf2_iterations <= MAX_PBKDF2_ITERATIONS):
            bad("pbkdf2_iterations 超出范围")
        if not (0 <= self.token_ttl_days <= 3650):
            bad("token_ttl_days 超出范围")
        if self.attachment_store not in ("local", "s3"):
            bad("attachment_store 仅支持 local|s3")
        if not (1 <= self.max_concurrent_requests <= 512):
            bad("max_concurrent_requests 超出范围")
        if not (1 <= self.max_concurrent_transfers <= self.max_concurrent_requests):
            bad("max_concurrent_transfers 超出范围")
        if not (1 <= self.request_timeout_seconds <= 600):
            bad("request_timeout_seconds 超出范围")
        if not (1 <= self.body_timeout_seconds <= 3600):
            bad("body_timeout_seconds 超出范围")
        for name in ("max_spaces_per_user", "max_devices_per_user",
                     "max_objects_per_space", "max_users"):
            if not (1 <= getattr(self, name) <= 10_000_000):
                bad(f"{name} 超出范围")
        if self.min_free_bytes < 0 or self.orphan_grace_seconds < 0:
            bad("min_free_bytes/orphan_grace_seconds 不得为负")
        # 可信代理网段解析（XFF 采信依据）；旧 trust_proxy=true 等价仅回环。
        nets = []
        for raw in self.trusted_proxies:
            try:
                nets.append(ipaddress.ip_network(str(raw).strip(), strict=False))
            except ValueError:
                bad(f"trusted_proxies 含非法网段: {raw!r}")
        if self.trust_proxy and not nets:
            nets = [ipaddress.ip_network("127.0.0.0/8"),
                    ipaddress.ip_network("::1/128")]
        self._trusted_nets = tuple(nets)
        if self.s3_addressing_style not in ("auto", "path", "virtual"):
            bad("s3_addressing_style 仅支持 auto|path|virtual")
        if not (1 <= self.s3_timeout_seconds <= 600 and 0 <= self.s3_retries <= 5):
            bad("s3_timeout_seconds/s3_retries 超出范围")
        if self.s3_prefix and not _PREFIX_RE.match(self.s3_prefix.strip("/")):
            bad("s3_prefix 非法（仅字母数字 . _ - 与 / 分段）")
        self.s3_prefix = (self.s3_prefix or "").strip("/")
        if self.attachment_store == "s3":
            if not self.s3_bucket or not _BUCKET_RE.match(self.s3_bucket):
                bad("S3 后端必须设置合法 DAYTRACE_S3_BUCKET")
            if not self.s3_access_key or not self.s3_secret_key:
                bad("S3 后端必须经环境变量或密钥文件提供访问凭据")
            if not re.match(r"^[a-z0-9\-]{1,32}$", self.s3_region or ""):
                bad("s3_region 非法")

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
            return value

        def _bool(name: str) -> bool:
            return env.get(name, "").strip().lower() in ("1", "true", "yes")

        trusted = tuple(
            part for part in env.get("DAYTRACE_TRUSTED_PROXIES", "").split(",")
            if part.strip())
        try:
            cfg = cls(
                data_dir=Path(env.get("DAYTRACE_DATA_DIR", "./data")).expanduser(),
                host=env.get("DAYTRACE_HOST", "127.0.0.1"),
                port=_int("DAYTRACE_PORT", 8787),
                max_object_bytes=_int("DAYTRACE_MAX_OBJECT_BYTES",
                                      DEFAULT_MAX_OBJECT_BYTES),
                space_quota_bytes=_int("DAYTRACE_SPACE_QUOTA_BYTES",
                                       DEFAULT_SPACE_QUOTA_BYTES),
                rate_limit_per_minute=_int("DAYTRACE_RATE_LIMIT_PER_MINUTE", 600),
                login_rate_limit_per_minute=_int(
                    "DAYTRACE_LOGIN_RATE_LIMIT_PER_MINUTE", 20),
                login_ip_rate_limit_per_minute=_int(
                    "DAYTRACE_LOGIN_IP_RATE_LIMIT_PER_MINUTE", 60),
                login_user_rate_limit_per_minute=_int(
                    "DAYTRACE_LOGIN_USER_RATE_LIMIT_PER_MINUTE", 30),
                login_global_rate_limit_per_minute=_int(
                    "DAYTRACE_LOGIN_GLOBAL_RATE_LIMIT_PER_MINUTE", 300),
                pbkdf2_iterations=_int("DAYTRACE_PBKDF2_ITERATIONS", 600_000),
                token_ttl_days=_int("DAYTRACE_TOKEN_TTL_DAYS", 90),
                attachment_store=env.get(
                    "DAYTRACE_ATTACHMENT_STORE", "local").strip().lower(),
                trust_proxy=_bool("DAYTRACE_TRUST_PROXY"),
                trusted_proxies=trusted,
                admin_username=env.get("DAYTRACE_ADMIN_USERNAME") or None,
                admin_password=_env_secret(env, "DAYTRACE_ADMIN_PASSWORD"),
                max_concurrent_requests=_int("DAYTRACE_MAX_CONCURRENT_REQUESTS", 32),
                max_concurrent_transfers=_int("DAYTRACE_MAX_CONCURRENT_TRANSFERS", 8),
                request_timeout_seconds=_int("DAYTRACE_REQUEST_TIMEOUT_SECONDS", 15),
                body_timeout_seconds=_int("DAYTRACE_BODY_TIMEOUT_SECONDS", 180),
                max_spaces_per_user=_int("DAYTRACE_MAX_SPACES_PER_USER", 20),
                max_devices_per_user=_int("DAYTRACE_MAX_DEVICES_PER_USER", 20),
                max_objects_per_space=_int("DAYTRACE_MAX_OBJECTS_PER_SPACE", 100_000),
                max_users=_int("DAYTRACE_MAX_USERS", 1_000),
                min_free_bytes=_int("DAYTRACE_MIN_FREE_BYTES", 64 * 1024 * 1024),
                orphan_grace_seconds=_int("DAYTRACE_ORPHAN_GRACE_SECONDS", 3600),
                debug_log=_bool("DAYTRACE_DEBUG_LOG"),
                s3_endpoint=env.get("DAYTRACE_S3_ENDPOINT") or None,
                s3_bucket=env.get("DAYTRACE_S3_BUCKET") or None,
                s3_region=env.get("DAYTRACE_S3_REGION", "us-east-1"),
                s3_prefix=env.get("DAYTRACE_S3_PREFIX", "daytrace"),
                s3_access_key=_env_secret(env, "DAYTRACE_S3_ACCESS_KEY"),
                s3_secret_key=_env_secret(env, "DAYTRACE_S3_SECRET_KEY"),
                s3_session_token=_env_secret(env, "DAYTRACE_S3_SESSION_TOKEN"),
                s3_addressing_style=env.get(
                    "DAYTRACE_S3_ADDRESSING_STYLE", "auto").strip().lower(),
                s3_allow_insecure_http=_bool("DAYTRACE_S3_ALLOW_INSECURE_HTTP"),
                s3_ca_file=env.get("DAYTRACE_S3_CA_FILE") or None,
                s3_timeout_seconds=_int("DAYTRACE_S3_TIMEOUT_SECONDS", 30),
                s3_retries=_int("DAYTRACE_S3_RETRIES", 2),
            )
        except ValueError as exc:
            raise SystemExit(f"配置非法: {exc}")
        if cfg.pbkdf2_iterations < 100_000:
            raise SystemExit("DAYTRACE_PBKDF2_ITERATIONS 过低（<100000），拒绝启动")
        for key, value in (overrides or {}).items():
            if value is not None:
                setattr(cfg, key, value)
        if overrides:
            cfg.__post_init__()
        return cfg

    def is_trusted_proxy(self, ip_text: str) -> bool:
        try:
            addr = ipaddress.ip_address(ip_text)
        except ValueError:
            return False
        return any(addr in net for net in self._trusted_nets)


# ---------------------------------------------------------------------------
# 本体存储后端（内容寻址：space + etag；键原文永不进入路径）
# ---------------------------------------------------------------------------

def _check_blob_ref(space_id: str, etag: str) -> None:
    if not _ID_RE.match(space_id or "") or not _ETAG_RE.match(etag or ""):
        raise StoreError(500, "store_error", "本体引用非法")


class LocalObjectStore:
    """本地磁盘本体存储。写入走同目录临时文件 + fsync + 原子 rename；
    已存在且校验通过的本体不重写。旧版 key 哈希布局只读兼容。"""

    name = "local"

    def __init__(self, root: Path, min_free_bytes: int = 0):
        self.root = root
        self.min_free_bytes = min_free_bytes
        self.root.mkdir(parents=True, exist_ok=True)
        self._chmod_dir(self.root)

    @staticmethod
    def _chmod_dir(path: Path) -> None:
        try:
            os.chmod(path, 0o700)
        except OSError:
            pass

    def _path(self, space_id: str, etag: str) -> Path:
        _check_blob_ref(space_id, etag)
        return self.root / space_id / etag

    def legacy_path(self, space_id: str, key: str) -> Path:
        if not _ID_RE.match(space_id or ""):
            raise StoreError(500, "store_error", "本体引用非法")
        return self.root / space_id / _sha256_hex(key.encode("utf-8"))

    def _check_free_space(self, incoming: int) -> None:
        if self.min_free_bytes <= 0:
            return
        try:
            free = shutil.disk_usage(self.root).free
        except OSError:
            return
        if free < self.min_free_bytes + incoming:
            raise StoreError(507, "disk_full", "服务端磁盘空间不足")

    def put_blob(self, space_id: str, etag: str, data: bytes) -> None:
        if _sha256_hex(data) != etag:
            raise StoreError(500, "store_error", "本体摘要与 etag 不符")
        target = self._path(space_id, etag)
        existing = self.get_blob(space_id, etag, len(data))
        if existing is not None:
            return  # 内容寻址：已存在且校验通过即完成
        self._check_free_space(len(data))
        target.parent.mkdir(parents=True, exist_ok=True)
        self._chmod_dir(target.parent)
        tmp = target.parent / (".tmp-" + secrets.token_hex(12))
        try:
            fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
            with os.fdopen(fd, "wb") as fh:
                fh.write(data)
                fh.flush()
                os.fsync(fh.fileno())
            os.replace(tmp, target)
            self._fsync_dir(target.parent)
        except OSError as exc:
            if exc.errno in (errno.ENOSPC, errno.EDQUOT):
                raise StoreError(507, "disk_full", "服务端磁盘空间不足")
            raise StoreError(502, "store_unavailable", "本体写入失败")
        finally:
            try:
                tmp.unlink()
            except OSError:
                pass

    def get_blob(self, space_id: str, etag: str,
                 max_bytes: int) -> bytes | None:
        path = self._path(space_id, etag)
        try:
            if path.is_symlink() or not path.is_file():
                return None
            size = path.stat().st_size
            if size > max_bytes:
                raise StoreError(502, "store_corrupt", "本体大小异常")
            data = path.read_bytes()
        except FileNotFoundError:
            return None
        except OSError:
            raise StoreError(502, "store_unavailable", "本体读取失败")
        if len(data) != size or _sha256_hex(data) != etag:
            raise StoreError(502, "store_corrupt", "本体校验失败")
        return data

    def get_legacy(self, space_id: str, key: str, etag: str,
                   max_bytes: int) -> bytes | None:
        """旧版布局（文件名=key 的 SHA-256）只读兼容，同样校验 etag。"""
        path = self.legacy_path(space_id, key)
        if path == self._path(space_id, etag):
            return None
        try:
            if path.is_symlink() or not path.is_file():
                return None
            if path.stat().st_size > max_bytes:
                raise StoreError(502, "store_corrupt", "本体大小异常")
            data = path.read_bytes()
        except FileNotFoundError:
            return None
        except OSError:
            raise StoreError(502, "store_unavailable", "本体读取失败")
        if _sha256_hex(data) != etag:
            raise StoreError(502, "store_corrupt", "本体校验失败")
        return data

    def head_blob(self, space_id: str, etag: str) -> int | None:
        path = self._path(space_id, etag)
        try:
            if path.is_symlink() or not path.is_file():
                return None
            return path.stat().st_size
        except OSError:
            return None

    def delete_blob(self, space_id: str, etag: str) -> None:
        try:
            self._path(space_id, etag).unlink()
        except FileNotFoundError:
            pass
        except OSError:
            raise StoreError(502, "store_unavailable", "本体删除失败")

    def list_blobs(self) -> list[dict]:
        """列举全部内容寻址本体（巡检/GC 用）；非法名/符号链接跳过并计数。"""
        out = []
        if not self.root.is_dir():
            return out
        for space_dir in sorted(self.root.iterdir()):
            if not _ID_RE.match(space_dir.name) or space_dir.is_symlink() \
                    or not space_dir.is_dir():
                continue
            for entry in sorted(space_dir.iterdir()):
                if not _ETAG_RE.match(entry.name) or entry.is_symlink() \
                        or not entry.is_file():
                    continue
                stat = entry.stat()
                out.append({"spaceId": space_dir.name, "etag": entry.name,
                            "size": stat.st_size, "mtime": stat.st_mtime})
        return out

    def cleanup_tmp(self, max_age_seconds: float = 0) -> int:
        """清理残留临时文件（崩溃/磁盘满遗留）。启动时单实例保证下全清。"""
        removed = 0
        cutoff = time.time() - max_age_seconds
        if not self.root.is_dir():
            return 0
        for space_dir in self.root.iterdir():
            if space_dir.is_symlink() or not space_dir.is_dir():
                continue
            for entry in space_dir.iterdir():
                if entry.name.startswith(".tmp-") and not entry.is_symlink():
                    try:
                        if entry.stat().st_mtime <= cutoff:
                            entry.unlink()
                            removed += 1
                    except OSError:
                        pass
        return removed

    def ping(self) -> None:
        if not self.root.is_dir() or not os.access(self.root, os.W_OK):
            raise StoreError(502, "store_unavailable", "本地本体目录不可写")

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
    """S3 兼容附件后端（标准库 SigV4 签名，http.client 直连不跟随重定向）。

    - 凭据只来自环境变量/密钥文件；endpoint 必须 https（回环或显式
      DAYTRACE_S3_ALLOW_INSECURE_HTTP 时才允许 http，如内网 MinIO）。
    - 对象键 <prefix>/<space>/<etag>，只存密文；上传后读回校验 SHA-256，
      读取校验大小与摘要，删除后 HEAD 确认；任何失败抛 StoreError，
      绝不回退本地盘。
    - 所需权限：该 prefix 下 PutObject/GetObject/DeleteObject/HeadObject，
      及 ListBucket（巡检/启动探活）。
    """

    name = "s3"
    _MAX_ERROR_BYTES = 64 * 1024
    _MAX_LIST_BYTES = 8 * 1024 * 1024

    def __init__(self, cfg: Config):
        self.cfg = cfg
        self.bucket = cfg.s3_bucket
        self.region = cfg.s3_region
        self.prefix = cfg.s3_prefix
        self._access_key = cfg.s3_access_key
        self._secret_key = cfg.s3_secret_key
        self._session_token = cfg.s3_session_token
        endpoint = cfg.s3_endpoint or f"https://s3.{self.region}.amazonaws.com"
        parts = urlsplit(endpoint)
        if parts.username or parts.password or parts.query or parts.fragment \
                or parts.path not in ("", "/"):
            raise SystemExit("DAYTRACE_S3_ENDPOINT 只能是 scheme://host[:port]")
        if not parts.hostname:
            raise SystemExit("DAYTRACE_S3_ENDPOINT 缺少主机名")
        host = parts.hostname
        is_loopback = host in ("localhost",) or (
            _is_ip(host) and ipaddress.ip_address(host).is_loopback)
        if parts.scheme == "http" and not (is_loopback
                                           or cfg.s3_allow_insecure_http):
            raise SystemExit(
                "DAYTRACE_S3_ENDPOINT 必须使用 https；内网明文需显式设置 "
                "DAYTRACE_S3_ALLOW_INSECURE_HTTP=true")
        if parts.scheme not in ("http", "https"):
            raise SystemExit("DAYTRACE_S3_ENDPOINT scheme 仅支持 http/https")
        self._scheme = parts.scheme
        self._endpoint_host = host
        self._endpoint_port = parts.port or (443 if parts.scheme == "https" else 80)
        style = cfg.s3_addressing_style
        if style == "auto":
            style = "virtual" if host.endswith(".amazonaws.com") else "path"
        if style == "virtual" and (_is_ip(host) or host == "localhost"):
            raise SystemExit("virtual-host 寻址不适用于 IP/localhost endpoint")
        self._style = style
        self._ssl_context = None
        if parts.scheme == "https":
            self._ssl_context = ssl.create_default_context(
                cafile=cfg.s3_ca_file or None)

    # -- 键与寻址 ----------------------------------------------------------
    def _key(self, space_id: str, etag: str) -> str:
        _check_blob_ref(space_id, etag)
        parts = [p for p in (self.prefix, space_id, etag) if p]
        return "/".join(parts)

    def _list_prefix(self) -> str:
        return (self.prefix + "/") if self.prefix else ""

    def _host_and_path(self, key: str | None) -> tuple[str, str, int]:
        """返回 (Host 头, 已编码路径, 连接端口)。"""
        if self._style == "virtual":
            host = f"{self.bucket}.{self._endpoint_host}"
            raw_path = "/" + key if key else "/"
        else:
            host = self._endpoint_host
            raw_path = "/" + self.bucket + ("/" + key if key else "")
        default_port = 443 if self._scheme == "https" else 80
        host_header = host if self._endpoint_port == default_port \
            else f"{host}:{self._endpoint_port}"
        # SigV4 规范 URI：逐段 quote，保留 / 分隔。
        encoded = "/".join(quote(seg, safe="~") for seg in raw_path.split("/"))
        return host_header, encoded, self._endpoint_port

    # -- SigV4 -------------------------------------------------------------
    def _sign(self, method: str, host_header: str, encoded_path: str,
              query: dict, body: bytes, extra_headers: dict) -> dict:
        now = datetime.now(timezone.utc)
        amz_date = now.strftime("%Y%m%dT%H%M%SZ")
        date_stamp = now.strftime("%Y%m%d")
        payload_hash = _sha256_hex(body)
        headers = {
            "host": host_header,
            "x-amz-content-sha256": payload_hash,
            "x-amz-date": amz_date,
        }
        if self._session_token:
            headers["x-amz-security-token"] = self._session_token
        headers.update({k.lower(): v for k, v in extra_headers.items()})
        signed_headers = ";".join(sorted(headers))
        canonical_headers = "".join(
            f"{k}:{headers[k].strip()}\n" for k in sorted(headers))
        canonical_query = "&".join(
            f"{quote(str(k), safe='~')}={quote(str(v), safe='~')}"
            for k, v in sorted(query.items()))
        canonical_request = "\n".join([
            method, encoded_path, canonical_query, canonical_headers,
            signed_headers, payload_hash])
        scope = f"{date_stamp}/{self.region}/s3/aws4_request"
        string_to_sign = "\n".join([
            "AWS4-HMAC-SHA256", amz_date, scope,
            _sha256_hex(canonical_request.encode("utf-8"))])

        def _hmac(key: bytes, msg: str) -> bytes:
            return hmac.new(key, msg.encode("utf-8"), hashlib.sha256).digest()

        k_date = _hmac(("AWS4" + self._secret_key).encode("utf-8"), date_stamp)
        k_region = _hmac(k_date, self.region)
        k_service = _hmac(k_region, "s3")
        k_signing = _hmac(k_service, "aws4_request")
        signature = hmac.new(k_signing, string_to_sign.encode("utf-8"),
                             hashlib.sha256).hexdigest()
        headers["Authorization"] = (
            f"AWS4-HMAC-SHA256 Credential={self._access_key}/{scope}, "
            f"SignedHeaders={signed_headers}, Signature={signature}")
        return headers

    def _request(self, method: str, key: str | None, query: dict | None = None,
                 body: bytes = b"", extra_headers: dict | None = None,
                 max_response_bytes: int = _MAX_ERROR_BYTES):
        """返回 (status, headers 小写 dict, body)。网络/5xx 有界重试；
        4xx 不重试。响应体超限即断开报错，防恶意/异常 endpoint 灌爆内存。"""
        query = query or {}
        host_header, encoded_path, port = self._host_and_path(key)
        target = encoded_path
        if query:
            target += "?" + "&".join(
                f"{quote(str(k), safe='~')}={quote(str(v), safe='~')}"
                for k, v in sorted(query.items()))
        last_error: Exception | None = None
        for attempt in range(self.cfg.s3_retries + 1):
            headers = self._sign(method, host_header, encoded_path, query,
                                 body, extra_headers or {})
            headers["Content-Length"] = str(len(body))
            headers["Accept-Encoding"] = "identity"
            conn = None
            try:
                if self._scheme == "https":
                    connect_host = host_header.rsplit(":", 1)[0] \
                        if self._style == "virtual" else self._endpoint_host
                    conn = http.client.HTTPSConnection(
                        connect_host, port, timeout=self.cfg.s3_timeout_seconds,
                        context=self._ssl_context)
                else:
                    connect_host = host_header.rsplit(":", 1)[0] \
                        if self._style == "virtual" else self._endpoint_host
                    conn = http.client.HTTPConnection(
                        connect_host, port, timeout=self.cfg.s3_timeout_seconds)
                conn.request(method, target, body=body, headers=headers)
                resp = conn.getresponse()
                data = resp.read(max_response_bytes + 1)
                if len(data) > max_response_bytes:
                    raise StoreError(502, "store_corrupt", "S3 响应体过大")
                resp_headers = {k.lower(): v for k, v in resp.getheaders()}
                if resp.status >= 500 or resp.status == 429:
                    last_error = StoreError(
                        502, "store_unavailable",
                        f"S3 服务端错误（HTTP {resp.status}）")
                else:
                    return resp.status, resp_headers, data
            except StoreError:
                raise
            except (OSError, http.client.HTTPException) as exc:
                last_error = StoreError(502, "store_unavailable",
                                        "S3 连接失败")
                if self.cfg.debug_log:
                    _log("s3_connect_error", error=type(exc).__name__)
            finally:
                if conn is not None:
                    conn.close()
            if attempt < self.cfg.s3_retries:
                time.sleep(min(0.2 * (2 ** attempt), 2.0))
        raise last_error or StoreError(502, "store_unavailable", "S3 不可用")

    @staticmethod
    def _raise_for_status(status: int, what: str) -> None:
        if status in (401, 403):
            raise StoreError(502, "store_auth_failed",
                             f"S3 {what}被拒绝（凭据或权限问题，HTTP {status}）")
        if status == 404:
            raise StoreError(502, "store_missing", f"S3 {what}不存在（HTTP 404）")
        if not (200 <= status < 300):
            raise StoreError(502, "store_unavailable",
                             f"S3 {what}失败（HTTP {status}）")

    # -- 本体接口 ----------------------------------------------------------
    def head_blob(self, space_id: str, etag: str) -> int | None:
        status, headers, _ = self._request("HEAD", self._key(space_id, etag))
        if status == 404:
            return None
        self._raise_for_status(status, "本体探查")
        meta_sha = headers.get("x-amz-meta-sha256")
        if meta_sha and meta_sha != etag:
            raise StoreError(502, "store_corrupt", "S3 本体元数据摘要不符")
        try:
            return int(headers.get("content-length", "-1"))
        except ValueError:
            raise StoreError(502, "store_corrupt", "S3 本体大小异常")

    def put_blob(self, space_id: str, etag: str, data: bytes) -> None:
        if _sha256_hex(data) != etag:
            raise StoreError(500, "store_error", "本体摘要与 etag 不符")
        existing = self.head_blob(space_id, etag)
        if existing is not None:
            if existing != len(data):
                raise StoreError(502, "store_corrupt", "S3 已有本体大小不符")
            fetched = self.get_blob(space_id, etag, len(data))
            if fetched != data:
                raise StoreError(502, "store_corrupt", "S3 已有本体校验失败")
            return  # 内容寻址且读回校验通过，不重复上传
        status, _, _ = self._request(
            "PUT", self._key(space_id, etag), body=data,
            extra_headers={"content-type": "application/octet-stream",
                           "x-amz-meta-sha256": etag})
        self._raise_for_status(status, "本体上传")
        # 上传后读回全量校验：ETag 不是内容摘要（分片/加密时），不可信。
        fetched = self.get_blob(space_id, etag, len(data))
        if fetched != data:
            raise StoreError(502, "store_corrupt", "S3 上传读回校验失败")

    def get_blob(self, space_id: str, etag: str,
                 max_bytes: int) -> bytes | None:
        status, headers, data = self._request(
            "GET", self._key(space_id, etag),
            max_response_bytes=max_bytes)
        if status == 404:
            return None
        self._raise_for_status(status, "本体读取")
        meta_sha = headers.get("x-amz-meta-sha256")
        if meta_sha and meta_sha != etag:
            raise StoreError(502, "store_corrupt", "S3 本体元数据摘要不符")
        if _sha256_hex(data) != etag:
            raise StoreError(502, "store_corrupt", "S3 本体校验失败")
        return data

    def delete_blob(self, space_id: str, etag: str) -> None:
        status, _, _ = self._request("DELETE", self._key(space_id, etag))
        if status not in (200, 202, 204, 404):
            self._raise_for_status(status, "本体删除")
        if self.head_blob(space_id, etag) is not None:
            raise StoreError(502, "store_unavailable", "S3 本体删除未生效")

    def list_blobs(self) -> list[dict]:
        out: list[dict] = []
        token = None
        prefix = self._list_prefix()
        while True:
            query = {"list-type": "2", "prefix": prefix, "max-keys": "1000"}
            if token:
                query["continuation-token"] = token
            status, _, data = self._request(
                "GET", None, query=query,
                max_response_bytes=self._MAX_LIST_BYTES)
            self._raise_for_status(status, "本体列举")
            if b"<!DOCTYPE" in data or b"<!ENTITY" in data:
                raise StoreError(502, "store_corrupt", "S3 列举响应含非法 XML")
            try:
                root = ET.fromstring(data)
            except ET.ParseError:
                raise StoreError(502, "store_corrupt", "S3 列举响应不是合法 XML")
            ns = {"s3": "http://s3.amazonaws.com/doc/2006-03-01/"}

            def _findall(tag):
                found = root.findall(f"s3:{tag}", ns)
                return found if found else root.findall(tag)

            for item in _findall("Contents"):
                key_el = item.find("s3:Key", ns)
                if key_el is None:
                    key_el = item.find("Key")
                size_el = item.find("s3:Size", ns)
                if size_el is None:
                    size_el = item.find("Size")
                if key_el is None or not key_el.text:
                    continue
                rel = key_el.text[len(prefix):] if prefix and \
                    key_el.text.startswith(prefix) else key_el.text
                parts = rel.split("/")
                if len(parts) != 2 or not _ID_RE.match(parts[0]) \
                        or not _ETAG_RE.match(parts[1]):
                    continue  # prefix 下的外来对象不碰、不报为本体
                try:
                    size = int(size_el.text) if size_el is not None else -1
                except (TypeError, ValueError):
                    size = -1
                out.append({"spaceId": parts[0], "etag": parts[1],
                            "size": size, "mtime": None})
            truncated_el = _findall("IsTruncated")
            truncated = bool(truncated_el and truncated_el[0].text == "true")
            if not truncated:
                break
            token_el = _findall("NextContinuationToken")
            if not token_el or not token_el[0].text:
                raise StoreError(502, "store_corrupt", "S3 列举分页令牌缺失")
            token = token_el[0].text
            if len(out) > 10_000_000:
                raise StoreError(502, "store_corrupt", "S3 本体数量异常")
        return out

    def ping(self) -> None:
        """启动探活：列举 prefix 下至多 1 个对象，验证 endpoint/凭据/权限。
        失败即拒绝启动，绝不回退本地盘。"""
        status, _, _ = self._request(
            "GET", None,
            query={"list-type": "2", "prefix": self._list_prefix(),
                   "max-keys": "1"},
            max_response_bytes=self._MAX_LIST_BYTES)
        self._raise_for_status(status, "启动探活")


def _is_ip(host: str) -> bool:
    try:
        ipaddress.ip_address(host)
        return True
    except ValueError:
        return False


def make_object_store(cfg: Config):
    if cfg.attachment_store == "local":
        return LocalObjectStore(cfg.data_dir / "objects", cfg.min_free_bytes)
    if cfg.attachment_store == "s3":
        try:
            return S3ObjectStore(cfg)
        except ValueError as exc:
            raise SystemExit(f"S3 配置非法: {exc}")
    raise SystemExit(f"未知的 DAYTRACE_ATTACHMENT_STORE: {cfg.attachment_store!r}")


# ---------------------------------------------------------------------------
# 密码与令牌
# ---------------------------------------------------------------------------

def hash_password(password: str, iterations: int) -> str:
    salt = secrets.token_bytes(16)
    digest = hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), salt,
                                 iterations)
    return "pbkdf2-sha256${}${}${}".format(
        iterations,
        base64.b64encode(salt).decode("ascii"),
        base64.b64encode(digest).decode("ascii"),
    )


def verify_password(password: str, stored: str) -> bool:
    """校验密码；存储串被篡改时迭代数/盐/摘要长度有硬上限，防 CPU DoS。"""
    if not isinstance(password, str) or len(password) > MAX_PASSWORD_LENGTH:
        return False
    try:
        scheme, iter_s, salt_b64, digest_b64 = stored.split("$")
        if scheme != "pbkdf2-sha256":
            return False
        iterations = int(iter_s)
        if not (1_000 <= iterations <= MAX_PBKDF2_ITERATIONS):
            return False
        salt = base64.b64decode(salt_b64, validate=True)
        expected = base64.b64decode(digest_b64, validate=True)
        if not (16 <= len(salt) <= 64) or len(expected) != 32:
            return False
        actual = hashlib.pbkdf2_hmac(
            "sha256", password.encode("utf-8"), salt, iterations)
    except (ValueError, TypeError, AttributeError):
        return False
    return hmac.compare_digest(actual, expected)


def validate_new_password(username: str, password: str) -> None:
    if not isinstance(password, str) \
            or not (MIN_PASSWORD_LENGTH <= len(password) <= MAX_PASSWORD_LENGTH):
        raise ApiError(400, "weak_password",
                       f"密码长度须为 {MIN_PASSWORD_LENGTH}-{MAX_PASSWORD_LENGTH} 位")
    if any(ord(c) < 0x20 or ord(c) == 0x7F for c in password):
        raise ApiError(400, "weak_password", "密码不得含控制字符")
    if username and password.lower() == username.lower():
        raise ApiError(400, "weak_password", "密码不得与用户名相同")


# ---------------------------------------------------------------------------
# 键校验（与 Android 端 validateSyncKey 语义一致，服务端更严）
# ---------------------------------------------------------------------------

def validate_object_key(key: str) -> str | None:
    """合法返回 None，非法返回错误说明。"""
    if not key or len(key) > MAX_KEY_LENGTH:
        return "对象键为空或过长"
    if key.startswith("/") or key.endswith("/") or "\\" in key:
        return "对象键不得以 / 开头/结尾或含反斜杠"
    if any(ord(c) < 0x20 or ord(c) == 0x7F for c in key):
        return "对象键不得含控制字符"
    segments = key.split("/")
    if len(segments) > MAX_KEY_SEGMENTS:
        return "对象键路径段过多"
    for segment in segments:
        if segment in ("", ".", "..") or len(segment) > 255 \
                or not _KEY_SEGMENT_RE.match(segment) \
                or segment.endswith("."):
            return "对象键路径段非法"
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
# 限流（内存滑动窗口；桶数量有上限并回收过期桶，防内存耗尽）
# ---------------------------------------------------------------------------

class RateLimiter:
    MAX_BUCKETS = 10_000

    def __init__(self):
        self._hits: dict[str, deque] = {}
        self._lock = threading.Lock()

    def _prune(self, bucket: str, now: float) -> deque:
        hits = self._hits.setdefault(bucket, deque())
        while hits and hits[0] <= now - 60:
            hits.popleft()
        return hits

    def _evict_if_needed(self, now: float) -> None:
        if len(self._hits) <= self.MAX_BUCKETS:
            return
        for key in [k for k, v in self._hits.items()
                    if not v or v[-1] <= now - 60]:
            del self._hits[key]
        while len(self._hits) > self.MAX_BUCKETS:
            oldest = min(self._hits, key=lambda k: self._hits[k][-1]
                         if self._hits[k] else 0)
            del self._hits[oldest]

    def check(self, bucket: str, limit: int) -> tuple[bool, int]:
        """只检查不记录。返回 (是否放行, 建议重试秒数)。limit<=0 不限流。"""
        if limit <= 0:
            return True, 0
        now = time.monotonic()
        with self._lock:
            hits = self._prune(bucket, now)
            if len(hits) >= limit:
                return False, max(1, int(60 - (now - hits[0])) + 1)
            return True, 0

    def record(self, bucket: str) -> None:
        now = time.monotonic()
        with self._lock:
            self._prune(bucket, now).append(now)
            self._evict_if_needed(now)

    def clear(self, bucket: str) -> None:
        with self._lock:
            self._hits.pop(bucket, None)

    def allow(self, bucket: str, limit: int) -> tuple[bool, int]:
        """检查并记录（API 通用限流用）。"""
        allowed, retry = self.check(bucket, limit)
        if allowed and limit > 0:
            self.record(bucket)
        return allowed, retry


# ---------------------------------------------------------------------------
# 文件锁（serve 单实例；恢复/迁移与运行中服务互斥；备份/检查可并发）
# ---------------------------------------------------------------------------

@contextmanager
def _file_lock(lock_path: Path, exclusive: bool, what: str):
    if fcntl is None:
        yield
        return
    lock_path.parent.mkdir(parents=True, exist_ok=True)
    fd = os.open(lock_path, os.O_RDWR | os.O_CREAT, 0o600)
    try:
        mode = fcntl.LOCK_EX if exclusive else fcntl.LOCK_SH
        try:
            fcntl.flock(fd, mode | fcntl.LOCK_NB)
        except OSError:
            raise SystemExit(
                f"{what}与正在运行的服务/运维操作冲突，请先停服后重试")
        yield
    finally:
        try:
            fcntl.flock(fd, fcntl.LOCK_UN)
        finally:
            os.close(fd)


def _parent_writable(data_dir: Path) -> bool:
    parent = data_dir.parent
    if not parent.is_dir() or not os.access(parent, os.W_OK | os.X_OK):
        return False
    # root 的 os.access 恒真；再按模式位判定，避免只读父目录误判可写。
    try:
        st = parent.stat()
    except OSError:
        return False
    if st.st_uid == os.geteuid():
        return bool(st.st_mode & 0o200)
    if st.st_gid == os.getegid():
        return bool(st.st_mode & 0o020)
    return bool(st.st_mode & 0o002)


def _ops_lock_path(data_dir: Path) -> Path:
    # 优先父目录：恢复原子换入 data_dir 时锁文件不被换掉，互斥不失效。
    # 但容器数据卷常挂在 /data，父目录 / 对非 root 不可写（CI 双实例
    # PermissionError: /.data.daytrace-ops.lock）；此时退到 data_dir 内，
    # 同一部署的所有进程判定一致，锁仍互斥（恢复走原地换入，见下）。
    if _parent_writable(data_dir):
        return data_dir.parent / f".{data_dir.name}.daytrace-ops.lock"
    return data_dir / ".daytrace-ops.lock"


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
    2: [
        "CREATE INDEX objects_space_etag ON objects(space_id, etag)",
        "CREATE INDEX devices_user ON devices(user_id, revoked_at)",
        "CREATE INDEX space_members_user ON space_members(user_id)",
        "CREATE INDEX spaces_owner ON spaces(owner_id)",
    ],
}


class Database:
    """单连接 + RLock 串行化元数据操作；写事务一律 BEGIN IMMEDIATE。
    本体 I/O 在锁外进行（见 DayTraceServer.put_object），避免慢后端
    阻塞全部请求。"""

    def __init__(self, path: Path):
        path.parent.mkdir(parents=True, exist_ok=True)
        self.path = path
        existed = path.is_file() and path.stat().st_size > 0
        self.conn = sqlite3.connect(str(path), timeout=5.0,
                                    check_same_thread=False,
                                    isolation_level=None)
        self.conn.row_factory = sqlite3.Row
        self.lock = threading.RLock()
        with self.lock:
            self.conn.execute("PRAGMA journal_mode=WAL")
            self.conn.execute("PRAGMA foreign_keys=ON")
            self.conn.execute("PRAGMA synchronous=FULL")
            self.conn.execute("PRAGMA busy_timeout=5000")
            self.conn.execute("PRAGMA wal_autocheckpoint=1000")
            if existed:
                result = self.conn.execute("PRAGMA quick_check").fetchone()[0]
                if result != "ok":
                    self.conn.close()
                    raise SystemExit(
                        "数据库完整性检查失败，拒绝启动（请从备份恢复）")
            self._migrate(existed)
        self._chmod_files()

    def _chmod_files(self) -> None:
        for suffix in ("", "-wal", "-shm"):
            try:
                os.chmod(str(self.path) + suffix, 0o600)
            except OSError:
                pass

    def _migrate(self, existed: bool) -> None:
        current = self.conn.execute("PRAGMA user_version").fetchone()[0]
        if current > SCHEMA_VERSION:
            raise SystemExit(
                f"数据库 schema 版本 {current} 高于本程序支持的 {SCHEMA_VERSION}，"
                "拒绝降级打开（请升级服务端）")
        if existed and 0 < current < SCHEMA_VERSION:
            # 迁移前留一份文件级备份（WAL 先 checkpoint 合并）。
            self.conn.execute("PRAGMA wal_checkpoint(TRUNCATE)")
            backup = self.path.with_name(
                f"{self.path.name}.pre-migration-v{current}-"
                f"{datetime.now().strftime('%Y%m%d%H%M%S')}")
            shutil.copyfile(self.path, backup)
            try:
                os.chmod(backup, 0o600)
            except OSError:
                pass
            _log("db_migration_backup", from_version=current)
        while current < SCHEMA_VERSION:
            nxt = current + 1
            self.conn.execute("BEGIN IMMEDIATE")
            try:
                for stmt in _MIGRATIONS[nxt]:
                    self.conn.execute(stmt)
                self.conn.execute(f"PRAGMA user_version={nxt}")
                self.conn.execute("COMMIT")
            except BaseException:
                self.conn.execute("ROLLBACK")
                raise
            current = nxt

    @contextmanager
    def write_txn(self):
        """调用方须已持有 self.lock。异常自动回滚。"""
        self.conn.execute("BEGIN IMMEDIATE")
        try:
            yield
        except BaseException:
            self.conn.execute("ROLLBACK")
            raise
        else:
            self.conn.execute("COMMIT")

    def close(self) -> None:
        with self.lock:
            try:
                self.conn.execute("PRAGMA wal_checkpoint(TRUNCATE)")
            except sqlite3.Error:
                pass
            self.conn.close()


# ---------------------------------------------------------------------------
# 服务核心（与 HTTP 层解耦，便于测试直接构造）
# ---------------------------------------------------------------------------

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
        try:
            os.chmod(cfg.data_dir, 0o700)
        except OSError:
            pass
        self.store = make_object_store(cfg)
        # S3 探活在开库前：配置/凭据/网络错误直接拒绝启动，不回退本地。
        self.store.ping()
        self.db = Database(cfg.data_dir / "daytrace.db")
        self.rate_limiter = RateLimiter()
        self.login_limiter = RateLimiter()
        self._dummy_hash: str | None = None
        self._blob_stripes = [threading.Lock() for _ in range(64)]
        self._ready_cache: tuple[float, bool] = (0.0, False)
        if isinstance(self.store, LocalObjectStore):
            removed = self.store.cleanup_tmp()
            if removed:
                _log("tmp_cleanup", removed=removed)
        self._init_admin_from_env()

    # -- 管理员初始化 ------------------------------------------------------
    def _init_admin_from_env(self) -> None:
        username, password = self.cfg.admin_username, self.cfg.admin_password
        if username is None and password is None:
            return
        if not username or not password:
            raise SystemExit(
                "DAYTRACE_ADMIN_USERNAME 与 DAYTRACE_ADMIN_PASSWORD(_FILE) "
                "必须同时设置")
        with self.db.lock:
            exists = self.db.conn.execute(
                "SELECT 1 FROM users WHERE is_admin=1 LIMIT 1").fetchone()
        if exists:
            # 已有管理员：忽略环境变量，绝不重置密码（避免重启被 env 劫持）。
            _log("admin_env_ignored")
            return
        try:
            self.create_user(username, password, is_admin=True)
        except ApiError as exc:
            raise SystemExit(f"管理员初始化失败: {exc.message}")
        _log("admin_created")

    # -- 用户 / 设备 -------------------------------------------------------
    def create_user(self, username: str, password: str,
                    is_admin: bool = False) -> str:
        if not isinstance(username, str) or not _USERNAME_RE.match(username):
            raise ApiError(400, "invalid_username",
                           "用户名仅允许字母数字 _ . -，长度 1-64")
        validate_new_password(username, password)
        password_hash = hash_password(password, self.cfg.pbkdf2_iterations)
        user_id = uuid.uuid4().hex
        with self.db.lock:
            try:
                with self.db.write_txn():
                    count = self.db.conn.execute(
                        "SELECT COUNT(*) AS c FROM users").fetchone()["c"]
                    if count >= self.cfg.max_users:
                        raise ApiError(507, "user_limit", "用户数量已达上限")
                    self.db.conn.execute(
                        "INSERT INTO users(id, username, password_hash,"
                        " is_admin, created_at) VALUES(?,?,?,?,?)",
                        (user_id, username, password_hash,
                         1 if is_admin else 0, _utc_now_iso()))
            except sqlite3.IntegrityError:
                raise ApiError(409, "username_taken", "用户名已存在")
        return user_id

    def login(self, username: str, password: str, device_name: str) -> dict:
        if not isinstance(username, str) or len(username) > 64 \
                or not isinstance(password, str) \
                or len(password) > MAX_PASSWORD_LENGTH:
            raise ApiError(401, "invalid_credentials", "用户名或密码错误")
        with self.db.lock:
            row = self.db.conn.execute(
                "SELECT * FROM users WHERE username=?", (username,)).fetchone()
        if row:
            stored = row["password_hash"]
        else:
            # 用户不存在也做一次等价校验（预计算哑哈希，耗时与真实一致）。
            if self._dummy_hash is None:
                self._dummy_hash = hash_password(
                    secrets.token_urlsafe(24), self.cfg.pbkdf2_iterations)
            stored = self._dummy_hash
        ok = verify_password(password, stored)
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
        name = "".join(c for c in name if ord(c) >= 0x20) or "未命名设备"
        with self.db.lock:
            with self.db.write_txn():
                # 事务内复核禁用状态与设备上限，防并发绕过。
                fresh = self.db.conn.execute(
                    "SELECT disabled FROM users WHERE id=?",
                    (row["id"],)).fetchone()
                if not fresh or fresh["disabled"]:
                    raise ApiError(401, "invalid_credentials", "用户名或密码错误")
                active = self.db.conn.execute(
                    "SELECT COUNT(*) AS c FROM devices WHERE user_id=?"
                    " AND revoked_at IS NULL"
                    " AND (expires_at IS NULL OR expires_at>?)",
                    (row["id"], _utc_now_iso())).fetchone()["c"]
                if active >= self.cfg.max_devices_per_user:
                    raise ApiError(507, "device_limit",
                                   "设备数量已达上限，请先撤销旧设备")
                self.db.conn.execute(
                    "INSERT INTO devices(id, user_id, name, token_hash,"
                    " created_at, expires_at) VALUES(?,?,?,?,?,?)",
                    (device_id, row["id"], name, _sha256_hex(token.encode()),
                     _utc_now_iso(), expires_at))
        return {
            "token": token,
            "deviceId": device_id,
            "userId": row["id"],
            "username": row["username"],
            "isAdmin": bool(row["is_admin"]),
            "expiresAt": expires_at,
        }

    def authenticate(self, token: str | None) -> Principal:
        if not token or not _TOKEN_RE.match(token):
            raise ApiError(401, "unauthorized", "缺少或非法的设备令牌")
        token_hash = _sha256_hex(token.encode())
        now = _utc_now_iso()
        with self.db.lock:
            row = self.db.conn.execute(
                "SELECT d.id AS device_id, d.expires_at, d.revoked_at,"
                " d.last_seen_at, u.id AS user_id, u.username, u.is_admin,"
                " u.disabled FROM devices d JOIN users u ON u.id=d.user_id"
                " WHERE d.token_hash=?",
                (token_hash,)).fetchone()
            if (not row or row["revoked_at"] or row["disabled"]
                    or (row["expires_at"] and row["expires_at"] <= now)):
                raise ApiError(401, "unauthorized", "令牌无效、已撤销或已过期")
            # last_seen 节流更新：避免每请求一次写事务造成锁竞争。
            last = row["last_seen_at"]
            if last is None or last <= datetime.fromtimestamp(
                    time.time() - 300, timezone.utc).isoformat(
                        timespec="seconds"):
                try:
                    with self.db.write_txn():
                        self.db.conn.execute(
                            "UPDATE devices SET last_seen_at=? WHERE id=?",
                            (now, row["device_id"]))
                except sqlite3.Error:
                    pass  # 活跃时间更新失败不影响认证
        return Principal(row["user_id"], row["username"],
                         bool(row["is_admin"]), row["device_id"])

    def list_devices(self, principal: Principal) -> list[dict]:
        with self.db.lock:
            rows = self.db.conn.execute(
                "SELECT id, name, created_at, last_seen_at, expires_at,"
                " revoked_at FROM devices WHERE user_id=?"
                " ORDER BY created_at",
                (principal.user_id,)).fetchall()
        return [{
            "deviceId": r["id"], "name": r["name"], "createdAt": r["created_at"],
            "lastSeenAt": r["last_seen_at"], "expiresAt": r["expires_at"],
            "revoked": r["revoked_at"] is not None,
            "current": r["id"] == principal.device_id,
        } for r in rows]

    def revoke_device(self, principal: Principal, device_id: str) -> None:
        if not _ID_RE.match(device_id or ""):
            raise ApiError(404, "not_found", "设备不存在或已撤销")
        with self.db.lock:
            with self.db.write_txn():
                cur = self.db.conn.execute(
                    "UPDATE devices SET revoked_at=? WHERE id=?"
                    " AND revoked_at IS NULL AND (user_id=? OR ?=1)",
                    (_utc_now_iso(), device_id, principal.user_id,
                     1 if principal.is_admin else 0))
                if cur.rowcount == 0:
                    raise ApiError(404, "not_found", "设备不存在或已撤销")

    def change_password(self, principal: Principal, current: str,
                        new: str) -> None:
        validate_new_password(principal.username, new)
        with self.db.lock:
            row = self.db.conn.execute(
                "SELECT password_hash FROM users WHERE id=?",
                (principal.user_id,)).fetchone()
        if not row or not verify_password(current or "", row["password_hash"]):
            raise ApiError(401, "invalid_credentials", "当前密码错误")
        new_hash = hash_password(new, self.cfg.pbkdf2_iterations)
        with self.db.lock:
            with self.db.write_txn():
                self.db.conn.execute(
                    "UPDATE users SET password_hash=? WHERE id=?",
                    (new_hash, principal.user_id))
                # 改密码撤销其他全部设备令牌，当前设备保留。
                self.db.conn.execute(
                    "UPDATE devices SET revoked_at=? WHERE user_id=?"
                    " AND id<>? AND revoked_at IS NULL",
                    (_utc_now_iso(), principal.user_id, principal.device_id))

    # -- 管理员用户管理 ----------------------------------------------------
    def list_users(self) -> list[dict]:
        with self.db.lock:
            rows = self.db.conn.execute(
                "SELECT id, username, is_admin, disabled, created_at"
                " FROM users ORDER BY created_at").fetchall()
        return [{"userId": r["id"], "username": r["username"],
                 "isAdmin": bool(r["is_admin"]),
                 "disabled": bool(r["disabled"]),
                 "createdAt": r["created_at"]} for r in rows]

    def admin_set_disabled(self, principal: Principal, username: str,
                           disabled: bool) -> None:
        with self.db.lock:
            with self.db.write_txn():
                row = self.db.conn.execute(
                    "SELECT id, is_admin FROM users WHERE username=?",
                    (username,)).fetchone()
                if not row:
                    raise ApiError(404, "not_found", "用户不存在")
                if disabled and row["id"] == principal.user_id:
                    raise ApiError(400, "bad_request", "不能禁用自己的账号")
                if disabled and row["is_admin"]:
                    others = self.db.conn.execute(
                        "SELECT COUNT(*) AS c FROM users WHERE is_admin=1"
                        " AND disabled=0 AND id<>?",
                        (row["id"],)).fetchone()["c"]
                    if others == 0:
                        raise ApiError(400, "bad_request",
                                       "不能禁用最后一个可用管理员")
                self.db.conn.execute(
                    "UPDATE users SET disabled=? WHERE id=?",
                    (1 if disabled else 0, row["id"]))
                if disabled:
                    self.db.conn.execute(
                        "UPDATE devices SET revoked_at=? WHERE user_id=?"
                        " AND revoked_at IS NULL",
                        (_utc_now_iso(), row["id"]))

    def admin_reset_password(self, username: str, new_password: str) -> None:
        validate_new_password(username, new_password)
        new_hash = hash_password(new_password, self.cfg.pbkdf2_iterations)
        with self.db.lock:
            with self.db.write_txn():
                cur = self.db.conn.execute(
                    "UPDATE users SET password_hash=? WHERE username=?",
                    (new_hash, username))
                if cur.rowcount == 0:
                    raise ApiError(404, "not_found", "用户不存在")
                self.db.conn.execute(
                    "UPDATE devices SET revoked_at=? WHERE revoked_at IS NULL"
                    " AND user_id=(SELECT id FROM users WHERE username=?)",
                    (_utc_now_iso(), username))

    # -- 空间 --------------------------------------------------------------
    def create_space(self, principal: Principal, name: str) -> dict:
        clean = (name or "").strip()[:64]
        if not clean or any(ord(c) < 0x20 for c in clean):
            raise ApiError(400, "invalid_space_name", "空间名为空或含控制字符")
        space_id = uuid.uuid4().hex
        with self.db.lock:
            with self.db.write_txn():
                count = self.db.conn.execute(
                    "SELECT COUNT(*) AS c FROM space_members WHERE user_id=?",
                    (principal.user_id,)).fetchone()["c"]
                if count >= self.cfg.max_spaces_per_user:
                    raise ApiError(507, "space_limit", "空间数量已达上限")
                self.db.conn.execute(
                    "INSERT INTO spaces(id, owner_id, name, created_at)"
                    " VALUES(?,?,?,?)",
                    (space_id, principal.user_id, clean, _utc_now_iso()))
                self.db.conn.execute(
                    "INSERT INTO space_members(space_id, user_id, role)"
                    " VALUES(?,?,'owner')",
                    (space_id, principal.user_id))
        return {"spaceId": space_id, "name": clean}

    def list_spaces(self, principal: Principal) -> list[dict]:
        with self.db.lock:
            rows = self.db.conn.execute(
                "SELECT s.id, s.name, s.created_at,"
                " COALESCE(SUM(o.size),0) AS used_bytes,"
                " COUNT(o.key) AS object_count"
                " FROM spaces s JOIN space_members m ON m.space_id=s.id"
                " LEFT JOIN objects o ON o.space_id=s.id"
                " WHERE m.user_id=? GROUP BY s.id ORDER BY s.created_at",
                (principal.user_id,)).fetchall()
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
                (space_id, principal.user_id)).fetchone()
        if not row:
            # 越权与不存在同为 404：不向其他用户泄露空间存在性（管理员亦然）。
            raise ApiError(404, "not_found", "空间不存在")

    # -- 对象 --------------------------------------------------------------
    def _blob_stripe(self, space_id: str, etag: str) -> threading.Lock:
        digest = hashlib.sha256(f"{space_id}:{etag}".encode()).digest()
        return self._blob_stripes[digest[0] % len(self._blob_stripes)]

    def _check_put_preconditions(self, space_id: str, key: str, size: int,
                                 if_match, if_none_match) -> dict:
        """调用方须持有 db.lock。返回当前行信息或抛条件/配额错误。"""
        row = self.db.conn.execute(
            "SELECT size, etag FROM objects WHERE space_id=? AND key=?",
            (space_id, key)).fetchone()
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
                raise ApiError(412, "precondition_failed",
                               "etag 不匹配，已被并发修改")
        used = self.db.conn.execute(
            "SELECT COALESCE(SUM(size),0) AS s, COUNT(*) AS c"
            " FROM objects WHERE space_id=?", (space_id,)).fetchone()
        delta = size - (row["size"] if row else 0)
        if used["s"] + delta > self.cfg.space_quota_bytes:
            raise ApiError(507, "quota_exceeded", "空间配额已满")
        if row is None and used["c"] >= self.cfg.max_objects_per_space:
            raise ApiError(507, "object_limit", "空间对象数量已达上限")
        return {"current_etag": current_etag}

    def put_object(self, space_id: str, key: str, data: bytes,
                   if_match: str | None, if_none_match: str | None) -> dict:
        """条件提交：预检 -> 写本体并校验（锁外，不阻塞其他请求）->
        事务内复核条件/配额/数量后提交元数据。并发同键 putIfAbsent
        恰有一个成功；本体先行保证元数据永不指向半成品。"""
        problem = validate_object_key(key)
        if problem:
            raise ApiError(400, "invalid_key", problem)
        if len(data) > self.cfg.max_object_bytes:
            raise ApiError(413, "object_too_large",
                           f"单对象上限 {self.cfg.max_object_bytes} 字节")
        etag = _sha256_hex(data)
        with self.db.lock:
            self._check_put_preconditions(space_id, key, len(data),
                                          if_match, if_none_match)
        # 条带锁串行化同一本体的 put 提交与 delete/GC，防引用竞态。
        with self._blob_stripe(space_id, etag):
            self.store.put_blob(space_id, etag, data)
            with self.db.lock:
                with self.db.write_txn():
                    info = self._check_put_preconditions(
                        space_id, key, len(data), if_match, if_none_match)
                    seq_row = self.db.conn.execute(
                        "SELECT value FROM meta WHERE key='next_seq'"
                    ).fetchone()
                    seq = int(seq_row["value"]) + 1 if seq_row else 1
                    now = _utc_now_iso()
                    self.db.conn.execute(
                        "INSERT INTO meta(key, value) VALUES('next_seq',?)"
                        " ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                        (str(seq),))
                    self.db.conn.execute(
                        "INSERT INTO objects(space_id, key, size, etag, seq,"
                        " modified_at) VALUES(?,?,?,?,?,?)"
                        " ON CONFLICT(space_id, key) DO UPDATE SET"
                        " size=excluded.size, etag=excluded.etag,"
                        " seq=excluded.seq, modified_at=excluded.modified_at",
                        (space_id, key, len(data), etag, seq, now))
        return {"key": key, "size": len(data), "etag": etag, "seq": seq,
                "created": info["current_etag"] is None, "modifiedAt": now}

    def get_object_meta(self, space_id: str, key: str) -> dict | None:
        with self.db.lock:
            row = self.db.conn.execute(
                "SELECT size, etag, seq, modified_at FROM objects"
                " WHERE space_id=? AND key=?",
                (space_id, key)).fetchone()
        if not row:
            return None
        return {"key": key, "size": row["size"], "etag": row["etag"],
                "seq": row["seq"], "modifiedAt": row["modified_at"]}

    def get_object_bytes(self, space_id: str, key: str,
                         meta: dict) -> bytes:
        """读取并校验本体；缺失/损坏明确报错，绝不拼凑或回退其他后端。
        本地旧布局本体校验通过后顺手迁移到内容寻址布局。"""
        data = self.store.get_blob(space_id, meta["etag"], meta["size"])
        if data is None and isinstance(self.store, LocalObjectStore):
            data = self.store.get_legacy(space_id, key, meta["etag"],
                                         meta["size"])
            if data is not None:
                try:
                    self.store.put_blob(space_id, meta["etag"], data)
                except StoreError:
                    pass  # 迁移失败不影响本次已校验的读取
        if data is None:
            raise StoreError(502, "store_missing",
                             "对象本体缺失（元数据与本体不一致）")
        if len(data) != meta["size"] or _sha256_hex(data) != meta["etag"]:
            raise StoreError(502, "store_corrupt", "对象本体校验失败")
        return data

    def head_object(self, space_id: str, key: str, meta: dict) -> None:
        size = self.store.head_blob(space_id, meta["etag"])
        if size is None and isinstance(self.store, LocalObjectStore):
            # 旧布局：全量读校验一次并迁移，之后走快路径。
            self.get_object_bytes(space_id, key, meta)
            return
        if size is None:
            raise StoreError(502, "store_missing",
                             "对象本体缺失（元数据与本体不一致）")
        if size != meta["size"]:
            raise StoreError(502, "store_corrupt", "对象本体大小不符")

    def delete_object(self, space_id: str, key: str) -> bool:
        """先删元数据（事务），再删无引用本体。本体删除失败只留孤儿
        由巡检/GC 回收，不让客户端重试撞 404 误判。"""
        with self.db.lock:
            with self.db.write_txn():
                row = self.db.conn.execute(
                    "SELECT etag FROM objects WHERE space_id=? AND key=?",
                    (space_id, key)).fetchone()
                if not row:
                    return False
                etag = row["etag"]
                self.db.conn.execute(
                    "DELETE FROM objects WHERE space_id=? AND key=?",
                    (space_id, key))
        with self._blob_stripe(space_id, etag):
            with self.db.lock:
                refs = self.db.conn.execute(
                    "SELECT COUNT(*) AS c FROM objects"
                    " WHERE space_id=? AND etag=?",
                    (space_id, etag)).fetchone()["c"]
            if refs == 0:
                try:
                    self.store.delete_blob(space_id, etag)
                except StoreError:
                    _log("blob_delete_deferred", store=self.store.name)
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
                    (space_id, since_seq, _like_prefix(prefix),
                     limit + 1)).fetchall()
            else:
                rows = self.db.conn.execute(
                    "SELECT key, size, etag, seq, modified_at FROM objects"
                    " WHERE space_id=? AND key>? AND key LIKE ? ESCAPE '\\'"
                    " ORDER BY key LIMIT ?",
                    (space_id, cursor or "", _like_prefix(prefix),
                     limit + 1)).fetchall()
        page = rows[:limit]
        items = [{"key": r["key"], "size": r["size"], "etag": r["etag"],
                  "seq": r["seq"], "modifiedAt": r["modified_at"]}
                 for r in page]
        next_cursor = None
        if len(rows) > limit and page:
            next_cursor = str(page[-1]["seq"]) if since_seq is not None \
                else page[-1]["key"]
        return {"items": items, "nextCursor": next_cursor}

    # -- 完整性巡检 / GC / 迁移 --------------------------------------------
    def _all_object_rows(self):
        with self.db.lock:
            return self.db.conn.execute(
                "SELECT space_id, key, size, etag FROM objects"
                " ORDER BY space_id, key").fetchall()

    def check_integrity(self) -> dict:
        """逐对象读本体校验；另列孤儿本体（无元数据引用）。"""
        problems: list[str] = []
        referenced: set[tuple[str, str]] = set()
        rows = self._all_object_rows()
        for row in rows:
            referenced.add((row["space_id"], row["etag"]))
            try:
                self.get_object_bytes(
                    row["space_id"], row["key"],
                    {"size": row["size"], "etag": row["etag"]})
            except StoreError as exc:
                problems.append(
                    f"{exc.code}: space={row['space_id']} key={row['key']}")
        orphans = []
        try:
            for blob in self.store.list_blobs():
                if (blob["spaceId"], blob["etag"]) not in referenced:
                    orphans.append(blob)
        except StoreError as exc:
            problems.append(f"orphan_scan_failed: {exc.code}")
        return {"problems": problems, "orphans": orphans,
                "objectCount": len(rows)}

    def gc_orphans(self, grace_seconds: int | None = None) -> dict:
        """删除超过宽限期且仍无引用的孤儿本体（宽限防删在途 put 本体；
        S3 无可靠 mtime 时以巡检时刻为准，调用方显式传 0 才立即删）。"""
        grace = self.cfg.orphan_grace_seconds if grace_seconds is None \
            else grace_seconds
        report = self.check_integrity()
        deleted, skipped = 0, 0
        now = time.time()
        for blob in report["orphans"]:
            mtime = blob.get("mtime")
            if mtime is not None and now - mtime < grace:
                skipped += 1
                continue
            if mtime is None and grace > 0:
                skipped += 1
                continue
            with self._blob_stripe(blob["spaceId"], blob["etag"]):
                with self.db.lock:
                    refs = self.db.conn.execute(
                        "SELECT COUNT(*) AS c FROM objects"
                        " WHERE space_id=? AND etag=?",
                        (blob["spaceId"], blob["etag"])).fetchone()["c"]
                if refs:
                    skipped += 1
                    continue
                self.store.delete_blob(blob["spaceId"], blob["etag"])
                deleted += 1
        return {"deleted": deleted, "skipped": skipped,
                "problems": report["problems"]}

    def migrate_blobs(self, source_store, dest_store,
                      dry_run: bool = False,
                      delete_source: bool = False) -> dict:
        """在本地与 S3 之间迁移全部被引用本体：逐个读源校验、写目标、
        读回校验（put_blob 内含）；任一失败中止且不删源。幂等可重跑。"""
        rows = self._all_object_rows()
        unique: dict[tuple[str, str], dict] = {}
        for row in rows:
            unique.setdefault((row["space_id"], row["etag"]), row)
        migrated = already = 0
        for (space_id, etag), row in sorted(unique.items()):
            if dest_store.head_blob(space_id, etag) == row["size"]:
                # 目标已有：仍读回校验摘要，防同名损坏本体蒙混。
                data = dest_store.get_blob(space_id, etag, row["size"])
                if data is not None and len(data) == row["size"]:
                    already += 1
                    continue
            data = None
            if isinstance(source_store, LocalObjectStore):
                data = source_store.get_blob(space_id, etag, row["size"])
                if data is None:
                    # 同 etag 可能挂在多个 key 下，任一旧布局文件即可。
                    for other in rows:
                        if other["space_id"] == space_id \
                                and other["etag"] == etag:
                            data = source_store.get_legacy(
                                space_id, other["key"], etag, row["size"])
                            if data is not None:
                                break
            else:
                data = source_store.get_blob(space_id, etag, row["size"])
            if data is None or len(data) != row["size"] \
                    or _sha256_hex(data) != etag:
                raise StoreError(
                    502, "store_missing",
                    f"迁移源本体缺失/损坏: space={space_id} etag={etag}")
            if not dry_run:
                dest_store.put_blob(space_id, etag, data)
            migrated += 1
        deleted = 0
        if delete_source and not dry_run:
            for space_id, etag in sorted(unique):
                source_store.delete_blob(space_id, etag)
                deleted += 1
        return {"objects": len(rows), "blobs": len(unique),
                "migrated": migrated, "alreadyPresent": already,
                "sourceDeleted": deleted, "dryRun": dry_run}

    def ready(self) -> bool:
        """就绪探活（DB + 本体后端），5 秒缓存防探活放大。"""
        now = time.monotonic()
        cached_at, cached = self._ready_cache
        if now - cached_at < 5:
            return cached
        ok = True
        try:
            with self.db.lock:
                self.db.conn.execute("SELECT 1").fetchone()
            self.store.ping()
        except Exception:
            ok = False
        self._ready_cache = (now, ok)
        return ok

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
                "tokenTtlDays": self.cfg.token_ttl_days,
            },
        }


def _like_prefix(prefix: str) -> str:
    return prefix.replace("\\", "\\\\").replace("%", "\\%") \
        .replace("_", "\\_") + "%"


# ---------------------------------------------------------------------------
# HTTP 层
# ---------------------------------------------------------------------------

def _parse_etag_header(value: str | None) -> str | None:
    """解析 If-Match / If-None-Match：返回 '*'、etag 十六进制或 None。
    格式非法抛 ApiError(400)。多值列表不支持（契约只需单值）。"""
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


class _RateLimited(Exception):
    def __init__(self, retry_after: int):
        self.retry_after = retry_after


def _strict_json_object(data: bytes) -> dict:
    """严格 JSON：拒重复键、过深嵌套、非对象顶层。"""
    if not data:
        return {}

    def _no_dupes(pairs):
        obj = {}
        for key, value in pairs:
            if key in obj:
                raise ValueError("duplicate key")
            obj[key] = value
        return obj

    try:
        text = data.decode("utf-8")
        if text.count("{") + text.count("[") > 64:
            raise ValueError("too deep")
        parsed = json.loads(text, object_pairs_hook=_no_dupes)
    except (ValueError, UnicodeDecodeError, RecursionError):
        raise ApiError(400, "invalid_json", "请求体不是合法 JSON 对象")
    if not isinstance(parsed, dict) or len(parsed) > 32:
        raise ApiError(400, "invalid_json", "请求体必须是 JSON 对象")
    return parsed


def _field_str(body: dict, name: str, default: str = "",
               max_len: int = 1024) -> str:
    value = body.get(name, default)
    if not isinstance(value, str) or len(value) > max_len:
        raise ApiError(400, "bad_request", f"字段 {name} 必须是字符串")
    return value


def _field_bool(body: dict, name: str, default: bool = False) -> bool:
    value = body.get(name, default)
    if not isinstance(value, bool):
        raise ApiError(400, "bad_request", f"字段 {name} 必须是布尔值")
    return value


class _Handler(BaseHTTPRequestHandler):
    # 不泄露版本：覆盖默认 Server 头生成。
    server_version = "daytrace"
    sys_version = ""
    protocol_version = "HTTP/1.1"
    timeout = 15  # 单次收发空闲超时，make_http_server 按配置覆盖到实例

    _route_label = "-"
    _status = 500
    _body_consumed = True
    _request_id = "-"
    _started = 0.0

    @property
    def app(self) -> DayTraceServer:
        return self.server.app  # type: ignore[attr-defined]

    # -- 脱敏日志：不记 IP/路径原文/查询/头/用户名/令牌 ---------------------
    def log_message(self, fmt, *args):  # noqa: D102
        pass  # 统一在 _dispatch 末尾记一条结构化日志

    def log_error(self, fmt, *args):  # noqa: D102
        _log("http_parse_error", request_id=self._request_id)

    def send_error(self, code, message=None, explain=None):
        """解析层错误也走 JSON 且关连接，不回 HTML/版本信息。"""
        self.close_connection = True
        self._status = code
        try:
            self._send_json(code, {"error": "bad_request",
                                   "message": "请求格式非法"})
        except Exception:
            pass

    def handle_expect_100(self):
        self.close_connection = True
        self._status = 417
        try:
            self._send_json(417, {"error": "expectation_failed",
                                  "message": "不支持 Expect: 100-continue"})
        except Exception:
            pass
        return False

    def version_string(self):
        return "daytrace"

    # -- 基础收发 ----------------------------------------------------------
    def _send_headers(self, status: int, content_type: str, length: int,
                      extra: dict | None = None):
        self._status = status
        self.send_response_only(status)
        self.send_header("Server", "daytrace")
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(length))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("X-Request-Id", self._request_id)
        for key, value in (extra or {}).items():
            self.send_header(key, value)
        self.end_headers()

    def _send_json(self, status: int, payload: dict,
                   extra_headers: dict | None = None):
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        extra = {"Content-Security-Policy": "default-src 'none'"}
        extra.update(extra_headers or {})
        self._send_headers(status, "application/json; charset=utf-8",
                           len(body), extra)
        if self.command != "HEAD":
            self.wfile.write(body)

    def _send_error(self, err: ApiError, extra_headers: dict | None = None):
        self._send_json(err.status,
                        {"error": err.code, "message": err.message},
                        extra_headers)

    def _read_body(self, limit: int) -> bytes:
        self._body_consumed = False
        if self.headers.get("Transfer-Encoding"):
            self.close_connection = True
            raise ApiError(411, "length_required",
                           "不支持分块传输，请提供 Content-Length")
        lengths = self.headers.get_all("Content-Length") or []
        if len(lengths) != 1:
            self.close_connection = True
            raise ApiError(411, "length_required",
                           "必须提供且仅提供一个 Content-Length")
        raw_len = lengths[0].strip()
        if not re.fullmatch(r"(0|[1-9][0-9]{0,11})", raw_len):
            self.close_connection = True
            raise ApiError(400, "bad_request", "Content-Length 非法")
        length = int(raw_len)
        if length > limit:
            # 不读超大请求体，直接拒绝并关连接，防止慢速灌满/请求走私。
            self.close_connection = True
            raise ApiError(413, "object_too_large", f"请求体上限 {limit} 字节")
        deadline = time.monotonic() + self.app.cfg.body_timeout_seconds
        chunks: list[bytes] = []
        remaining = length
        while remaining > 0:
            if time.monotonic() > deadline:
                self.close_connection = True
                raise ApiError(408, "request_timeout", "请求体接收超时")
            chunk = self.rfile.read(min(remaining, 64 * 1024))
            if not chunk:
                self.close_connection = True
                raise ApiError(400, "bad_request", "请求体不完整")
            chunks.append(chunk)
            remaining -= len(chunk)
        self._body_consumed = True
        return b"".join(chunks)

    def _read_json(self) -> dict:
        return _strict_json_object(self._read_body(MAX_JSON_BODY_BYTES))

    def _client_ip(self) -> str:
        """XFF 仅当直连对端是可信代理时采信：从链右端跳过可信代理，
        第一个不可信地址为真实客户端；伪造/畸形 XFF 一律忽略。"""
        peer = self.client_address[0]
        cfg = self.app.cfg
        if not cfg._trusted_nets or not cfg.is_trusted_proxy(peer):
            return peer
        forwarded = self.headers.get("X-Forwarded-For", "")
        if not forwarded or len(forwarded) > 512:
            return peer
        entries = [part.strip() for part in forwarded.split(",")]
        if not entries or len(entries) > 10 \
                or any(not _is_ip(entry) for entry in entries):
            return peer
        for entry in reversed(entries):
            if not cfg.is_trusted_proxy(entry):
                return entry
        return entries[0]

    def _bearer_token(self) -> str | None:
        values = self.headers.get_all("Authorization") or []
        if len(values) > 1:
            raise ApiError(400, "bad_request", "Authorization 头重复")
        if not values:
            return None
        auth = values[0].strip()
        if auth.lower().startswith("bearer "):
            return auth[7:].strip() or None
        return None

    def _require_auth(self) -> Principal:
        return self.app.authenticate(self._bearer_token())

    def _check_rate(self, bucket: str, limiter: RateLimiter, limit: int,
                    record: bool = True):
        if record:
            allowed, retry = limiter.allow(bucket, limit)
        else:
            allowed, retry = limiter.check(bucket, limit)
        if not allowed:
            raise _RateLimited(retry)

    # -- 路由 --------------------------------------------------------------
    def do_GET(self): self._dispatch()
    def do_HEAD(self): self._dispatch()
    def do_PUT(self): self._dispatch()
    def do_POST(self): self._dispatch()
    def do_DELETE(self): self._dispatch()
    def do_OPTIONS(self): self._dispatch()
    def do_PATCH(self): self._dispatch()

    def _validate_request_shape(self):
        if self.request_version not in ("HTTP/1.0", "HTTP/1.1"):
            raise ApiError(400, "bad_request", "HTTP 版本不支持")
        if len(self.headers) > MAX_HEADER_COUNT:
            self.close_connection = True
            raise ApiError(431, "headers_too_large", "请求头过多")
        total = sum(len(k) + len(v) for k, v in self.headers.items())
        if total > MAX_HEADER_BYTES:
            self.close_connection = True
            raise ApiError(431, "headers_too_large", "请求头过大")
        for name in ("Host", "If-Match", "If-None-Match", "Range",
                     "X-Forwarded-For", "Content-Type"):
            if len(self.headers.get_all(name) or []) > 1:
                self.close_connection = True
                raise ApiError(400, "bad_request", f"{name} 头重复")
        if self.request_version == "HTTP/1.1" \
                and not self.headers.get("Host"):
            raise ApiError(400, "bad_request", "缺少 Host 头")
        raw = self.path
        if len(raw.encode("utf-8", "ignore")) > MAX_PATH_BYTES + MAX_QUERY_BYTES \
                or "#" in raw or raw.startswith(("http://", "https://")) \
                or raw == "*":
            self.close_connection = True
            raise ApiError(400, "bad_request", "请求目标非法")

    def _dispatch(self):
        self._status = 500
        self._route_label = "-"
        self._body_consumed = True
        self._request_id = secrets.token_hex(6)
        self._started = time.monotonic()
        try:
            self._validate_request_shape()
            self._route()
            if not self._body_consumed:
                # 未读完请求体就响应：关连接防 keep-alive 串话/走私。
                self.close_connection = True
        except _RateLimited as rl:
            self.close_connection = True
            self._safe_send_error(
                ApiError(429, "rate_limited", "请求过于频繁，请稍后重试"),
                {"Retry-After": str(rl.retry_after)})
        except ApiError as err:
            if not self._body_consumed:
                self.close_connection = True
            self._safe_send_error(err)
        except sqlite3.OperationalError as exc:
            self.close_connection = True
            if "full" in str(exc).lower():
                self._safe_send_error(
                    ApiError(507, "disk_full", "服务端磁盘空间不足"))
            else:
                self._safe_send_error(
                    ApiError(503, "busy", "服务端繁忙，请稍后重试"),
                    {"Retry-After": "1"})
        except (BrokenPipeError, ConnectionResetError, TimeoutError,
                socket.timeout):
            self.close_connection = True
            self._status = 499
        except Exception as exc:  # 兜底：不把堆栈/内部细节回给客户端
            self.close_connection = True
            _log("internal_error", request_id=self._request_id,
                 error=type(exc).__name__)
            if self.app.cfg.debug_log:
                import traceback
                traceback.print_exc(file=sys.stderr)
            self._safe_send_error(ApiError(500, "internal", "服务端内部错误"))
        finally:
            _log("request", method=self.command, route=self._route_label,
                 status=self._status, request_id=self._request_id,
                 ms=int((time.monotonic() - self._started) * 1000))

    def _safe_send_error(self, err: ApiError,
                         extra: dict | None = None) -> None:
        try:
            self._send_error(err, extra)
        except Exception:
            self.close_connection = True

    def _parse_target(self) -> tuple[str, dict]:
        split = urlsplit(self.path)
        if split.scheme or split.netloc:
            raise ApiError(400, "bad_request", "请求目标非法")
        if len(split.path.encode()) > MAX_PATH_BYTES \
                or len(split.query.encode()) > MAX_QUERY_BYTES:
            raise ApiError(414, "uri_too_long", "请求目标过长")
        try:
            path = unquote_to_bytes(split.path).decode("utf-8")
        except UnicodeDecodeError:
            raise ApiError(400, "bad_request", "路径编码非法")
        if any(ord(c) < 0x20 or ord(c) == 0x7F for c in path):
            raise ApiError(400, "bad_request", "路径含控制字符")
        query: dict[str, str] = {}
        if split.query:
            try:
                pairs = parse_qsl(split.query, keep_blank_values=True,
                                  max_num_fields=16, errors="strict")
            except ValueError:
                raise ApiError(400, "bad_request", "查询串非法")
            for key, value in pairs:
                if key in query or len(key) > 64 or len(value) > 1024:
                    raise ApiError(400, "bad_request", "查询参数非法")
                query[key] = value
        return path, query

    def _route(self):
        path, query = self._parse_target()
        method = self.command
        app = self.app
        cfg = app.cfg

        if path == "/healthz" and method in ("GET", "HEAD"):
            self._route_label = "/healthz"
            self._send_json(200, {"status": "ok", "apiVersion": API_VERSION,
                                  "schemaVersion": SCHEMA_VERSION,
                                  "serverVersion": SERVER_VERSION})
            return
        if path == "/readyz" and method in ("GET", "HEAD"):
            self._route_label = "/readyz"
            ready = app.ready()
            self._send_json(200 if ready else 503,
                            {"status": "ready" if ready else "not_ready"})
            return
        if path == "/v1/meta" and method == "GET":
            self._route_label = "/v1/meta"
            self._send_json(200, app.meta())
            return

        # 登录多维限流（IP/用户名/IP+用户名/全局，只计失败）。
        if path == "/v1/auth/login" and method == "POST":
            self._route_label = "/v1/auth/login"
            body = self._read_json()
            username = _field_str(body, "username", max_len=64)
            password = _field_str(body, "password",
                                  max_len=MAX_PASSWORD_LENGTH)
            device_name = _field_str(body, "deviceName", max_len=64)
            client_ip = self._client_ip()
            buckets = [
                (f"login-ip:{client_ip}",
                 cfg.login_ip_rate_limit_per_minute),
                (f"login-user:{username.lower()}",
                 cfg.login_user_rate_limit_per_minute),
                (f"login-pair:{client_ip}:{username.lower()}",
                 cfg.login_rate_limit_per_minute),
                ("login-global", cfg.login_global_rate_limit_per_minute),
            ]
            for bucket, limit in buckets:
                self._check_rate(bucket, app.login_limiter, limit,
                                 record=False)
            try:
                result = app.login(username, password, device_name)
            except ApiError:
                for bucket, _ in buckets:
                    app.login_limiter.record(bucket)
                raise
            app.login_limiter.clear(buckets[2][0])
            self._send_json(200, result)
            return

        if not path.startswith("/v1/"):
            self._route_label = "(unknown)"
            raise ApiError(404, "not_found", "路径不存在")
        if method in ("OPTIONS", "PATCH"):
            self._route_label = "(method)"
            raise ApiError(405, "method_not_allowed", "方法不支持")
        token = self._bearer_token()
        token_bucket = _sha256_hex(token.encode())[:16] if token \
            else f"anon:{self._client_ip()}"
        self._check_rate(f"api:{token_bucket}", app.rate_limiter,
                         cfg.rate_limit_per_minute)
        self._check_rate(f"api-ip:{self._client_ip()}", app.rate_limiter,
                         cfg.rate_limit_per_minute * 2
                         if cfg.rate_limit_per_minute else 0)
        principal = self._require_auth()

        if path == "/v1/auth/logout" and method == "POST":
            self._route_label = "/v1/auth/logout"
            self._read_body(MAX_JSON_BODY_BYTES)
            app.revoke_device(principal, principal.device_id)
            self._send_json(200, {"revoked": True})
            return
        if path == "/v1/auth/password" and method == "POST":
            self._route_label = "/v1/auth/password"
            body = self._read_json()
            app.change_password(
                principal,
                _field_str(body, "currentPassword",
                           max_len=MAX_PASSWORD_LENGTH),
                _field_str(body, "newPassword",
                           max_len=MAX_PASSWORD_LENGTH))
            self._send_json(200, {"changed": True})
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
        if path == "/v1/admin/users" and method in ("GET", "POST"):
            self._route_label = "/v1/admin/users"
            if not principal.is_admin:
                raise ApiError(403, "forbidden", "需要管理员权限")
            if method == "GET":
                self._send_json(200, {"users": app.list_users()})
                return
            body = self._read_json()
            username = _field_str(body, "username", max_len=64)
            user_id = app.create_user(
                username,
                _field_str(body, "password", max_len=MAX_PASSWORD_LENGTH),
                _field_bool(body, "isAdmin", False))
            self._send_json(201, {"userId": user_id, "username": username})
            return
        m = re.match(r"^/v1/admin/users/([^/]+)/(disable|enable|"
                     r"reset-password)$", path)
        if m and method == "POST":
            self._route_label = "/v1/admin/users/{name}/{action}"
            if not principal.is_admin:
                raise ApiError(403, "forbidden", "需要管理员权限")
            username, action = m.group(1), m.group(2)
            if not _USERNAME_RE.match(username):
                raise ApiError(404, "not_found", "用户不存在")
            if action == "reset-password":
                body = self._read_json()
                app.admin_reset_password(
                    username,
                    _field_str(body, "password",
                               max_len=MAX_PASSWORD_LENGTH))
            else:
                self._read_body(MAX_JSON_BODY_BYTES)
                app.admin_set_disabled(principal, username,
                                       action == "disable")
            self._send_json(200, {"ok": True})
            return
        if path == "/v1/spaces" and method == "POST":
            self._route_label = "/v1/spaces"
            body = self._read_json()
            self._send_json(201, app.create_space(
                principal, _field_str(body, "name", max_len=64)))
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
                    raise ApiError(405, "method_not_allowed",
                                   "列举仅支持 GET")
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
                    self._send_headers(204, "application/octet-stream", 0)
                else:
                    raise ApiError(404, "not_found", "对象不存在")
            else:
                raise ApiError(405, "method_not_allowed", "方法不支持")
            return

        self._route_label = "(unknown)"
        raise ApiError(404, "not_found", "路径不存在")

    # -- 对象端点 ----------------------------------------------------------
    def _transfer_slot(self):
        """大对象传输并发上限（内存占用上界 = 上限 × 并发数）。"""
        semaphore = self.server.transfer_semaphore  # type: ignore[attr-defined]
        if not semaphore.acquire(timeout=5):
            raise _RateLimited(5)
        return semaphore

    def _handle_put(self, space_id: str, key: str):
        if_match = _parse_etag_header(self.headers.get("If-Match"))
        if_none_match = _parse_etag_header(self.headers.get("If-None-Match"))
        if if_match is not None and if_none_match is not None:
            raise ApiError(400, "bad_request",
                           "If-Match 与 If-None-Match 不得同时提供")
        if if_match is None and if_none_match is None:
            raise ApiError(428, "precondition_required",
                           "PUT 必须携带 If-Match 或 If-None-Match 条件头")
        semaphore = self._transfer_slot()
        try:
            data = self._read_body(self.app.cfg.max_object_bytes)
            result = self.app.put_object(space_id, key, data, if_match,
                                         if_none_match)
        finally:
            semaphore.release()
        status = 201 if result["created"] else 200
        self._send_json(status, result, {"ETag": f'"{result["etag"]}"'})

    def _handle_get(self, space_id: str, key: str, head_only: bool):
        meta = self.app.get_object_meta(space_id, key)
        if meta is None:
            raise ApiError(404, "not_found", "对象不存在")
        size, etag = meta["size"], meta["etag"]
        if_none_match = _parse_etag_header(self.headers.get("If-None-Match"))
        if if_none_match in ("*", etag):
            self._send_headers(304, "application/octet-stream", 0,
                               {"ETag": f'"{etag}"'})
            return
        start, end, partial = 0, size - 1, False
        range_header = self.headers.get("Range")
        if range_header and not head_only:
            start, end = self._parse_range(range_header, size)
            partial = True
        if head_only:
            self.app.head_object(space_id, key, meta)
            self._send_headers(200, "application/octet-stream", size, {
                "ETag": f'"{etag}"', "Accept-Ranges": "bytes",
                "X-DayTrace-Seq": str(meta["seq"])})
            return
        semaphore = self._transfer_slot()
        try:
            # 先全量读回校验再发响应头：损坏本体返回明确 502，
            # 不发半截数据让客户端猜。
            data = self.app.get_object_bytes(space_id, key, meta)
        finally:
            semaphore.release()
        length = (end - start + 1) if size else 0
        extra = {"ETag": f'"{etag}"', "Accept-Ranges": "bytes",
                 "X-DayTrace-Seq": str(meta["seq"])}
        if partial:
            extra["Content-Range"] = f"bytes {start}-{end}/{size}"
        self._send_headers(206 if partial else 200,
                           "application/octet-stream", length, extra)
        if size:
            self.wfile.write(data[start:end + 1])

    @staticmethod
    def _parse_range(header: str, size: int) -> tuple[int, int]:
        m = re.match(r"^bytes=(\d{0,18})-(\d{0,18})$", header.strip())
        if not m or size == 0:
            raise ApiError(416, "range_not_satisfiable", "Range 不可满足")
        start_s, end_s = m.groups()
        if start_s == "" and end_s == "":
            raise ApiError(416, "range_not_satisfiable", "Range 不可满足")
        if start_s == "":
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
        allowed = {"prefix", "cursor", "limit", "sinceSeq"}
        if set(query) - allowed:
            raise ApiError(400, "bad_request", "未知查询参数")
        prefix = query.get("prefix", "")
        problem = validate_prefix(prefix)
        if problem:
            raise ApiError(400, "invalid_prefix", problem)
        cursor = query.get("cursor") or None
        if cursor is not None:
            problem = validate_object_key(cursor)
            if problem:
                raise ApiError(400, "invalid_cursor", problem)
        limit_raw = query.get("limit", "200")
        if not re.fullmatch(r"[0-9]{1,9}", limit_raw):
            raise ApiError(400, "bad_request", "limit 必须是整数")
        limit = int(limit_raw)
        if limit <= 0:
            raise ApiError(400, "bad_request", "limit 必须为正数")
        since_seq = None
        if "sinceSeq" in query:
            if not re.fullmatch(r"[0-9]{1,18}", query["sinceSeq"]):
                raise ApiError(400, "bad_request", "sinceSeq 必须是整数")
            since_seq = int(query["sinceSeq"])
            cursor = None
        result = self.app.list_objects(space_id, prefix, cursor, limit,
                                       since_seq)
        self._send_json(200, result)


class _BoundedHTTPServer(ThreadingHTTPServer):
    """并发上限：超限立即 503 并关连接，不无限起线程吃内存；
    单 IP 并发另设上限，防单源占满全部槽位。"""
    daemon_threads = True
    request_queue_size = 128
    allow_reuse_address = True

    def __init__(self, address, handler, app: DayTraceServer):
        self.app = app
        self._semaphore = threading.BoundedSemaphore(
            app.cfg.max_concurrent_requests)
        self.transfer_semaphore = threading.BoundedSemaphore(
            app.cfg.max_concurrent_transfers)
        self._per_ip_limit = app.cfg.max_concurrent_requests \
            if app.cfg._trusted_nets else \
            max(4, app.cfg.max_concurrent_requests // 2)
        self._per_ip: dict[str, int] = {}
        self._per_ip_lock = threading.Lock()
        super().__init__(address, handler)

    def process_request(self, request, client_address):
        ip = client_address[0]
        with self._per_ip_lock:
            current = self._per_ip.get(ip, 0)
            if current >= self._per_ip_limit:
                self._reject_busy(request)
                return
            self._per_ip[ip] = current + 1
        if not self._semaphore.acquire(blocking=False):
            with self._per_ip_lock:
                self._decrement_ip(ip)
            self._reject_busy(request)
            return
        try:
            super().process_request(request, client_address)
        except BaseException:
            self._semaphore.release()
            with self._per_ip_lock:
                self._decrement_ip(ip)
            raise

    def _decrement_ip(self, ip: str) -> None:
        remaining = self._per_ip.get(ip, 1) - 1
        if remaining <= 0:
            self._per_ip.pop(ip, None)
        else:
            self._per_ip[ip] = remaining

    def process_request_thread(self, request, client_address):
        try:
            super().process_request_thread(request, client_address)
        finally:
            self._semaphore.release()
            with self._per_ip_lock:
                self._decrement_ip(client_address[0])

    @staticmethod
    def _reject_busy(request) -> None:
        body = b'{"error":"busy","message":"server busy"}'
        try:
            request.settimeout(5)
            request.sendall(
                b"HTTP/1.1 503 Service Unavailable\r\n"
                b"Server: daytrace\r\nContent-Type: application/json\r\n"
                b"Content-Length: " + str(len(body)).encode() + b"\r\n"
                b"Retry-After: 1\r\nConnection: close\r\n\r\n" + body)
        except OSError:
            pass
        finally:
            try:
                request.close()
            except OSError:
                pass

    def handle_error(self, request, client_address):
        _log("connection_error")


def make_http_server(app: DayTraceServer) -> ThreadingHTTPServer:
    handler = type("BoundHandler", (_Handler,),
                   {"timeout": app.cfg.request_timeout_seconds})
    httpd = _BoundedHTTPServer((app.cfg.host, app.cfg.port), handler, app)
    return httpd


# ---------------------------------------------------------------------------
# 备份 / 恢复 / 完整性检查
# ---------------------------------------------------------------------------
# 备份格式 v2：manifest.json + daytrace.db 快照 + blobs/<space>/<etag>
# （无论本体在本地还是 S3，备份都下载/复制密文本体入档，可跨后端恢复）。
# 一致性：先 SQLite 在线快照，再按快照引用的不可变本体逐个校验入档；
# 并发删除导致本体缺失时重做快照（至多 3 次），仍缺失则明确失败、
# 不产出残缺备份。恢复：全量校验（成员白名单/数量/总大小/哈希/DB
# 完整性/引用闭合）后才落盘，S3 目标先上传校验本体再换 DB。

_MAX_BACKUP_MEMBERS = 200_000
_MAX_BACKUP_TOTAL_BYTES = 64 * 1024 ** 3
_MAX_MANIFEST_BYTES = 16 * 1024 * 1024
_BLOB_MEMBER_RE = re.compile(r"^blobs/([0-9a-f]{32})/([0-9a-f]{64})$")
_LEGACY_MEMBER_RE = re.compile(r"^objects/([0-9a-f]{32})/([0-9a-f]{64})$")


def _snapshot_db(db_path: Path, snapshot: Path) -> tuple[int, list]:
    src = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True, timeout=5.0)
    try:
        dst = sqlite3.connect(str(snapshot))
        try:
            src.backup(dst)
            schema = dst.execute("PRAGMA user_version").fetchone()[0]
            dst.row_factory = sqlite3.Row
            try:
                rows = dst.execute(
                    "SELECT space_id, key, size, etag FROM objects").fetchall()
            except sqlite3.Error:
                raise SystemExit("数据库缺少 objects 表，备份中止")
            check = dst.execute("PRAGMA quick_check").fetchone()[0]
            if check != "ok":
                raise SystemExit("数据库快照完整性检查失败，备份中止")
        finally:
            dst.close()
    finally:
        src.close()
    try:
        os.chmod(snapshot, 0o600)
    except OSError:
        pass
    return schema, rows


def backup_data_dir(data_dir: Path, output: Path,
                    cfg: Config | None = None) -> dict:
    db_path = data_dir / "daytrace.db"
    if not db_path.is_file():
        raise SystemExit(f"数据目录无 daytrace.db，无法备份: {data_dir}")
    if output.is_symlink():
        raise SystemExit("备份输出路径是符号链接，拒绝写入")
    if cfg is None:
        cfg = Config(data_dir=data_dir)
    store = make_object_store(cfg)
    store.ping()
    output.parent.mkdir(parents=True, exist_ok=True)
    with _file_lock(_ops_lock_path(data_dir), exclusive=False, what="备份"):
        last_missing = None
        for _attempt in range(3):
            staging = output.parent / (".daytrace-backup-"
                                       + secrets.token_hex(8))
            staging.mkdir(parents=True, mode=0o700)
            try:
                schema, rows = _snapshot_db(db_path, staging / "daytrace.db")
                unique: dict[tuple[str, str], tuple[int, str]] = {}
                for row in rows:
                    unique.setdefault((row["space_id"], row["etag"]),
                                      (row["size"], row["key"]))
                files: dict[str, dict] = {}
                members: list[tuple[Path, str]] = [
                    (staging / "daytrace.db", "daytrace.db")]
                missing = None
                for (space_id, etag), (size, key) in sorted(unique.items()):
                    try:
                        data = store.get_blob(space_id, etag, size)
                        if data is None and isinstance(store,
                                                       LocalObjectStore):
                            data = store.get_legacy(space_id, key, etag, size)
                    except StoreError as exc:
                        raise SystemExit(f"备份读取本体失败: {exc.message}")
                    if data is None or len(data) != size:
                        missing = (space_id, etag)
                        break
                    blob_path = staging / "blobs" / space_id / etag
                    blob_path.parent.mkdir(parents=True, exist_ok=True)
                    fd = os.open(blob_path,
                                 os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
                    with os.fdopen(fd, "wb") as fh:
                        fh.write(data)
                        fh.flush()
                        os.fsync(fh.fileno())
                    arcname = f"blobs/{space_id}/{etag}"
                    files[arcname] = {"sha256": etag, "size": size}
                    members.append((blob_path, arcname))
                if missing is not None:
                    last_missing = missing
                    continue  # 并发删除所致：重做快照再试
                db_data = (staging / "daytrace.db").read_bytes()
                files["daytrace.db"] = {"sha256": _sha256_hex(db_data),
                                        "size": len(db_data)}
                manifest = {
                    "format": BACKUP_FORMAT,
                    "formatVersion": BACKUP_FORMAT_VERSION,
                    "schemaVersion": schema,
                    "serverVersion": SERVER_VERSION,
                    "attachmentStore": store.name,
                    "createdAt": _utc_now_iso(),
                    "objectCount": len(rows),
                    "files": files,
                }
                manifest_path = staging / "manifest.json"
                manifest_path.write_text(
                    json.dumps(manifest, ensure_ascii=False, indent=2),
                    encoding="utf-8")
                os.chmod(manifest_path, 0o600)
                # 先写同目录临时档 + fsync，再原子替换，失败不留残档。
                tmp_output = output.parent / (".daytrace-backup-out-"
                                              + secrets.token_hex(8))
                try:
                    with tarfile.open(tmp_output, "w:gz") as tar:
                        for path, arcname in [(manifest_path,
                                               "manifest.json")] + members:
                            info = tar.gettarinfo(str(path), arcname)
                            info.mode = 0o600
                            info.uid = info.gid = 0
                            info.uname = info.gname = ""
                            info.mtime = int(time.time())
                            with open(path, "rb") as fh:
                                tar.addfile(info, fh)
                    fd = os.open(tmp_output, os.O_RDWR)
                    try:
                        os.fsync(fd)
                    finally:
                        os.close(fd)
                    os.chmod(tmp_output, 0o600)
                    os.replace(tmp_output, output)
                    LocalObjectStore._fsync_dir(output.parent)
                except OSError as exc:
                    try:
                        tmp_output.unlink()
                    except OSError:
                        pass
                    if exc.errno in (errno.ENOSPC, errno.EDQUOT):
                        raise SystemExit("备份失败：磁盘空间不足")
                    raise SystemExit(f"备份写入失败: {exc.strerror or exc}")
                return manifest
            finally:
                shutil.rmtree(staging, ignore_errors=True)
        raise SystemExit(
            f"备份失败：本体持续缺失 space={last_missing[0]} "
            f"etag={last_missing[1]}（先跑 check 巡检）")


def _validate_manifest(manifest) -> dict:
    if not isinstance(manifest, dict):
        raise SystemExit("备份 manifest 非法，拒绝恢复")
    if manifest.get("format") != BACKUP_FORMAT:
        raise SystemExit("不是 DayTrace 服务端备份，拒绝恢复")
    if manifest.get("formatVersion") not in (1, 2):
        raise SystemExit("备份格式版本不支持，拒绝恢复")
    schema = manifest.get("schemaVersion")
    if not isinstance(schema, int) or schema < 1:
        raise SystemExit("备份 schema 版本非法，拒绝恢复")
    if schema > SCHEMA_VERSION:
        raise SystemExit("备份 schema 版本高于本程序，拒绝恢复（请升级服务端）")
    files = manifest.get("files")
    if not isinstance(files, dict) or "daytrace.db" not in files:
        raise SystemExit("备份 manifest 文件清单非法，拒绝恢复")
    for name, info in files.items():
        if not isinstance(info, dict) \
                or not _ETAG_RE.match(str(info.get("sha256", ""))) \
                or not isinstance(info.get("size"), int) \
                or info["size"] < 0:
            raise SystemExit("备份 manifest 条目非法，拒绝恢复")
        if name != "daytrace.db" and not _BLOB_MEMBER_RE.match(name) \
                and not _LEGACY_MEMBER_RE.match(name):
            raise SystemExit(f"备份含非法成员名，拒绝恢复: {name!r}")
    return manifest


def restore_backup(archive: Path, data_dir: Path, force: bool = False,
                   cfg: Config | None = None) -> dict:
    """恢复备份：全量校验后才动目标；S3 目标先上传校验本体；
    目标已有数据默认拒绝，--force 时旧数据挪到旁路目录保留。
    与运行中服务互斥（文件锁），请先停服。"""
    if not archive.is_file() or archive.is_symlink():
        raise SystemExit(f"备份文件不存在或为符号链接: {archive}")
    if cfg is None:
        cfg = Config(data_dir=data_dir)
    # 父目录不可写（容器卷挂 /data）时暂存与换入都在 data_dir 内原地完成，
    # 挂载点本身不可 move；目标目录已存在（空卷/空目录）同样原地换入，
    # 否则 shutil.move(staging, existing_dir) 会把暂存嵌进目标子目录，
    # 恢复数据对服务不可见（CI 新卷恢复实测）。
    in_place = not _parent_writable(data_dir) or data_dir.exists()
    if in_place:
        data_dir.mkdir(parents=True, exist_ok=True)
    with _file_lock(_ops_lock_path(data_dir), exclusive=True, what="恢复"):
        staging_parent = data_dir if in_place else data_dir.parent
        staging_parent.mkdir(parents=True, exist_ok=True)
        staging = staging_parent / (".daytrace-restore-"
                                    + secrets.token_hex(8))
        staging.mkdir(parents=True, mode=0o700)
        try:
            manifest = _extract_and_verify(archive, staging)
            # DB 引用闭合校验：每个被引用本体都在档内且摘要相符。
            rows = _verify_restored_db(staging, manifest)
            if cfg.attachment_store == "s3":
                store = make_object_store(cfg)
                store.ping()
                _upload_restored_blobs(staging, rows, store)
                # S3 模式本地只保留 DB；objects/ 不放本体避免误以为回退。
                shutil.rmtree(staging / "objects", ignore_errors=True)
                shutil.rmtree(staging / "blobs", ignore_errors=True)
            else:
                _materialize_local_blobs(staging, rows)
            (staging / "manifest.json").unlink(missing_ok=True)
            shutil.rmtree(staging / "blobs", ignore_errors=True)
            (staging / "objects").mkdir(exist_ok=True)
            # 校验全过后才动目标目录，原子换入。
            existing = data_dir / "daytrace.db"
            aside = None
            if existing.exists() and not force:
                raise SystemExit(
                    f"目标数据目录已有数据: {data_dir}（确认覆盖请加 "
                    "--force，旧数据会挪到旁路目录保留）")
            if in_place:
                if existing.exists():
                    aside = data_dir / (".pre-restore-"
                                        + datetime.now().strftime(
                                            "%Y%m%d%H%M%S")
                                        + "-" + secrets.token_hex(4))
                    aside.mkdir(mode=0o700)
                    for child in list(data_dir.iterdir()):
                        if child in (staging, aside) or child.name in (
                                ".daytrace-ops.lock", ".serve.lock"):
                            continue
                        shutil.move(str(child), str(aside / child.name))
                    _log("restore_aside_kept")
                for child in list(staging.iterdir()):
                    shutil.move(str(child), str(data_dir / child.name))
                staging.rmdir()
            else:
                if existing.exists():
                    aside = data_dir.with_name(
                        data_dir.name + ".pre-restore-"
                        + datetime.now().strftime("%Y%m%d%H%M%S")
                        + "-" + secrets.token_hex(4))
                    shutil.move(str(data_dir), str(aside))
                    _log("restore_aside_kept")
                try:
                    shutil.move(str(staging), str(data_dir))
                except OSError:
                    if aside is not None and not data_dir.exists():
                        shutil.move(str(aside), str(data_dir))
                    raise
            staging = None  # 已换入，finally 不再清理
            try:
                os.chmod(data_dir, 0o700)
                os.chmod(data_dir / "daytrace.db", 0o600)
            except OSError:
                pass
            return manifest
        finally:
            if staging is not None:
                shutil.rmtree(staging, ignore_errors=True)


def _open_backup_tar(archive: Path):
    try:
        return tarfile.open(archive, "r:gz")
    except PermissionError:
        # 权限问题不是损坏：容器恢复时备份档属主/模式与运行用户不一致
        # （如 docker cp 出的 0600 文件再挂回非 root 容器）会走到这里，
        # 误报「损坏」会把排查方向带偏。
        raise SystemExit(
            "备份文件不可读（权限不足），拒绝恢复："
            "请确认恢复进程用户对备份文件有读权限")
    except (tarfile.TarError, OSError, EOFError) as exc:
        raise SystemExit(
            f"备份文件损坏或不是 tar.gz，拒绝恢复（{type(exc).__name__}）")


def _extract_and_verify(archive: Path, staging: Path) -> dict:
    """两遍顺序流式解包到私有暂存目录：成员白名单、数量/总大小上限、
    逐文件哈希校验，防 tar 遍历/链接/解压炸弹/重复成员。

    不对 gzip 流做回退 seek：先顺序扫一遍收集成员清单与 manifest，
    校验通过后重新打开归档顺序解包。成员上千的大备份靠 gzip 回退
    seek 重读既慢又脆弱（CI 1102 对象恢复曾在此报损坏拒绝）。"""
    members = []  # (name, size, isfile)
    manifest_raw = None
    with _open_backup_tar(archive) as tar:
        while True:
            try:
                member = tar.next()
            except (tarfile.TarError, OSError, EOFError) as exc:
                raise SystemExit(
                    "备份文件损坏或不是 tar.gz，拒绝恢复"
                    f"（{type(exc).__name__}）")
            if member is None:
                break
            members.append((member.name, member.size, member.isfile()))
            if len(members) > _MAX_BACKUP_MEMBERS:
                raise SystemExit("备份成员数量异常，拒绝恢复")
            if member.name == "manifest.json" and member.isfile():
                if member.size > _MAX_MANIFEST_BYTES:
                    raise SystemExit("备份 manifest 过大，拒绝恢复")
                source = tar.extractfile(member)
                manifest_raw = source.read(_MAX_MANIFEST_BYTES + 1) \
                    if source is not None else None
    seen: set[str] = set()
    total = 0
    for name, size, isfile in members:
        if name in seen:
            raise SystemExit("备份含重复成员，拒绝恢复")
        seen.add(name)
        if not isfile:
            raise SystemExit(f"备份含非普通文件成员，拒绝恢复: {name!r}")
        if name not in ("manifest.json", "daytrace.db") \
                and not _BLOB_MEMBER_RE.match(name) \
                and not _LEGACY_MEMBER_RE.match(name):
            raise SystemExit(f"备份含非法成员，拒绝恢复: {name!r}")
        if size < 0 or size > _MAX_BACKUP_TOTAL_BYTES:
            raise SystemExit("备份成员大小异常，拒绝恢复")
        total += size
        if total > _MAX_BACKUP_TOTAL_BYTES:
            raise SystemExit("备份解压总大小异常，拒绝恢复")
    if "manifest.json" not in seen or "daytrace.db" not in seen:
        raise SystemExit("备份缺少 manifest.json 或 daytrace.db，拒绝恢复")
    if manifest_raw is None or len(manifest_raw) > _MAX_MANIFEST_BYTES:
        raise SystemExit("备份 manifest 过大，拒绝恢复")
    try:
        manifest = json.loads(manifest_raw.decode("utf-8"))
    except (ValueError, UnicodeDecodeError):
        raise SystemExit("备份 manifest 不是合法 JSON，拒绝恢复")
    _validate_manifest(manifest)
    expected: dict = manifest["files"]
    actual = {name for name, _, _ in members if name != "manifest.json"}
    if set(expected) != actual:
        raise SystemExit("备份文件集合与 manifest 不一致，拒绝恢复")
    sizes = {name: size for name, size, _ in members}
    for name, info in expected.items():
        if sizes[name] != info["size"]:
            raise SystemExit(
                f"备份文件大小与 manifest 不符，拒绝恢复: {name}")
    # 第二遍：重新打开，顺序解包并逐文件校验，不做任何回退 seek。
    extracted: set[str] = set()
    with _open_backup_tar(archive) as tar:
        while True:
            try:
                member = tar.next()
            except (tarfile.TarError, OSError, EOFError) as exc:
                raise SystemExit(
                    "备份文件损坏或不是 tar.gz，拒绝恢复"
                    f"（{type(exc).__name__}）")
            if member is None:
                break
            if member.name in extracted:
                raise SystemExit("备份含重复成员，拒绝恢复")
            extracted.add(member.name)
            target = staging / member.name
            target.parent.mkdir(parents=True, exist_ok=True)
            if member.name == "manifest.json":
                target.write_bytes(manifest_raw)
                continue
            info = expected.get(member.name)
            if info is None:
                raise SystemExit(
                    f"备份含非法成员，拒绝恢复: {member.name!r}")
            source = tar.extractfile(member)
            if source is None:
                raise SystemExit(
                    f"备份文件校验失败，拒绝恢复: {member.name}")
            digest = hashlib.sha256()
            written = 0
            fd = os.open(target, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
            with os.fdopen(fd, "wb") as out:
                while True:
                    chunk = source.read(1024 * 1024)
                    if not chunk:
                        break
                    written += len(chunk)
                    if written > info["size"]:
                        raise SystemExit("备份文件大小异常，拒绝恢复")
                    digest.update(chunk)
                    out.write(chunk)
                out.flush()
                os.fsync(out.fileno())
            if written != info["size"] \
                    or digest.hexdigest() != info["sha256"]:
                raise SystemExit(
                    f"备份文件校验失败，拒绝恢复: {member.name}")
    if extracted != seen:
        raise SystemExit("备份文件集合与 manifest 不一致，拒绝恢复")
    return manifest


def _verify_restored_db(staging: Path, manifest: dict) -> list:
    db_path = staging / "daytrace.db"
    conn = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True, timeout=5.0)
    try:
        if conn.execute("PRAGMA quick_check").fetchone()[0] != "ok":
            raise SystemExit("备份数据库完整性检查失败，拒绝恢复")
        schema = conn.execute("PRAGMA user_version").fetchone()[0]
        if schema != manifest["schemaVersion"]:
            raise SystemExit("备份数据库 schema 与 manifest 不符，拒绝恢复")
        conn.row_factory = sqlite3.Row
        rows = conn.execute(
            "SELECT space_id, key, size, etag FROM objects").fetchall()
    except sqlite3.Error:
        raise SystemExit("备份数据库不可读，拒绝恢复")
    finally:
        conn.close()
    files = manifest["files"]
    for row in rows:
        v2_name = f"blobs/{row['space_id']}/{row['etag']}"
        legacy_name = (f"objects/{row['space_id']}/"
                       f"{_sha256_hex(row['key'].encode('utf-8'))}")
        info = files.get(v2_name) or files.get(legacy_name)
        if info is None:
            raise SystemExit(
                f"备份缺被引用本体，拒绝恢复: space={row['space_id']} "
                f"key={row['key']}")
        if info["size"] != row["size"] or info["sha256"] != row["etag"]:
            raise SystemExit(
                f"备份本体与元数据不符，拒绝恢复: space={row['space_id']} "
                f"key={row['key']}")
    return rows


def _blob_source_path(staging: Path, row) -> Path:
    v2 = staging / "blobs" / row["space_id"] / row["etag"]
    if v2.is_file():
        return v2
    return (staging / "objects" / row["space_id"]
            / _sha256_hex(row["key"].encode("utf-8")))


def _materialize_local_blobs(staging: Path, rows) -> None:
    """把档内本体统一落成内容寻址布局 objects/<space>/<etag>。"""
    done: set[tuple[str, str]] = set()
    for row in rows:
        ref = (row["space_id"], row["etag"])
        if ref in done:
            continue
        done.add(ref)
        source = _blob_source_path(staging, row)
        target = staging / "objects" / row["space_id"] / row["etag"]
        target.parent.mkdir(parents=True, exist_ok=True)
        if source.resolve() != target.resolve():
            shutil.copyfile(source, target)
            os.chmod(target, 0o600)


def _upload_restored_blobs(staging: Path, rows, store) -> None:
    done: set[tuple[str, str]] = set()
    for row in rows:
        ref = (row["space_id"], row["etag"])
        if ref in done:
            continue
        done.add(ref)
        data = _blob_source_path(staging, row).read_bytes()
        if len(data) != row["size"] or _sha256_hex(data) != row["etag"]:
            raise SystemExit("恢复本体校验失败，拒绝恢复")
        try:
            store.put_blob(row["space_id"], row["etag"], data)
        except StoreError as exc:
            raise SystemExit(
                f"恢复上传 S3 本体失败，目标未改动: {exc.message}")


def check_data_dir(data_dir: Path, cfg: Config | None = None) -> list[str]:
    """完整性检查（兼容旧签名）：返回问题清单，孤儿本体不算问题。"""
    if cfg is None:
        cfg = Config(data_dir=data_dir)
    app = DayTraceServer(cfg)
    try:
        return app.check_integrity()["problems"]
    finally:
        app.db.close()


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------

def _prompt_password(env_name: str) -> str:
    password = _env_secret(os.environ, env_name)
    if password:
        return password
    if sys.stdin.isatty():
        first = getpass.getpass("设置密码（至少 10 位）: ")
        second = getpass.getpass("再次输入: ")
        if first != second:
            raise SystemExit("两次密码不一致")
        return first
    raise SystemExit(f"非交互环境请用环境变量 {env_name}(_FILE) 提供密码")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        prog="daytrace-server",
        description="拾光日记 DayTrace 自建同步服务端（仅标准库，只存密文对象）")
    parser.add_argument("--data-dir",
                        help="数据目录（默认环境变量 DAYTRACE_DATA_DIR 或 ./data）")
    sub = parser.add_subparsers(dest="command", required=True)

    p_serve = sub.add_parser("serve", help="启动 HTTP 服务")
    p_serve.add_argument("--host")
    p_serve.add_argument("--port", type=int)

    p_admin = sub.add_parser("create-admin", help="创建管理员（无默认密码）")
    p_admin.add_argument("--username", required=True)

    p_user = sub.add_parser("create-user", help="创建普通用户")
    p_user.add_argument("--username", required=True)
    p_user.add_argument("--admin", action="store_true", help="同时设为管理员")

    p_backup = sub.add_parser("backup", help="备份（DB 快照 + 密文本体）到 tar.gz")
    p_backup.add_argument("--output", required=True)

    p_restore = sub.add_parser("restore", help="从 tar.gz 恢复（先校验后落盘）")
    p_restore.add_argument("--input", required=True)
    p_restore.add_argument("--force", action="store_true",
                           help="目标已有数据时覆盖（旧数据挪到旁路目录保留）")

    sub.add_parser("check", help="完整性巡检：元数据与本体逐个校验 + 孤儿报告")

    p_patrol = sub.add_parser("patrol", help="巡检并可选清理孤儿本体")
    p_patrol.add_argument("--delete-orphans", action="store_true")
    p_patrol.add_argument("--grace-seconds", type=int, default=None,
                          help="孤儿宽限期秒数（默认配置值；S3 立即删须传 0）")

    p_migrate = sub.add_parser(
        "migrate-attachments", help="本地与 S3 之间迁移附件本体")
    p_migrate.add_argument("--from", dest="source", required=True,
                           choices=("local", "s3"))
    p_migrate.add_argument("--to", dest="dest", required=True,
                           choices=("local", "s3"))
    p_migrate.add_argument("--dry-run", action="store_true")
    p_migrate.add_argument("--delete-source", action="store_true",
                           help="全部迁移校验成功后删除源本体")

    args = parser.parse_args(argv)
    overrides = {}
    if args.data_dir:
        overrides["data_dir"] = Path(args.data_dir).expanduser()
    if args.command == "serve":
        overrides["host"] = args.host
        overrides["port"] = args.port
    cfg = Config.from_env(overrides)

    if args.command == "backup":
        manifest = backup_data_dir(cfg.data_dir,
                                   Path(args.output).expanduser(), cfg)
        print(f"备份完成: {args.output}（{manifest['objectCount']} 个对象，"
              f"{len(manifest['files'])} 个文件，"
              f"schema v{manifest['schemaVersion']}，"
              f"后端 {manifest['attachmentStore']}）")
        return 0
    if args.command == "restore":
        manifest = restore_backup(Path(args.input).expanduser(), cfg.data_dir,
                                  force=args.force, cfg=cfg)
        print(f"恢复完成: {cfg.data_dir}（备份时间 {manifest['createdAt']}，"
              f"schema v{manifest['schemaVersion']}）")
        return 0

    if args.command != "serve":
        # 运维命令不触发管理员初始化，避免 check/patrol 产生副作用。
        cfg.admin_username = None
        cfg.admin_password = None
    # 迁移/巡检删孤儿与运行中服务互斥；其余命令持共享锁。
    exclusive = args.command == "migrate-attachments" or (
        args.command == "patrol" and args.delete_orphans)
    serve_lock = None
    if args.command == "serve":
        serve_lock = _file_lock(cfg.data_dir / ".serve.lock", exclusive=True,
                                what="启动服务（已有实例在运行？）")
        serve_lock.__enter__()
    try:
        with _file_lock(_ops_lock_path(cfg.data_dir), exclusive=exclusive,
                        what="运维操作"):
            return _run_with_app(args, cfg)
    finally:
        if serve_lock is not None:
            serve_lock.__exit__(None, None, None)


def _run_with_app(args, cfg: Config) -> int:
    app = DayTraceServer(cfg)
    try:
        if args.command in ("create-admin", "create-user"):
            env_name = ("DAYTRACE_ADMIN_PASSWORD"
                        if args.command == "create-admin"
                        else "DAYTRACE_NEW_USER_PASSWORD")
            password = _prompt_password(env_name)
            try:
                user_id = app.create_user(
                    args.username, password,
                    is_admin=(args.command == "create-admin" or args.admin))
            except ApiError as err:
                raise SystemExit(f"创建失败: {err.message}")
            print(f"已创建用户 {args.username}（id={user_id}）")
            return 0
        if args.command == "check":
            report = app.check_integrity()
            for problem in report["problems"]:
                print(problem, file=sys.stderr)
            print(f"巡检：{report['objectCount']} 个对象，"
                  f"{len(report['problems'])} 个问题，"
                  f"{len(report['orphans'])} 个孤儿本体"
                  f"（后端 {app.store.name}）")
            return 1 if report["problems"] else 0
        if args.command == "patrol":
            if args.delete_orphans:
                result = app.gc_orphans(args.grace_seconds)
                print(f"孤儿清理：删除 {result['deleted']}，"
                      f"保留 {result['skipped']}，"
                      f"问题 {len(result['problems'])}")
                return 1 if result["problems"] else 0
            report = app.check_integrity()
            print(f"巡检：{report['objectCount']} 个对象，"
                  f"{len(report['problems'])} 个问题，"
                  f"{len(report['orphans'])} 个孤儿本体"
                  f"（加 --delete-orphans 清理）")
            return 1 if report["problems"] else 0
        if args.command == "migrate-attachments":
            if args.source == args.dest:
                raise SystemExit("--from 与 --to 不能相同")
            # 目标后端由环境配置决定时复用 app.store；另一端单独构造，
            # 迁移不改变当前运行配置，完成后改环境变量重启切换。
            stores = {}
            for name in (args.source, args.dest):
                if name == cfg.attachment_store:
                    stores[name] = app.store
                elif name == "local":
                    stores[name] = LocalObjectStore(
                        cfg.data_dir / "objects", cfg.min_free_bytes)
                else:
                    import dataclasses
                    s3_cfg = Config(**{
                        f.name: getattr(cfg, f.name)
                        for f in dataclasses.fields(cfg)
                    } | {"attachment_store": "s3"})
                    stores[name] = make_object_store(s3_cfg)
                    stores[name].ping()
            result = app.migrate_blobs(
                stores[args.source], stores[args.dest],
                dry_run=args.dry_run, delete_source=args.delete_source)
            print(f"迁移完成：{result['objects']} 个对象/"
                  f"{result['blobs']} 个本体，迁移 {result['migrated']}，"
                  f"目标已有 {result['alreadyPresent']}，"
                  f"删源 {result['sourceDeleted']}"
                  f"{'（dry-run）' if result['dryRun'] else ''}")
            print("提示：切换后端请改 DAYTRACE_ATTACHMENT_STORE 后重启，"
                  "并先跑 check 巡检。")
            return 0
        # serve
        httpd = make_http_server(app)
        host, port = httpd.server_address[:2]
        _log("listening", host=host, port=port, store=app.store.name,
             version=SERVER_VERSION)
        print("[daytrace] 提醒：生产环境必须经反向代理 HTTPS 暴露，"
              "见 server/README.md", file=sys.stderr)

        def _shutdown(signum, _frame):
            _log("shutdown_signal", signal=signum)
            threading.Thread(target=httpd.shutdown, daemon=True).start()

        signal.signal(signal.SIGTERM, _shutdown)
        signal.signal(signal.SIGINT, _shutdown)
        try:
            httpd.serve_forever(poll_interval=0.5)
        finally:
            httpd.server_close()
            _log("stopped")
        return 0
    finally:
        app.db.close()


if __name__ == "__main__":
    raise SystemExit(main())
