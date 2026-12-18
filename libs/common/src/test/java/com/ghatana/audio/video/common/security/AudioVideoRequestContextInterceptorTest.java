package com.ghatana.audio.video.common.security;

import com.ghatana.audio.video.common.security.AuditEventSink.AuditRecord;
import com.ghatana.audio.video.common.security.AuditEventSink.AuditRecord.Outcome;
import io.grpc.Context;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.Status;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link AudioVideoRequestContextInterceptor}.
 *
 * <p>Uses a {@link LinkedBlockingQueue} to collect audit records so that tests
 * are not racy against the sink's background drain thread.
 *
 * @doc.type class
 * @doc.purpose Unit tests for the audio-video RBAC/audit gRPC interceptor
 * @doc.layer product
 * @doc.pattern TestCase
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AudioVideoRequestContextInterceptor")
class AudioVideoRequestContextInterceptorTest {

    private static final String TRANSCRIBE_METHOD = "com.ghatana.audio.video.stt.grpc.STTService/Transcribe";
    private static final String TTS_SYNTHESIZE_METHOD = "com.ghatana.audio.video.tts.grpc.TTSService/Synthesize";
    private static final String HEALTH_METHOD = "/grpc.health.v1.Health/Check";

    private LinkedBlockingQueue<AuditRecord> emittedQueue;
    private AudioVideoRequestContextInterceptor interceptor;

    @BeforeEach
    void setUp() {
        emittedQueue = new LinkedBlockingQueue<>();
        AuditEventSink sink = AuditEventSink.withConsumer(emittedQueue::add);
        interceptor = new AudioVideoRequestContextInterceptor(sink);
    }

    /** Blocks up to 2 s for the next audit record from the background drain thread. */
    private AuditRecord awaitRecord() throws InterruptedException {
        AuditRecord record = emittedQueue.poll(2, TimeUnit.SECONDS);
        assertThat(record).as("Expected an audit record to be emitted within 2 s").isNotNull();
        return record;
    }

    // Ã¢â€â‚¬Ã¢â€â‚¬ Missing tenant Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬

    @Nested
    @DisplayName("missing tenant")
    class MissingTenant {

