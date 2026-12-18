"""Check the local scrape allowlist and Media service dashboard queries."""
import json
import pathlib
import re
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]


class MonitoringConfigTest(unittest.TestCase):
    def test_scrape_keeps_observed_provider_metrics_without_widening_to_all_metrics(self):
        config = (ROOT / "deploy/local-dev/prometheus.yml").read_text()
        match = re.search(r"regex: '([^']+)'\s+action: keep", config)
        self.assertIsNotNone(match)
        allowed = re.compile(match.group(1))
        for name in (
            "media_runtime_jvm_threads",
            "media_workflow_stage_duration_seconds_bucket",
            "media_capture_sessions",
            "media_dev_provider_state",
            "media_provider_profile_readiness",
            "media_provider_profile_checked_at_seconds",
            "media_provider_profile_observation_conflict",
            "media_provider_quality_observation_timestamp_seconds",
            "media_provider_quality_measured_value",
        ):
            self.assertIsNotNone(allowed.fullmatch(name), name)
        for family in ("transcode_admission", "source_authorization"):
            for suffix in ("bucket", "count", "sum"):
                self.assertIsNotNone(allowed.fullmatch(f"media_{family}_duration_seconds_{suffix}"))
            for suffix in ("raw_request", "duration_seconds_max", "duration_seconds_count_by_principal"):
                self.assertIsNone(allowed.fullmatch(f"media_{family}_{suffix}"))
        for name in ("process_open_fds", "jvm_memory_used_bytes", "media_provider_raw_payload",
                     "media_provider_quality_raw_transcript", "http_server_requests_seconds_count"):
            self.assertIsNone(allowed.fullmatch(name), name)

    def test_dashboard_aggregates_provider_dimensions_and_preserves_unknown_quality(self):
        dashboard = json.loads((ROOT / "infra/monitoring/grafana/dashboard.json").read_text())
        panels = {panel["title"]: panel for panel in dashboard["panels"]}
        quality = panels["Provider profiles without measured quality"]["targets"][0]["expr"]
        self.assertIn("unless", quality)
        self.assertIn("media_provider_quality_observation_timestamp_seconds", quality)
        self.assertIn("0 * count by (service, modality)", quality)
        for title in ("Provider readiness by modality", "Provider profiles without measured quality",
                      "Durable workflow backlog", "Render stage latency p95"):
            query = panels[title]["targets"][0]["expr"]
            self.assertNotRegex(query, r"tenant_id|principal_id|request_id|provider_id|job_id")
        self.assertIn("aggregate_store_queries_supported",
                      panels["Durable workflow backlog"]["targets"][0]["expr"])
        self.assertIn("sum by (le, service)", panels["Render stage latency p95"]["targets"][0]["expr"])


if __name__ == "__main__":
    unittest.main()
