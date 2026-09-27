import getpass
import glob
import os
import posixpath
import stat
import sys

import paramiko


HOST = "111.228.1.214"
REMOTE_ROOT = "/app/hr3/hr-toolkit-validation/pty-smoke-20260922"
JAVA8 = "/usr/lib/jvm/java-1.8.0-openjdk-1.8.0.492.b09-2.el9_7.x86_64/jre/bin/java"


def remote_exec(client, command):
    stdin, stdout, stderr = client.exec_command(command, timeout=30)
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


def cleanup_legacy_sqlite_temp(client):
    prefix = "hr-toolkit-sqlite-spike-"
    with client.open_sftp() as sftp:
        for entry in sftp.listdir_attr("/tmp"):
            if not entry.filename.startswith(prefix) or not stat.S_ISDIR(entry.st_mode):
                continue
            directory = posixpath.join("/tmp", entry.filename)
            children = sftp.listdir(directory)
            if any(name != "state.db" for name in children):
                raise RuntimeError("refusing to clean unexpected files in {}".format(directory))
            for name in children:
                sftp.remove(posixpath.join(directory, name))
            sftp.rmdir(directory)
            print("cleaned legacy spike directory {}".format(directory))


def main():
    local_root = os.path.dirname(os.path.abspath(__file__))
    files = {
        "lib/pty4j-0.12.10-jdk8.jar": "pty4j.jar",
        "lib/pty4j-purejavacomm.jar": "purejavacomm.jar",
        "lib/jetbrains-annotations.jar": "annotations.jar",
        "lib/slf4j-api-1.7.36.jar": "slf4j-api.jar",
        "lib/slf4j-nop-1.7.36.jar": "slf4j-nop.jar",
        "lib/jna-5.12.1.jar": "jna.jar",
        "lib/jna-platform-5.12.1.jar": "jna-platform.jar",
        "lib/netty-common.jar": "netty-common.jar",
        "lib/netty-buffer.jar": "netty-buffer.jar",
        "lib/netty-transport.jar": "netty-transport.jar",
        "lib/netty-resolver.jar": "netty-resolver.jar",
        "lib/netty-codec.jar": "netty-codec.jar",
        "lib/netty-handler.jar": "netty-handler.jar",
        "lib/netty-codec-http.jar": "netty-codec-http.jar",
        "lib/sqlite-jdbc.jar": "sqlite-jdbc.jar",
        "lib/slf4j-api.jar": "slf4j-api-2.jar",
        "lib/slf4j-nop.jar": "slf4j-nop-2.jar",
    }

    if not REMOTE_ROOT.startswith("/app/hr3/hr-toolkit-validation/"):
        raise RuntimeError("remote target escaped the approved hr3 validation area")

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
        cleanup_legacy_sqlite_temp(client)
        remote_exec(
            client,
            "test -d /app/hr3 && test -x {0} && mkdir -p {1}/com/hrtoolkit/spike {1}/tmp".format(
                JAVA8, REMOTE_ROOT
            ),
        )

        with client.open_sftp() as sftp:
            for local_name, remote_name in files.items():
                local_path = os.path.join(local_root, *local_name.split("/"))
                remote_path = posixpath.join(REMOTE_ROOT, remote_name)
                sftp.put(local_path, remote_path)

            class_dir = os.path.join(local_root, "build", "com", "hrtoolkit", "spike")
            for local_path in glob.glob(os.path.join(class_dir, "*.class")):
                remote_path = posixpath.join(
                    REMOTE_ROOT, "com/hrtoolkit/spike", os.path.basename(local_path)
                )
                sftp.put(local_path, remote_path)

        pty_classpath = ":".join(
            [
                REMOTE_ROOT,
                posixpath.join(REMOTE_ROOT, "pty4j.jar"),
                posixpath.join(REMOTE_ROOT, "purejavacomm.jar"),
                posixpath.join(REMOTE_ROOT, "annotations.jar"),
                posixpath.join(REMOTE_ROOT, "slf4j-api.jar"),
                posixpath.join(REMOTE_ROOT, "slf4j-nop.jar"),
                posixpath.join(REMOTE_ROOT, "jna.jar"),
                posixpath.join(REMOTE_ROOT, "jna-platform.jar"),
                posixpath.join(REMOTE_ROOT, "netty-common.jar"),
                posixpath.join(REMOTE_ROOT, "netty-buffer.jar"),
                posixpath.join(REMOTE_ROOT, "netty-transport.jar"),
                posixpath.join(REMOTE_ROOT, "netty-resolver.jar"),
                posixpath.join(REMOTE_ROOT, "netty-codec.jar"),
                posixpath.join(REMOTE_ROOT, "netty-handler.jar"),
                posixpath.join(REMOTE_ROOT, "netty-codec-http.jar"),
            ]
        )
        platform_classpath = ":".join(
            [
                REMOTE_ROOT,
                posixpath.join(REMOTE_ROOT, "netty-common.jar"),
                posixpath.join(REMOTE_ROOT, "netty-buffer.jar"),
                posixpath.join(REMOTE_ROOT, "netty-transport.jar"),
                posixpath.join(REMOTE_ROOT, "netty-resolver.jar"),
                posixpath.join(REMOTE_ROOT, "netty-codec.jar"),
                posixpath.join(REMOTE_ROOT, "netty-handler.jar"),
                posixpath.join(REMOTE_ROOT, "netty-codec-http.jar"),
                posixpath.join(REMOTE_ROOT, "sqlite-jdbc.jar"),
                posixpath.join(REMOTE_ROOT, "slf4j-api-2.jar"),
                posixpath.join(REMOTE_ROOT, "slf4j-nop-2.jar"),
            ]
        )
        remote_exec(client, "{} -version 2>&1".format(JAVA8))
        remote_exec(
            client,
            "cd {0} && {1} -Djava.io.tmpdir={0}/tmp -cp '{2}' com.hrtoolkit.spike.PlatformSmokeTest".format(
                REMOTE_ROOT, JAVA8, platform_classpath
            ),
        )
        remote_exec(
            client,
            "cd {0} && {1} -cp '{2}' com.hrtoolkit.spike.PseudoTerminalSmokeTest".format(
                REMOTE_ROOT, JAVA8, pty_classpath
            ),
        )
        remote_exec(
            client,
            "cd {0} && {1} -cp '{2}' com.hrtoolkit.spike.LinuxPseudoTerminalBehaviorTest".format(
                REMOTE_ROOT, JAVA8, pty_classpath
            ),
        )
        remote_exec(
            client,
            "cd {0} && {1} -cp '{2}' com.hrtoolkit.spike.WebSocketPtyBridgeTest".format(
                REMOTE_ROOT, JAVA8, pty_classpath
            ),
        )
        remote_exec(
            client,
            "find {0} -maxdepth 1 -type f -printf '%f %s bytes\\n' | sort".format(
                REMOTE_ROOT
            ),
        )
    finally:
        client.close()


if __name__ == "__main__":
    main()
