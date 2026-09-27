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
BLOCKED_PTY_ROOT = "/app/hr3/hr-toolkit-validation/root-only-pty"
BLOCKED_TMP_ROOT = "/app/hr3/hr-toolkit-validation/root-only-tmp"
READ_ONLY_WORK = "/app/hr3/hr-toolkit-validation/appuser-readonly-work"
JAVA8 = "/usr/lib/jvm/java-1.8.0-openjdk-1.8.0.492.b09-2.el9_7.x86_64/jre/bin/java"


def run(client, command, expected_status=0, timeout=45):
    stdin, stdout, stderr = client.exec_command(command, timeout=timeout)
    del stdin
    output = stdout.read().decode("utf-8", "replace")
    error = stderr.read().decode("utf-8", "replace")
    status = stdout.channel.recv_exit_status()
    if output:
        print(output.rstrip())
    if error:
        print(error.rstrip(), file=sys.stderr)
    if status != expected_status:
        raise RuntimeError(
            "remote command returned {}, expected {}: {}".format(
                status, expected_status, command
            )
        )
    return output + error


def appuser_java(
    classpath,
    class_name,
    pty_root,
    working_directory,
    java_tmp,
    jvm_args=None,
    program_args=None,
):
    jvm_args = jvm_args or []
    program_args = program_args or []
    arguments = [
        "runuser",
        "-u",
        "appuser",
        "--",
        JAVA8,
    ] + jvm_args + [
        "-Djava.io.tmpdir={}".format(java_tmp),
        "-Dpty4j.tmpdir={}".format(pty_root),
        "-cp",
        classpath,
        class_name,
    ] + program_args
    return "cd {} && {}".format(
        shlex.quote(working_directory),
        " ".join(shlex.quote(value) for value in arguments),
    )


