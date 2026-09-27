import getpass
import hashlib
import os
import re
import stat
import time

import paramiko


HOST = "111.228.1.214"
HR3_ROOT = "/app/hr3"
TOMCAT_ROOT = HR3_ROOT + "/tomcat"
CONFIG = HR3_ROOT + "/config/application.yml"
VALIDATION_ROOT = HR3_ROOT + "/hr-toolkit-validation/tomcat-state"
DIRECT_PROBE = "http://127.0.0.1:8082/longshine/api/Com/GetCustTag"
FRONTEND_PROBE = "http://127.0.0.1:82/longshine/api/Com/GetCustTag"
EXPECTED_BODY = "peccbj"
STARTED_MARKER = "\u673a\u5668\u7801\u4e0d\u5339\u914d"


def run(client, command, timeout=45, check=True):
    stdin, stdout, stderr = client.exec_command(command, timeout=timeout)
    del stdin
    output = stdout.read().decode("utf-8", "replace")
    error = stderr.read().decode("utf-8", "replace")
    status = stdout.channel.recv_exit_status()
    if check and status != 0:
        raise RuntimeError(error.strip() or "command failed: {}".format(command))
    return status, output, error


def java_pids(client):
    _, output, _ = run(client, "ps -eo pid=,comm=,args=", check=True)
    result = []
    for line in output.splitlines():
        parts = line.strip().split(None, 2)
        if len(parts) != 3 or parts[1] != "java":
            continue
        args = parts[2]
        if "-Dcatalina.base={}".format(TOMCAT_ROOT) not in args:
            continue
        if "org.apache.catalina.startup.Bootstrap start" not in args:
            continue
        result.append(int(parts[0]))
    return result


def port_listening(client):
    status, _, _ = run(
        client,
        "ss -lnt 2>/dev/null | grep -q ':8082[[:space:]]'",
        check=False,
    )
    return status == 0


def http_probe(client, url):
    marker = "__STATUS__"
    command = (
        "curl -sS --max-time 5 --connect-timeout 2 -X POST "
        "-w '\\n{}%{{http_code}}' '{}'"
    ).format(marker, url)
    status, output, error = run(client, command, timeout=8, check=False)
    if status != 0:
        return False, False, "000", error.strip()[:120]
    body, separator, code = output.rpartition("\n" + marker)
    if not separator:
        return False, False, "000", "missing status marker"
    body = body.strip()
    started = code.strip() == "200" and (
        body == EXPECTED_BODY or STARTED_MARKER in body
    )
    licensed = code.strip() == "200" and body == EXPECTED_BODY
    return started, licensed, code.strip(), body[:120]


def snapshot(client):
    pids = java_pids(client)
    connector = port_listening(client)
    app_ready, app_licensed, app_code, app_body = http_probe(client, DIRECT_PROBE)
    frontend_ready, frontend_licensed, frontend_code, frontend_body = http_probe(client, FRONTEND_PROBE)
    if not pids:
        stage = "STOPPED"
    elif not connector:
        stage = "CONTAINER_STARTING"
    elif not app_ready:
        stage = "APPLICATION_STARTING"
    elif not frontend_ready:
        stage = "FRONTEND_PENDING"
    else:
        stage = "READY"
    return {
        "stage": stage,
        "pids": pids,
        "connector": connector,
        "licensed": app_licensed and frontend_licensed,
        "app": "{}:{}".format(app_code, app_body),
        "frontend": "{}:{}".format(frontend_code, frontend_body),
    }


def wait_for(client, accepted, timeout, label):
    deadline = time.time() + timeout
    seen = []
    last = None
    while time.time() < deadline:
        current = snapshot(client)
        signature = (
            current["stage"],
            current["connector"],
            current["app"],
            current["frontend"],
        )
        if signature != last:
            elapsed = int(timeout - max(0, deadline - time.time()))
            print("{} t={}s {}".format(label, elapsed, current))
            seen.append(current["stage"])
            last = signature
        if current["stage"] in accepted:
            return current, seen
        time.sleep(2)
    return snapshot(client), seen


def stop_tomcat(client):
    before = java_pids(client)
    if not before:
        return
    run(client, TOMCAT_ROOT + "/bin/shutdown.sh", timeout=30, check=False)
    deadline = time.time() + 30
    while time.time() < deadline and java_pids(client):
        time.sleep(1)
    remaining = java_pids(client)
    if remaining:
        run(client, "kill -TERM " + " ".join(str(pid) for pid in remaining))
        deadline = time.time() + 15
        while time.time() < deadline and java_pids(client):
            time.sleep(1)
    remaining = java_pids(client)
    if remaining:
        run(client, "kill -KILL " + " ".join(str(pid) for pid in remaining))
    stopped, _ = wait_for(client, {"STOPPED"}, 20, "STOP")
    if stopped["stage"] != "STOPPED":
        raise RuntimeError("hr3 Tomcat did not stop: {}".format(stopped))


