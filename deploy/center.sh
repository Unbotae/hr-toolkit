#!/bin/sh
set -eu

folder=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
config="$folder/../center.conf"

read_center_config() {
  line_number=0
  while IFS= read -r line || [ -n "$line" ]; do
    line_number=$((line_number + 1))
    line=${line#"${line%%[![:space:]]*}"}
    line=${line%"${line##*[![:space:]]}"}
    case "$line" in
      ''|'#'*) continue ;;
      *=*) ;;
      *) echo "center.conf 第 $line_number 行应为 配置项=值" >&2; return 1 ;;
    esac

    key=${line%%=*}
    key=${key%"${key##*[![:space:]]}"}
    value=${line#*=}
    value=${value#"${value%%[![:space:]]*}"}
    case "$key" in
      PORT) configured_port=$value ;;
      PUBLIC_HOST) configured_public_host=$value ;;
      BASE_PATH) configured_base_path=$value ;;
      LISTEN_HOST) configured_host=$value ;;
      *) echo "center.conf 第 $line_number 行包含未知配置项：$key" >&2; return 1 ;;
    esac
  done < "$config"
}

action=${1:-start}
case "$action" in
  start)
    if [ -e "$config" ]; then
      if [ ! -f "$config" ] || [ ! -r "$config" ]; then
        echo '无法读取 center.conf' >&2
        exit 1
      fi
      read_center_config
    fi
    ;;
  stop) ;;
  *) echo '用法：sh center.sh [start|stop]' >&2; exit 2 ;;
esac

export HR_TOOLKIT_ROLE=center
export HR_TOOLKIT_PORT=${HR_TOOLKIT_PORT:-${configured_port:-18080}}
export HR_TOOLKIT_BASE_PATH=${HR_TOOLKIT_BASE_PATH:-${configured_base_path:-/hr-toolkit}}
export HR_TOOLKIT_HOST=${HR_TOOLKIT_HOST:-${configured_host:-0.0.0.0}}
export HR_TOOLKIT_PUBLIC_HOST=${HR_TOOLKIT_PUBLIC_HOST:-${configured_public_host:-}}

. "$folder/process-identity.sh"
toolkit_launch_role "$folder" "$action"
