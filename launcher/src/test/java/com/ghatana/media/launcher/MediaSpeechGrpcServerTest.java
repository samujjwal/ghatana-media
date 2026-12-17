package com.ghatana.media.launcher;

import io.grpc.CallOptions;
import io.grpc.Grpc;
import io.grpc.MethodDescriptor;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.TlsChannelCredentials;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.ServerCalls;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MediaSpeechGrpcServerTest {
    @TempDir Path temporary;
    private static final MethodDescriptor.Marshaller<String> TEXT = new MethodDescriptor.Marshaller<>() {
        @Override public InputStream stream(String value) {
            return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
        }
        @Override public String parse(InputStream value) {
            try { return new String(value.readAllBytes(), StandardCharsets.UTF_8); }
            catch (java.io.IOException failure) { throw new IllegalStateException(failure); }
        }
    };

    @Test void disabledByDefaultAndIncompleteOrNonDevelopmentConfigurationFailsClosed() {
        assertThat(MediaSpeechGrpcServer.compose(Map.of(), null, null, Optional.empty())).isEmpty();
        var runtime = mock(MediaRuntime.class);
        var config = mock(MediaRuntimeConfig.class);
        when(runtime.config()).thenReturn(config);
        assertThatThrownBy(() -> MediaSpeechGrpcServer.compose(
                Map.of(MediaSpeechGrpcServer.PREFIX + "PORT", "1234"), runtime, null, Optional.empty()))
                .isInstanceOf(IllegalStateException.class);
        when(config.isolatedDevelopmentExecution()).thenReturn(true);
        assertThatThrownBy(() -> MediaSpeechGrpcServer.compose(
                Map.of(MediaSpeechGrpcServer.PREFIX + "PORT", "1234"), runtime,
                mock(MediaDevSpeechRuntime.class), Optional.of(mock(
                        com.ghatana.media.runtime.internal.MediaWorkspaceSelectionStore.class))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("TRUST_ROOTS");
    }

    @Test void networkTransportRequiresClientCertificate() throws Exception {
        Path cert = Path.of(getClass().getResource("/speech-grpc-tls/rotation-a-cert.pem").toURI());
        Path fixtureKey = Path.of(getClass().getResource("/speech-grpc-tls/rotation-a-key.pem").toURI());
        Path key = Files.copy(fixtureKey, temporary.resolve("server-key.pem"));
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-------"));
        var method = MethodDescriptor.<String, String>newBuilder().setType(MethodDescriptor.MethodType.UNARY)
                .setFullMethodName("test.SpeechTransport/Ping").setRequestMarshaller(TEXT)
                .setResponseMarshaller(TEXT).build();
        var service = ServerServiceDefinition.builder("test.SpeechTransport")
                .addMethod(method, ServerCalls.asyncUnaryCall((request, response) -> {
                    response.onNext(request);
                    response.onCompleted();
                })).build();
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-r--r--"));
        assertThatThrownBy(() -> MediaSpeechGrpcServer.start(0, cert, cert, key, List.of(service)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("private");
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-------"));
        var server = MediaSpeechGrpcServer.start(0, cert, cert, key, List.of(service));
        var authenticated = Grpc.newChannelBuilderForAddress("localhost", server.getPort(),
                TlsChannelCredentials.newBuilder().trustManager(cert.toFile())
                        .keyManager(cert.toFile(), key.toFile()).build()).build();
        var anonymous = Grpc.newChannelBuilderForAddress("localhost", server.getPort(),
                TlsChannelCredentials.newBuilder().trustManager(cert.toFile()).build()).build();
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        java.time.Duration.ofSeconds(2), 2, "", "", true, false, temporary),
                new LocalMediaRuntimeSupport.FileArtifactStore(temporary),
                new LocalMediaRuntimeSupport.JobStore(), new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(), List.of());
        var listener = new MediaSpeechGrpcServer(server);
        try {
            runtime.observeDevSpeechGrpc(listener);
            assertThat(runtime.healthSnapshot().get("devSpeechGrpc"))
                    .isEqualTo(Map.of("scope", "LISTENER_STATE_ONLY", "running", true));
            assertThat(runtime.prometheusMetrics()).contains("media_dev_speech_grpc_transport_running 1.0");
            assertThat(ClientCalls.blockingUnaryCall(authenticated, method,
                    CallOptions.DEFAULT.withDeadlineAfter(5, TimeUnit.SECONDS), "ping")).isEqualTo("ping");
            assertThatThrownBy(() -> ClientCalls.blockingUnaryCall(anonymous, method,
                    CallOptions.DEFAULT.withDeadlineAfter(5, TimeUnit.SECONDS), "ping"))
                    .isInstanceOfSatisfying(StatusRuntimeException.class,
                            failure -> assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE));
            listener.close();
            assertThat(runtime.healthSnapshot().get("devSpeechGrpc"))
                    .isEqualTo(Map.of("scope", "LISTENER_STATE_ONLY", "running", false));
            assertThat(runtime.prometheusMetrics()).contains("media_dev_speech_grpc_transport_running 0.0");
        } finally {
            runtime.close();
            authenticated.shutdownNow();
            anonymous.shutdownNow();
            server.shutdownNow();
            server.awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}
