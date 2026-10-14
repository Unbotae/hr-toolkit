#!/bin/sh
set -eu
test "$(hostname)" != hr-toolkit-auxiliary
test -f /opt/lab/acceptance.swap
test -f /opt/hr3/interface/longshine-api-1.0.4.jar
marker=/opt/lab/interface-port-conflict.pid
log=/opt/lab/interface-port-conflict.log
case "${1:-}" in
arm)
    test ! -e "$marker"
    test -f /opt/lab/PortHoldFixture.class
    nohup /opt/java/temurin8/bin/java -Xms8m -Xmx16m -cp /opt/lab PortHoldFixture 19095 900 > "$log" 2>&1 < /dev/null &
    pid=$!
    printf '%s\n' "$pid" > "$marker"
    n=0
    while ! grep -q PORT_FIXTURE_WAITING "$log" && [ "$n" -lt 30 ]; do
        kill -0 "$pid"
        sleep 1
        n=$((n + 1))
    done
    grep -q PORT_FIXTURE_WAITING "$log"
    echo INTERFACE_PORT_FIXTURE_ARMED
    ;;
disarm)
    test -f "$marker" || exit 0
    pid=$(cat "$marker")
    case "$pid" in ''|*[!0-9]*) exit 2 ;; esac
    if test -r "/proc/$pid/cmdline"; then
        case "$(tr '\000' ' ' < "/proc/$pid/cmdline")" in
            */opt/java/temurin8/bin/java*PortHoldFixture\ 19095\ 900*) /bin/kill -TERM "$pid" ;;
            *) exit 2 ;;
        esac
    fi
    rm -- "$marker"
    echo INTERFACE_PORT_FIXTURE_DISARMED
    ;;
*) exit 2 ;;
esac
