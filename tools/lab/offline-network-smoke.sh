#!/bin/sh
set -eu
test "$(hostname)" = hr-toolkit-auxiliary
home=/home/appuser/hr-toolkit-offline-20261015-c6187352
java=/opt/java/jdk1.8.0_291/bin/java
if [ "${1:-}" = inside ]; then
    ip link set lo up
    exec su -s /bin/sh appuser -c "cd '$home' && exec '$java' -Xms24m -Xmx96m -jar /home/appuser/hr-toolkit-aux.jar --host=127.0.0.1 --port=18187 --base-path=/hr-toolkit --config=$home/hr-toolkit.yml --work-dir=$home/work"
fi
test ! -e "$home"
mkdir "$home"
chown appuser:appuser "$home"
setsid unshare -n sh "$0" inside > "$home/console.log" 2>&1 < /dev/null &
namespace=$!
cleanup() {
    if kill -0 "$namespace" 2>/dev/null; then
        sid=$(ps -o sid= -p "$namespace" | tr -d ' ')
        test "$sid" = "$namespace" || return 1
        /bin/kill -TERM -- "-$namespace" 2>/dev/null || true
        n=0
        while kill -0 "$namespace" 2>/dev/null && [ "$n" -lt 20 ]; do sleep 1; n=$((n + 1)); done
        if kill -0 "$namespace" 2>/dev/null; then /bin/kill -KILL -- "-$namespace"; fi
        wait "$namespace" 2>/dev/null || true
    fi
}
trap cleanup EXIT HUP INT TERM
ready=false
n=0
while [ "$n" -lt 180 ]; do
    kill -0 "$namespace" || exit 1
    if nsenter -t "$namespace" -n curl -fsS --max-time 3 http://127.0.0.1:18187/hr-toolkit/api/bootstrap > "$home/bootstrap.json" 2>/dev/null; then ready=true; break; fi
    sleep 1
    n=$((n + 1))
done
test "$ready" = true
test -z "$(nsenter -t "$namespace" -n ip route show)"
test "$(nsenter -t "$namespace" -n ip -o link show | wc -l)" -eq 1
nsenter -t "$namespace" -n curl -fsS http://127.0.0.1:18187/hr-toolkit/ > "$home/index.html"
! grep -Eq '(src|href)="https?://' "$home/index.html"
count=0
for asset in $(grep -Eo '(src|href)="\./assets/[^"]+"' "$home/index.html" | cut -d '"' -f2); do
    nsenter -t "$namespace" -n curl -fsS "http://127.0.0.1:18187/hr-toolkit/${asset#./}" > /dev/null
    count=$((count + 1))
done
test "$count" -ge 2
test "$(stat -c %U "$home/hr-toolkit.yml")" = appuser
echo "PASS OFFLINE_NAMESPACE_NO_ROUTES_JAVA8_APPUSER_BOOTSTRAP_AND_ASSETS=$count"
sha256sum /home/appuser/hr-toolkit-aux.jar
