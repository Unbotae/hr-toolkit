#!/bin/sh
set -eu
account=hrtoolkitbackup
password_file=/opt/lab/small-backup-password-private.txt
test -f "$password_file"
trap 'rm -f -- "$password_file"' EXIT HUP INT TERM
if id "$account" >/dev/null 2>&1; then
    echo LAB_BACKUP_ACCOUNT_ALREADY_EXISTS
    exit 0
fi
useradd -m -s /bin/bash "$account"
password=$(cat "$password_file")
printf '%s:%s\n' "$account" "$password" | chpasswd
unset password
echo LAB_NONROOT_BACKUP_ACCOUNT_CREATED
