#!/usr/bin/env bash
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")"
if ! python3 -c 'import sys; sys.exit(sys.version_info < (3, 8))' 2>/dev/null; then
    printf '%s\n' '{"status":"error","message":"需要在服务器安装 Python 3.8 或更高版本。"}'
    exit 2
fi
exec python3 -B check.py "$@"
