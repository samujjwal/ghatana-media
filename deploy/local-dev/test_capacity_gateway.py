import json
import unittest
from unittest.mock import patch

import capacity_gateway as gateway
import profile_control_plane as profile
import stack


class CapacityGatewayTest(unittest.TestCase):
    def test_only_separate_pinned_target_can_change_gateway(self):
        target = {"id": "0123456789abcdef", "composeProject": "media-local-0123456789abcdef",
                  "localPortOffset": 10000, "reusedImages": ["sha256:" + c * 64 for c in "ab"]}
        with patch.object(stack, "PORT_OFFSET", 10000):
            gateway.require_isolated(target)
            for changes in ({"localPortOffset": 0}, {"composeProject": "media-local"},
                            {"reusedImages": []}, {"id": "other"}):
                with self.subTest(changes=changes), self.assertRaises(stack.StackError):
                    gateway.require_isolated({**target, **changes})
        with patch.object(stack, "PORT_OFFSET", 0), self.assertRaises(stack.StackError):
            gateway.require_isolated(target)

    def test_overlay_is_finite_and_only_changes_gateway_limits(self):
        text = gateway.OVERLAY.read_text()
        self.assertEqual(text.count("RATE_LIMIT_"), 2)
        for key, value in gateway.LIMIT.items():
            self.assertIn(f'{key}: "{value}"', text)
            self.assertGreater(int(value), 0)
        self.assertEqual(gateway.DEFAULT["RATE_LIMIT_REQUESTS_PER_MINUTE"], "100")

    def test_recovery_requires_exact_cross_service_delegation(self):
        facts = {"tenantId": "tenant", "principalId": "actor", "workspaceId": "workspace",
                 "artifactId": "artifact"}
        job = {"jobId": "job", "requestId": "request", "tenantId": "tenant", "principalId": "actor",
               "artifactId": "artifact", "workspaceId": "workspace", "fingerprint": "fingerprint", "version": 1,
               "delegations": 1, "outputs": 0, "otherActive": 0,
               "attempts": [{"number": 1, "state": "DISPATCH_INTENDED", "effect": False}]}
        observation = {"outcome": "BOUND_JOB_OBSERVED_UNFENCED", "jobId": "job", "requestId": "request",
                       "requestFingerprint": "fingerprint"}
        for verified in (None, False):
            with self.assertRaises(stack.StackError):
                profile.require_recovery_binding(observation, {**job, "delegationVerified": verified}, facts, "job", "request")
        profile.require_recovery_binding(observation, {**job, "delegationVerified": True}, facts, "job", "request")
        with self.assertRaises(stack.StackError):
            profile.require_recovery_binding(observation, {**job, "delegationVerified": True, "outputs": 1}, facts, "job", "request")

        def readback(state, shared, db, query):
            if "FROM media_processing_jobs j" in query:
                return json.dumps(job).encode()
            if "FROM media_job_workload_delegation_refs" in query:
                return b'{"ref":"delegation","attempt":1}'
            self.assertIn("actor_principal_id='actor'", query)
            self.assertIn("workload_subject='subject'", query)
            return b"0"

        env = {"WORKLOAD_OIDC_ISSUER": "issuer", "WORKLOAD_OIDC_CLIENT_ID": "worker", "WORKLOAD_OIDC_SUBJECT": "subject"}
        with patch.object(stack, "_psql", side_effect=readback), patch.object(stack, "_env_values", return_value=env):
            observed = profile.recovery_job_readback(None, None, {"mediaDatabase": "media"}, facts, "job")
        self.assertFalse(observed["delegationVerified"])
