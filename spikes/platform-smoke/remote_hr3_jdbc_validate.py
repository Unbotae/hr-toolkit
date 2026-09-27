import getpass
import glob
import os
import posixpath
import shlex
import sys

import paramiko


HOST = "111.228.1.214"
REMOTE_ROOT = "/app/hr3/hr-toolkit-validation/pty-smoke-20260922"
JAVA8 = "/usr/lib/jvm/java-1.8.0-openjdk-1.8.0.492.b09-2.el9_7.x86_64/jre/bin/java"
APPLICATION_YML = "/app/hr3/config/application.yml"


def run(client, command, timeout=45):
    stdin, stdout, stderr = client.exec_command(command, timeout=timeout)
    del stdin
    output = stdout.read().decode("utf-8", "replace")
    error = stderr.read().decode("utf-8", "replace")
    status = stdout.channel.recv_exit_status()
    if output:
        print(output.rstrip())
    if error:
        print(error.rstrip(), file=sys.stderr)
    if status != 0:
        raise RuntimeError("remote command failed with exit {}".format(status))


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
        run(client, "test -r {}".format(APPLICATION_YML))
        local_root = os.path.dirname(os.path.abspath(__file__))
        files = {
            "lib/snakeyaml.jar": "snakeyaml.jar",
            "lib/dmjdbc.jar": "dmjdbc.jar",
            "lib/mysql-connector.jar": "mysql-connector.jar",
            "lib/jedis.jar": "jedis.jar",
            "lib/commons-pool2.jar": "commons-pool2.jar",
        }
        with client.open_sftp() as sftp:
            for local_name, remote_name in files.items():
                sftp.put(
                    os.path.join(local_root, *local_name.split("/")),
                    posixpath.join(REMOTE_ROOT, remote_name),
                )
            class_directory = os.path.join(local_root, "build", "com", "hrtoolkit", "spike")
            for local_path in glob.glob(os.path.join(class_directory, "JdbcDriverIsolationTest*.class")):
                sftp.put(
                    local_path,
                    posixpath.join(
                        REMOTE_ROOT,
                        "com/hrtoolkit/spike",
                        os.path.basename(local_path),
                    ),
                )
            for local_path in glob.glob(os.path.join(class_directory, "RedisConfigProbeTest*.class")):
                sftp.put(
                    local_path,
                    posixpath.join(
                        REMOTE_ROOT,
                        "com/hrtoolkit/spike",
                        os.path.basename(local_path),
                    ),
                )

        dm_jar = posixpath.join(REMOTE_ROOT, "dmjdbc.jar")
        mysql_jar = posixpath.join(REMOTE_ROOT, "mysql-connector.jar")
        classpath = ":".join(
            [REMOTE_ROOT, posixpath.join(REMOTE_ROOT, "snakeyaml.jar")]
        )
        command = [
            "runuser", "-u", "appuser", "--", JAVA8,
            "-cp", classpath,
            "com.hrtoolkit.spike.JdbcDriverIsolationTest",
            dm_jar, mysql_jar, APPLICATION_YML,
        ]
        run(client, " ".join(shlex.quote(value) for value in command), timeout=60)
        redis_classpath = ":".join(
            [
                REMOTE_ROOT,
                posixpath.join(REMOTE_ROOT, "snakeyaml.jar"),
                posixpath.join(REMOTE_ROOT, "jedis.jar"),
                posixpath.join(REMOTE_ROOT, "commons-pool2.jar"),
                posixpath.join(REMOTE_ROOT, "slf4j-api.jar"),
                posixpath.join(REMOTE_ROOT, "slf4j-nop.jar"),
            ]
        )
        redis_command = [
            "runuser", "-u", "appuser", "--", JAVA8,
            "-cp", redis_classpath,
            "com.hrtoolkit.spike.RedisConfigProbeTest",
            APPLICATION_YML,
        ]
        run(client, " ".join(shlex.quote(value) for value in redis_command), timeout=60)
    finally:
        client.close()


if __name__ == "__main__":
    main()
