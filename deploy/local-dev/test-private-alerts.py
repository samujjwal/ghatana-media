#!/usr/bin/env python3
"""Run an isolated Prometheus-to-Alertmanager private receipt fire/clear drill."""
import argparse
import json
import os
from pathlib import Path
import re
import secrets
import sqlite3
import subprocess
import time
import urllib.request
import uuid

import stack

HERE = Path(__file__).resolve().parent


def live_receiver_receipts(compose, command):
    """Read the durable receipts through the restarted, healthy receiver container."""
    container = command(compose + ["ps", "-q", "private-alert-receiver"], check=False)
    if not re.fullmatch(r"[0-9a-f]{64}", container):
        return None
    health = command(["docker", "inspect", "--format", "{{.State.Health.Status}}", container], check=False)
    if health != "healthy":
        return None
    raw = command(compose + ["exec", "-T", "private-alert-receiver", "python", "/opt/receiver.py",
                             "--directory", "/data", "--token-file", "/run/alerts/token", "--read"], check=False)
    try:
        rows = json.loads(raw)
        if not isinstance(rows, list) or any(not isinstance(row, dict)
                or not isinstance(row.get("fingerprint"), str)
                or not isinstance(row.get("startsAt"), str)
                or row.get("status") not in {"firing", "resolved"} for row in rows):
            return None
        return {(row["fingerprint"], row["startsAt"], row["status"]) for row in rows}
    except (ValueError, TypeError):
        return None


def run(state, shared):
    stack._check_execution_target(state, shared, pin=True)
    target = stack._load_json(state / "target.json")
    if target.get("tenant") != "media-local":
        raise RuntimeError("isolated media-local target required")
    root = state / "private-alert-receipts"
    if not root.exists():
        root.mkdir(mode=0o700)
        (root / "data").mkdir(mode=0o700)
        stack._write_private(root / "token", secrets.token_hex(32), exclusive=True)
        stack._write_private(root / "binding.json", json.dumps({"targetId": target["id"]}), exclusive=True)
    if (root.is_symlink() or root.stat().st_mode & 0o077 or (root / "data").is_symlink()
            or not (root / "data").is_dir() or (root / "data").stat().st_mode & 0o077
            or (root / "token").is_symlink() or (root / "token").stat().st_mode & 0o077
            or stack._load_json(root / "binding.json").get("targetId") != target["id"]):
        raise RuntimeError("private receipt target binding invalid")

    project = target["composeProject"] + "-alert-drill-" + uuid.uuid4().hex[:8]
    env = stack._compose_process_environment()
    env.update(MEDIA_TARGET_PROJECT=target["composeProject"], MEDIA_ALERT_RECEIPT_DIR=str(root),
               MEDIA_ALERT_RECEIVER_USER=f"{os.getuid()}:{os.getgid()}")
    compose = ["docker", "compose", "-p", project, "-f", str(HERE / "compose.monitoring.yml"),
               "-f", str(HERE / "compose.monitoring-private.yml")]

    def command(args, check=True):
        return subprocess.run(args, env=env, capture_output=True, text=True, timeout=180, check=check).stdout.strip()

    def service(name):
        cid = command(compose + ["ps", "-q", name])
        if not re.fullmatch(r"[0-9a-f]{64}", cid):
            raise RuntimeError("missing or ambiguous isolated service")
        return cid

    def receipts():
        path = root / "data/receipts.sqlite"
        if not path.exists():
            return []
        with sqlite3.connect(path.as_uri() + "?mode=ro", uri=True) as db:
            return list(db.execute("SELECT fingerprint, starts_at, status FROM receipts"))

    def wait(description, predicate, timeout=180):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            try:
                if predicate():
                    print(description, flush=True)
                    return
            except (OSError, ValueError):
                pass
            time.sleep(2)
        raise RuntimeError("timeout waiting for " + description)

    started = False
    disconnected = False
    try:
        started = True
        command(compose + ["up", "-d", "--no-build", "--wait", "--wait-timeout", "90"])
        prom = service("prometheus")
        address = command(compose + ["port", "prometheus", "9090"])
        if not re.fullmatch(r"127\.0\.0\.1:[0-9]+", address):
            raise RuntimeError("Prometheus must bind loopback")

        def healthy():
            with urllib.request.urlopen("http://" + address + "/api/v1/targets", timeout=5) as response:
                targets = json.load(response)["data"]["activeTargets"]
            return (len(targets) == 1 and targets[0]["scrapeUrl"] == "http://media:8090/metrics"
                    and targets[0]["health"] == "up")

        wait("private launcher scrape healthy", healthy)
        before = set(receipts())
        network = target["composeProject"] + "_default"
        command(["docker", "network", "disconnect", network, prom])
        disconnected = True
        try:
            wait("private receiver persisted firing alert",
                 lambda: any(row not in before and row[2] == "firing" for row in receipts()))
        finally:
            command(["docker", "network", "connect", network, prom])
            disconnected = False
        # Docker can republish the ephemeral loopback port after a network reconnect.
        address = command(compose + ["port", "prometheus", "9090"])
        if not re.fullmatch(r"127\.0\.0\.1:[0-9]+", address):
            raise RuntimeError("Prometheus must bind loopback after reconnect")
        wait("private launcher scrape recovered", healthy)
        firing = {row[:2] for row in receipts() if row not in before and row[2] == "firing"}
        wait("private receiver persisted matching resolution",
             lambda: any(row[:2] in firing and row[2] == "resolved" for row in receipts()))
        saved = set(receipts())
        command(compose + ["restart", "private-alert-receiver"])
        def receiver_recovered():
            observed = live_receiver_receipts(compose, command)
            return observed is not None and observed >= saved

        wait("healthy private receiver read back receipts after restart", receiver_recovered)
    finally:
        if disconnected:
            command(["docker", "network", "connect", target["composeProject"] + "_default", prom], check=False)
        if started:
            command(compose + ["down", "--volumes"], check=False)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state-dir", type=Path, required=True)
    parser.add_argument("--shared-root", type=Path, default=stack.MEDIA_ROOT.parent / "ghatana-shared")
    args = parser.parse_args()
    run(args.state_dir.expanduser().resolve(), args.shared_root.expanduser().resolve())
