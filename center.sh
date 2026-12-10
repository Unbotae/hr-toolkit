#!/bin/sh
set -eu
folder=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
exec sh "$folder/deploy/center.sh" "${1:-start}"