def start_tomcat(client):
    status, output, error = run(client, TOMCAT_ROOT + "/bin/startup.sh", timeout=30, check=False)
    if status != 0:
        raise RuntimeError("startup.sh failed: {} {}".format(output.strip(), error.strip()))


def write_exact(sftp, path, data, attrs):
    temporary = path + ".hr-toolkit-validation"
    with sftp.open(temporary, "wb") as stream:
        stream.write(data)
    sftp.chmod(temporary, stat.S_IMODE(attrs.st_mode))
    sftp.chown(temporary, attrs.st_uid, attrs.st_gid)
    if hasattr(sftp, "posix_rename"):
        sftp.posix_rename(temporary, path)
    else:
        sftp.rename(temporary, path)


def main():
    if not CONFIG.startswith(HR3_ROOT + "/") or not TOMCAT_ROOT.startswith(HR3_ROOT + "/"):
        raise RuntimeError("target escaped approved hr3 scope")

    password = getpass.getpass("SSH password for root@{}: ".format(HOST))
    client = paramiko.SSHClient()
    client.set_missing_host_key_policy(paramiko.AutoAddPolicy())
    client.connect(
        HOST,
        username="root",
        password=password,
        timeout=10,
        look_for_keys=False,
        allow_agent=False,
    )

    original = None
    original_sha = None
    attrs = None
    backup_path = None
    try:
        print("BASELINE {}".format(snapshot(client)))
        if snapshot(client)["stage"] != "READY":
            raise RuntimeError("hr3 application must be started before disruptive validation")

        with client.open_sftp() as sftp:
            attrs = sftp.stat(CONFIG)
            with sftp.open(CONFIG, "rb") as stream:
                original = stream.read()
        original_sha = hashlib.sha256(original).hexdigest()
        run(client, "mkdir -p '{}' && chmod 700 '{}'".format(VALIDATION_ROOT, VALIDATION_ROOT))
        backup_path = VALIDATION_ROOT + "/application.yml.original"
        with client.open_sftp() as sftp:
            with sftp.open(backup_path, "wb") as stream:
                stream.write(original)
            sftp.chmod(backup_path, 0o600)

        print("NORMAL_RESTART begin")
        stop_tomcat(client)
        start_tomcat(client)
        healthy, normal_seen = wait_for(client, {"READY"}, 240, "NORMAL")
        if healthy["stage"] != "READY":
            raise RuntimeError("normal hr3 startup failed: {}".format(healthy))
        print("NORMAL_RESTART pass stages={}".format(normal_seen))

        text = original.decode("utf-8")
        matches = re.findall(r"jdbc:dm://[^\s\"']+", text)
        if len(matches) != 1:
            raise RuntimeError("expected one DM JDBC URL, found {}".format(len(matches)))
        broken_url = re.sub(r":5236(?=/)", ":59999", matches[0], count=1)
        if broken_url == matches[0]:
            raise RuntimeError("could not create isolated invalid HR3 database endpoint")
        broken = text.replace(matches[0], broken_url, 1).encode("utf-8")

        print("FAILURE_RESTART begin")
        stop_tomcat(client)
        with client.open_sftp() as sftp:
            write_exact(sftp, CONFIG, broken, attrs)
        start_tomcat(client)
        failed_state, failure_seen = wait_for(
            client,
            {"READY"},
            120,
            "FAILURE",
        )
        if failed_state["stage"] == "READY":
            raise RuntimeError("invalid database configuration unexpectedly became ready")
        if not java_pids(client):
            failure_kind = "PROCESS_EXITED"
        elif not port_listening(client):
            failure_kind = "CONNECTOR_NOT_LISTENING"
        else:
            failure_kind = "APPLICATION_NOT_READY"
        print("FAILURE_RESTART observed kind={} stages={} final={}".format(
            failure_kind, failure_seen, failed_state
        ))
    finally:
        if original is not None and attrs is not None:
            try:
                stop_tomcat(client)
                with client.open_sftp() as sftp:
                    write_exact(sftp, CONFIG, original, attrs)
                if original_sha is None or hashlib.sha256(original).hexdigest() != original_sha:
                    raise RuntimeError("in-memory original configuration changed")
                start_tomcat(client)
                recovered, recovery_seen = wait_for(client, {"READY"}, 300, "RECOVERY")
                print("RECOVERY stages={} final={}".format(recovery_seen, recovered))
                if recovered["stage"] != "READY":
                    raise RuntimeError("hr3 did not recover after exact configuration restore")
                with client.open_sftp() as sftp:
                    with sftp.open(CONFIG, "rb") as stream:
                        restored_sha = hashlib.sha256(stream.read()).hexdigest()
                    if restored_sha != original_sha:
                        raise RuntimeError("restored application.yml checksum mismatch")
                    if backup_path is not None:
                        sftp.remove(backup_path)
                    try:
                        sftp.rmdir(VALIDATION_ROOT)
                    except IOError:
                        pass
                print("PASS hr3 Tomcat normal/failure/recovery validation")
            finally:
                client.close()
        else:
            client.close()


if __name__ == "__main__":
    main()
