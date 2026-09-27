import getpass
import glob
import os
import posixpath
import shlex
import sys

import paramiko


HOST = "111.228.1.214"
REMOTE_ROOT = "/app/hr3/hr-toolkit-validation/pty-smoke-20260922"
RUNTIME_ROOT = "/app/hr3/hr-toolkit-validation/appuser-runtime"
JAVA8 = "/usr/lib/jvm/java-1.8.0-openjdk-1.8.0.492.b09-2.el9_7.x86_64/jre/bin/java"


def run(client, command, timeout=120):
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
        local_root = os.path.dirname(os.path.abspath(__file__))
        class_directory = os.path.join(local_root, "build", "com", "hrtoolkit", "spike")
        with client.open_sftp() as sftp:
            for pattern in ("StreamingTransferServer*.class", "StreamingTransferTest*.class"):
                for local_path in glob.glob(os.path.join(class_directory, pattern)):
                    sftp.put(
                        local_path,
                        posixpath.join(
                            REMOTE_ROOT,
                            "com/hrtoolkit/spike",
                            os.path.basename(local_path),
                        ),
                    )
        classpath = ":".join(
            [
                REMOTE_ROOT,
                posixpath.join(REMOTE_ROOT, "netty-common.jar"),
                posixpath.join(REMOTE_ROOT, "netty-buffer.jar"),
                posixpath.join(REMOTE_ROOT, "netty-transport.jar"),
                posixpath.join(REMOTE_ROOT, "netty-resolver.jar"),
                posixpath.join(REMOTE_ROOT, "netty-codec.jar"),
                posixpath.join(REMOTE_ROOT, "netty-handler.jar"),
                posixpath.join(REMOTE_ROOT, "netty-codec-http.jar"),
            ]
        )
        command = [
            "runuser", "-u", "appuser", "--", JAVA8,
            "-Xmx64m",
            "-Djava.io.tmpdir=" + posixpath.join(RUNTIME_ROOT, "tmp"),
            "-cp", classpath,
            "com.hrtoolkit.spike.StreamingTransferTest",
            str(64 * 1024 * 1024),
        ]
        run(client, " ".join(shlex.quote(value) for value in command), timeout=180)
        run(
            client,
            "test -z \"$(find '{}' -maxdepth 2 -type f -name '*.part' -print -quit)\"".format(
                RUNTIME_ROOT
            ),
        )
        print("PASS hr3 appuser slow-connection streaming validation")
    finally:
        client.close()


if __name__ == "__main__":
    main()
