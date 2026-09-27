import getpass
import glob
import os
import posixpath
import shlex
import stat
import sys

import paramiko


HOST = "111.228.1.214"
REMOTE_CLASSES = "/app/hr3/hr-toolkit-validation/pty-smoke-20260922"
REMOTE_RUNTIME = "/app/hr3/hr-toolkit-validation/ssh-sftp"
JAVA8 = "/usr/lib/jvm/java-1.8.0-openjdk-1.8.0.492.b09-2.el9_7.x86_64/jre/bin/java"


def run(client, command, timeout=90):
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
        raise RuntimeError("remote command failed with exit {}: {}".format(status, command))
    return output


def main():
    if not REMOTE_RUNTIME.startswith("/app/hr3/hr-toolkit-validation/"):
        raise RuntimeError("remote target escaped the approved hr3 validation area")

    local_root = os.path.dirname(os.path.abspath(__file__))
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

    authorized_keys = None
    authorized_keys_existed = False
    authorized_keys_mode = None
    ssh_directory_existed = False
    home = None
    try:
        account = run(client, "getent passwd appuser").strip().split(":")
        if len(account) < 7:
            raise RuntimeError("cannot resolve appuser account")
        home = account[5]
        ssh_directory = posixpath.join(home, ".ssh")
        authorized_keys_path = posixpath.join(ssh_directory, "authorized_keys")

        run(client, "ss -lnt | grep -q ':22 '")
        run(client, "mkdir -p {}".format(REMOTE_RUNTIME))
        run(client, "chown appuser:appuser {}".format(REMOTE_RUNTIME))
        run(client, "chmod 700 {}".format(REMOTE_RUNTIME))

        with client.open_sftp() as sftp:
            sftp.put(
                os.path.join(local_root, "lib", "jsch-0.2.26.jar"),
                posixpath.join(REMOTE_CLASSES, "jsch.jar"),
            )
            class_directory = os.path.join(local_root, "build", "com", "hrtoolkit", "spike")
            for local_path in glob.glob(os.path.join(class_directory, "SshSftpSmokeTest*.class")):
                sftp.put(
                    local_path,
                    posixpath.join(
                        REMOTE_CLASSES,
                        "com/hrtoolkit/spike",
                        os.path.basename(local_path),
                    ),
                )

        private_key = posixpath.join(REMOTE_RUNTIME, "id_rsa")
        public_key = posixpath.join(REMOTE_RUNTIME, "id_rsa.pub")
        classpath = REMOTE_CLASSES + ":" + posixpath.join(REMOTE_CLASSES, "jsch.jar")
        generate = [
            "runuser", "-u", "appuser", "--", JAVA8,
            "-Djava.io.tmpdir=" + REMOTE_RUNTIME,
            "-cp", classpath,
            "com.hrtoolkit.spike.SshSftpSmokeTest",
            "generate", private_key, public_key,
        ]
        run(client, " ".join(shlex.quote(value) for value in generate))

        with client.open_sftp() as sftp:
            try:
                sftp.stat(ssh_directory)
                ssh_directory_existed = True
            except IOError:
                ssh_directory_existed = False
            with sftp.open(public_key, "rb") as stream:
                public_line = stream.read().decode("ascii").strip()
            try:
                attributes = sftp.stat(authorized_keys_path)
                authorized_keys_existed = True
                authorized_keys_mode = stat.S_IMODE(attributes.st_mode)
                with sftp.open(authorized_keys_path, "rb") as stream:
                    authorized_keys = stream.read()
            except IOError:
                authorized_keys = b""

        run(client, "mkdir -p {}".format(shlex.quote(ssh_directory)))
        run(client, "chown appuser:appuser {}".format(shlex.quote(ssh_directory)))
        run(client, "chmod 700 {}".format(shlex.quote(ssh_directory)))
        content = authorized_keys
        if content and not content.endswith(b"\n"):
            content += b"\n"
        content += public_line.encode("ascii") + b"\n"
        with client.open_sftp() as sftp:
            with sftp.open(authorized_keys_path, "wb") as stream:
                stream.write(content)
        run(client, "chown appuser:appuser {}".format(shlex.quote(authorized_keys_path)))
        run(client, "chmod 600 {}".format(shlex.quote(authorized_keys_path)))

        verify = [
            "timeout", "--signal=TERM", "--kill-after=5s", "120s",
            "runuser", "-u", "appuser", "--", JAVA8,
            "-Djava.io.tmpdir=" + REMOTE_RUNTIME,
            "-cp", classpath,
            "com.hrtoolkit.spike.SshSftpSmokeTest",
            "127.0.0.1", "22", "appuser", private_key, REMOTE_RUNTIME,
        ]
        run(client, " ".join(shlex.quote(value) for value in verify), timeout=150)
        print("PASS hr3 appuser Java SSH/SFTP validation")
    finally:
        if home is not None:
            ssh_directory = posixpath.join(home, ".ssh")
            authorized_keys_path = posixpath.join(ssh_directory, "authorized_keys")
            with client.open_sftp() as sftp:
                if authorized_keys_existed:
                    with sftp.open(authorized_keys_path, "wb") as stream:
                        stream.write(authorized_keys or b"")
                    if authorized_keys_mode is not None:
                        sftp.chmod(authorized_keys_path, authorized_keys_mode)
                else:
                    try:
                        sftp.remove(authorized_keys_path)
                    except IOError:
                        pass
                    if not ssh_directory_existed:
                        try:
                            sftp.rmdir(ssh_directory)
                        except IOError:
                            pass
                for name in ("id_rsa", "id_rsa.pub"):
                    try:
                        sftp.remove(posixpath.join(REMOTE_RUNTIME, name))
                    except IOError:
                        pass
                for name in ("failed.bin.part", "payload.bin.part", "payload.bin", "payload-renamed.bin"):
                    try:
                        sftp.remove(posixpath.join(REMOTE_RUNTIME, name))
                    except IOError:
                        pass
                try:
                    for entry in sftp.listdir_attr(REMOTE_RUNTIME):
                        if not entry.filename.startswith("hr-toolkit-sftp-") or not stat.S_ISDIR(entry.st_mode):
                            continue
                        child = posixpath.join(REMOTE_RUNTIME, entry.filename)
                        for child_entry in sftp.listdir_attr(child):
                            if child_entry.filename not in ("upload.bin", "download.bin"):
                                raise RuntimeError(
                                    "refusing to remove unexpected SFTP residual {}".format(
                                        child_entry.filename
                                    )
                                )
                            sftp.remove(posixpath.join(child, child_entry.filename))
                        sftp.rmdir(child)
                except IOError:
                    pass
                try:
                    for entry in sftp.listdir_attr(REMOTE_RUNTIME):
                        if stat.S_ISREG(entry.st_mode):
                            raise RuntimeError(
                                "refusing to remove non-key residual file {}".format(entry.filename)
                            )
                    sftp.rmdir(REMOTE_RUNTIME)
                except IOError:
                    pass
        client.close()


if __name__ == "__main__":
    main()
