import getpass

import paramiko


HOST = "111.228.1.214"
TARGETS = (
    ("application.yml", "/app/hr3/config/application.yml"),
    ("application logs", "/app/hr3/log_path"),
    ("tomcat startup", "/app/hr3/tomcat/bin/startup.sh"),
    ("tomcat shutdown", "/app/hr3/tomcat/bin/shutdown.sh"),
    ("tomcat webapps", "/app/hr3/tomcat/webapps"),
    ("frontend", "/app/hr3/webapp/webapp"),
)


def status(client, command):
    stdin, stdout, stderr = client.exec_command(command, timeout=15)
    del stdin
    stdout.read()
    stderr.read()
    return stdout.channel.recv_exit_status()


def output(client, command):
    stdin, stdout, stderr = client.exec_command(command, timeout=15)
    del stdin
    value = stdout.read().decode("utf-8", "replace").strip()
    error = stderr.read().decode("utf-8", "replace").strip()
    code = stdout.channel.recv_exit_status()
    if code != 0:
        raise RuntimeError(error or "remote probe failed")
    return value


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
        for label, path in TARGETS:
            readable = status(client, "runuser -u appuser -- test -r {}".format(path)) == 0
            writable = status(client, "runuser -u appuser -- test -w {}".format(path)) == 0
            executable = status(client, "runuser -u appuser -- test -x {}".format(path)) == 0
            print("{} read={} write={} execute={}".format(
                label, readable, writable, executable
            ))
        pid = output(
            client,
            "pgrep -f '^/usr/lib/jvm/.*/bin/java .*Dcatalina.base=/app/hr3/tomcat .*Bootstrap start$'",
        ).splitlines()[0]
        can_signal = status(client, "runuser -u appuser -- kill -0 {}".format(pid)) == 0
        print("tomcat pid={} appuserCanSignal={}".format(pid, can_signal))
    finally:
        client.close()


if __name__ == "__main__":
    main()
