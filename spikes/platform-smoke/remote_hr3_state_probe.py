import getpass
import hashlib
import json
import re

import paramiko


HOST = "111.228.1.214"
HR3_ROOT = "/app/hr3"
TOMCAT_ROOT = HR3_ROOT + "/tomcat"
DIRECT_APP_PORT = 8082
NGINX_PORTS = (80, 81, 82, 83, 84)
PATHS = ("/", "/hr3/", "/longshine/")


def run(client, command, timeout=20):
    stdin, stdout, stderr = client.exec_command(command, timeout=timeout)
    del stdin
    value = stdout.read().decode("utf-8", "replace")
    error = stderr.read().decode("utf-8", "replace")
    status = stdout.channel.recv_exit_status()
    if status != 0:
        raise RuntimeError(error.strip() or "remote probe failed")
    return value


def curl(client, url, method="GET"):
    marker = "__HR_TOOLKIT_STATUS__"
    command = [
        "curl", "-sS", "--max-time", "8", "--connect-timeout", "3",
        "-X", method, "-w", "\\n" + marker + "%{http_code}", url,
    ]
    quoted = " ".join("'{}'".format(value.replace("'", "'\\''")) for value in command)
    try:
        output = run(client, quoted, timeout=12)
    except RuntimeError as exc:
        return {"status": "000", "error": str(exc)[:160]}
    body, separator, status = output.rpartition("\n" + marker)
    if not separator:
        return {"status": "000", "error": "missing curl status marker"}
    compact = re.sub(r"\s+", " ", body).strip()
    title = ""
    title_match = re.search(r"<title[^>]*>(.*?)</title>", body, re.I | re.S)
    if title_match:
        title = re.sub(r"\s+", " ", title_match.group(1)).strip()[:120]
    return {
        "status": status.strip(),
        "bytes": len(body.encode("utf-8")),
        "sha256": hashlib.sha256(body.encode("utf-8")).hexdigest()[:16],
        "title": title,
        "sample": compact[:160],
    }


def main():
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
    try:
        identity = run(client, "hostname; uname -m; date '+%F %T %z'").splitlines()
        print("TARGET " + " | ".join(identity))

        process = run(
            client,
            "ps -eo pid=,comm=,args= | grep '[D]catalina.base=/app/hr3/tomcat' || true",
        ).strip()
        print("HR3_TOMCAT " + (process if process else "NOT_FOUND"))

        listeners = run(
            client,
            "ss -lntp 2>/dev/null | grep -E ':(80|81|82|83|84|8082|8007|9999)[[:space:]]' || true",
        ).strip()
        print("LISTENERS")
        print(listeners if listeners else "NONE")

        direct = curl(
            client,
            "http://127.0.0.1:{}/longshine/api/Com/GetCustTag".format(DIRECT_APP_PORT),
            method="POST",
        )
        print("DIRECT_APP " + json.dumps(direct, ensure_ascii=False, sort_keys=True))

        for port in NGINX_PORTS:
            for path in PATHS:
                result = curl(client, "http://127.0.0.1:{}{}".format(port, path))
                if result.get("status") != "000":
                    print(
                        "FRONTEND port={} path={} {}".format(
                            port,
                            path,
                            json.dumps(result, ensure_ascii=False, sort_keys=True),
                        )
                    )
            business = curl(
                client,
                "http://127.0.0.1:{}/longshine/api/Com/GetCustTag".format(port),
                method="POST",
            )
            print(
                "BUSINESS port={} {}".format(
                    port,
                    json.dumps(business, ensure_ascii=False, sort_keys=True),
                )
            )

        residue = run(
            client,
            "printf 'processes='; ps -eo pid,args | grep '[c]om.hrtoolkit.spike' || true; "
            "printf '\\nssh_dir='; test -e /app/hr3/hr-toolkit-validation/ssh-sftp && echo present || echo absent; "
            "printf 'tomcat_state_dir='; test -e /app/hr3/hr-toolkit-validation/tomcat-state && echo present || echo absent; "
            "printf 'auth_marker='; grep -c 'hr-toolkit-validation' /home/appuser/.ssh/authorized_keys 2>/dev/null || true; "
            "printf 'transfer_parts='; find /app/hr3/hr-toolkit-validation -maxdepth 3 -type f -name '*.part' 2>/dev/null | wc -l; "
            "printf 'redis_hr3='; ps -eo pid,args | grep '[r]edis-server 127.0.0.1:6381' || true; "
            "printf 'dm_5236='; ss -lnt 2>/dev/null | grep -c ':5236[[:space:]]' || true",
        ).strip()
        print("RESIDUE")
        print(residue)
    finally:
        client.close()


if __name__ == "__main__":
    main()
