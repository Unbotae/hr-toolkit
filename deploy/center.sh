#!/bin/sh
set -eu

# 可在这里修改主控端口和用于反向代理的路径。
export HR_TOOLKIT_PORT=${HR_TOOLKIT_PORT:-18080}
export HR_TOOLKIT_BASE_PATH=${HR_TOOLKIT_BASE_PATH:-/hr-toolkit}
export HR_TOOLKIT_ROLE=center
export HR_TOOLKIT_HOST=127.0.0.1

folder=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
case "${1:-start}" in
  start|stop)
    . "$folder/process-identity.sh"
    toolkit_launch_role "$folder" "${1:-start}"
    ;;
  *) echo '用法：sh deploy/center.sh [start|stop]' >&2; exit 2 ;;
esac
