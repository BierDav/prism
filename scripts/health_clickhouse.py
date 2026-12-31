#!/usr/bin/env python3
"""A throwaway ClickHouse with the health and chats databases, for tests on synthetic data.

    python3 scripts/health_clickhouse.py [--clickhouse PATH] -- COMMAND...

Starts a server of its own on free loopback ports in a temporary directory,
loads health.sql, chats.sql and their users from deploy/clickhouse (the files
the cluster uses) with random passwords, runs COMMAND with

    PRISM_TEST_HEALTH_CLICKHOUSE   the HTTP address
    PRISM_TEST_HEALTH_WRITER       health_writer's password
    PRISM_TEST_HEALTH_READER       health_reader's password
    PRISM_TEST_HEALTH_ADMIN        admin's password
    PRISM_TEST_CHATS_PASSWORD      chats' password
    PRISM_TEST_HEALTH_LOG          the server's log

and removes everything when it ends. It never contacts a real ClickHouse.
`clickhouse` comes from PATH, else from `nix shell nixpkgs#clickhouse`.
"""

import argparse
import hashlib
import os
import re
import secrets
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DEPLOY = ROOT / "deploy/clickhouse"
REPLICATED = re.compile(r"ReplicatedReplacingMergeTree\('[^']*', '[^']*', ")

CONFIG = """<clickhouse>
  <logger><level>warning</level><log>{dir}/server.log</log><errorlog>{dir}/server.err.log</errorlog></logger>
  <listen_host>127.0.0.1</listen_host><http_port>{http}</http_port><tcp_port>{tcp}</tcp_port>
  <path>{dir}/data/</path><tmp_path>{dir}/tmp/</tmp_path><user_files_path>{dir}/files/</user_files_path>
  <users_config>users.xml</users_config><mark_cache_size>67108864</mark_cache_size>
  <!-- Its own memory, not that of everything in the shell's cgroup. -->
  <memory_worker_use_cgroup>0</memory_worker_use_cgroup><max_server_memory_usage>3221225472</max_server_memory_usage>
  <query_log remove="1"/><query_thread_log remove="1"/><text_log remove="1"/><trace_log remove="1"/>
  <metric_log remove="1"/><asynchronous_metric_log remove="1"/><part_log remove="1"/>
</clickhouse>
"""


def statements(sql):
    """As selfhosted-platform's bootstrap.py splits it."""
    return [part.strip() for part in sql.split(";") if part.strip()]


def free_ports(count):
    held = [socket.create_server(("127.0.0.1", 0)) for _ in range(count)]
    ports = [s.getsockname()[1] for s in held]
    for s in held:
        s.close()
    return ports


def query(url, password, sql, user="admin"):
    request = urllib.request.Request(url, data=sql.encode(), headers={"X-ClickHouse-User": user, "X-ClickHouse-Key": password})
    try:
        with urllib.request.urlopen(request, timeout=60) as response:
            return response.read().decode()
    except urllib.error.HTTPError as error:
        raise SystemExit("ClickHouse refused:\n%s\n=> %s" % (sql[:200], error.read(800).decode("utf-8", "replace")))


def users(writer, reader, chats, admin):
    digest = lambda password: hashlib.sha256(password.encode()).hexdigest()
    health, chat = ((DEPLOY / name).read_text() for name in ("health-users.xml", "chats-users.xml"))
    part = lambda xml, tag: re.search("<%s>(.*)</%s>" % (tag, tag), xml, re.S).group(1)
    root = ('<admin><password_sha256_hex>%s</password_sha256_hex><networks><ip>127.0.0.1</ip></networks>'
            "<profile>default</profile><quota>default</quota><access_management>1</access_management></admin>" % digest(admin))
    xml = "<clickhouse><profiles><default/>%s</profiles><users>%s</users><quotas><default/></quotas></clickhouse>" % (
        part(health, "profiles") + part(chat, "profiles"), root + part(health, "users") + part(chat, "users"))
    for name, password in (("HEALTH_WRITER", writer), ("HEALTH_READER", reader), ("CHATS", chats)):
        xml = xml.replace(name + "_SHA256", digest(password))
    return xml


def binary(given):
    found = given or shutil.which("clickhouse")
    if found:
        return found
    out = subprocess.run(["nix", "build", "--no-link", "--print-out-paths", "nixpkgs#clickhouse"], check=True, capture_output=True, text=True)
    return out.stdout.split()[-1] + "/bin/clickhouse"


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--clickhouse", help="the clickhouse binary")
    parser.add_argument("command", nargs="+")
    args = parser.parse_args()
    clickhouse = binary(args.clickhouse)
    writer, reader, chats, admin = (secrets.token_urlsafe(24) for _ in range(4))
    with tempfile.TemporaryDirectory(prefix="prism-health-ch-") as tmp:
        http, tcp = free_ports(2)
        Path(tmp, "config.xml").write_text(CONFIG.format(dir=tmp, http=http, tcp=tcp))
        Path(tmp, "users.xml").write_text(users(writer, reader, chats, admin))
        server = subprocess.Popen([clickhouse, "server", "--config-file", tmp + "/config.xml"], cwd=tmp,
                                  stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        url = "http://127.0.0.1:%d/" % http
        try:
            until = time.monotonic() + 40
            while True:
                try:
                    urllib.request.urlopen(url + "ping", timeout=2).read()
                    break
                except OSError:
                    if server.poll() is not None or time.monotonic() > until:
                        log = Path(tmp, "server.err.log")
                        raise SystemExit("ClickHouse didn't start:\n" + (log.read_text()[-3000:] if log.exists() else ""))
                    time.sleep(0.2)
            schema = REPLICATED.sub("ReplacingMergeTree(", "".join((DEPLOY / name).read_text() for name in ("health.sql", "chats.sql")))
            # Twice: the cluster repeats it on every sync.
            for sql in statements(schema) * 2:
                query(url, admin, sql)
            env = dict(os.environ, PRISM_TEST_HEALTH_CLICKHOUSE=url, PRISM_TEST_HEALTH_WRITER=writer,
                       PRISM_TEST_HEALTH_READER=reader, PRISM_TEST_HEALTH_ADMIN=admin,
                       PRISM_TEST_CHATS_PASSWORD=chats, PRISM_TEST_HEALTH_LOG=tmp + "/server.log")
            return subprocess.run(args.command, env=env).returncode
        finally:
            server.terminate()
            try:
                server.wait(20)
            except subprocess.TimeoutExpired:
                server.kill()
                server.wait()


if __name__ == "__main__":
    sys.exit(main())
