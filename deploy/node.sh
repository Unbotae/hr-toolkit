#!/bin/sh
set -eu

# 跨服务器使用时填写主控可达的节点内网地址。
export HR_TOOLKIT_HOST=${HR_TOOLKIT_HOST:-127.0.0.1}
export HR_TOOLKIT_PORT=${HR_TOOLKIT_PORT:-18443}
export HR_TOOLKIT_ROLE=node

folder=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
case "${1:-start}" in
  start|stop)
    . "$folder/process-identity.sh"
    toolkit_launch_role "$folder" "${1:-start}"
    ;;
  *) echo '用法：sh deploy/node.sh [start|stop]' >&2; exit 2 ;;
esac
