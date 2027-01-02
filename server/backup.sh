#!/bin/sh
# DayTrace 服务端备份：生成带 manifest + 逐文件 SHA-256 的 tar.gz。
# 用法：./backup.sh [输出文件]   （默认 ./daytrace-backup-<时间>.tar.gz）
# 数据目录由 DAYTRACE_DATA_DIR 指定（默认 ./data）；Docker 部署时在
# 容器内执行：docker compose exec daytrace-server python3 /app/daytrace_server.py backup --output /data/backup.tar.gz
set -eu
cd "$(dirname "$0")"
OUTPUT="${1:-./daytrace-backup-$(date +%Y%m%d%H%M%S).tar.gz}"
exec python3 daytrace_server.py backup --output "$OUTPUT"