def main():
    if not RUNTIME_ROOT.startswith("/app/hr3/hr-toolkit-validation/"):
        raise RuntimeError("runtime target escaped the approved hr3 validation area")
    if not BLOCKED_PTY_ROOT.startswith("/app/hr3/hr-toolkit-validation/"):
        raise RuntimeError("blocked target escaped the approved hr3 validation area")
    if not BLOCKED_TMP_ROOT.startswith("/app/hr3/hr-toolkit-validation/"):
        raise RuntimeError("blocked temp target escaped the approved hr3 validation area")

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
        run(client, "test -d /app/hr3 && test -x {}".format(JAVA8))
        run(client, "test -r {}/pty4j.jar".format(REMOTE_ROOT))
        with client.open_sftp() as sftp:
            class_directory = os.path.join(
                os.path.dirname(os.path.abspath(__file__)),
                "build",
                "com",
                "hrtoolkit",
                "spike",
            )
            for local_path in glob.glob(os.path.join(class_directory, "*.class")):
                remote_path = posixpath.join(
                    REMOTE_ROOT,
                    "com/hrtoolkit/spike",
                    os.path.basename(local_path),
                )
                sftp.put(local_path, remote_path)
        run(client, "mkdir -p {0}/tmp {0}/pty {0}/work".format(RUNTIME_ROOT))
        run(client, "chown -R appuser:appuser {}".format(RUNTIME_ROOT))
        run(client, "chmod 700 {0} {0}/tmp {0}/pty {0}/work".format(RUNTIME_ROOT))
        run(client, "mkdir -p {}".format(BLOCKED_PTY_ROOT))
        run(client, "chown root:root {}".format(BLOCKED_PTY_ROOT))
        run(client, "chmod 700 {}".format(BLOCKED_PTY_ROOT))
        run(client, "mkdir -p {}".format(BLOCKED_TMP_ROOT))
        run(client, "chown root:root {}".format(BLOCKED_TMP_ROOT))
        run(client, "chmod 700 {}".format(BLOCKED_TMP_ROOT))
        run(client, "mkdir -p {}".format(READ_ONLY_WORK))
        run(client, "chown root:root {}".format(READ_ONLY_WORK))
        run(client, "chmod 755 {}".format(READ_ONLY_WORK))

        print("== target identity and mount flags ==")
        run(client, "runuser -u appuser -- id")
        run(client, "findmnt -no TARGET,FSTYPE,OPTIONS -T {}".format(RUNTIME_ROOT))

        print("== appuser positive path ==")
        run(
            client,
            appuser_java(
                platform_classpath,
                "com.hrtoolkit.spike.PlatformSmokeTest",
                posixpath.join(RUNTIME_ROOT, "pty"),
                posixpath.join(RUNTIME_ROOT, "work"),
                posixpath.join(RUNTIME_ROOT, "tmp"),
            ),
        )
        run(
            client,
            appuser_java(
                platform_classpath,
                "com.hrtoolkit.spike.SQLiteResilienceTest",
                posixpath.join(RUNTIME_ROOT, "pty"),
                posixpath.join(RUNTIME_ROOT, "work"),
                posixpath.join(RUNTIME_ROOT, "tmp"),
            ),
        )
        for test_class in (
            "com.hrtoolkit.spike.PseudoTerminalSmokeTest",
            "com.hrtoolkit.spike.LinuxPseudoTerminalBehaviorTest",
            "com.hrtoolkit.spike.WebSocketPtyBridgeTest",
            "com.hrtoolkit.spike.WebSocketPtyLifecycleTest",
        ):
            run(
                client,
                appuser_java(
                    pty_classpath,
                    test_class,
                    posixpath.join(RUNTIME_ROOT, "pty"),
                    posixpath.join(RUNTIME_ROOT, "work"),
                    posixpath.join(RUNTIME_ROOT, "tmp"),
                ),
            )

        print("== 1.5 GiB streaming upload and download with 64 MiB heap ==")
        run(client, "df -Pk {}".format(RUNTIME_ROOT))
        run(
            client,
            appuser_java(
                platform_classpath,
                "com.hrtoolkit.spike.StreamingTransferTest",
                posixpath.join(RUNTIME_ROOT, "pty"),
                posixpath.join(RUNTIME_ROOT, "work"),
                posixpath.join(RUNTIME_ROOT, "tmp"),
                jvm_args=["-Xmx64m"],
                program_args=["1610612736"],
            ),
            timeout=600,
        )

        print("== non-writable current directory with explicit runtime roots ==")
        run(client, "runuser -u appuser -- test ! -w {}".format(READ_ONLY_WORK))
        run(
            client,
            appuser_java(
                pty_classpath,
                "com.hrtoolkit.spike.PseudoTerminalSmokeTest",
                posixpath.join(RUNTIME_ROOT, "pty"),
                READ_ONLY_WORK,
                posixpath.join(RUNTIME_ROOT, "tmp"),
            ),
        )

        print("== explicit unwritable PTY root ==")
        blocked_output = run(
            client,
            appuser_java(
                pty_classpath,
                "com.hrtoolkit.spike.PseudoTerminalSmokeTest",
                BLOCKED_PTY_ROOT,
                posixpath.join(RUNTIME_ROOT, "work"),
                posixpath.join(RUNTIME_ROOT, "tmp"),
            ),
            expected_status=1,
        )
        failure_markers = (
            "Cannot extract pty4j native",
            "Permission denied",
            "AccessDeniedException",
            "IllegalStateException",
        )
        if not any(marker in blocked_output for marker in failure_markers):
            raise RuntimeError("PTY failure did not explain the directory permission problem")

        print("== explicit unwritable Java temp root ==")
        blocked_tmp_output = run(
            client,
            appuser_java(
                platform_classpath,
                "com.hrtoolkit.spike.PlatformSmokeTest",
                posixpath.join(RUNTIME_ROOT, "pty"),
                posixpath.join(RUNTIME_ROOT, "work"),
                BLOCKED_TMP_ROOT,
            ),
            expected_status=1,
        )
        if not any(marker in blocked_tmp_output for marker in ("Permission denied", "AccessDeniedException")):
            raise RuntimeError("Java temp failure did not explain the directory permission problem")

        print("== recovery after correcting PTY root ==")
        run(
            client,
            appuser_java(
                pty_classpath,
                "com.hrtoolkit.spike.PseudoTerminalSmokeTest",
                posixpath.join(RUNTIME_ROOT, "pty"),
                posixpath.join(RUNTIME_ROOT, "work"),
                posixpath.join(RUNTIME_ROOT, "tmp"),
            ),
        )
        run(
            client,
            appuser_java(
                platform_classpath,
                "com.hrtoolkit.spike.PlatformSmokeTest",
                posixpath.join(RUNTIME_ROOT, "pty"),
                posixpath.join(RUNTIME_ROOT, "work"),
                posixpath.join(RUNTIME_ROOT, "tmp"),
            ),
        )

        print("== extraction ownership and boundary ==")
        ownership = run(
            client,
            "find {0}/pty -maxdepth 3 -printf '%u:%g %m %p\\n' | sort".format(
                RUNTIME_ROOT
            ),
        )
        if "root:" in ownership:
            raise RuntimeError("PTY runtime contains root-owned files")
        run(client, "test -z \"$(find {0} -maxdepth 1 -type f -print -quit)\"".format(BLOCKED_PTY_ROOT))
        run(client, "test -z \"$(find {0} -maxdepth 1 -type f -print -quit)\"".format(BLOCKED_TMP_ROOT))
        print("PASS appuser restricted-directory validation")
    finally:
        client.close()


if __name__ == "__main__":
    main()
