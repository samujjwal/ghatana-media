"""Offline boundary tests for the private local development target."""

import contextlib
import hashlib
import importlib.util
import io
import json
import os
import pathlib
import subprocess
import tempfile
import time
import unittest
from unittest import mock


STACK_PATH = pathlib.Path(__file__).with_name("stack.py")
SPEC = importlib.util.spec_from_file_location("media_local_dev_stack", STACK_PATH)
stack = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(stack)


class LocalStackTest(unittest.TestCase):
    def test_media_readiness_accepts_core_execution_but_reports_full_product_truthfully(self):
        ready = stack._parse_media_readiness_response(200, json.dumps({
            "status": "READY", "readinessScope": "CORE_EXECUTION",
            "coreExecutionReady": True, "fullProductReady": False,
        }).encode())

        self.assertEqual({
            "readinessScope": "CORE_EXECUTION",
            "coreExecutionReady": True,
            "fullProductReady": False,
        }, ready)

    def test_media_full_product_scope_waits_until_full_product_is_ready(self):
        unready = stack._parse_media_readiness_response(200, json.dumps({
            "status": "READY", "readinessScope": "FULL_PRODUCT",
            "coreExecutionReady": True, "fullProductReady": False,
        }).encode())
        ready = stack._parse_media_readiness_response(200, json.dumps({
            "status": "READY", "readinessScope": "FULL_PRODUCT",
            "coreExecutionReady": True, "fullProductReady": True,
        }).encode())

        self.assertIsNone(unready)
        self.assertEqual("FULL_PRODUCT", ready["readinessScope"])
        self.assertTrue(ready["fullProductReady"])

    def test_media_readiness_rejects_http_errors_and_malformed_contracts(self):
        with self.assertRaisesRegex(stack.StackError, "HTTP 404"):
            stack._parse_media_readiness_response(404, b"not found")
        with self.assertRaisesRegex(stack.StackError, "invalid JSON"):
            stack._parse_media_readiness_response(200, b"not json")
        with self.assertRaisesRegex(stack.StackError, "unsupported readiness scope"):
            stack._parse_media_readiness_response(200, json.dumps({
                "status": "READY", "readinessScope": "UNKNOWN",
                "coreExecutionReady": True, "fullProductReady": False,
            }).encode())
        with self.assertRaisesRegex(stack.StackError, "omitted readiness flags"):
            stack._parse_media_readiness_response(200, json.dumps({
                "status": "READY", "readinessScope": "CORE_EXECUTION",
                "coreExecutionReady": True,
            }).encode())

    def test_wait_media_readiness_retries_unready_response_before_accepting_core_scope(self):
        def response(payload):
            result = mock.Mock(status=200)
            result.read.return_value = json.dumps(payload).encode()
            return contextlib.nullcontext(result)

        with mock.patch.object(stack.urllib.request, "urlopen", side_effect=[
                response({"status": "NOT_READY", "readinessScope": "CORE_EXECUTION",
                          "coreExecutionReady": False, "fullProductReady": False}),
                response({"status": "READY", "readinessScope": "CORE_EXECUTION",
                          "coreExecutionReady": True, "fullProductReady": False}),
        ]) as urlopen, mock.patch.object(stack.time, "sleep"):
            readiness = stack._wait_media_readiness("http://127.0.0.1:18090/health/ready", timeout=2)

        self.assertTrue(readiness["coreExecutionReady"])
        self.assertFalse(readiness["fullProductReady"])
        self.assertEqual(2, urlopen.call_count)

    def test_wait_media_readiness_bounds_request_and_sleep_by_remaining_timeout(self):
        now = [10.0]

        def sleep(seconds):
            now[0] += seconds

        with mock.patch.object(stack.time, "monotonic", side_effect=lambda: now[0]), \
                mock.patch.object(stack.time, "sleep", side_effect=sleep) as sleeper, \
                mock.patch.object(stack.urllib.request, "urlopen", side_effect=stack.urllib.error.URLError("offline")) as urlopen:
            with self.assertRaisesRegex(stack.StackError, "readiness timed out"):
                stack._wait_media_readiness("http://127.0.0.1:18090/health/ready", timeout=0.5)

        self.assertEqual(1, urlopen.call_count)
        self.assertEqual(0.5, urlopen.call_args.kwargs["timeout"])
        sleeper.assert_called_once_with(0.5)

    def _owner_target_fixture(self, root: pathlib.Path, username: str = "media-owner"):
        state = root / "operator-state"
        owners = state / "owners"
        owners.mkdir(parents=True)
        shared = root / "shared"
        shared.mkdir()
        subject = "owner-service-subject"
        principal = "oidc:" + hashlib.sha256(stack.ISSUER.encode()).hexdigest()[:24] + ":" + subject
        workspace = stack._workspace_id("media-local", principal)
        target = {
            "tenant": "media-local",
            "sharedRoot": str(shared.resolve()),
            "databaseSystemIdentifier": "1234567890123456789",
            "targetBindingRef": "sha256:" + "a" * 64,
        }
        stack._write_private(state / "target.json", json.dumps(target), 0o600)
        expires = (stack.dt.datetime.now(stack.dt.timezone.utc) + stack.dt.timedelta(days=30)) \
            .isoformat().replace("+00:00", "Z")
        request = {
            "action": "grant", "tenantId": "media-local", "workspaceId": workspace,
            "principalId": principal, "requestId": "becc05c2-1e5d-4bc2-9d8d-7c760d79ccdd",
            "expectedRevision": "0", "scopes": stack.OWNER_SCOPES, "expiresAt": expires,
        }
        owner_stem = hashlib.sha256(username.encode()).hexdigest()[:16]
        owner_file = owners / f"{owner_stem}.json"
        stack._write_private(owners / f"{owner_stem}-membership-request.json",
                             json.dumps(request), 0o400, exclusive=True)
        return state, shared, owner_file, subject, request, target

    @staticmethod
    def _membership_result(request, target, *, status="APPLIED", readback_overrides=None,
                           missing_readback=False):
        readback = {
            "action": "GRANT",
            "membershipRevision": str(int(request.get("expectedRevision", "0")) + 1),
            "membershipState": "ACTIVE",
            "scopes": sorted(request["scopes"]), "issuedAt": "2026-12-08T12:00:00Z",
            "expiresAt": request["expiresAt"], "effectiveRevocationAt": None,
            "targetBindingRef": target["targetBindingRef"],
        }
        readback.update(readback_overrides or {})
        response = {"status": status, "code": status,
                    "readback": None if missing_readback else readback}
        return subprocess.CompletedProcess([], 0, stdout=json.dumps(response).encode(), stderr=b"")

    def test_init_creates_private_target_and_compatible_realm_without_printing_credentials(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            shared = root / "shared"
            (shared / "shared-services/auth-gateway/src/main/resources/db/migration/auth-gateway").mkdir(parents=True)
            (shared / "platform/java/audit/src/main/resources/db/migration/audit").mkdir(parents=True)
            (shared / "shared-services/auth-gateway/docker-compose.yml").write_text("services: {}\n")
            state = root / "operator-state"
            stdout = io.StringIO()
            with mock.patch.object(stack, "_docker_context_endpoint", return_value="unix:///local/docker.sock"), \
                 contextlib.redirect_stdout(stdout):
                stack.init_target(state, shared, new_local_target=True)

            output = stdout.getvalue()
            self.assertNotIn("KEYCLOAK_ADMIN_PASSWORD", output)
            self.assertEqual(0o700, state.stat().st_mode & 0o777)
            for path in (state / ".env", state / "secrets/media-job-worker-client-secret",
                         state / "secrets/media-lifecycle-subscriber-client-secret",
                         state / "secrets/keycloak-admin-password", state / "certs/db.key",
                         state / "certs/shared-https.key", state / "certs/trust.p12",
                         state / "realm-import/ghatana-media-realm.json"):
                self.assertEqual(0, path.stat().st_mode & 0o077, path.name)

            env = stack._env_values(state)
            self.assertEqual(
                "docker.io/pgsty/silo@sha256:c20d112390b9a9ce8c11b8af95ad35bcaa62f4759663c09c936cd8d2b511f329",
                env["S3_COMPATIBLE_IMAGE"],
            )
            self.assertEqual("media:job:execute", stack.WORKLOAD_ROLE)
            self.assertEqual("ghatana-media-workloads", env["WORKLOAD_OIDC_AUDIENCE"])
            self.assertEqual("media-job-worker", env["WORKLOAD_OIDC_PURPOSE"])
            self.assertEqual("media-job-worker", env["WORKLOAD_OIDC_CLIENT_ID"])
            self.assertEqual("false", env["MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED"])
            self.assertEqual("", env["MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_WORKSPACE_ID"])
            self.assertNotIn("MEDIA_POLICY_SNAPSHOT_HOST_PATH", env)
            self.assertNotIn("MEDIA_POLICY_SNAPSHOT_SHA256", env)
            self.assertNotIn(stack.SOURCE_RIGHTS_ALLOWLIST_HOST_PATH_ENV, env)
            self.assertEqual("media-lifecycle-subscriber", env["MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_CLIENT_ID"])
            self.assertEqual(
                "https://shared-https:9443/realms/ghatana-media/protocol/openid-connect/token",
                env["MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_TOKEN_URL"],
            )
            self.assertEqual(
                "/run/secrets/media-lifecycle-subscriber-client-secret",
                env["MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_CLIENT_SECRET_FILE"],
            )
            self.assertEqual("3600", env["MEDIA_WORKLOAD_DELEGATION_MAX_LIFETIME_SECONDS"])
            expected_jwks = "https://shared-https:9443/realms/ghatana-media/protocol/openid-connect/certs"
            self.assertEqual(expected_jwks, env["WORKSPACE_OIDC_JWKS_URL"])
            self.assertEqual(expected_jwks, env["WORKLOAD_OIDC_JWKS_URL"])
            self.assertIn("sslrootcert=/run/media/ca.crt", env["MEDIA_DB_URL"])
            self.assertGreaterEqual(len(env["MEDIA_DEV_JWT_HMAC_SECRET"].encode()), 32)
            self.assertNotEqual(env["MEDIA_DEV_JWT_HMAC_SECRET"], env["JWT_KEY_RING"].split("=", 1)[1])
            self.assertIn("jdbc:postgresql://localhost:15432/", env["MEDIA_TIMELINE_DB_URL"])
            self.assertEqual(target_user := stack._load_json(state / "target.json")["mediaTimelineDatabaseUser"],
                             env["MEDIA_TIMELINE_DB_USER"])
            self.assertNotEqual(env["MEDIA_DB_USER"], target_user)
            self.assertNotEqual(env["MEDIA_DB_PASSWORD"], env["MEDIA_TIMELINE_DB_PASSWORD"])
            self.assertIn("media.operation-slice.submit-job.v1", stack.OWNER_SCOPES)
            self.assertIn("media.operation.job.submit.v1", stack.OWNER_SCOPES)
            self.assertNotEqual(env["MEDIA_S3_SECRET_KEY"], env["MEDIA_LIFECYCLE_FEED_TOKEN_KEY"])
            self.assertNotEqual(env["MEDIA_LIFECYCLE_FEED_TOKEN_KEY"], env["MEDIA_LIFECYCLE_REDACTION_KEY"])
            realm = json.loads((state / "realm-import/ghatana-media-realm.json").read_text())
            public = next(c for c in realm["clients"] if c["clientId"] == "ghatana-media-explorer")
            self.assertTrue(public["enabled"])
            self.assertTrue(public["publicClient"])
            self.assertEqual("openid-connect", public["protocol"])
            self.assertTrue(public["standardFlowEnabled"])
            self.assertFalse(public["implicitFlowEnabled"])
            self.assertFalse(public["directAccessGrantsEnabled"])
            self.assertFalse(public["serviceAccountsEnabled"])
            self.assertNotIn("secret", public)
            self.assertEqual("S256", public["attributes"]["pkce.code.challenge.method"])
            self.assertIn("http://127.0.0.1:4178/*", public["redirectUris"])
            self.assertIn("http://localhost:4178/*", public["redirectUris"])
            self.assertIn("http://127.0.0.1:4178", public["webOrigins"])
            self.assertEqual(["web-origins", "acr", "profile", "basic", "email"],
                             public["defaultClientScopes"])
            self.assertEqual([], public["optionalClientScopes"])
            self.assertNotIn("roles", public["defaultClientScopes"])
            self.assertNotIn("roles", public["optionalClientScopes"])
            public_maps = {m["name"]: m["config"] for m in public["protocolMappers"]}
            self.assertEqual("ghatana-media", public_maps["media-audience"]["included.custom.audience"])
            self.assertEqual("realm_access.roles", public_maps["media-explorer-realm-roles"]["claim.name"])
            self.assertEqual("true", public_maps["media-explorer-realm-roles"]["access.token.claim"])
            self.assertEqual("false", public_maps["media-explorer-realm-roles"]["userinfo.token.claim"])
            self.assertEqual("tenant_id", public_maps["workspace-tenant-id"]["user.attribute"])
            self.assertEqual("workspace-membership", public_maps["workspace-purpose"]["claim.value"])
            self.assertEqual("tenantId", public_maps["workspace-tenant-id"]["claim.name"])
            self.assertEqual("tenant_id", public_maps["media-tenant-id"]["claim.name"])
            worker = next(c for c in realm["clients"] if c["clientId"] == "media-job-worker")
            self.assertFalse(worker["publicClient"])
            self.assertTrue(worker["serviceAccountsEnabled"])
            self.assertNotIn("roles", worker["defaultClientScopes"])
            worker_maps = {m["name"]: m["config"] for m in worker["protocolMappers"]}
            self.assertEqual("ghatana-media-workloads",
                             worker_maps["media-workload-audience"]["included.custom.audience"])
            self.assertEqual("media-job-worker", worker_maps["media-workload-purpose"]["claim.value"])
            self.assertEqual("realm_access.roles",
                             worker_maps["media-workload-realm-roles"]["claim.name"])
            self.assertEqual("tenant_id", worker_maps["media-workload-tenantId"]["user.attribute"])
            self.assertEqual("true", worker_maps["media-workload-realm-roles"]["access.token.claim"])
            self.assertTrue(any(r["name"] == "media:job:execute" for r in realm["roles"]["realm"]))
            self.assertNotIn(env["MEDIA_JOB_WORKER_CLIENT_SECRET"], output)
            self.assertNotIn((state / "secrets/media-lifecycle-subscriber-client-secret").read_text(), output)
            subscriber = next(c for c in realm["clients"] if c["clientId"] == "media-lifecycle-subscriber")
            self.assertFalse(subscriber["publicClient"])
            self.assertTrue(subscriber["serviceAccountsEnabled"])
            self.assertFalse(subscriber["standardFlowEnabled"])
            self.assertFalse(subscriber["directAccessGrantsEnabled"])
            self.assertEqual(["service_account"], subscriber["defaultClientScopes"])
            subscriber_maps = {m["name"]: m["config"] for m in subscriber["protocolMappers"]}
            self.assertEqual("ghatana-media", subscriber_maps["media-lifecycle-subscriber-audience"]["included.custom.audience"])
            self.assertEqual("false", subscriber_maps["media-lifecycle-subscriber-audience"]["userinfo.token.claim"])
            self.assertEqual("workspace-membership", subscriber_maps["workspace-purpose"]["claim.value"])
            self.assertEqual("tenant_id", subscriber_maps["workspace-tenant-id"]["user.attribute"])
            self.assertEqual("tenantId", subscriber_maps["workspace-tenant-id"]["claim.name"])
            self.assertEqual("tenant_id", subscriber_maps["media-tenant-id"]["claim.name"])
            self.assertNotIn("media-workload-realm-roles", subscriber_maps)
            self.assertNotIn("roles", subscriber["defaultClientScopes"])
            self.assertNotIn("media:job:execute", subscriber_maps)
            self.assertEqual([
                "media.operation.lifecycle-events.checkpoint.ack.v1",
                "media.operation.lifecycle-events.checkpoint.read.v1",
                "media.operation.lifecycle-events.projection.apply.v1",
                "media.operation.lifecycle-events.read.v1",
            ], stack.LIFECYCLE_SUBSCRIBER_SCOPES)
            self.assertNotIn("media.operation.job.lifecycle-ref.read.v1", stack.LIFECYCLE_SUBSCRIBER_SCOPES)

    def test_local_pkce_client_contract_rejects_unsafe_or_unusable_changes(self):
        repo_root = STACK_PATH.parents[2]
        realm = json.loads((repo_root / "deploy/keycloak/realm/ghatana-media-realm.json").read_text())
        original = next(c for c in realm["clients"] if c["clientId"] == "ghatana-media-explorer")
        stack._require_local_pkce_client(original)

        mutations = (
            ("PKCE disabled", lambda client: client["attributes"].pop("pkce.code.challenge.method")),
            ("password grant enabled", lambda client: client.update(directAccessGrantsEnabled=True)),
            ("implicit grant enabled", lambda client: client.update(implicitFlowEnabled=True)),
            ("public client disabled", lambda client: client.update(publicClient=False)),
            ("loopback redirect missing", lambda client: client["redirectUris"].remove("http://127.0.0.1:4178/*")),
            ("loopback origin missing", lambda client: client["webOrigins"].remove("http://127.0.0.1:4178")),
        )
        for label, mutate in mutations:
            client = json.loads(json.dumps(original))
            mutate(client)
            with self.subTest(change=label), self.assertRaises(stack.StackError):
                stack._require_local_pkce_client(client)

    def test_lifecycle_subscriber_membership_is_bound_to_owner_workspace_and_exact_scopes(self):
        with tempfile.TemporaryDirectory() as temp:
            state = pathlib.Path(temp) / "operator-state"
            (state / "secrets").mkdir(parents=True)
            owner_principal = "oidc:" + hashlib.sha256(stack.ISSUER.encode()).hexdigest()[:24] + ":owner-sub"
            owner_workspace = stack._workspace_id("media-local", owner_principal)
            owner_request = {
                "action": "grant", "tenantId": "media-local", "workspaceId": owner_workspace,
                "principalId": owner_principal, "requestId": "becc05c2-1e5d-4bc2-9d8d-7c760d79ccdd",
                "expectedRevision": "0", "scopes": stack.OWNER_SCOPES,
                "expiresAt": "2027-01-08T12:00:00Z",
            }
            owner_dir = state / "owners"
            owner_dir.mkdir(mode=0o700)
            owner_stem = hashlib.sha256(b"media-owner").hexdigest()[:16]
            owner_request_path = owner_dir / f"{owner_stem}-membership-request.json"
            stack._write_private(owner_request_path, json.dumps(owner_request), 0o400, exclusive=True)
            bound_owner_request = stack._owner_workspace_request(state, "media-owner")
            target = {"databaseSystemIdentifier": "1234567890123456789",
                      "targetBindingRef": "sha256:" + "a" * 64}

            request = stack._lifecycle_subscriber_membership_request(
                state, target, bound_owner_request, "subscriber-service-account-sub")
            retry = stack._lifecycle_subscriber_membership_request(
                state, target, bound_owner_request, "subscriber-service-account-sub")

            self.assertEqual(request, retry)
            self.assertEqual({"action", "tenantId", "workspaceId", "principalId", "requestId",
                              "expectedRevision", "scopes", "expiresAt"}, set(request))
            self.assertEqual("grant", request["action"])
            self.assertEqual("media-local", request["tenantId"])
            self.assertEqual(owner_workspace, request["workspaceId"])
            self.assertEqual(
                "oidc:" + hashlib.sha256(stack.ISSUER.encode()).hexdigest()[:24]
                + ":subscriber-service-account-sub", request["principalId"])
            self.assertEqual("0", request["expectedRevision"])
            self.assertEqual(stack.LIFECYCLE_SUBSCRIBER_SCOPES, request["scopes"])
            self.assertNotIn("media.operation.job.lifecycle-ref.read.v1", request["scopes"])
            self.assertNotIn("media:job:execute", request["scopes"])

            request_path = state / "secrets/media-lifecycle-subscriber-membership-request.json"
            self.assertEqual(0o400, request_path.stat().st_mode & 0o777)

            invalid_bindings = (
                {"tenantId": "tenant-other"},
                {"workspaceId": owner_workspace + ".other"},
                {"principalId": owner_principal + ".other"},
                {"scopes": ["media.operation-slice.list-projects.v1"]},
            )
            for changed_fields in invalid_bindings:
                with self.subTest(changed_fields=changed_fields):
                    changed = {**owner_request, **changed_fields}
                    stack._write_private(owner_request_path, json.dumps(changed), 0o400)
                    with self.assertRaisesRegex(stack.StackError, "not bound to the local owner workspace"):
                        stack._owner_workspace_request(state, "media-owner")

    def test_lifecycle_subscriber_claims_require_exact_service_identity_purpose_audience_and_tenant(self):
        now = 1_796_721_000
        claims = {
            "iss": stack.ISSUER, "azp": stack.LIFECYCLE_SUBSCRIBER_CLIENT,
            "sub": "subscriber-service-account-sub", "aud": stack.AUDIENCE,
            "purpose": stack.WORKSPACE_PURPOSE, "typ": "Bearer",
            "tenant_id": "media-local", "tenantId": "media-local", "jti": "token-id",
            "iat": now - 10, "nbf": now - 10, "exp": now + 290,
        }
        self.assertTrue(stack._lifecycle_subscriber_claims_valid(claims, claims["sub"], now))
        for field, value in (("azp", "media-job-worker"), ("aud", "ghatana-media-workloads"),
                             ("purpose", "media-job-worker"), ("tenant_id", "tenant-other"),
                             ("tenantId", "tenant-other")):
            changed = {**claims, field: value}
            self.assertFalse(stack._lifecycle_subscriber_claims_valid(changed, claims["sub"], now), field)

    def test_keycloak_omitted_authorization_services_flag_matches_only_pinned_false_default(self):
        expected = stack._lifecycle_subscriber_client("private-test-secret")
        client = {key: value for key, value in expected.items() if key != "authorizationServicesEnabled"}

        self.assertTrue(stack._keycloak_client_field_matches(
            client, "authorizationServicesEnabled", False))
        self.assertFalse(stack._keycloak_client_field_matches(
            {**client, "authorizationServicesEnabled": True}, "authorizationServicesEnabled", False))
        self.assertFalse(stack._keycloak_client_field_matches(
            {**client, "authorizationServicesEnabled": None}, "authorizationServicesEnabled", False))
        self.assertFalse(stack._keycloak_client_field_matches(
            {**client, "enabled": None}, "enabled", True))

    def test_lifecycle_subscriber_staging_leaves_worker_disabled_and_workspace_blank(self):
        env = {
            "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED": "true",
            "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_WORKSPACE_ID": "stale-workspace",
        }

        stack._stage_lifecycle_subscriber_disabled(env)

        self.assertEqual("false", env["MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED"])
        self.assertEqual("", env["MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_WORKSPACE_ID"])

    def test_up_refuses_enabled_subscriber_without_owner_snapshot_inputs(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            state = root / "operator-state"
            state.mkdir()
            target = {"sharedRoot": str(root / "shared")}
            stack._write_private(state / "target.json", json.dumps(target), 0o600)
            stack._save_env(state, {
                "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED": "true",
                "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_WORKSPACE_ID": "workspace-id",
            })

            with mock.patch.object(stack, "_run") as run:
                with self.assertRaisesRegex(
                        stack.StackError, "requires an owner policy snapshot path and SHA-256"):
                    stack.up_target(state, pathlib.Path(target["sharedRoot"]))
            run.assert_not_called()

    def test_up_builds_current_auth_gateway_before_starting_services(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            state = root / "operator-state"
            state.mkdir()
            shared = root / "shared"
            shared.mkdir()
            shared_compose = shared / "shared-services/auth-gateway/docker-compose.yml"
            shared_compose.parent.mkdir(parents=True)
            shared_compose.write_text("services: {}\n")
            stack._write_private(state / "target.json", json.dumps({
                "sharedRoot": str(shared), "composeProject": "local-media-test",
            }), 0o600)
            stack._save_env(state, {"MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED": "false"})
            calls = []
            config = {"services": {"keycloak": {"ports": [{"published": "18180"}]}}}

            def compose(_state, _shared, args, **_kwargs):
                calls.append(("compose", args))
                if args == ["config", "--format", "json"]:
                    return subprocess.CompletedProcess([], 0, stdout=json.dumps(config).encode(), stderr=b"")
                return subprocess.CompletedProcess([], 0, stdout=b"", stderr=b"")

            def run(args, **_kwargs):
                calls.append(("run", args))
                if args == ["docker", "ps", "--quiet"]:
                    return subprocess.CompletedProcess([], 0, stdout=b"same-project-container\n", stderr=b"")
                if args[:2] == ["docker", "inspect"]:
                    bindings = '{"8080/tcp":[{"HostIp":"127.0.0.1","HostPort":"18180"}]}'
                    line = f"same-project-container\tlocal-media-test\t{bindings}\n"
                    return subprocess.CompletedProcess([], 0, stdout=line.encode(), stderr=b"")
                return subprocess.CompletedProcess([], 0, stdout=b"local", stderr=b"")

            with mock.patch.object(stack, "_verify_compose_paths"), \
                 mock.patch.object(stack, "_compose", side_effect=compose), \
                 mock.patch.object(stack, "_run", side_effect=run), \
                 mock.patch.object(stack, "_install_tls_target") as install_tls, \
                 mock.patch.object(stack, "_exec_migrations_and_bind"), \
                 mock.patch.object(stack, "_wait_http"), \
                 mock.patch.object(stack, "_wait_media_readiness", return_value={
                     "readinessScope": "CORE_EXECUTION",
                     "coreExecutionReady": True,
                     "fullProductReady": False,
                 }) as wait_media, \
                 contextlib.redirect_stdout(io.StringIO()) as stdout:
                stack.up_target(state, shared)

            build_index = calls.index(("compose", ["build", "auth-gateway"]))
            up_index = next(index for index, (kind, args) in enumerate(calls)
                            if kind == "run" and args[-5:] == ["up", "-d", "auth-gateway", "shared-https", "media"])
            restart_index = next(index for index, (kind, args) in enumerate(calls)
                                 if kind == "run" and args[-2:] == ["restart", "media"])
            self.assertLess(build_index, up_index)
            self.assertLess(up_index, restart_index)
            install_tls.assert_called_once()
            wait_media.assert_called_once_with("http://127.0.0.1:18090/health/ready", timeout=180)
            self.assertIn("CORE_EXECUTION; fullProductReady=false", stdout.getvalue())

    def test_up_refuses_port_owned_by_another_compose_project_before_build_or_containers(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            state = root / "operator-state"
            state.mkdir()
            shared = root / "shared"
            shared.mkdir()
            shared_compose = shared / "shared-services/auth-gateway/docker-compose.yml"
            shared_compose.parent.mkdir(parents=True)
            shared_compose.write_text("services: {}\n")
            stack._write_private(state / "target.json", json.dumps({
                "sharedRoot": str(shared), "composeProject": "local-media-test",
            }), 0o600)
            stack._save_env(state, {"MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED": "false"})
            config = {"services": {"keycloak": {"ports": [{"published": "18180"}]}}}
            commands = []

            def compose(_state, _shared, args, **_kwargs):
                commands.append(("compose", args))
                return subprocess.CompletedProcess([], 0, stdout=json.dumps(config).encode(), stderr=b"")

            def run(args, **_kwargs):
                commands.append(("run", args))
                if args[:2] == ["docker", "info"]:
                    return subprocess.CompletedProcess([], 0, stdout=b"local", stderr=b"")
                if args == ["docker", "ps", "--quiet"]:
                    return subprocess.CompletedProcess([], 0, stdout=b"other-container-id\n", stderr=b"")
                if args[:2] == ["docker", "inspect"]:
                    bindings = '{"8080/tcp":[{"HostIp":"127.0.0.1","HostPort":"18180"}]}'
                    line = f"other-container-id\tother-compose-project\t{bindings}\n"
                    return subprocess.CompletedProcess([], 0, stdout=line.encode(), stderr=b"")
                self.fail(f"unexpected command in offline preflight: {args}")

            with mock.patch.object(stack, "_verify_compose_paths"), \
                 mock.patch.object(stack, "_compose", side_effect=compose), \
                 mock.patch.object(stack, "_run", side_effect=run), \
                 mock.patch.object(stack, "_install_tls_target") as install_tls, \
                 mock.patch.object(stack, "_exec_migrations_and_bind") as migrate:
                with self.assertRaisesRegex(
                        stack.StackError,
                        r"required local loopback port 18180 is already owned by project other-compose-project"):
                    stack.up_target(state, shared)

            self.assertNotIn(("compose", ["build", "auth-gateway"]), commands)
            install_tls.assert_not_called()
            migrate.assert_not_called()

    def test_up_refuses_unlabeled_container_port_and_reports_short_container_id(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            state = root / "operator-state"
            state.mkdir()
            shared = root / "shared"
            shared.mkdir()
            shared_compose = shared / "shared-services/auth-gateway/docker-compose.yml"
            shared_compose.parent.mkdir(parents=True)
            shared_compose.write_text("services: {}\n")
            stack._write_private(state / "target.json", json.dumps({
                "sharedRoot": str(shared), "composeProject": "local-media-test",
            }), 0o600)
            stack._save_env(state, {"MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED": "false"})
            config = {"services": {"keycloak": {"ports": [{"published": "18180"}]}}}
            commands = []

            def compose(_state, _shared, args, **_kwargs):
                commands.append(("compose", args))
                return subprocess.CompletedProcess([], 0, stdout=json.dumps(config).encode(), stderr=b"")

            def run(args, **_kwargs):
                commands.append(("run", args))
                if args[:2] == ["docker", "info"]:
                    return subprocess.CompletedProcess([], 0, stdout=b"local", stderr=b"")
                if args == ["docker", "ps", "--quiet"]:
                    return subprocess.CompletedProcess([], 0, stdout=b"0123456789abcdef\n", stderr=b"")
                if args[:2] == ["docker", "inspect"]:
                    bindings = '{"8080/tcp":[{"HostIp":"127.0.0.1","HostPort":"18180"}]}'
                    line = f"0123456789abcdef\t<unlabelled>\t{bindings}\n"
                    return subprocess.CompletedProcess([], 0, stdout=line.encode(), stderr=b"")
                self.fail(f"unexpected command in offline preflight: {args}")

            with mock.patch.object(stack, "_verify_compose_paths"), \
                 mock.patch.object(stack, "_compose", side_effect=compose), \
                 mock.patch.object(stack, "_run", side_effect=run), \
                 mock.patch.object(stack, "_install_tls_target") as install_tls, \
                 mock.patch.object(stack, "_exec_migrations_and_bind") as migrate:
                with self.assertRaisesRegex(
                        stack.StackError,
                        r"required local loopback port 18180 is already owned by project <unlabelled> "
                        r"\(container 0123456789ab\)"):
                    stack.up_target(state, shared)

            self.assertNotIn(("compose", ["build", "auth-gateway"]), commands)
            install_tls.assert_not_called()
            migrate.assert_not_called()

    def test_up_does_not_start_services_when_auth_gateway_build_fails(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            state = root / "operator-state"
            state.mkdir()
            shared = root / "shared"
            shared.mkdir()
            shared_compose = shared / "shared-services/auth-gateway/docker-compose.yml"
            shared_compose.parent.mkdir(parents=True)
            shared_compose.write_text("services: {}\n")
            stack._write_private(state / "target.json", json.dumps({
                "sharedRoot": str(shared), "composeProject": "local-media-test",
            }), 0o600)
            stack._save_env(state, {"MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED": "false"})
            run = mock.Mock(side_effect=lambda args, **_kwargs: subprocess.CompletedProcess(
                [], 0, stdout=b"" if args == ["docker", "ps", "--quiet"] else b"local", stderr=b""))
            config = {"services": {"keycloak": {"ports": [{"published": "18180"}]}}}
            compose_calls = []

            def compose(_state, _shared, args, **_kwargs):
                compose_calls.append(args)
                if args == ["config", "--format", "json"]:
                    return subprocess.CompletedProcess([], 0, stdout=json.dumps(config).encode(), stderr=b"")
                raise stack.StackError("build failed")

            with mock.patch.object(stack, "_verify_compose_paths"), \
                 mock.patch.object(stack, "_compose", side_effect=compose), \
                 mock.patch.object(stack, "_run", side_effect=run), \
                 mock.patch.object(stack, "_install_tls_target") as install_tls, \
                 mock.patch.object(stack, "_exec_migrations_and_bind") as migrate:
                with self.assertRaisesRegex(stack.StackError, "build failed"):
                    stack.up_target(state, shared)

            self.assertEqual([["config", "--format", "json"], ["build", "auth-gateway"]], compose_calls)
            self.assertEqual(2, run.call_count)  # Docker context and empty-container preflights.
            install_tls.assert_not_called()
            migrate.assert_not_called()

    def test_owner_policy_snapshot_requires_both_inputs_and_exact_digest(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            snapshot = root / "owner-policy.json"
            snapshot.write_bytes(b'{"policy":"owner-provided"}\n')
            digest = hashlib.sha256(snapshot.read_bytes()).hexdigest()

            self.assertIsNone(stack._require_lifecycle_subscriber_policy_configuration({
                "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED": "false",
            }))
            for env in (
                {"MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED": "true",
                 "MEDIA_POLICY_SNAPSHOT_HOST_PATH": str(snapshot)},
                {"MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED": "false",
                 "MEDIA_POLICY_SNAPSHOT_SHA256": digest},
            ):
                with self.subTest(env=env), self.assertRaisesRegex(
                        stack.StackError, "configured together|requires an owner policy"):
                    stack._require_lifecycle_subscriber_policy_configuration(env)

            with self.assertRaisesRegex(stack.StackError, "64 lowercase hexadecimal"):
                stack._owner_policy_snapshot_configuration({
                    "MEDIA_POLICY_SNAPSHOT_HOST_PATH": str(snapshot),
                    "MEDIA_POLICY_SNAPSHOT_SHA256": "A" * 64,
                })
            with self.assertRaisesRegex(stack.StackError, "SHA-256 does not match"):
                stack._owner_policy_snapshot_configuration({
                    "MEDIA_POLICY_SNAPSHOT_HOST_PATH": str(snapshot),
                    "MEDIA_POLICY_SNAPSHOT_SHA256": "0" * 64,
                })

    def test_owner_policy_snapshot_rejects_relative_missing_symlink_directory_and_oversize_paths(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            regular = root / "owner-policy.json"
            regular.write_bytes(b"policy")
            digest = hashlib.sha256(regular.read_bytes()).hexdigest()
            symlink = root / "owner-policy-link.json"
            symlink.symlink_to(regular)
            oversized = root / "oversized-policy.json"
            oversized.write_bytes(b"x" * (stack.MAX_OWNER_POLICY_SNAPSHOT_BYTES + 1))

            for path in (pathlib.Path("relative-policy.json"), root / "missing.json",
                         symlink, root, oversized):
                with self.subTest(path=path), self.assertRaises(stack.StackError):
                    stack._owner_policy_snapshot_configuration({
                        "MEDIA_POLICY_SNAPSHOT_HOST_PATH": str(path),
                        "MEDIA_POLICY_SNAPSHOT_SHA256": digest,
                    })

    def test_valid_owner_policy_snapshot_adds_read_only_mount_and_media_path_and_digest(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            state = root / "operator-state"
            state.mkdir()
            shared_compose = root / "shared/shared-services/auth-gateway/docker-compose.yml"
            shared_compose.parent.mkdir(parents=True)
            shared_compose.write_text("services: {}\n")
            stack._write_private(state / "target.json", json.dumps({"composeProject": "media-local-test"}))
            snapshot = root / "owner-policy.json"
            snapshot.write_bytes(b'{"policy":"owner-provided"}\n')
            digest = hashlib.sha256(snapshot.read_bytes()).hexdigest()
            stack._save_env(state, {
                "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED": "true",
                "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_WORKSPACE_ID": "workspace-id",
                "MEDIA_POLICY_SNAPSHOT_HOST_PATH": str(snapshot),
                "MEDIA_POLICY_SNAPSHOT_SHA256": digest,
            })

            config = stack._require_lifecycle_subscriber_policy_configuration(stack._env_values(state))
            self.assertEqual((str(snapshot), digest), config)
            args = stack._compose_args(state, shared_compose.parent.parent.parent,
                                       owner_policy_snapshot=config is not None)
            self.assertIn(str(stack.OWNER_POLICY_COMPOSE_FILE), args)

            source = stack.OWNER_POLICY_COMPOSE_FILE.read_text()
            self.assertIn("MEDIA_POLICY_SNAPSHOT_PATH: /run/media/owner-policy-snapshot.json", source)
            self.assertIn("MEDIA_POLICY_SNAPSHOT_SHA256: ${MEDIA_POLICY_SNAPSHOT_SHA256:?", source)
            self.assertIn("source: ${MEDIA_POLICY_SNAPSHOT_HOST_PATH:?", source)
            self.assertIn("target: /run/media/owner-policy-snapshot.json", source)
            self.assertIn("read_only: true", source)
            self.assertIn("create_host_path: false", source)

    def test_source_rights_allowlist_is_optional_and_requires_one_exact_target(self):
        target_id = "0123456789abcdef"
        target = {
            "id": target_id,
            "mediaDatabase": "media_" + target_id,
            "bucket": "media-local-" + target_id,
        }
        env = {
            "MEDIA_DB_URL": f"jdbc:postgresql://db:5432/media_{target_id}?sslmode=verify-full&sslrootcert=/run/media/ca.crt",
            "MEDIA_BUCKET": "media-local-" + target_id,
        }
        self.assertIsNone(stack._source_rights_allowlist_configuration(env, target))

        expected = stack._expected_source_rights_target(target, env)
        document = {"schema": stack.SOURCE_RIGHTS_ALLOWLIST_SCHEMA, "targets": [expected]}
        raw = json.dumps(document, separators=(",", ":")).encode()
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            state = root / "operator-state"
            state.mkdir()
            shared_compose = root / "shared/shared-services/auth-gateway/docker-compose.yml"
            shared_compose.parent.mkdir(parents=True)
            shared_compose.write_text("services: {}\n")
            stack._write_private(state / "target.json", json.dumps({"composeProject": "media-local-test"}))
            host_file = root / "root-owned-allowlist.json"
            env[stack.SOURCE_RIGHTS_ALLOWLIST_HOST_PATH_ENV] = str(host_file)
            with mock.patch.object(stack, "_read_root_owned_source_rights_allowlist", return_value=raw):
                self.assertEqual(str(host_file), stack._source_rights_allowlist_configuration(env, target))

            args = stack._compose_args(state, shared_compose.parent.parent.parent, source_rights_allowlist=True)
            self.assertIn(str(stack.SOURCE_RIGHTS_ALLOWLIST_COMPOSE_FILE), args)

        self.assertEqual(expected, document["targets"][0])

    def test_source_rights_allowlist_rejects_malformed_stale_or_broad_bindings(self):
        target_id = "0123456789abcdef"
        target = {
            "id": target_id,
            "mediaDatabase": "media_" + target_id,
            "bucket": "media-local-" + target_id,
        }
        env = {
            "MEDIA_DB_URL": f"jdbc:postgresql://db:5432/media_{target_id}?sslmode=verify-full&sslrootcert=/run/media/ca.crt",
            "MEDIA_BUCKET": "media-local-" + target_id,
        }
        expected = stack._expected_source_rights_target(target, env)
        valid = {"schema": stack.SOURCE_RIGHTS_ALLOWLIST_SCHEMA, "targets": [expected]}
        stack._parse_source_rights_allowlist(json.dumps(valid).encode(), expected)

        mismatched_target = {**expected, "s3Bucket": "another-bucket"}
        cases = (
            b"{",
            b'{"schema":"wrong","targets":[]}',
            b'{"schema":"media.dev.source-rights-target-allowlist.v1","schema":"duplicate","targets":[]}',
            json.dumps({**valid, "targets": [expected, expected]}).encode(),
            json.dumps({"schema": valid["schema"], "targets": [mismatched_target]}).encode(),
            json.dumps({**valid, "unexpected": True}).encode(),
            b"x" * (stack.MAX_SOURCE_RIGHTS_ALLOWLIST_BYTES + 1),
        )
        for raw in cases:
            with self.subTest(raw_length=len(raw)), self.assertRaises(stack.StackError):
                stack._parse_source_rights_allowlist(raw, expected)

        with self.assertRaisesRegex(stack.StackError, "absolute"):
            stack._source_rights_allowlist_configuration({
                **env, stack.SOURCE_RIGHTS_ALLOWLIST_HOST_PATH_ENV: "relative/allowlist.json",
            }, target)
        with tempfile.TemporaryDirectory() as temp:
            ordinary_file = pathlib.Path(temp) / "allowlist.json"
            ordinary_file.write_text(json.dumps(valid))
            with self.assertRaises(stack.StackError):
                stack._read_root_owned_source_rights_allowlist(ordinary_file)

    def test_source_rights_allowlist_up_preflight_fails_before_docker_and_override_is_read_only(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            state = root / "operator-state"
            state.mkdir()
            shared = root / "shared"
            shared.mkdir()
            stack._write_private(state / "target.json", json.dumps({
                "id": "0123456789abcdef", "mediaDatabase": "media_0123456789abcdef",
                "bucket": "media-local-0123456789abcdef", "composeProject": "media-local-test",
            }))
            stack._save_env(state, {
                "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED": "false",
                stack.SOURCE_RIGHTS_ALLOWLIST_HOST_PATH_ENV: "relative/allowlist.json",
            })
            with mock.patch.object(stack, "_run") as run:
                with self.assertRaisesRegex(stack.StackError, "must be absolute"):
                    stack.up_target(state, shared)
                run.assert_not_called()

            source = stack.SOURCE_RIGHTS_ALLOWLIST_COMPOSE_FILE.read_text()
            self.assertIn("MEDIA_DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_FILE: /run/media/source-rights-target-allowlist.json", source)
            self.assertIn("${MEDIA_DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_HOST_PATH:?", source)
            self.assertIn("target: /run/media/source-rights-target-allowlist.json", source)
            self.assertIn("read_only: true", source)
            self.assertIn("create_host_path: false", source)

    def test_lifecycle_subscriber_command_stages_grant_without_enabling_worker(self):
        with tempfile.TemporaryDirectory() as temp:
            state, shared, _, _, owner_request, target = self._owner_target_fixture(pathlib.Path(temp))
            stack._save_env(state, {
                "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED": "true",
                "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_WORKSPACE_ID": "stale-workspace",
            })
            grants = [
                {"scopes": stack.OWNER_SCOPES},
                {"scopes": stack.LIFECYCLE_SUBSCRIBER_SCOPES},
            ]
            stdout = io.StringIO()
            with mock.patch.object(stack, "_verify_compose_paths"), \
                 mock.patch.object(stack, "_ensure_lifecycle_subscriber_identity",
                                   return_value="subscriber-service-account-subject"), \
                 mock.patch.object(stack, "_apply_membership_grant", side_effect=grants) as apply_grant, \
                 contextlib.redirect_stdout(stdout):
                stack.lifecycle_subscriber_target(state, shared, "media-owner")

            env = stack._env_values(state)
            self.assertEqual("false", env["MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED"])
            self.assertEqual("", env["MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_WORKSPACE_ID"])
            self.assertIn("remains disabled", stdout.getvalue())
            self.assertEqual(2, apply_grant.call_count)
            self.assertEqual(stack.LIFECYCLE_SUBSCRIBER_SCOPES,
                             apply_grant.call_args_list[1].args[2]["scopes"])
            self.assertEqual(owner_request["workspaceId"],
                             stack._load_json(state / "target.json")["lifecycleSubscriberWorkspaceId"])

    def test_owner_target_requires_exact_active_target_bound_grant_readback(self):
        invalid_readbacks = (
            {"action": "REVOKE"},
            {"membershipRevision": None},
            {"membershipState": "EXPIRED"},
            {"scopes": ["media.operation-slice.list-projects.v1"]},
            {"scopes": sorted(stack.OWNER_SCOPES) + [stack.OWNER_SCOPES[0]]},
            {"targetBindingRef": "sha256:" + "b" * 64},
        )
        cases = [(None, "APPLIED"), *((overrides, "APPLIED") for overrides in invalid_readbacks),
                 (None, "REJECTED")]
        for overrides, status in cases:
            with self.subTest(readback=overrides, status=status), tempfile.TemporaryDirectory() as temp:
                state, shared, owner_file, subject, request, target = self._owner_target_fixture(pathlib.Path(temp))
                result = self._membership_result(
                    request, target, status=status, readback_overrides=overrides)
                with mock.patch.object(stack, "_env_values", return_value={}), \
                     mock.patch.object(stack, "_verify_compose_paths"), \
                     mock.patch.object(stack, "_ensure_owner", return_value=(subject, owner_file)), \
                     mock.patch.object(stack, "_compose", return_value=result) as compose, \
                     contextlib.redirect_stdout(io.StringIO()):
                    if overrides is None and status == "APPLIED":
                        stack.owner_target(state, shared, "media-owner", "media-local")
                    else:
                        with self.assertRaisesRegex(stack.StackError, "exact target-bound membership grant"):
                            stack.owner_target(state, shared, "media-owner", "media-local")
                compose.assert_called_once()
                self.assertEqual(json.dumps(request, separators=(",", ":")).encode(),
                                 compose.call_args.kwargs["input_bytes"])

    def test_existing_owner_scope_update_is_cas_bound_immutable_and_idempotent(self):
        with tempfile.TemporaryDirectory() as temp:
            state, shared, owner_file, subject, current, target = self._owner_target_fixture(pathlib.Path(temp))
            original = {**current, "scopes": stack.LEGACY_OWNER_SCOPES}
            request_path = owner_file.with_name(owner_file.stem + "-membership-request.json")
            stack._write_private(request_path, json.dumps(original), 0o400)

            request = stack._owner_scope_update_request(state, "media-owner", original)
            retry = stack._owner_scope_update_request(state, "media-owner", original)
            self.assertEqual(request, retry)
            self.assertEqual("1", request["expectedRevision"])
            self.assertEqual(stack.OWNER_SCOPES, request["scopes"])
            self.assertEqual(original["expiresAt"], request["expiresAt"])
            self.assertNotEqual(original["requestId"], request["requestId"])
            update_path = owner_file.with_name(owner_file.stem + "-membership-request-r2.json")
            self.assertEqual(0o400, update_path.stat().st_mode & 0o777)
            self.assertEqual(request, stack._owner_workspace_request(state, "media-owner"))

            applied = self._membership_result(request, target)
            with mock.patch.object(stack, "_env_values", return_value={}), \
                 mock.patch.object(stack, "_verify_compose_paths"), \
                 mock.patch.object(stack, "_ensure_owner", return_value=(subject, owner_file)), \
                 mock.patch.object(stack, "_compose", return_value=applied) as compose, \
                 contextlib.redirect_stdout(io.StringIO()):
                stack.owner_target(state, shared, "media-owner", "media-local", update_shared_scopes=True)
            compose.assert_called_once()
            self.assertEqual(request, json.loads(compose.call_args.kwargs["input_bytes"]))

            replayed = self._membership_result(request, target, status="REPLAYED")
            with mock.patch.object(stack, "_env_values", return_value={}), \
                 mock.patch.object(stack, "_verify_compose_paths"), \
                 mock.patch.object(stack, "_ensure_owner", return_value=(subject, owner_file)), \
                 mock.patch.object(stack, "_compose", return_value=replayed) as compose, \
                 contextlib.redirect_stdout(io.StringIO()):
                stack.owner_target(state, shared, "media-owner", "media-local")
            compose.assert_called_once()
            self.assertEqual(request, json.loads(compose.call_args.kwargs["input_bytes"]))

    def test_owner_scope_update_refuses_changed_original_binding(self):
        with tempfile.TemporaryDirectory() as temp:
            state, _, owner_file, _, current, _ = self._owner_target_fixture(pathlib.Path(temp))
            original = {**current, "scopes": stack.LEGACY_OWNER_SCOPES}
            request_path = owner_file.with_name(owner_file.stem + "-membership-request.json")
            stack._write_private(request_path, json.dumps(original), 0o400)
            update = stack._owner_scope_update_request(state, "media-owner", original)
            changed = {**original, "workspaceId": original["workspaceId"] + ".other"}
            with self.assertRaisesRegex(stack.StackError, "not bound to the local owner workspace"):
                stack._owner_scope_update_request(state, "media-owner", changed)
            update_path = owner_file.with_name(owner_file.stem + "-membership-request-r2.json")
            self.assertEqual(update, stack._load_json(update_path))

    def test_lifecycle_subscriber_rechecks_owner_grant_before_subscriber_grant(self):
        cases = ((True, None), (False, {"targetBindingRef": "sha256:" + "b" * 64}))
        for missing, overrides in cases:
            with self.subTest(readback=overrides), tempfile.TemporaryDirectory() as temp:
                state, shared, _, _, owner_request, target = self._owner_target_fixture(pathlib.Path(temp))
                stack._write_private(state / ".env", "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED=false\n", 0o600)
                result = self._membership_result(
                    owner_request, target, readback_overrides=overrides, missing_readback=missing)
                with mock.patch.object(stack, "_verify_compose_paths"), \
                     mock.patch.object(stack, "_compose", return_value=result) as compose, \
                     mock.patch.object(stack, "_ensure_lifecycle_subscriber_identity") as identity, \
                     mock.patch.object(stack, "_lifecycle_subscriber_membership_request") as subscriber_request:
                    with self.assertRaisesRegex(stack.StackError, "exact target-bound membership grant"):
                        stack.lifecycle_subscriber_target(state, shared, "media-owner")
                compose.assert_called_once()
                identity.assert_not_called()
                subscriber_request.assert_not_called()

    def test_target_binding_is_immutable_and_bound_to_database_identity(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            shared = root / "shared"
            (shared / "shared-services/auth-gateway/src/main/resources/db/migration/auth-gateway").mkdir(parents=True)
            (shared / "platform/java/audit/src/main/resources/db/migration/audit").mkdir(parents=True)
            (shared / "shared-services/auth-gateway/docker-compose.yml").write_text("services: {}\n")
            state = root / "operator-state"
            with mock.patch.object(stack, "_docker_context_endpoint", return_value="unix:///local/docker.sock"):
                stack.init_target(state, shared, new_local_target=True)
            stack._target_binding(state, shared, "1234567890123456789")
            target = stack._load_json(state / "target.json")
            payload = json.loads((state / "shared-bootstrap/target-binding.json").read_text())
            self.assertEqual("1234567890123456789", payload["serverSystemIdentifier"])
            self.assertEqual("DEVELOPMENT", payload["environment"])
            self.assertEqual("auth", payload["databaseName"])
            self.assertEqual(64, len(target["leafCertificateSha256"]))
            self.assertRegex(target["deployerPublicKeySha256"], r"^sha256:[0-9a-f]{64}$")
            bootstrap_path = state / "shared-bootstrap/membership-admin-bootstrap.json"
            bootstrap = json.loads(bootstrap_path.read_text())
            self.assertEqual(target["deployerPublicKeySha256"], bootstrap["deployerPublicKeySha256"])
            for name in ("auth-gateway-workspace-provisioner-username",
                         "auth-gateway-workspace-provisioner-password"):
                self.assertEqual((state / "secrets" / name).read_bytes(),
                                 (state / "shared-bootstrap" / name).read_bytes())
                self.assertEqual(0o400, (state / "shared-bootstrap" / name).stat().st_mode & 0o777)
            # Same exact identity reuses the immutable binding and signature.
            stack._target_binding(state, shared, "1234567890123456789")
            # Existing targets with the original raw-hex pin normalize without
            # changing the signed payload, certificate, key, or DB identity.
            target["deployerPublicKeySha256"] = target["deployerPublicKeySha256"].removeprefix("sha256:")
            bootstrap["deployerPublicKeySha256"] = bootstrap["deployerPublicKeySha256"].removeprefix("sha256:")
            stack._write_private(state / "target.json", json.dumps(target, indent=2, sort_keys=True) + "\n")
            stack._write_private(bootstrap_path, json.dumps(bootstrap, indent=2, sort_keys=True) + "\n", 0o400)
            stack._target_binding(state, shared, "1234567890123456789")
            target = stack._load_json(state / "target.json")
            bootstrap = json.loads(bootstrap_path.read_text())
            self.assertEqual(target["deployerPublicKeySha256"], bootstrap["deployerPublicKeySha256"])
            self.assertRegex(target["deployerPublicKeySha256"], r"^sha256:[0-9a-f]{64}$")
            with self.assertRaises(stack.StackError):
                stack._target_binding(state, shared, "2234567890123456789")

    def test_existing_target_cannot_be_reinitialized(self):
        with tempfile.TemporaryDirectory() as temp:
            state = pathlib.Path(temp) / "target"
            state.mkdir()
            with mock.patch.object(stack, "_docker_context_endpoint") as context:
                with self.assertRaisesRegex(stack.StackError, "reinitialization is refused"):
                    stack.init_target(state, pathlib.Path(temp), new_local_target=True)
                context.assert_not_called()

    def test_remote_docker_context_is_refused(self):
        calls = [
            mock.Mock(stdout=b"remote-prod\n"),
            mock.Mock(stdout=b'[{"Endpoints":{"docker":{"Host":"tcp://prod.example:2376"}}}]'),
        ]
        with mock.patch.object(stack, "_run", side_effect=calls):
            with self.assertRaisesRegex(stack.StackError, "remote Docker contexts are refused"):
                stack._docker_context_endpoint()

    def test_runner_rejects_arbitrary_selector_before_gradle(self):
        with mock.patch.object(stack, "_run") as run:
            with self.assertRaises(stack.StackError):
                stack.run_test("; rm -rf /")
            run.assert_not_called()

    def test_jdk27_detection_accepts_the_feature_release_version_format(self):
        self.assertTrue(stack._is_jdk27('openjdk version "27" 2026-09-15'))
        self.assertTrue(stack._is_jdk27('openjdk version "27.0.1" 2026-09-15'))
        self.assertFalse(stack._is_jdk27('openjdk version "127" 2026-09-15'))

    def test_gradle_lock_accepts_a_task_specific_writable_directory(self):
        with tempfile.TemporaryDirectory() as root:
            lock_dir = pathlib.Path(root) / "gradle-locks"
            with mock.patch.dict(os.environ, {"GHATANA_MEDIA_GRADLE_LOCK_DIR": str(lock_dir)}):
                with stack._gradle_lock():
                    self.assertTrue((lock_dir / "integration-tests.lock").is_file())

    def test_gradle_lock_rejects_relative_override_in_both_entrypoints(self):
        with mock.patch.dict(os.environ, {"GHATANA_MEDIA_GRADLE_LOCK_DIR": "relative-locks"}):
            with self.assertRaisesRegex(stack.StackError, "must be an absolute path"):
                stack._gradle_lock_directory()
        env = os.environ.copy()
        env["GHATANA_MEDIA_GRADLE_LOCK_DIR"] = "relative-locks"
        result = subprocess.run(
            [str(stack.MEDIA_ROOT / "gradlew"), "--version"], cwd=stack.MEDIA_ROOT,
            env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=10,
        )
        self.assertNotEqual(0, result.returncode)
        self.assertIn(b"must be an absolute path", result.stderr)

    def test_junit_result_requires_exact_selected_method_and_clean_outcome(self):
        selector = "j18-canonical"
        test_class = stack.TEST_SELECTORS[selector]
        test_method = stack.TEST_SELECTOR_METHODS[selector]
        xml = (f'<testsuite tests="1" skipped="0" failures="0" errors="0">'
               f'<testcase classname="{test_class}" name="{test_method}()" />'
               "</testsuite>").encode()
        self.assertEqual((1, 0, 0, 0), stack._validate_junit_result(xml, selector))

        for case in (
            f'<testsuite tests="1" skipped="0" failures="0" errors="0"><testcase classname="{test_class}" name="someOtherMethod()" /></testsuite>',
            '<testsuite tests="1" skipped="0" failures="0" errors="0"><testcase classname="unrelated.Test" name="canonicalJ18RenderPublishesAndReplaysAcrossLauncherRestart()" /></testsuite>',
            f'<testsuite tests="1" skipped="1" failures="0" errors="0"><testcase classname="{test_class}" name="{test_method}()"><skipped /></testcase></testsuite>',
            f'<testsuite tests="1" skipped="0" failures="1" errors="0"><testcase classname="{test_class}" name="{test_method}()"><failure /></testcase></testsuite>',
            f'<testsuite tests="1" skipped="0" failures="0" errors="1"><testcase classname="{test_class}" name="{test_method}()"><error /></testcase></testsuite>',
        ):
            with self.subTest(case=case), self.assertRaises(stack.StackError):
                stack._validate_junit_result(case.encode(), selector)

    def test_junit_result_rejects_missing_cases_and_malformed_xml(self):
        for xml in (b"<testsuite />", b"<testsuite><testcase"):
            with self.subTest(xml=xml), self.assertRaises(stack.StackError):
                stack._validate_junit_result(xml, "j18-canonical")

    def test_junit_result_rejects_unexpected_root_and_inconsistent_summary(self):
        test_class = stack.TEST_SELECTORS["j18-canonical"]
        test_method = stack.TEST_SELECTOR_METHODS["j18-canonical"]
        xmls = (
            f'<other tests="1"><testcase classname="{test_class}" name="{test_method}()" /></other>',
            f'<testsuite tests="2" skipped="0" failures="0" errors="0"><testcase classname="{test_class}" name="{test_method}()" /></testsuite>',
            f'<testsuite tests="1" skipped="0" failures="0" errors="0"><testcase classname="{test_class}" name="{test_method}()"><failure /></testcase></testsuite>',
            f'<testsuites tests="2" skipped="0" failures="0" errors="0"><testsuite tests="1" skipped="0" failures="0" errors="0"><testcase classname="{test_class}" name="{test_method}()" /></testsuite></testsuites>',
        )
        for xml in xmls:
            with self.subTest(xml=xml), self.assertRaises(stack.StackError):
                stack._validate_junit_result(xml.encode(), "j18-canonical")

    def test_junit_capture_rejects_in_place_mutation(self):
        with tempfile.TemporaryDirectory() as root:
            report = pathlib.Path(root) / "report.xml"
            with self.assertRaisesRegex(stack.StackError, "no readable JUnit XML"):
                stack._capture_junit_result(report, "j18-canonical")
            report.write_text("<testsuite />")
            before = mock.Mock(st_dev=1, st_ino=2, st_size=10, st_mtime_ns=3)
            after = mock.Mock(st_dev=1, st_ino=2, st_size=11, st_mtime_ns=4)
            with mock.patch.object(stack.os, "fstat", side_effect=[before, after]):
                with self.assertRaisesRegex(stack.StackError, "changed while"):
                    stack._capture_junit_result(report, "j18-canonical")

    def test_junit_result_rejects_a_stale_unchanged_report(self):
        signature = (1, 2, 3, 4)
        with self.assertRaisesRegex(stack.StackError, "stale"):
            stack._validate_junit_freshness(signature, signature, 4, reused=False)
        with self.assertRaisesRegex(stack.StackError, "stale"):
            stack._validate_junit_freshness(None, (1, 2, 3, 4), 5, reused=False)
        stack._validate_junit_freshness(signature, signature, 5, reused=True)

    def test_test_runner_keeps_host_lock_through_junit_capture_and_validation(self):
        selector = "j18-canonical"
        active = {"locked": False}
        original_capture = stack._capture_junit_result
        original_validate = stack._validate_junit_result

        @contextlib.contextmanager
        def lock():
            active["locked"] = True
            try:
                yield 93
            finally:
                active["locked"] = False

        def capture(*args, **kwargs):
            self.assertTrue(active["locked"], "JUnit capture must remain under the Gradle host lock")
            return original_capture(*args, **kwargs)

        def validate(*args, **kwargs):
            self.assertTrue(active["locked"], "JUnit validation must remain under the Gradle host lock")
            return original_validate(*args, **kwargs)

        with tempfile.TemporaryDirectory() as root:
            root_path = pathlib.Path(root)
            report = root_path / "integration-tests/build/test-results/test" / f"TEST-{stack.TEST_SELECTORS[selector]}.xml"
            report.parent.mkdir(parents=True)
            xml = (
                f'<testsuite tests="1" skipped="0" failures="0" errors="0">'
                f'<testcase classname="{stack.TEST_SELECTORS[selector]}" '
                f'name="{stack.TEST_SELECTOR_METHODS[selector]}()" /></testsuite>'
            )

            def run(command, **kwargs):
                if command[-1:] == ["-version"]:
                    return subprocess.CompletedProcess(command, 0, b"", b'openjdk version "27.0.1"')
                self.assertEqual("93", kwargs["env"]["GHATANA_MEDIA_GRADLE_LOCK_FD"])
                self.assertEqual((93,), kwargs["pass_fds"])
                report.write_text(xml)
                return subprocess.CompletedProcess(command, 0, b"", b"")

            with (
                mock.patch.object(stack, "MEDIA_ROOT", root_path),
                mock.patch.object(stack, "_gradle_lock", side_effect=lock),
                mock.patch.object(stack, "_capture_junit_result", side_effect=capture),
                mock.patch.object(stack, "_validate_junit_result", side_effect=validate),
                mock.patch.object(stack, "_run", side_effect=run),
            ):
                stack.run_test(selector)
        self.assertFalse(active["locked"])

    def test_gradle_wrapper_serializes_direct_builds_on_the_shared_lock(self):
        with tempfile.TemporaryDirectory() as root:
            root_path = pathlib.Path(root)
            java_home = root_path / "jdk"
            java_bin = java_home / "bin" / "java"
            java_bin.parent.mkdir(parents=True)
            events = root_path / "events.txt"
            java_bin.write_text(
                "#!/usr/bin/env python3\n"
                "import pathlib, sys, time\n"
                f"events = pathlib.Path({str(events)!r})\n"
                "with events.open('a') as out: out.write('start\\n')\n"
                "time.sleep(0.2)\n"
                "with events.open('a') as out: out.write('end\\n')\n"
            )
            java_bin.chmod(0o755)
            env = os.environ.copy()
            env["JAVA_HOME"] = str(java_home)
            env["GHATANA_MEDIA_GRADLE_LOCK_DIR"] = str(root_path / "locks")
            first = subprocess.Popen(
                [str(stack.MEDIA_ROOT / "gradlew"), "--version"], cwd=stack.MEDIA_ROOT,
                env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            )
            second = subprocess.Popen(
                [str(stack.MEDIA_ROOT / "gradlew"), "--version"], cwd=stack.MEDIA_ROOT,
                env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            )
            first_output = first.communicate(timeout=10)
            second_output = second.communicate(timeout=10)
            self.assertEqual(0, first.returncode, first_output)
            self.assertEqual(0, second.returncode, second_output)
            self.assertEqual(["start", "end", "start", "end"], events.read_text().splitlines())

            inherited_env = env.copy()
            with mock.patch.dict(os.environ, {"GHATANA_MEDIA_GRADLE_LOCK_DIR": str(root_path / "locks")}):
                with stack._gradle_lock() as lock_fd:
                    inherited_env["GHATANA_MEDIA_GRADLE_LOCK_FD"] = str(lock_fd)
                    inherited = subprocess.run(
                        [str(stack.MEDIA_ROOT / "gradlew"), "--version"], cwd=stack.MEDIA_ROOT,
                        env=inherited_env, pass_fds=(lock_fd,), stdout=subprocess.PIPE,
                        stderr=subprocess.PIPE, timeout=10,
                    )
            self.assertEqual(0, inherited.returncode, (inherited.stdout, inherited.stderr))
            self.assertEqual(["start", "end", "start", "end", "start", "end"], events.read_text().splitlines())

    def test_settings_lock_serializes_raw_gradle_and_clean_wrapper_invocations(self):
        settings = (stack.MEDIA_ROOT / "settings.gradle.kts").read_text()
        self.assertIn("scripts/gradle-host-lock.sh", settings)
        self.assertIn('System.getProperty("ghatana.media.gradle.lockHeld")', settings)
        self.assertIn('ProcessBuilder("flock", "--exclusive", "--nonblock"', settings)
        self.assertIn("-Dghatana.media.gradle.lockHeld=true", (stack.MEDIA_ROOT / "gradlew").read_text())

        with tempfile.TemporaryDirectory() as root:
            root_path = pathlib.Path(root)
            lock_file = root_path / "locks" / "integration-tests.lock"
            lock_file.parent.mkdir()
            fake_bin = root_path / "bin"
            fake_bin.mkdir()
            flock_probe = fake_bin / "flock"
            attempted_lock = root_path / "clean-attempted-lock"
            flock_probe.write_text(
                "#!/bin/sh\n"
                f"printf attempted > {str(attempted_lock)!r}\n"
                "exec /usr/bin/flock \"$@\"\n"
            )
            flock_probe.chmod(0o755)
            java_home = root_path / "jdk"
            java_bin = java_home / "bin" / "java"
            java_bin.parent.mkdir(parents=True)
            launched = root_path / "gradle-clean-started"
            java_bin.write_text(
                "#!/usr/bin/env python3\n"
                "import pathlib\n"
                f"pathlib.Path({str(launched)!r}).write_text('started')\n"
            )
            java_bin.chmod(0o755)
            env = os.environ.copy()
            env["JAVA_HOME"] = str(java_home)
            env["GHATANA_MEDIA_GRADLE_LOCK_DIR"] = str(lock_file.parent)
            env["PATH"] = str(fake_bin) + os.pathsep + env.get("PATH", "")

            processes = []
            raw_gradle = clean = None
            try:
                raw_gradle = subprocess.Popen(
                    [str(stack.MEDIA_ROOT / "scripts/gradle-host-lock.sh"), str(lock_file)],
                    stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                )
                processes.append(raw_gradle)
                self.assertEqual(b"LOCKED\n", raw_gradle.stdout.readline())
                clean = subprocess.Popen(
                    [str(stack.MEDIA_ROOT / "gradlew"), "clean"], cwd=stack.MEDIA_ROOT,
                    env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                )
                processes.append(clean)
                deadline = time.monotonic() + 10
                while not attempted_lock.exists() and time.monotonic() < deadline:
                    if clean.poll() is not None:
                        break
                    time.sleep(0.01)
                self.assertTrue(attempted_lock.exists(), "clean must reach the shared lock before this assertion")
                self.assertFalse(launched.exists(), "clean must not reach Gradle while the shared lock is held")

                raw_gradle.stdin.close()
                raw_gradle.stdin = None
                raw_output = raw_gradle.communicate(timeout=10)
                clean_output = clean.communicate(timeout=10)
                self.assertEqual(0, raw_gradle.returncode, raw_output)
                self.assertEqual(0, clean.returncode, clean_output)
                self.assertTrue(launched.is_file())
            finally:
                if raw_gradle is not None and raw_gradle.stdin is not None:
                    raw_gradle.stdin.close()
                    raw_gradle.stdin = None
                for process in processes:
                    if process.poll() is None:
                        process.terminate()
                    try:
                        process.communicate(timeout=5)
                    except subprocess.TimeoutExpired:
                        process.kill()
                        process.communicate(timeout=5)

    def test_gradle_wrapper_rejects_unlocked_inherited_fd_when_lock_is_held(self):
        with tempfile.TemporaryDirectory() as root:
            root_path = pathlib.Path(root)
            lock_dir = root_path / "locks"
            lock_file = lock_dir / "integration-tests.lock"
            java_home = root_path / "jdk"
            java_bin = java_home / "bin" / "java"
            java_bin.parent.mkdir(parents=True)
            launched = root_path / "java-launched"
            java_bin.write_text(
                "#!/usr/bin/env python3\n"
                "import pathlib\n"
                f"pathlib.Path({str(launched)!r}).write_text('unexpected')\n"
            )
            java_bin.chmod(0o755)
            env = os.environ.copy()
            env["JAVA_HOME"] = str(java_home)
            env["GHATANA_MEDIA_GRADLE_LOCK_DIR"] = str(lock_dir)

            with mock.patch.dict(os.environ, {"GHATANA_MEDIA_GRADLE_LOCK_DIR": str(lock_dir)}):
                with stack._gradle_lock():
                    unlocked_fd = os.open(lock_file, os.O_RDWR)
                    try:
                        env["GHATANA_MEDIA_GRADLE_LOCK_FD"] = str(unlocked_fd)
                        result = subprocess.run(
                            [str(stack.MEDIA_ROOT / "gradlew"), "--version"], cwd=stack.MEDIA_ROOT,
                            env=env, pass_fds=(unlocked_fd,), stdout=subprocess.PIPE,
                            stderr=subprocess.PIPE, timeout=10,
                        )
                    finally:
                        os.close(unlocked_fd)

            self.assertNotEqual(0, result.returncode)
            self.assertIn(b"not held or cannot be acquired", result.stderr)
            self.assertFalse(launched.exists())

    def test_selector_runner_uses_the_focused_runtime_integration_closure(self):
        command = stack._selector_gradle_command("j13")
        self.assertIn("-Pghatana.media.compositeScope=FOCUSED", command)
        self.assertIn("-Pghatana.media.focusedModules=runtime-integration", command)
        self.assertIn("--offline", command)
        self.assertNotIn("-Pghatana.media.compositeScope=FULL", command)

    def test_workload_delegation_selector_targets_authority_restart_integration(self):
        selector = "workload-delegation"
        test_class = "com.ghatana.media.launcher.MediaWorkloadDelegationAuthorityRestartIT"
        self.assertIn(selector, stack.TEST_SELECTORS)
        self.assertEqual(test_class, stack.TEST_SELECTORS[selector])

        command = stack._selector_gradle_command(selector)
        self.assertEqual(test_class, command[command.index("--tests") + 1])
        self.assertIn(":services:media:integration-tests:test", command)
        self.assertIn("--offline", command)

    def test_job_recovery_selector_targets_one_browser_test_and_class_report(self):
        selector = "job-recovery"
        test_class = "com.ghatana.media.integration.MediaDevIssuerHeadlessRestartIT"
        test_method = "ownerIssuedDevIdentityCompletesAndReadsBackUploadAndTranscodeAcrossRestart"
        self.assertIn(selector, stack.TEST_SELECTORS)
        self.assertEqual(test_class, stack.TEST_SELECTORS[selector])
        self.assertEqual(test_method, stack.TEST_SELECTOR_METHODS[selector])

        command = stack._selector_gradle_command(selector)
        self.assertEqual(test_class + "." + test_method, command[command.index("--tests") + 1])
        self.assertIn("-Pghatana.media.compositeScope=FOCUSED", command)
        self.assertIn("-Pghatana.media.focusedModules=runtime-integration", command)
        self.assertIn("--offline", command)
        self.assertEqual(
            stack.MEDIA_ROOT / "integration-tests/build/test-results/test"
            / f"TEST-{test_class}.xml",
            stack._selector_report_path(selector),
        )

    def test_render_tool_environment_maps_media_paths_without_overriding_ghatana_values(self):
        env = {
            "PATH": "/task/bin",
            "MEDIA_DEV_RENDER_FFMPEG": "/media/ffmpeg",
            "MEDIA_DEV_RENDER_FFPROBE": "/media/ffprobe",
            "GHATANA_MEDIA_FFMPEG": "/owner/ffmpeg",
        }
        with mock.patch.object(stack.shutil, "which") as which:
            stack._configure_render_tool_environment(env)

        which.assert_not_called()
        self.assertEqual("/media/ffmpeg", env["MEDIA_DEV_RENDER_FFMPEG"])
        self.assertEqual("/media/ffprobe", env["MEDIA_DEV_RENDER_FFPROBE"])
        self.assertEqual("/owner/ffmpeg", env["GHATANA_MEDIA_FFMPEG"])
        self.assertEqual("/media/ffprobe", env["GHATANA_MEDIA_FFPROBE"])

    def test_render_tool_environment_maps_installed_tools_when_environment_is_missing(self):
        env = {"PATH": "/task/bin"}
        with mock.patch.object(
                stack.shutil, "which", side_effect=["/usr/bin/ffmpeg", "/usr/bin/ffprobe"]) as which:
            stack._configure_render_tool_environment(env)

        self.assertEqual(2, which.call_count)
        self.assertEqual("/usr/bin/ffmpeg", env["MEDIA_DEV_RENDER_FFMPEG"])
        self.assertEqual("/usr/bin/ffprobe", env["MEDIA_DEV_RENDER_FFPROBE"])
        self.assertEqual("/usr/bin/ffmpeg", env["GHATANA_MEDIA_FFMPEG"])
        self.assertEqual("/usr/bin/ffprobe", env["GHATANA_MEDIA_FFPROBE"])

    def test_render_tool_environment_uses_explicit_ghatana_paths_before_path_fallback(self):
        env = {
            "PATH": "/task/bin",
            "GHATANA_MEDIA_FFMPEG": "/owner/ffmpeg",
            "GHATANA_MEDIA_FFPROBE": "/owner/ffprobe",
        }
        with mock.patch.object(stack.shutil, "which") as which:
            stack._configure_render_tool_environment(env)

        which.assert_not_called()
        self.assertEqual("/owner/ffmpeg", env["MEDIA_DEV_RENDER_FFMPEG"])
        self.assertEqual("/owner/ffprobe", env["MEDIA_DEV_RENDER_FFPROBE"])

    def test_local_identity_api_json_uses_the_http_helper_contract(self):
        with mock.patch.object(stack, "_container_api", return_value=(200, b'{"enabled":true}')) as request:
            status, value = stack._api_json("GET", "/admin/realms/ghatana-media/clients", "worker-token")
        self.assertEqual((200, {"enabled": True}), (status, value))
        request.assert_called_once_with(
            "GET", "/admin/realms/ghatana-media/clients", token="worker-token", body=None)

    def test_workspace_tenant_mapper_uses_the_owner_profile_attribute(self):
        expected = next(mapper for mapper in stack._workspace_mappers()
                        if mapper["name"] == "workspace-tenant-id")
        existing = {**expected, "id": "mapper-id", "config": {**expected["config"], "user.attribute": "tenantId"}}
        with mock.patch.object(stack, "_api_json", side_effect=[(200, [existing]), (204, None)]) as request:
            stack._ensure_protocol_mappers("admin-token", "client-id", [expected], "local Explorer")
        self.assertEqual("tenant_id", request.call_args.args[3]["config"]["user.attribute"])
        self.assertEqual("mapper-id", request.call_args.args[3]["id"])

    def test_explorer_reconciliation_removes_roles_scope_and_creates_all_managed_mappers(self):
        calls = []
        scope_reads = {"default-client-scopes": 0, "optional-client-scopes": 0}
        mapper_reads = 0

        def api(method, path, token, body=None):
            nonlocal mapper_reads
            calls.append((method, path, body))
            for endpoint, others in (("default-client-scopes", [{"id": "profile-scope-id", "name": "profile"}]),
                                     ("optional-client-scopes", [{"id": "phone-scope-id", "name": "phone"}])):
                if method == "GET" and path.endswith("/" + endpoint):
                    scope_reads[endpoint] += 1
                    if scope_reads[endpoint] == 1:
                        return 200, [{"id": "roles-scope-id", "name": "roles"}, *others]
                    return 200, others
            if method == "GET" and path.endswith("/protocol-mappers/models"):
                mapper_reads += 1
                if mapper_reads == 1:
                    return 200, []
                installed = [body for verb, _, body in calls if verb == "POST" and body is not None]
                return 200, [{**mapper, "id": f"mapper-{mapper['name']}",
                              "config": {**mapper["config"], "keycloak-default": "false"}}
                             for mapper in installed]
            if method == "DELETE":
                return 204, None
            if method == "POST":
                return 201, None
            self.fail(f"unexpected Keycloak request: {method} {path}")

        with mock.patch.object(stack, "_api_json", side_effect=api):
            stack._ensure_explorer_token_surface("admin-token", "explorer-client-id")

        deletes = [path for method, path, _ in calls if method == "DELETE"]
        self.assertEqual(2, len(deletes))
        self.assertTrue(any("/default-client-scopes/roles-scope-id" in path for path in deletes))
        self.assertTrue(any("/optional-client-scopes/roles-scope-id" in path for path in deletes))
        self.assertEqual({"default-client-scopes": 2, "optional-client-scopes": 2}, scope_reads)
        self.assertEqual(2, mapper_reads)
        installed = [body for method, _, body in calls if method == "POST"]
        self.assertEqual({mapper["name"] for mapper in stack._explorer_mappers()},
                         {mapper["name"] for mapper in installed})
        direct_roles = next(mapper for mapper in installed
                            if mapper["name"] == "media-explorer-realm-roles")
        self.assertEqual("oidc-usermodel-realm-role-mapper", direct_roles["protocolMapper"])
        self.assertEqual("realm_access.roles", direct_roles["config"]["claim.name"])
        self.assertEqual("true", direct_roles["config"]["access.token.claim"])

    def test_explorer_reconciliation_fails_closed_on_scope_or_mapper_readback_mismatch(self):
        for mismatch in ("scope", "mapper"):
            with self.subTest(mismatch=mismatch):
                scope_reads = {"default-client-scopes": 0, "optional-client-scopes": 0}
                mapper_reads = 0
                calls = []

                def api(method, path, token, body=None):
                    nonlocal mapper_reads
                    calls.append((method, path, body))
                    for endpoint in scope_reads:
                        if method == "GET" and path.endswith("/" + endpoint):
                            scope_reads[endpoint] += 1
                            if scope_reads[endpoint] == 1:
                                return 200, [{"id": f"{endpoint}-roles", "name": "roles"}]
                            if mismatch == "scope" and endpoint == "default-client-scopes":
                                return 200, [{"id": f"{endpoint}-roles", "name": "roles"}]
                            return 200, []
                    if method == "GET" and path.endswith("/protocol-mappers/models"):
                        mapper_reads += 1
                        if mapper_reads == 1:
                            return 200, []
                        installed = [entry[2] for entry in calls if entry[0] == "POST" and entry[2] is not None]
                        readback = [{**mapper, "id": f"mapper-{mapper['name']}"} for mapper in installed]
                        if mismatch == "mapper":
                            readback[0] = {**readback[0],
                                           "config": {**readback[0]["config"], "claim.value": "wrong"}}
                        return 200, readback
                    if method == "DELETE":
                        return 204, None
                    if method == "POST":
                        return 201, None
                    self.fail(f"unexpected Keycloak request: {method} {path}")

                with mock.patch.object(stack, "_api_json", side_effect=api):
                    if mismatch == "scope":
                        with self.assertRaisesRegex(stack.StackError, "role scope remains assigned"):
                            stack._ensure_explorer_token_surface("admin-token", "explorer-client-id")
                        self.assertEqual(2, scope_reads["optional-client-scopes"])
                        self.assertEqual(0, mapper_reads)
                    else:
                        with self.assertRaisesRegex(stack.StackError, "mapper readback does not match"):
                            stack._ensure_explorer_token_surface("admin-token", "explorer-client-id")
                        self.assertEqual(2, mapper_reads)

    def test_explorer_protocol_mapper_reconciliation_updates_drift_and_creates_missing(self):
        expected = stack._explorer_mappers()[:2]
        drifted = {**expected[0], "id": "workspace-purpose-id",
                   "config": {**expected[0]["config"], "claim.value": "wrong-purpose"}}
        calls = []

        def api(method, path, token, body=None):
            calls.append((method, path, body))
            if method == "GET":
                return 200, [drifted]
            if method == "PUT":
                return 204, None
            if method == "POST":
                return 201, None
            self.fail(f"unexpected Keycloak request: {method} {path}")

        with mock.patch.object(stack, "_api_json", side_effect=api):
            stack._ensure_protocol_mappers("admin-token", "explorer-client-id", expected, "test Explorer")

        updates = [call for call in calls if call[0] == "PUT"]
        creates = [call for call in calls if call[0] == "POST"]
        self.assertEqual(1, len(updates))
        self.assertEqual("workspace-purpose-id", updates[0][2]["id"])
        self.assertEqual(expected[0]["config"], updates[0][2]["config"])
        self.assertEqual([expected[1]], [call[2] for call in creates])

    def test_s3_bucket_bootstrap_sends_credentials_only_over_stdin(self):
        env = {"MINIO_ROOT_USER": "local-user", "MINIO_ROOT_PASSWORD": "private-s3-password"}
        results = [subprocess.CompletedProcess([], 0), subprocess.CompletedProcess([], 0)]
        with mock.patch.object(stack, "_compose", side_effect=results) as compose:
            stack._create_bucket(pathlib.Path("state"), pathlib.Path("shared"), env, "media-local-bucket")
        first_args = compose.call_args_list[0].args[2]
        first_input = compose.call_args_list[0].kwargs["input_bytes"]
        second_args = compose.call_args_list[1].args[2]
        self.assertIn("alias", first_args)
        self.assertIn("mb", second_args)
        self.assertNotIn("local-user", " ".join(first_args))
        self.assertNotIn("private-s3-password", " ".join(first_args))
        self.assertEqual(b"local-user\nprivate-s3-password\n", first_input)

    def test_compose_sources_keep_endpoints_loopback_only_and_no_latest_images(self):
        source = (STACK_PATH.parent / "compose.yml").read_text()
        self.assertIn('127.0.0.1:18180:8080', source)
        self.assertIn('127.0.0.1:18443:8443', source)
        self.assertIn('127.0.0.1:18090:8090', source)
        self.assertIn('127.0.0.1:19000:9000', source)
        self.assertNotIn('5432:5432', source)
        self.assertNotIn(":latest", source)
        self.assertIn("MEDIA_JOB_WORKLOAD_CLIENT_SECRET_FILE", source)
        self.assertIn("MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED: ${MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED:-false}", source)
        self.assertIn("MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_WORKSPACE_ID", source)
        self.assertIn("MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_TOKEN_URL", source)
        self.assertIn("media-lifecycle-subscriber-client-secret:/run/secrets/media-lifecycle-subscriber-client-secret:ro", source)
        self.assertIn("/run/media/trust.p12:ro", source)
        self.assertIn("/run/media/ca.crt:ro", source)
        self.assertIn("trustStorePassword", source)
        self.assertIn("MEDIA_DEV_JWT_HMAC_SECRET", source)
        self.assertIn("MEDIA_DEV_IDENTITY_ENABLED: ${MEDIA_DEV_IDENTITY_ENABLED:-false}", source)
        self.assertIn("MEDIA_DEV_JWT_HMAC_SECRET: ${MEDIA_DEV_JWT_HMAC_SECRET:-}", source)
        self.assertIn("MEDIA_RIGHTS_DEV_ENABLED: ${MEDIA_RIGHTS_DEV_ENABLED:-false}", source)
        self.assertIn('MEDIA_JOB_DELEGATION_REQUIRED: "true"', source)
        self.assertIn("MEDIA_OIDC_REQUIRED: ${MEDIA_OIDC_REQUIRED:-true}", source)
        self.assertIn(
            'MEDIA_OIDC_JWKS_URI: "${MEDIA_OIDC_JWKS_URI:-https://shared-https:9443/', source
        )
        self.assertIn("MEDIA_OIDC_TENANT_CLAIM: ${MEDIA_OIDC_TENANT_CLAIM:-tenant_id}", source)
        self.assertIn(
            "MEDIA_OIDC_PERMISSION_CLAIMS: ${MEDIA_OIDC_PERMISSION_CLAIMS:-realm_access.roles}", source
        )
        example = (STACK_PATH.parents[2] / ".env.example").read_text()
        for key in (
            "WORKSPACE_OIDC_ISSUER",
            "WORKSPACE_OIDC_JWKS_URL",
            "WORKSPACE_OIDC_AUDIENCE",
            "VITE_MEDIA_OIDC_ISSUER",
            "VITE_MEDIA_OIDC_CLIENT_ID",
            "MEDIA_OIDC_ISSUER",
            "MEDIA_OIDC_AUDIENCE",
            "MEDIA_OIDC_REQUIRED",
            "MEDIA_OIDC_JWKS_URI",
            "MEDIA_OIDC_TENANT_CLAIM",
            "MEDIA_OIDC_PERMISSION_CLAIMS",
            "MEDIA_DEV_IDENTITY_ENABLED",
            "MEDIA_DEV_JWT_HMAC_SECRET",
            "MEDIA_RIGHTS_DEV_ENABLED",
        ):
            self.assertRegex(example, rf"(?m)^{key}=.*$")
        self.assertRegex(example, r"(?m)^MEDIA_DEV_IDENTITY_ENABLED=false$")
        self.assertRegex(example, r"(?m)^MEDIA_DEV_JWT_HMAC_SECRET=$")
        self.assertRegex(example, r"(?m)^MEDIA_RIGHTS_DEV_ENABLED=false$")
        self.assertNotIn("MEDIA_OIDC_JWKS_URI: http://keycloak", source)
        self.assertIn("MEDIA_TIMELINE_DB_URL", source)
        self.assertIn("media-dev-entrypoint", source)
        self.assertIn("MEDIA_DEV_RENDER_FFMPEG: /usr/bin/ffmpeg", source)
        dockerfile = (STACK_PATH.parent / "Media.Dockerfile").read_text()
        self.assertIn("ffmpeg=8.1.4-r0", dockerfile)
        self.assertIn("socat=1.8.1.3-r0", dockerfile)
        self.assertIn("!deploy/local-dev/media-dev-entrypoint.sh", (STACK_PATH.parents[2] / ".dockerignore").read_text())


if __name__ == "__main__":
    unittest.main()
