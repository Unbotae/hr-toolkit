#!/bin/sh
set -eu

# 可在这里修改主控端口和访问路径。
export HR_TOOLKIT_PORT=${HR_TOOLKIT_PORT:-18080}
export HR_TOOLKIT_BASE_PATH=${HR_TOOLKIT_BASE_PATH:-/hr-toolkit}
export HR_TOOLKIT_ROLE=center
# 可指定现场已有证书；首次启动默认自动创建 HTTPS 证书。
export HR_TOOLKIT_HOST=${HR_TOOLKIT_HOST:-0.0.0.0}
export HR_TOOLKIT_HTTPS_KEYSTORE=${HR_TOOLKIT_HTTPS_KEYSTORE:-}
export HR_TOOLKIT_HTTPS_PASSWORD_FILE=${HR_TOOLKIT_HTTPS_PASSWORD_FILE:-}

folder=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
case "${1:-start}" in
  start|stop)
    . "$folder/process-identity.sh"
    toolkit_launch_role "$folder" "${1:-start}"
    ;;
  *) echo '用法：sh deploy/center.sh [start|stop]' >&2; exit 2 ;;
esac
