from __future__ import annotations

import json
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import jwt
import pytest
from cryptography.hazmat.primitives.asymmetric import rsa

from document_intelligence.auth import (
    CATALOG_PERMISSION,
    DI_PERMISSION_PREFIX,
    PARSE_PERMISSION,
    InvalidWorkloadToken,
    OidcWorkloadAuthenticator,
    WorkloadAuthConfig,
)


ISSUER = "http://127.0.0.1:18180/realms/ghatana-media"
AUDIENCE = "ghatana-document-intelligence"
CLIENT_ID = "media-document-intelligence"
SUBJECT = "di-service-account-subject"
TENANT = "media-local"
PURPOSE = "document-intelligence-parse"
PERMISSIONS = [CATALOG_PERMISSION, PARSE_PERMISSION]


def _rsa_key():
    return rsa.generate_private_key(public_exponent=65537, key_size=2048)


def _config(jwks_uri: str = "http://127.0.0.1:18765/keys", issuer: str = ISSUER):
    return WorkloadAuthConfig(
        issuer=issuer,
        jwks_uri=jwks_uri,
        audience=AUDIENCE,
        client_id=CLIENT_ID,
        subject=SUBJECT,
        tenant_id=TENANT,
        purpose=PURPOSE,
    )


def _claims(**overrides):
    import time

    now = int(time.time())
    claims = {
        "iss": ISSUER,
        "aud": AUDIENCE,
        "azp": CLIENT_ID,
        "sub": SUBJECT,
        "purpose": PURPOSE,
        "typ": "Bearer",
        "tenant_id": TENANT,
        "tenantId": TENANT,
        "jti": "token-123",
        "iat": now,
        "nbf": now,
        "exp": now + 180,
        "realm_access": {"roles": list(PERMISSIONS)},
    }
    claims.update(overrides)
    return claims


def _token(private_key, **claim_overrides):
    return jwt.encode(_claims(**claim_overrides), private_key, algorithm="RS256", headers={"kid": "test-key"})


class _FixedKey:
    def __init__(self, key):
        self.key = key


class _FixedResolver:
    def __init__(self, key):
        self.key = key

    def get_signing_key_from_jwt(self, _token):
        return _FixedKey(self.key)


def test_authenticator_accepts_the_pinned_keycloak_workload_contract():
    private_key = _rsa_key()
    authenticator = OidcWorkloadAuthenticator(_config(), _FixedResolver(private_key.public_key()))
    identity = authenticator.authenticate(_token(private_key))
    assert identity.subject == SUBJECT
    assert identity.tenant_id == TENANT
    assert identity.client_id == CLIENT_ID
    assert identity.permissions == frozenset(PERMISSIONS)


@pytest.mark.parametrize(
    "overrides",
    [
        {"iss": "https://attacker.invalid/realm"},
        {"aud": [AUDIENCE, "untrusted-extra-audience"]},
        {"azp": "media-job-worker"},
        {"sub": "different-service-account"},
        {"tenant_id": "other-tenant"},
        {"tenantId": "other-tenant"},
        {"purpose": "media-job-worker"},
        {"typ": "Refresh"},
        {"realm_access": {"roles": [CATALOG_PERMISSION]}},
        {"realm_access": {"roles": PERMISSIONS + [DI_PERMISSION_PREFIX + "admin"]}},
        {"exp": 1},
    ],
)
def test_authenticator_rejects_wrong_identity_scope_and_expiry(overrides):
    private_key = _rsa_key()
    authenticator = OidcWorkloadAuthenticator(_config(), _FixedResolver(private_key.public_key()))
    with pytest.raises(InvalidWorkloadToken):
        authenticator.authenticate(_token(private_key, **overrides))


def test_authenticator_rejects_bad_signature_and_overlong_lifetime():
    signer = _rsa_key()
    wrong_signer = _rsa_key()
    authenticator = OidcWorkloadAuthenticator(_config(), _FixedResolver(signer.public_key()))
    with pytest.raises(InvalidWorkloadToken):
        authenticator.authenticate(_token(wrong_signer))
    import time

    now = int(time.time())
    with pytest.raises(InvalidWorkloadToken):
        authenticator.authenticate(_token(signer, iat=now, nbf=now, exp=now + 301))


@pytest.mark.parametrize("audience", [AUDIENCE, [AUDIENCE]])
def test_authenticator_accepts_keycloak_single_audience_encodings(audience):
    private_key = _rsa_key()
    authenticator = OidcWorkloadAuthenticator(_config(), _FixedResolver(private_key.public_key()))
    assert authenticator.authenticate(_token(private_key, aud=audience)).subject == SUBJECT


@pytest.mark.parametrize(
    "field,value",
    [
        ("issuer", "http://identity.example/realms/ghatana-media"),
        ("issuer", "http://127.0.0.1@evil.example/realms/ghatana-media"),
        ("issuer", "http://127.0.0.1/realms/ghatana-media?next=https://evil.example"),
        ("issuer", "https://identity.example/realms/ghatana-media#fragment"),
        ("jwks_uri", "http://keycloak.attacker/realms/ghatana-media/keys"),
        ("jwks_uri", "http://user@keycloak:8080/keys"),
        ("jwks_uri", "http://127.0.0.1:18180/keys?attacker=true"),
    ],
)
def test_auth_config_rejects_unsafe_identity_provider_urls(field, value):
    with pytest.raises(ValueError):
        OidcWorkloadAuthenticator(_config(**{field: value}))


class _JwksState:
    def __init__(self, keys):
        self.keys = keys


class _JwksHandler(BaseHTTPRequestHandler):
    state: _JwksState

    def do_GET(self):
        if self.path != "/keys":
            self.send_error(404)
            return
        payload = json.dumps({"keys": self.state.keys}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def log_message(self, _format, *_args):
        return


def _public_jwk(key, kid):
    value = json.loads(jwt.algorithms.RSAAlgorithm.to_jwk(key.public_key()))
    value.update({"kid": kid, "use": "sig", "alg": "RS256"})
    return value


def test_pyjwt_jwks_client_refreshes_after_signing_key_rotation():
    first = _rsa_key()
    rotated = _rsa_key()
    state = _JwksState([_public_jwk(first, "first")])
    _JwksHandler.state = state
    server = ThreadingHTTPServer(("127.0.0.1", 0), _JwksHandler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        config = _config(f"http://127.0.0.1:{server.server_port}/keys")
        authenticator = OidcWorkloadAuthenticator(config)
        first_token = jwt.encode(_claims(), first, algorithm="RS256", headers={"kid": "first"})
        assert authenticator.authenticate(first_token).subject == SUBJECT
        state.keys = [_public_jwk(rotated, "rotated")]
        rotated_token = jwt.encode(_claims(), rotated, algorithm="RS256", headers={"kid": "rotated"})
        assert authenticator.authenticate(rotated_token).subject == SUBJECT
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=2)
