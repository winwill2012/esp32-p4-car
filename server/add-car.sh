#!/usr/bin/env bash
set -euo pipefail
cd -- "$(dirname -- "$0")"
umask 077
if ! python3 -c 'import sys; sys.exit(sys.version_info < (3, 8))' 2>/dev/null; then
    printf '%s\n' '{"status":"error","message":"请先安装 Python 3.8 或以上版本。"}'
    exit 2
fi
exec python3 -B -X utf8 add_car.py "$@"
