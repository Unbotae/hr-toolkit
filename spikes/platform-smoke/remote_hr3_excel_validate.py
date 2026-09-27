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
JARS = (
    "poi-5.5.1.jar",
    "poi-ooxml-5.5.1.jar",
    "poi-ooxml-lite-5.5.1.jar",
    "xmlbeans-5.3.0.jar",
    "commons-compress-1.28.0.jar",
    "commons-io-2.21.0.jar",
    "curvesapi-1.08.jar",
    "log4j-api-2.24.3.jar",
    "log4j-core-2.24.3.jar",
    "commons-collections4-4.5.0.jar",
    "commons-codec-1.20.0.jar",
    "commons-math3-3.6.1.jar",
    "SparseBitSet-1.3.jar",
)


def run(client, command, timeout=180):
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
        with client.open_sftp() as sftp:
            for jar in JARS:
                sftp.put(
                    os.path.join(local_root, "lib", jar),
                    posixpath.join(REMOTE_ROOT, jar),
                )
            class_directory = os.path.join(local_root, "build", "com", "hrtoolkit", "spike")
            for local_path in glob.glob(os.path.join(class_directory, "StreamingExcelExportTest*.class")):
                sftp.put(
                    local_path,
                    posixpath.join(
                        REMOTE_ROOT,
                        "com/hrtoolkit/spike",
                        os.path.basename(local_path),
                    ),
                )
        classpath = ":".join([REMOTE_ROOT] + [posixpath.join(REMOTE_ROOT, jar) for jar in JARS])
        command = [
            "runuser", "-u", "appuser", "--", JAVA8,
            "-Xmx128m",
            "-Djava.io.tmpdir=" + posixpath.join(RUNTIME_ROOT, "tmp"),
            "-Djava.awt.headless=true",
            "-cp", classpath,
            "com.hrtoolkit.spike.StreamingExcelExportTest",
        ]
        run(client, " ".join(shlex.quote(value) for value in command), timeout=240)
        run(
            client,
            "test -z \"$(find '{}' -maxdepth 2 -name 'hr-toolkit-excel-*' -print -quit)\"".format(
                RUNTIME_ROOT
            ),
        )
        print("PASS hr3 appuser streaming Excel validation")
    finally:
        client.close()


if __name__ == "__main__":
    main()
