"""Opt-in live check. Interrupt only the monitor's scrape connection, never the launcher."""
import argparse
import json
import pathlib
import re
import time
import urllib.request

import stack


def wait_for(description, predicate, timeout=150):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if predicate():
            print(description, flush=True)
            return
        time.sleep(3)
    raise RuntimeError("monitoring timeout waiting for " + description)


def main(state):
    shared = (stack.MEDIA_ROOT.parent / "ghatana-shared").resolve()
    stack._check_execution_target(state, shared)
    project = stack._load_json(state / "target.json")["composeProject"]
    if stack._operator_paging(project):
        raise RuntimeError("outage drill disabled while operator paging is configured")
    network = project + "_default"

    def docker(*args):
        return stack._run(["docker", *args], timeout=60).stdout.decode().strip()

    def service(name, port):
        container = docker("ps", "--no-trunc", "--quiet", "--filter",
                           "label=com.docker.compose.project=" + project + "-monitor",
                           "--filter", "label=com.docker.compose.service=" + name)
        if not re.fullmatch("[0-9a-f]{64}", container):
            raise RuntimeError("missing or ambiguous monitoring service")
        address = docker("port", container, port + "/tcp")
        if not re.fullmatch(r"127[.]0[.]0[.]1:[0-9]+", address):
            raise RuntimeError("monitoring port is not private")
        return container, "http://" + address

    prom, url = service("prometheus", "9090")
    manager, api = service("alertmanager", "9093")

    def read(endpoint):
        with urllib.request.urlopen(endpoint, timeout=5) as response:
            return json.load(response)

    def healthy():
        targets = read(url + "/api/v1/targets")["data"]["activeTargets"]
        return len(targets) == 1 and targets[0]["scrapeUrl"] == "http://media:8090/metrics" and targets[0]["health"] == "up"

    def firing():
        return any(item["labels"]["alertname"] == "MediaLocalLauncherScrapeFailed"
                   and item["status"]["state"] == "active" for item in read(api + "/api/v2/alerts"))

    wait_for("installed launcher scrape healthy", healthy)
    series = read(url + "/api/v1/query?query=%7Bjob%3D%22media-launcher%22%7D")["data"]["result"]
    labels = {key for sample in series for key in sample["metric"]}
    if not any(sample["metric"]["__name__"] == "media_runtime_jvm_threads" for sample in series):
        raise RuntimeError("missing runtime telemetry")
    if len(series) > 5010 or any(re.search("tenant|principal|request_id|token|artifact|workspace|session_id", key)
                                  for key in labels):
        raise RuntimeError("sensitive dimensions or unbounded scrape")
    print("Series count", len(series), flush=True)
    if firing():
        raise RuntimeError("pre-existing alert")
    docker("network", "disconnect", network, prom)
    try:
        wait_for("Alertmanager received the launcher outage", firing)
    finally:
        docker("network", "connect", network, prom)
    wait_for("scrape recovered", healthy)
    wait_for("Alertmanager cleared the launcher outage", lambda: not firing())
    docker("restart", manager, prom)
    # Restart can change dynamically published ports.
    _, url = service("prometheus", "9090")
    _, api = service("alertmanager", "9093")
    for endpoint in [url, api]:
        stack._wait_http(endpoint + "/-/ready", timeout=60)
    wait_for("scrape healthy after monitoring restart", healthy)
    wait_for("receiver clear after monitoring restart", lambda: not firing())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state-dir", type=pathlib.Path, required=True)
    main(parser.parse_args().state_dir.resolve())
