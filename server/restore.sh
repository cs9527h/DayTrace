#!/bin/sh
# DayTrace 服务端恢复：先全量校验 manifest 与文件哈希，再落盘。
# 用法：./restore.sh <备份文件> [--force]
# 目标数据目录（DAYTRACE_DATA_DIR，默认 ./data）已有数据时默认拒绝；
# --force 覆盖且把旧数据挪到旁路目录保留。恢复前请先停服。
set -eu
cd "$(dirname "$0")"
if [ $# -lt 1 ]; then
  echo "用法: $0 <备份文件> [--force]" >&2
  exit 2
fi
exec python3 daytrace_server.py restore --input "$1" ${2:-}
