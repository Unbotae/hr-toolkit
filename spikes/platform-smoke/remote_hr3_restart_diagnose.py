import argparse
import getpass
import hashlib
import os
import re

import paramiko


HOST = "111.228.1.214"
CONFIG = "/app/hr3/config/application.yml"
BACKUP = "/app/hr3/hr-toolkit-validation/tomcat-state/application.yml.original"
CATALINA = "/app/hr3/tomcat/logs/catalina.out"
CATALINA_DAILY = "/app/hr3/tomcat/logs/catalina.2026-09-22.log"
LOCALHOST_DAILY = "/app/hr3/tomcat/logs/localhost.2026-09-22.log"


def run(client, command, timeout=30):
    stdin, stdout, stderr = client.exec_command(command, timeout=timeout)
    del stdin
    output = stdout.read().decode("utf-8", "replace")
    error = stderr.read().decode("utf-8", "replace")
    status = stdout.channel.recv_exit_status()
    if status != 0:
        raise RuntimeError(error.strip() or "remote diagnosis failed")
    return output


def digest(sftp, path):
    with sftp.open(path, "rb") as stream:
        data = stream.read()
    return hashlib.sha256(data).hexdigest(), len(data)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--cleanup-identical-backup", action="store_true")
    args = parser.parse_args()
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
        with client.open_sftp() as sftp:
            current_hash, current_size = digest(sftp, CONFIG)
            try:
                backup_hash, backup_size = digest(sftp, BACKUP)
                backup_exists = True
            except IOError:
                backup_hash, backup_size = "", 0
                backup_exists = False
        print("CONFIG sha256={} bytes={}".format(current_hash, current_size))
        print(
            "BACKUP exists={} same={} sha256={} bytes={}".format(
                backup_exists,
                backup_exists and backup_hash == current_hash,
                backup_hash,
                backup_size,
            )
        )
        if args.cleanup_identical_backup:
            if not backup_exists or backup_hash != current_hash:
                raise RuntimeError("refusing cleanup because backup is absent or differs")
            with client.open_sftp() as sftp:
                sftp.remove(BACKUP)
                try:
                    sftp.rmdir(os.path.dirname(BACKUP))
                except IOError:
                    pass
            print("BACKUP_CLEANUP removed_identical_copy=true")

        metadata = run(
            client,
            "stat -c '%n|%U:%G|%a|%s|%y' '{}' '{}'; "
            "ps -eo pid=,lstart=,args= | grep '[D]catalina.base=/app/hr3/tomcat'".format(
                CONFIG, BACKUP
            ),
        )
        print("METADATA")
        print(metadata.strip())

        _, tail, _ = client.exec_command("tail -n 4000 '{}'".format(CATALINA), timeout=30)
        text = tail.read().decode("utf-8", "replace")
        patterns = re.compile(
            r"(?i)(licen[cs]e|lickey|机器码|授权|校验失败|started .* in |deployment of web application|server startup)"
        )
        matches = []
        for line in text.splitlines():
            if patterns.search(line):
                cleaned = re.sub(r"(?i)(password|pwd|secret)\s*[:=]\s*\S+", r"\1=<redacted>", line)
                matches.append(cleaned[:500])
        print("CATALINA_MATCHES count={}".format(len(matches)))
        for line in matches[-120:]:
            print(line)

        inventory = run(
            client,
            "printf 'TOMCAT_LOGS\\n'; find /app/hr3/tomcat/logs -maxdepth 1 -type f -printf '%TY-%Tm-%Td %TH:%TM:%TS|%s|%p\\n' | sort | tail -20; "
            "printf 'APP_LOGS\\n'; find /app/hr3/log_path -maxdepth 2 -type f -printf '%TY-%Tm-%Td %TH:%TM:%TS|%s|%p\\n' | sort | tail -30",
        )
        print(inventory.strip())

        log_matches = run(
            client,
            "grep -R -n -E -i 'LicenceHelp|license|机器码不匹配|试用版校验失败|lickey' "
            "/app/hr3/log_path/error /app/hr3/log_path/info 2>/dev/null | tail -120 || true",
        )
        print("APPLICATION_LICENSE_MATCHES")
        print(log_matches.strip() if log_matches.strip() else "NONE")

        with client.open_sftp() as sftp:
            with sftp.open(CONFIG, "rb") as stream:
                config_text = stream.read().decode("utf-8", "replace")
        key_names = []
        for line in config_text.splitlines():
            stripped = line.strip()
            if re.search(r"(?i)(lic|key|reg)", stripped) and ":" in stripped:
                key_names.append(stripped.split(":", 1)[0])
        print("CONFIG_RELATED_KEYS {}".format(sorted(set(key_names))))

        diagnostics = run(
            client,
            "printf 'CATALINA_DAILY\\n'; "
            "grep -n -E 'SEVERE|WARNING|Exception|Error|Started|Server startup|Deployment of web application' '{}' 2>/dev/null | tail -160 || true; "
            "printf 'LOCALHOST_DAILY\\n'; cat '{}' 2>/dev/null || true".format(
                CATALINA_DAILY, LOCALHOST_DAILY
            ),
        )
        print(diagnostics.strip())
    finally:
        client.close()


if __name__ == "__main__":
    main()
