#!/bin/sh
set -eu
test "$(hostname)" = hr-toolkit-auxiliary
home=/home/appuser/hr-toolkit-fresh-20261015
case "${1:-}" in
start)
    test ! -e "$home"
    test -f /home/appuser/hr-toolkit-aux.jar
    mkdir -p "$home/work"
    mount -t tmpfs -o size=64m,noexec,nosuid tmpfs "$home/work"
    cp /home/appuser/hr-toolkit-aux.jar "$home/hr-toolkit-console.jar"
    chown appuser:appuser "$home" "$home/work"
    su -s /bin/sh appuser -c "cd '$home' && nohup /opt/java/jdk1.8.0_291/bin/java -Xms24m -Xmx96m -jar $home/hr-toolkit-console.jar --host=127.0.0.1 --port=18186 --base-path=/hr-toolkit --config=$home/hr-toolkit.yml --work-dir=$home/work > $home/console.log 2>&1 < /dev/null &"
    echo FRESH_APPUSER_CONSOLE_LAUNCHED
    ;;
stop)
    for pid in $(pgrep -f '^/opt/java/jdk1.8.0_291/bin/java .*--port=18186 .*hr-toolkit-fresh-20261015/' || true); do
        kill -TERM "$pid"
        n=0
        while kill -0 "$pid" 2>/dev/null && [ "$n" -lt 20 ]; do sleep 1; n=$((n + 1)); done
        if kill -0 "$pid" 2>/dev/null; then kill -KILL "$pid"; fi
    done
    if pgrep -f '^/opt/java/jdk1.8.0_291/bin/java .*--port=18186 .*hr-toolkit-fresh-20261015/' >/dev/null; then exit 1; fi
    if mountpoint -q "$home/work"; then umount "$home/work"; fi
    echo FRESH_APPUSER_CONSOLE_STOPPED
    ;;
reset)
    test -d "$home"
    previous="$home.before-$(date +%s)"
    test ! -e "$previous"
    sh "$0" stop
    mv "$home" "$previous"
    sh "$0" start
    ;;
*) exit 2 ;;
esac