        @Test
        @DisplayName("rejects with INVALID_ARGUMENT when both JWT and metadata tenant are absent")
        void rejectsWhenBothTenantsAbsent() throws InterruptedException {
            ServerCall<Object, Object> call = mockCall(TRANSCRIBE_METHOD);
            Metadata headers = rolesHeader("av:user");
            ServerCallHandler<Object, Object> handler = mockHandler();

            interceptor.interceptCall(call, headers, handler);

            ArgumentCaptor<Status> status = ArgumentCaptor.forClass(Status.class);
            verify(call).close(status.capture(), any());
            assertThat(status.getValue().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
            verify(handler, never()).startCall(any(), any());

            AuditRecord record = awaitRecord();
            assertThat(record.outcome()).isEqualTo(Outcome.DENIED_MISSING_TENANT);
        }

        @Test
        @DisplayName("does not use unverified tenant context as a fallback for the missing JWT identity")
        void rejectsMetadataTenantWithoutVerifiedIdentity() throws InterruptedException {
            ServerCall<Object, Object> call = mockCall(TRANSCRIBE_METHOD);
            Metadata headers = rolesHeader("av:user");
            ServerCallHandler<Object, Object> handler = mockHandler();
            Context context = Context.current()
                    .withValue(JwtServerInterceptor.CTX_SUBJECT, "forged-context-subject")
                    .withValue(com.ghatana.security.tenant.TenantGrpcInterceptor.TENANT_ID_CTX_KEY,
                            "metadata-tenant");

            context.run(() -> interceptor.interceptCall(call, headers, handler));

            ArgumentCaptor<Status> status = ArgumentCaptor.forClass(Status.class);
            verify(call).close(status.capture(), any());
            assertThat(status.getValue().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
            verify(handler, never()).startCall(any(), any());
            assertThat(awaitRecord().outcome()).isEqualTo(Outcome.DENIED_MISSING_TENANT);
        }
    }

    // Ã¢â€â‚¬Ã¢â€â‚¬ Cross-tenant mismatch Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬

    @Nested
    @DisplayName("cross-tenant mismatch")
    class CrossTenantMismatch {

        @Test
        @DisplayName("rejects when JWT tenant differs from x-tenant-id metadata")
        void rejectsOnTenantMismatch() throws InterruptedException {
            ServerCall<Object, Object> call = mockCall(TRANSCRIBE_METHOD);
            Metadata headers = rolesHeader("av:user");
            ServerCallHandler<Object, Object> handler = mockHandler();

            // JWT context Ã¢â€ â€™ tenant-A; TenantGrpcInterceptor context Ã¢â€ â€™ tenant-B
            Context outerCtx = verifiedContext("user-1", "tenant-A");

            outerCtx.run(() -> {
                Context innerCtx = Context.current()
                    .withValue(
                        com.ghatana.security.tenant.TenantGrpcInterceptor.TENANT_ID_CTX_KEY,
                        "tenant-B");
                innerCtx.run(() -> interceptor.interceptCall(call, headers, handler));
            });

            ArgumentCaptor<Status> status = ArgumentCaptor.forClass(Status.class);
            verify(call).close(status.capture(), any());
            assertThat(status.getValue().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
            assertThat(status.getValue().getDescription()).contains("Cross-tenant");
            verify(handler, never()).startCall(any(), any());

            AuditRecord record = awaitRecord();
            assertThat(record.outcome()).isEqualTo(Outcome.DENIED_CROSS_TENANT);
        }

        @Test
        @DisplayName("rejects a forged raw x-tenant-id header even when Shared tenant context is not installed")
        void rejectsForgedTenantHeaderWithoutSharedInterceptorContext() throws InterruptedException {
            ServerCall<Object, Object> call = mockCall(TRANSCRIBE_METHOD);
            Metadata headers = rolesHeader("av:user");
            headers.put(com.ghatana.security.tenant.TenantGrpcInterceptor.TENANT_ID_KEY, "tenant-B");
            ServerCallHandler<Object, Object> handler = mockHandler();

            verifiedContext("user-1", "tenant-A").run(() -> interceptor.interceptCall(call, headers, handler));

            ArgumentCaptor<Status> status = ArgumentCaptor.forClass(Status.class);
            verify(call).close(status.capture(), any());
            assertThat(status.getValue().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
            verify(handler, never()).startCall(any(), any());
            assertThat(awaitRecord().outcome()).isEqualTo(Outcome.DENIED_CROSS_TENANT);
        }
    }

    // Ã¢â€â‚¬Ã¢â€â‚¬ Missing principal (unauthenticated) Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬

    @Nested
    @DisplayName("missing principal")
    class MissingPrincipal {

        @Test
        @DisplayName("rejects with UNAUTHENTICATED when subject is absent from context")
        void rejectsWhenSubjectAbsent() throws InterruptedException {
            ServerCall<Object, Object> call = mockCall(TRANSCRIBE_METHOD);
            Metadata headers = rolesHeader("av:user");

            Context ctx = verifiedContext("", "tenant-X");

            ServerCallHandler<Object, Object> handler = mockHandler();
            ctx.run(() -> interceptor.interceptCall(call, headers, handler));

            ArgumentCaptor<Status> status = ArgumentCaptor.forClass(Status.class);
            verify(call).close(status.capture(), any());
            assertThat(status.getValue().getCode()).isEqualTo(Status.Code.UNAUTHENTICATED);
            verify(handler, never()).startCall(any(), any());

            AuditRecord record = awaitRecord();
            assertThat(record.outcome()).isEqualTo(Outcome.DENIED_UNAUTHENTICATED);
        }
    }

    // Ã¢â€â‚¬Ã¢â€â‚¬ Insufficient role Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬

    @Nested
    @DisplayName("insufficient role")
    class InsufficientRole {

        @Test
        @DisplayName("rejects PERMISSION_DENIED when caller has no matching role")
        void rejectsWhenRoleInsufficient() throws InterruptedException {
            ServerCall<Object, Object> call = mockCall(TRANSCRIBE_METHOD);
            Metadata headers = rolesHeader("av:readonly");

            Context ctx = verifiedContext("user-2", "tenant-Y");

            ServerCallHandler<Object, Object> handler = mockHandler();
            ctx.run(() -> interceptor.interceptCall(call, headers, handler));

            ArgumentCaptor<Status> status = ArgumentCaptor.forClass(Status.class);
            verify(call).close(status.capture(), any());
            assertThat(status.getValue().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
            assertThat(status.getValue().getDescription()).contains("Insufficient role");
            verify(handler, never()).startCall(any(), any());

            AuditRecord record = awaitRecord();
            assertThat(record.outcome()).isEqualTo(Outcome.DENIED_INSUFFICIENT_ROLE);
        }

        @Test
        @DisplayName("all explicit-deny RPCs reject user and admin before backend dispatch")
        void explicitDenyMatrixHasNoBackendEffects() throws InterruptedException {
            Set<String> explicitDenials = AudioVideoMethodRbacRegistry.explicitlyDispositionedMethods().stream()
                    .filter(method -> AudioVideoMethodRbacRegistry.methodDisposition(method)
                            == AudioVideoMethodRbacRegistry.MethodDisposition.EXPLICIT_DENY)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
            assertThat(explicitDenials).hasSize(27).doesNotContain(TRANSCRIBE_METHOD);

            Set<String> coveredMethods = new HashSet<>();
            for (String method : explicitDenials) {
                for (String verifiedRole : Set.of("av:user", "av:admin")) {
                    ServerCall<Object, Object> call = mockCall(method);
                    ServerCallHandler<Object, Object> handler = mockHandler();
                    // Caller-controlled role metadata deliberately disagrees with the verified token role.
                    Metadata headers = rolesHeader("av:user".equals(verifiedRole) ? "av:admin" : "av:user");

                    verifiedContext("verified-" + verifiedRole, "tenant-deny-matrix", Set.of(verifiedRole))
                            .run(() -> interceptor.interceptCall(call, headers, handler));

                    ArgumentCaptor<Status> status = ArgumentCaptor.forClass(Status.class);
                    verify(call).close(status.capture(), any());
                    assertThat(status.getValue().getCode()).as(method + " for " + verifiedRole)
                            .isEqualTo(Status.Code.PERMISSION_DENIED);
                    verify(handler, never()).startCall(any(), any());

                    AuditRecord record = awaitRecord();
                    assertThat(record.grpcMethod()).isEqualTo(method);
                    assertThat(record.roles()).isEqualTo(verifiedRole);
                    assertThat(record.tenantId()).isEqualTo("tenant-deny-matrix");
                    assertThat(record.principal()).isEqualTo("verified-" + verifiedRole);
                    assertThat(record.outcome()).isEqualTo(Outcome.DENIED_INSUFFICIENT_ROLE);
                    coveredMethods.add(method);
                }
            }
            assertThat(coveredMethods).hasSize(27).containsExactlyInAnyOrderElementsOf(explicitDenials);
        }

        @Test
        @DisplayName("unmapped RPCs reject user and admin before backend dispatch")
        void unmappedMethodsNeverReachBackend() throws InterruptedException {
            String method = "com.ghatana.audio.video.unknown.grpc.UnknownService/DoWork";
            assertThat(AudioVideoMethodRbacRegistry.methodDisposition(method))
                    .isEqualTo(AudioVideoMethodRbacRegistry.MethodDisposition.UNMAPPED);

            for (String verifiedRole : Set.of("av:user", "av:admin")) {
                ServerCall<Object, Object> call = mockCall(method);
                ServerCallHandler<Object, Object> handler = mockHandler();
                Metadata headers = rolesHeader("av:user".equals(verifiedRole) ? "av:admin" : "av:user");

                verifiedContext("verified-" + verifiedRole, "tenant-unmapped", Set.of(verifiedRole))
                        .run(() -> interceptor.interceptCall(call, headers, handler));

                ArgumentCaptor<Status> status = ArgumentCaptor.forClass(Status.class);
                verify(call).close(status.capture(), any());
                assertThat(status.getValue().getCode()).as(method + " for " + verifiedRole)
                        .isEqualTo(Status.Code.PERMISSION_DENIED);
                verify(handler, never()).startCall(any(), any());

                AuditRecord record = awaitRecord();
                assertThat(record.grpcMethod()).isEqualTo(method);
                assertThat(record.roles()).isEqualTo(verifiedRole);
                assertThat(record.tenantId()).isEqualTo("tenant-unmapped");
                assertThat(record.principal()).isEqualTo("verified-" + verifiedRole);
                assertThat(record.outcome()).isEqualTo(Outcome.DENIED_INSUFFICIENT_ROLE);
            }
        }

        @Test
        @DisplayName("rejects loadModel for av:user role (requires av:admin)")
        void rejectsLoadModelForUserRole() throws InterruptedException {
            ServerCall<Object, Object> call = mockCall("com.ghatana.audio.video.stt.grpc.STTService/LoadModel");
            Metadata headers = rolesHeader("av:user");

            Context ctx = verifiedContext("user-3", "tenant-Z");

            ServerCallHandler<Object, Object> handler = mockHandler();
            ctx.run(() -> interceptor.interceptCall(call, headers, handler));

            ArgumentCaptor<Status> status = ArgumentCaptor.forClass(Status.class);
            verify(call).close(status.capture(), any());
            assertThat(status.getValue().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);

            AuditRecord record = awaitRecord();
            assertThat(record.outcome()).isEqualTo(Outcome.DENIED_INSUFFICIENT_ROLE);
        }
    }

    // Ã¢â€â‚¬Ã¢â€â‚¬ Allowed Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬

    @Nested
    @DisplayName("role metadata is not authority")
    class AllowedCalls {

        @Test
        @DisplayName("dispatches a source-granted method using the verified role")
        @SuppressWarnings("unchecked")
        void verifiedRoleAllowsGrantedMethodAndAuditsDecision() throws InterruptedException {
            ServerCall<Object, Object> call = mockCall(TTS_SYNTHESIZE_METHOD);
            Metadata headers = rolesHeader("av:admin");
            ServerCallHandler<Object, Object> handler = mockHandler();
            when(handler.startCall(any(), any())).thenReturn(mock(ServerCall.Listener.class));

            verifiedContext("verified-synthesizer", "tenant-synthesize", Set.of("av:user"))
                    .run(() -> interceptor.interceptCall(call, headers, handler));

            verify(call, never()).close(any(), any());
            verify(handler).startCall(any(), any());
            AuditRecord record = awaitRecord();
            assertThat(record.grpcMethod()).isEqualTo(TTS_SYNTHESIZE_METHOD);
            assertThat(record.tenantId()).isEqualTo("tenant-synthesize");
            assertThat(record.principal()).isEqualTo("verified-synthesizer");
            assertThat(record.roles()).isEqualTo("av:user");
            assertThat(record.outcome()).isEqualTo(Outcome.ALLOWED);
        }

        @Test
        @DisplayName("denies an authenticated user even when caller metadata claims av:user")
        void callerUserRoleCannotAuthorize() throws InterruptedException {
            ServerCall<Object, Object> call = mockCall(TRANSCRIBE_METHOD);
            Metadata headers = rolesHeader("av:user");
            ServerCallHandler<Object, Object> handler = mockHandler();

            Context ctx = verifiedContext("user-good", "tenant-good");

            ctx.run(() -> interceptor.interceptCall(call, headers, handler));

            ArgumentCaptor<Status> status = ArgumentCaptor.forClass(Status.class);
            verify(call).close(status.capture(), any());
            assertThat(status.getValue().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
            verify(handler, never()).startCall(any(), any());

            AuditRecord record = awaitRecord();
            assertThat(record.outcome()).isEqualTo(Outcome.DENIED_INSUFFICIENT_ROLE);
            assertThat(record.tenantId()).isEqualTo("tenant-good");
            assertThat(record.principal()).isEqualTo("user-good");
            assertThat(record.roles()).isBlank();
        }

        @Test
        @DisplayName("denies loadModel even when caller metadata claims av:admin")
        void callerAdminRoleCannotAuthorize() throws InterruptedException {
            ServerCall<Object, Object> call = mockCall("com.ghatana.audio.video.stt.grpc.STTService/LoadModel");
            Metadata headers = rolesHeader("av:admin");
            ServerCallHandler<Object, Object> handler = mockHandler();

            Context ctx = verifiedContext("admin-1", "tenant-admin");

            ctx.run(() -> interceptor.interceptCall(call, headers, handler));

            ArgumentCaptor<Status> status = ArgumentCaptor.forClass(Status.class);
            verify(call).close(status.capture(), any());
            assertThat(status.getValue().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
            verify(handler, never()).startCall(any(), any());

            AuditRecord record = awaitRecord();
            assertThat(record.outcome()).isEqualTo(Outcome.DENIED_INSUFFICIENT_ROLE);
            assertThat(record.roles()).isBlank();
        }
    }

    // Ã¢â€â‚¬Ã¢â€â‚¬ Health check exempt Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬

    @Nested
    @DisplayName("health check exemption")
    class HealthCheckExemption {

        @Test
        @DisplayName("health check bypasses all RBAC and tenant checks")
        @SuppressWarnings("unchecked")
        void healthCheckIsExempt() throws InterruptedException {
            ServerCall<Object, Object> call = mockCall(HEALTH_METHOD);
            Metadata headers = new Metadata();
            ServerCallHandler<Object, Object> handler = mockHandler();
            when(handler.startCall(any(), any())).thenReturn(mock(ServerCall.Listener.class));

            interceptor.interceptCall(call, headers, handler);

            verify(call, never()).close(any(), any());
            verify(handler).startCall(any(), any());
            // No audit events emitted for exempt methods Ã¢â‚¬â€ wait briefly to confirm none arrive
            assertThat(emittedQueue.poll(300, TimeUnit.MILLISECONDS))
                .as("No audit record expected for health check").isNull();
        }
    }

    // Ã¢â€â‚¬Ã¢â€â‚¬ Audit record fields Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬

    @Nested
    @DisplayName("audit record contents")
    class AuditRecordContents {

        @Test
        @DisplayName("denied record excludes caller role metadata and retains verified identity")
        @SuppressWarnings("unchecked")
        void allowedRecordHasCorrectFields() throws InterruptedException {
            String deniedMethod = "com.ghatana.audio.video.tts.grpc.TTSService/GetMetrics";
            ServerCall<Object, Object> call = mockCall(deniedMethod);
            Metadata headers = rolesHeader("av:user");
            ServerCallHandler<Object, Object> handler = mockHandler();

            Context ctx = verifiedContext("alice", "acme");

            ctx.run(() -> interceptor.interceptCall(call, headers, handler));

            AuditRecord record = awaitRecord();
            assertThat(record.tenantId()).isEqualTo("acme");
            assertThat(record.principal()).isEqualTo("alice");
            assertThat(record.roles()).isBlank();
            assertThat(record.grpcMethod()).isEqualTo(deniedMethod);
            assertThat(record.outcome()).isEqualTo(Outcome.DENIED_INSUFFICIENT_ROLE);
            assertThat(record.reason()).contains("insufficient");
        }
    }

    // Ã¢â€â‚¬Ã¢â€â‚¬ Helpers Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬Ã¢â€â‚¬

    @SuppressWarnings("unchecked")
    private static <ReqT, RespT> ServerCall<ReqT, RespT> mockCall(String fullMethod) {
        ServerCall<ReqT, RespT> call = mock(ServerCall.class);
        MethodDescriptor<ReqT, RespT> descriptor = MethodDescriptor.<ReqT, RespT>newBuilder()
            .setType(MethodDescriptor.MethodType.UNARY)
            .setFullMethodName(fullMethod)
            .setRequestMarshaller(mock(MethodDescriptor.Marshaller.class))
            .setResponseMarshaller(mock(MethodDescriptor.Marshaller.class))
            .build();
        when(call.getMethodDescriptor()).thenReturn(descriptor);
        return call;
    }

    @SuppressWarnings("unchecked")
    private static <ReqT, RespT> ServerCallHandler<ReqT, RespT> mockHandler() {
        return mock(ServerCallHandler.class);
    }

    private static Metadata rolesHeader(String roles) {
        Metadata headers = new Metadata();
        headers.put(Metadata.Key.of("x-roles", Metadata.ASCII_STRING_MARSHALLER), roles);
        return headers;
    }

    private static Context verifiedContext(String subject, String tenant) {
        return Context.current().withValue(JwtServerInterceptor.VERIFIED_IDENTITY,
                new JwtServerInterceptor.VerifiedIdentity(subject, tenant, Set.of()));
    }

    private static Context verifiedContext(String subject, String tenant, Set<String> roles) {
        return Context.current().withValue(JwtServerInterceptor.VERIFIED_IDENTITY,
                new JwtServerInterceptor.VerifiedIdentity(subject, tenant, roles));
    }
}

