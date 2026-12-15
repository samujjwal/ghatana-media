"""Fail-closed OIDC authentication for Document Intelligence service calls."""

from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime, timezone
from typing import Any, Protocol
from urllib.parse import urlsplit

import jwt
from jwt import PyJWKClient
from jwt.exceptions import PyJWKClientConnectionError, PyJWKClientError, PyJWTError


CATALOG_PERMISSION = "media:document-intelligence:catalog:read"
PARSE_PERMISSION = "media:document-intelligence:parse"
DI_PERMISSION_PREFIX = "media:document-intelligence:"


class AuthenticationUnavailable(Exception):
    """The configured identity provider cannot currently be reached."""


class InvalidWorkloadToken(Exception):
    """The bearer token does not satisfy the pinned workload contract."""


@dataclass(frozen=True)
class WorkloadIdentity:
    subject: str
    tenant_id: str
    client_id: str
    permissions: frozenset[str]


@dataclass(frozen=True)
class WorkloadAuthConfig:
    issuer: str
    jwks_uri: str
    audience: str
    client_id: str
    subject: str
    tenant_id: str
    purpose: str
    allowed_permissions: frozenset[str] = frozenset({CATALOG_PERMISSION, PARSE_PERMISSION})
    max_lifetime_seconds: int = 300
    clock_skew_seconds: int = 30

    def validate(self) -> None:
        required = (self.issuer, self.jwks_uri, self.audience, self.client_id,
                    self.subject, self.tenant_id, self.purpose)
        if any(not value or value.strip() != value or "\x00" in value for value in required):
            raise ValueError("Document Intelligence OIDC settings must be non-empty exact values")
        _validate_service_url(self.issuer, "issuer")
        _validate_service_url(self.jwks_uri, "JWKS URI")
        if self.allowed_permissions != frozenset({CATALOG_PERMISSION, PARSE_PERMISSION}):
            raise ValueError("Document Intelligence permissions must match the bounded parse contract")
        if self.max_lifetime_seconds < 1 or self.max_lifetime_seconds > 300:
            raise ValueError("Document Intelligence token lifetime must be between 1 and 300 seconds")
        if self.clock_skew_seconds < 0 or self.clock_skew_seconds > 60:
            raise ValueError("Document Intelligence clock skew must be between 0 and 60 seconds")


def _validate_service_url(value: str, label: str) -> None:
    try:
        parsed = urlsplit(value)
        port = parsed.port
    except ValueError as exc:
        raise ValueError(f"Document Intelligence OIDC {label} URL is invalid") from exc
    if (
        parsed.scheme not in {"https", "http"}
        or not parsed.hostname
        or parsed.username is not None
        or parsed.password is not None
        or parsed.query
        or parsed.fragment
        or not parsed.path.startswith("/")
        or parsed.path.startswith("//")
        or (port is not None and not 1 <= port <= 65535)
    ):
        raise ValueError(f"Document Intelligence OIDC {label} URL is invalid")
    if parsed.scheme == "http" and parsed.hostname.lower() not in {"127.0.0.1", "localhost", "::1", "keycloak"}:
        raise ValueError(f"Document Intelligence OIDC {label} HTTP URL must target loopback or local Keycloak")


class SigningKeyResolver(Protocol):
    def get_signing_key_from_jwt(self, token: str) -> Any: ...


class OidcWorkloadAuthenticator:
    """Verify a short-lived, least-privilege Keycloak client-credentials token."""

    def __init__(self, config: WorkloadAuthConfig, key_resolver: SigningKeyResolver | None = None):
        config.validate()
        self.config = config
        self._keys = key_resolver or PyJWKClient(
            config.jwks_uri,
            cache_jwk_set=True,
            lifespan=300,
            timeout=5,
        )

    def authenticate(self, token: str) -> WorkloadIdentity:
        if not token or len(token) > 16_384:
            raise InvalidWorkloadToken("invalid bearer token")
        try:
            signing_key = self._keys.get_signing_key_from_jwt(token).key
            claims = jwt.decode(
                token,
                signing_key,
                algorithms=["RS256"],
                issuer=self.config.issuer,
                audience=self.config.audience,
                leeway=self.config.clock_skew_seconds,
                options={
                    "require": ["iss", "aud", "azp", "sub", "purpose", "typ", "tenant_id",
                                "tenantId", "jti", "iat", "nbf", "exp", "realm_access"],
                },
            )
        except PyJWKClientConnectionError as exc:
            raise AuthenticationUnavailable("identity provider signing keys are unavailable") from exc
        except (PyJWKClientError, PyJWTError, ValueError, TypeError) as exc:
            raise InvalidWorkloadToken("invalid bearer token") from exc

        audience = claims.get("aud")
        roles_block = claims.get("realm_access")
        roles = roles_block.get("roles") if isinstance(roles_block, dict) else None
        if isinstance(audience, str):
            exact_audience = audience == self.config.audience
        else:
            exact_audience = isinstance(audience, list) and audience == [self.config.audience]
        if not isinstance(roles, list) or any(not isinstance(role, str) for role in roles):
            raise InvalidWorkloadToken("invalid workload permissions")
        permissions = frozenset(role for role in roles if role.startswith(DI_PERMISSION_PREFIX))
        now = int(datetime.now(timezone.utc).timestamp())
        issued_at = claims.get("iat")
        not_before = claims.get("nbf")
        expires_at = claims.get("exp")
        if not all(isinstance(value, int) and not isinstance(value, bool)
                   for value in (issued_at, not_before, expires_at)):
            raise InvalidWorkloadToken("invalid workload token time claims")
        if (
            not exact_audience
            or claims.get("azp") != self.config.client_id
            or claims.get("sub") != self.config.subject
            or claims.get("purpose") != self.config.purpose
            or claims.get("typ") != "Bearer"
            or claims.get("tenant_id") != self.config.tenant_id
            or claims.get("tenantId") != self.config.tenant_id
            or not isinstance(claims.get("jti"), str)
            or not claims["jti"]
            or permissions != self.config.allowed_permissions
            or not_before > now + self.config.clock_skew_seconds
            or issued_at > now + self.config.clock_skew_seconds
            or issued_at < now - self.config.max_lifetime_seconds - self.config.clock_skew_seconds
            or expires_at <= issued_at
            or expires_at - issued_at > self.config.max_lifetime_seconds
        ):
            raise InvalidWorkloadToken("workload token does not match the pinned service contract")
        return WorkloadIdentity(
            subject=self.config.subject,
            tenant_id=self.config.tenant_id,
            client_id=self.config.client_id,
            permissions=permissions,
        )
