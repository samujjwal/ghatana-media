from __future__ import annotations

import pytest
from httpx import ASGITransport, AsyncClient

from document_intelligence.app import create_app
from document_intelligence.auth import CATALOG_PERMISSION, PARSE_PERMISSION, InvalidWorkloadToken, WorkloadIdentity
from document_intelligence.config import WorkerSettings
from document_intelligence.lifecycle import WorkerRuntime


class _TestAuthenticator:
    def __init__(self, permissions):
        self.permissions = frozenset(permissions)

    def authenticate(self, token):
        if token != "signed-test-token":
            raise InvalidWorkloadToken("invalid test token")
        return WorkloadIdentity("test-subject", "media-local", "media-document-intelligence", self.permissions)


@pytest.mark.asyncio
async def test_health_remains_public_and_api_fails_closed_without_oidc_configuration(tmp_path):
    settings = WorkerSettings(temp_root=tmp_path, model_cache_root=tmp_path)
    app = create_app(settings, WorkerRuntime.create(settings))
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://worker") as client:
        health = await client.get("/healthz")
        catalog = await client.get("/v1/providers")
        extract = await client.post("/v1/extract", json={})
    assert health.status_code == 200
    assert catalog.status_code == 503
    assert catalog.json()["code"] == "AUTHENTICATION_NOT_CONFIGURED"
    assert extract.status_code == 403
    assert extract.json()["code"] == "INSUFFICIENT_PERMISSION"


@pytest.mark.asyncio
async def test_catalog_and_parse_operations_require_bearer_and_the_operation_permission(tmp_path):
    settings = WorkerSettings(temp_root=tmp_path, model_cache_root=tmp_path)
    app = create_app(settings, WorkerRuntime.create(settings),
                     authenticator=_TestAuthenticator({CATALOG_PERMISSION}))
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://worker") as client:
        no_bearer = await client.get("/v1/providers")
        catalog = await client.get("/v1/providers", headers={"Authorization": "Bearer signed-test-token"})
        cancel = await client.delete(
            "/v1/operations/operation-1",
            headers={"Authorization": "Bearer signed-test-token", "X-Operation-Generation": "a" * 32},
        )
    assert no_bearer.status_code == 401
    assert no_bearer.headers["www-authenticate"] == "Bearer"
    # Catalog permission is accepted before the not-ready provider state is evaluated.
    assert catalog.status_code == 503
    assert catalog.json()["code"] != "AUTHENTICATION_NOT_CONFIGURED"
    assert cancel.status_code == 403
    assert cancel.json()["code"] == "INSUFFICIENT_PERMISSION"


@pytest.mark.asyncio
async def test_health_and_readiness_are_the_only_public_health_routes(tmp_path):
    settings = WorkerSettings(temp_root=tmp_path, model_cache_root=tmp_path)
    app = create_app(settings, WorkerRuntime.create(settings))
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://worker") as client:
        health = await client.get("/healthz")
        ready = await client.get("/readyz")
        runtime_assets = await client.get("/v1/runtime-assets")
        parse = await client.post("/v1/parse")
        cancel = await client.delete("/v1/operations/operation-1")
    assert health.status_code == 200
    assert ready.status_code in {200, 503}
    assert runtime_assets.status_code == 503
    assert runtime_assets.json()["code"] == "AUTHENTICATION_NOT_CONFIGURED"
    assert parse.status_code == 401
    assert parse.json()["code"] == "AUTHENTICATION_REQUIRED"
    assert cancel.status_code == 401
    assert cancel.json()["code"] == "AUTHENTICATION_REQUIRED"
