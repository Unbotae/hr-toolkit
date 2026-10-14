#!/bin/sh
set -eu
directory=/opt/lab/pty-noexec-20261015
test ! -e "$directory"
mkdir "$directory"
cleanup() {
    if mountpoint -q "$directory"; then umount "$directory"; fi
    rmdir "$directory"
}
trap cleanup EXIT HUP INT TERM
mount -t tmpfs -o size=16m,noexec,nosuid tmpfs "$directory"
chown appuser:appuser "$directory"
su -s /bin/sh appuser -c "/opt/java/temurin8/bin/java -cp /opt/lab:/opt/lab/hr-toolkit-console-20261015.jar PtyCloseProbe '$directory'"
