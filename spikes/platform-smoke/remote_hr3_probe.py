import getpass
import sys

import paramiko


HOST = "111.228.1.214"
TARGET = "/app/hr3"


def run(client, label, command):
    stdin, stdout, stderr = client.exec_command(command, timeout=20)
    del stdin
    output = stdout.read().decode("utf-8", "replace")
    error = stderr.read().decode("utf-8", "replace")
    status = stdout.channel.recv_exit_status()
    print("=== {} (exit {}) ===".format(label, status))
    if output:
        print(output.rstrip())
    if error:
        print(error.rstrip(), file=sys.stderr)
    if status != 0:
        raise RuntimeError("remote probe failed: {}".format(label))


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
        run(client, "identity", "hostname; id; uname -a; java -version 2>&1")
        run(
            client,
            "hr3 target",
            "test -d {0} && readlink -f {0} && stat -c '%U:%G %a %F' {0}".format(TARGET),
        )
        run(
            client,
            "hr3 inventory",
            "find {0} -mindepth 1 -maxdepth 2 -printf '%y %p\\n' 2>/dev/null | sort | head -80".format(TARGET),
        )
        run(
            client,
            "hr3 processes",
            "ps -eo pid,user,args | grep '[\\/]app/hr3' || true",
        )
    finally:
        client.close()


if __name__ == "__main__":
    main()
