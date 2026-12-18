package com.ghatana.media.integration;

import com.ghatana.media.integration.MediaDevVoiceSynthesisJourneyIT.Host;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import com.ghatana.tts.core.grpc.proto.AudioChunk;
import com.ghatana.tts.core.grpc.proto.SynthesizeRequest;
import com.ghatana.tts.core.grpc.proto.SynthesisOptions;
import com.ghatana.tts.core.grpc.proto.TTSServiceGrpc;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.grpc.ClientInterceptors;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.stub.MetadataUtils;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.charset.StandardCharsets;
import java.util.Date;

import static com.ghatana.media.integration.MediaDevLiveFixtures.*;
import static com.ghatana.media.integration.MediaDevVoiceJourneySupport.*;
import static com.ghatana.media.integration.MediaDevVoiceSynthesisJourneyIT.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/** J-04 real stock synthesis and registered PCM streaming under bounded concurrent load. */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaDevVoiceStreamingJourneyIT {
    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    private record StreamReceipt(String artifactId, String version, String sha256, byte[] pcm,
                                 boolean replayed) { }

    private record DistinctStock(SynthesizeRequest request, StreamReceipt receipt) { }

    private static SynthesizeRequest distinctRequest(String tenant, String workspace, String run, int index) {
        return SynthesizeRequest.newBuilder().setRequestId("grpc-distinct-" + run + "-" + index)
                .setTenantId(tenant).setWorkspaceId(workspace).setVoiceId("af_heart")
                .setText("Stock voice sample number " + index + ".")
                .setOptions(SynthesisOptions.newBuilder().setLanguage("en")).build();
    }

    /** Start distinct, previously unseen requests together and collect actual synthesis receipts. */
    private static java.util.List<StreamReceipt> liveDistinctSynthesis(ManagedChannel channel, String jwt,
            String oidc, String tenant, String workspace, String run, int offset, int clients) throws Exception {
        var start = new CyclicBarrier(clients);
        var successes = new java.util.concurrent.atomic.AtomicInteger();
        var failures = new java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.LongAdder>();
        long started = System.nanoTime();
        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var results = new ArrayList<java.util.concurrent.Future<StreamReceipt>>();
            for (int i = 0; i < clients; i++) {
                var request = distinctRequest(tenant, workspace, run, offset + i);
                results.add(callers.submit(() -> {
                    try {
                        start.await(20, TimeUnit.SECONDS);
                        var receipt = readGrpcStream(channel, jwt, oidc, request, false);
                        successes.incrementAndGet();
                        return receipt;
                    } catch (Exception | AssertionError failure) {
                        String type = failure instanceof io.grpc.StatusRuntimeException grpc
                                ? grpc.getStatus().getCode().name() : failure.getClass().getSimpleName();
                        failures.computeIfAbsent(type, ignored -> new java.util.concurrent.atomic.LongAdder()).increment();
                        throw failure;
                    }
                }));
            }
            try {
                var receipts = new ArrayList<StreamReceipt>();
                for (var result : results) receipts.add(result.get(190, TimeUnit.SECONDS));
                System.out.printf("J04 fresh cohort clients=%d completed=%d elapsedMs=%d%n", clients,
                        successes.get(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
                return receipts;
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failure) {
                throw new AssertionError("J04 fresh cohort clients=" + clients + " completed=" + successes.get()
                        + " failures=" + failures + " elapsedMs="
                        + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), failure);
            } finally {
                for (var result : results) if (!result.isDone()) result.cancel(true);
            }
        }
    }

    private static String distinctOidc(MediaDevIssuerHeadlessAuthFixture auth) {
        return auth.token(java.util.List.of("media:artifact:create", "media:artifact:write", "media:artifact:read",
                "media:project:dev:read", "media:project:dev:write"), 900);
    }

    private static final class CapacityRefused extends RuntimeException { }

    private static TTSServiceGrpc.TTSServiceBlockingStub grpcStub(ManagedChannel channel, String jwt, String oidc) {
        var headers = new Metadata();
        headers.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer " + jwt);
        headers.put(Metadata.Key.of("x-media-oidc-authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer " + oidc);
        return TTSServiceGrpc.newBlockingStub(ClientInterceptors.intercept(channel,
                MetadataUtils.newAttachHeadersInterceptor(headers))).withDeadlineAfter(180, TimeUnit.SECONDS);
    }

    private static StreamReceipt readGrpcStream(ManagedChannel channel, String jwt, String oidc,
            SynthesizeRequest request, boolean recovery) {
        var stub = grpcStub(channel, jwt, oidc);
        var chunks = recovery ? stub.recoverStreamSynthesis(request) : stub.streamSynthesize(request);
        var pcm = new ByteArrayOutputStream();
        long sequence = 0;
        AudioChunk receipt = null;
        while (chunks.hasNext()) {
            var chunk = chunks.next();
            assertThat(receipt).as("no chunks after final receipt").isNull();
            assertThat(chunk.getSequence()).isEqualTo(sequence);
            assertThat(chunk.getSampleOffset()).isEqualTo(pcm.size() / 2);
            assertThat(chunk.getSampleRate()).isEqualTo(24_000);
            if (chunk.getIsFinal()) {
                assertThat(chunk.getAudioData().isEmpty()).isTrue();
                assertThat(chunk.getSampleCount()).isEqualTo(pcm.size() / 2);
                receipt = chunk;
            } else {
                assertThat(chunk.getAudioData().size()).isBetween(2, 32_768);
                assertThat(chunk.getAudioData().size() % 2).isZero();
                pcm.writeBytes(chunk.getAudioData().toByteArray());
                sequence++;
            }
        }
        assertThat(sequence).isPositive();
        assertThat(receipt).as("durable final receipt").isNotNull();
        assertThat(receipt.getArtifactId()).isNotBlank();
        assertThat(receipt.getArtifactVersionId()).isNotBlank();
        assertThat(receipt.getSha256()).matches("[0-9a-f]{64}");
        return new StreamReceipt(receipt.getArtifactId(), receipt.getArtifactVersionId(), receipt.getSha256(),
                pcm.toByteArray(), receipt.getReplayed());
    }

    /** Cancel after receiving one PCM message, before requesting or acknowledging the final receipt. */
    private static byte[] loseTerminalReceipt(ManagedChannel channel, String jwt, String oidc,
            SynthesizeRequest request) throws Exception {
        var call = grpcStub(channel, jwt, oidc).getChannel().newCall(
                TTSServiceGrpc.getStreamSynthesizeMethod(),
                io.grpc.CallOptions.DEFAULT.withDeadlineAfter(180, TimeUnit.SECONDS));
        var first = new java.util.concurrent.CompletableFuture<byte[]>();
        var closed = new java.util.concurrent.CompletableFuture<Status>();
        call.start(new io.grpc.ClientCall.Listener<>() {
            @Override public void onMessage(AudioChunk chunk) {
                if (chunk.getIsFinal() || chunk.getSequence() != 0 || chunk.getSampleOffset() != 0
                        || chunk.getSampleRate() != 24_000 || chunk.getAudioData().isEmpty()) {
                    first.completeExceptionally(new AssertionError("expected a nonterminal first PCM chunk"));
                } else {
                    first.complete(chunk.getAudioData().toByteArray());
                }
                call.cancel("test discards terminal acknowledgement", null);
            }
            @Override public void onClose(Status status, Metadata trailers) {
                closed.complete(status);
                if (!first.isDone()) first.completeExceptionally(status.asRuntimeException());
            }
        }, new Metadata());
        try {
            call.request(1);
            call.sendMessage(request);
            call.halfClose();
            byte[] pcm = first.get(190, TimeUnit.SECONDS);
            assertThat(pcm.length).isBetween(2, 32_768);
            assertThat(pcm.length % 2).isZero();
            assertThat(closed.get(10, TimeUnit.SECONDS).getCode()).isEqualTo(Status.Code.CANCELLED);
            return pcm;
        } finally {
            call.cancel("test cleanup", null);
        }
    }

    private record SpeechPublication(String state, long fence, int attempts, String outputs,
                                     long lifecycleEvents, long processingEvents) { }

    /** Snapshot the actual durable request fence and publication rows before and after replay. */
    private static SpeechPublication speechPublication(String tenant, String principal, String requestId)
            throws Exception {
        try (var connection = java.sql.DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(), POSTGRES.getPassword());
             var ledger = connection.prepareStatement("SELECT state,lease_token,attempts,outputs_json "
                     + "FROM media_dev_request_ledger WHERE tenant_id=? AND principal_id=? "
                     + "AND lane='speech.synthesize' AND request_id=?")) {
            ledger.setString(1, tenant);
            ledger.setString(2, principal);
            ledger.setString(3, requestId);
            String state, outputs;
            long fence;
            int attempts;
            try (var row = ledger.executeQuery()) {
                assertThat(row.next()).as("durable synthesis request").isTrue();
                state = row.getString(1);
                fence = row.getLong(2);
                attempts = row.getInt(3);
                outputs = row.getString(4);
                assertThat(row.next()).isFalse();
            }
            long[] counts = new long[2];
            String[] tables = {"media_lifecycle_outbox", "media_processing_lifecycle_outbox"};
            for (int i = 0; i < tables.length; i++) {
                try (var query = connection.prepareStatement("SELECT count(*) FROM " + tables[i] + " WHERE tenant_id=?")) {
                    query.setString(1, tenant);
                    try (var row = query.executeQuery()) {
                        row.next();
                        counts[i] = row.getLong(1);
                    }
                }
            }
            return new SpeechPublication(state, fence, attempts, outputs, counts[0], counts[1]);
        }
    }

    private static String transportJwt(String secret, String principal, String tenant) throws Exception {
        var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), new JWTClaimsSet.Builder()
                .subject(principal).claim("tenantId", tenant).claim("roles", java.util.List.of("av:user"))
                .expirationTime(Date.from(Instant.now().plusSeconds(1800))).build());
        jwt.sign(new MACSigner(secret.getBytes(StandardCharsets.UTF_8)));
        return jwt.serialize();
    }

    /** Real transport drops the terminal receipt after the first PCM chunk, then reopens the durable result. */
    @Test
    void lostTerminalAcknowledgementRecoversExactRealStockWithoutRedispatch() throws Exception {
        var speech = new java.util.HashMap<>(kokoroEnvironment(modelRoot()));
        speech.put("MEDIA_KOKORO_WORKER", "true");
        speech.put("MEDIA_KOKORO_DEVICE", "cpu");
        requireRealToolchain(speech);
        Host host = host("grpclostack", speech, POSTGRES, LOCALSTACK);
        String run = UUID.randomUUID().toString().replace("-", "");
        String secret = UUID.randomUUID() + "-" + UUID.randomUUID();
        Process launcher = null;
        ManagedChannel channel = null;
        try (var auth = new MediaDevIssuerHeadlessAuthFixture(POSTGRES, host.services().resolve("shared-auth"),
                run, host.tenant(), "grpc-lost-ack-owner-" + run, Set.of("media.operation.synthesis.v1"))) {
            Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
            String certPath = "libs/common/src/test/resources/tls/rotation-a-cert.pem";
            while (root != null && !Files.isRegularFile(root.resolve(certPath))) root = root.getParent();
            assertThat(root).as("test TLS fixture root").isNotNull();
            Path cert = root.resolve(certPath);
            Path key = Files.copy(root.resolve("libs/common/src/test/resources/tls/rotation-a-key.pem"),
                    host.services().resolve("speech-test-key.pem"));
            Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-------"));
            int grpcPort;
            try (var socket = new java.net.ServerSocket(0)) { grpcPort = socket.getLocalPort(); }
            var env = host.environment();
            auth.configure(env);
            env.put("AV_JWT_SECRET", secret);
            env.put("MEDIA_DEV_REQUEST_LEDGER", "postgresql");
            env.put("MEDIA_DEV_SPEECH_GRPC_PORT", Integer.toString(grpcPort));
            env.put("MEDIA_DEV_SPEECH_GRPC_TRUST_ROOTS", cert.toString());
            env.put("MEDIA_DEV_SPEECH_GRPC_SERVER_CERT", cert.toString());
            env.put("MEDIA_DEV_SPEECH_GRPC_SERVER_KEY", key.toString());
            launcher = startLauncher(host.classpath(), env, host.log());
            awaitReady(launcher, host.port(), host.log());
            String oidc = distinctOidc(auth);
            auth.selectWorkspaceContext(host.port(), oidc);
            String jwt = transportJwt(secret, auth.principal(), host.tenant());
            channel = io.grpc.Grpc.newChannelBuilderForAddress("localhost", grpcPort,
                    io.grpc.TlsChannelCredentials.newBuilder().trustManager(cert.toFile())
                            .keyManager(cert.toFile(), key.toFile()).build()).build();
            var request = SynthesizeRequest.newBuilder().setRequestId("grpc-lost-ack-" + run)
                    .setTenantId(host.tenant()).setWorkspaceId(auth.workspace()).setVoiceId("af_heart")
                    .setText("A lawful stock voice with a deliberately lost terminal acknowledgement.")
                    .setOptions(SynthesisOptions.newBuilder().setLanguage("en")).build();
            byte[] firstChunk = loseTerminalReceipt(channel, jwt, oidc, request);
            var published = speechPublication(host.tenant(), auth.principal(), request.getRequestId());
            assertThat(published.state()).isEqualTo("COMPLETED");
            assertThat(published.fence()).isEqualTo(1);
            assertThat(published.attempts()).isEqualTo(1);
            assertThat(countArtifacts(POSTGRES, host.tenant(), auth.principal(), "audio/wav")).isEqualTo(1);

            stopLauncher(launcher);
            launcher = startLauncher(host.classpath(), env, host.log());
            awaitReady(launcher, host.port(), host.log());
            oidc = distinctOidc(auth);
            jwt = transportJwt(secret, auth.principal(), host.tenant());
            auth.selectWorkspaceContext(host.port(), oidc);
            var recovered = readGrpcStream(channel, jwt, oidc, request, true);
            assertThat(recovered.replayed()).isTrue();
            assertThat(recovered.pcm()).startsWith(firstChunk);
            assertThat(published.outputs()).contains(recovered.artifactId(), recovered.version());
            var stored = storedArtifact(POSTGRES, host.tenant(), auth.principal(), recovered.artifactId());
            assertThat(stored.versionId()).isEqualTo(recovered.version());
            byte[] wav = s3Bytes(LOCALSTACK, host.bucket(), stored);
            assertThat(sha256(wav)).isEqualTo(recovered.sha256());
            try (var audio = javax.sound.sampled.AudioSystem.getAudioInputStream(new ByteArrayInputStream(wav))) {
                assertThat(audio.getFormat().getSampleRate()).isEqualTo(24_000);
                assertThat(audio.getFormat().getChannels()).isEqualTo(1);
                assertThat(audio.readAllBytes()).isEqualTo(recovered.pcm());
            }
            var retry = readGrpcStream(channel, jwt, oidc, request, false);
            assertThat(retry.replayed()).isTrue();
            assertThat(retry.artifactId()).isEqualTo(recovered.artifactId());
            assertThat(retry.version()).isEqualTo(recovered.version());
            assertThat(retry.sha256()).isEqualTo(recovered.sha256());
            assertThat(retry.pcm()).isEqualTo(recovered.pcm());
            assertThat(speechPublication(host.tenant(), auth.principal(), request.getRequestId())).isEqualTo(published);
            Instant now = Instant.now();
            auth.reviseOwnerMembership(run, 2, Set.of(), now.minusSeconds(1), now.plusSeconds(600));
            var denied = grpcStub(channel, jwt, oidc).recoverStreamSynthesis(request);
            assertThatThrownBy(denied::hasNext).isInstanceOfSatisfying(io.grpc.StatusRuntimeException.class,
                    failure -> assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED));
            assertThat(countArtifacts(POSTGRES, host.tenant(), auth.principal(), "audio/wav")).isEqualTo(1);
            assertThat(speechPublication(host.tenant(), auth.principal(), request.getRequestId())).isEqualTo(published);
        } finally {
            if (channel != null) channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            cleanup(host, launcher, POSTGRES, LOCALSTACK);
        }
    }

    /** Real mTLS gRPC, current Shared membership, actual Kokoro, durable ledger and exact WAV readback. */
    @Test
    void canonicalGrpcStockStreamsAndRecoveryAtOneSixteenAndSixtyFourClients() throws Exception {
        var speech = kokoroEnvironment(modelRoot());
        requireRealToolchain(speech);
        Host host = host("grpc", speech, POSTGRES, LOCALSTACK);
        // Explicitly size this isolated transport for the 64-client measurement. The default
        // tenant limit is five and correctly refuses excess concurrent calls.
        host.environment().put("AV_RATE_LIMIT_MAX_CONCURRENT", "128");
        host.environment().put("AV_RATE_LIMIT_MAX_CONCURRENT_PER_TENANT", "64");
        String run = UUID.randomUUID().toString().replace("-", "");
        String secret = UUID.randomUUID() + "-" + UUID.randomUUID();
        Process launcher = null;
        ManagedChannel channel = null;
        try (var auth = new MediaDevIssuerHeadlessAuthFixture(POSTGRES, host.services().resolve("shared-auth"),
                run, host.tenant(), "grpc-stock-owner-" + run, Set.of("media.operation.synthesis.v1"))) {
            Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
            String certPath = "libs/common/src/test/resources/tls/rotation-a-cert.pem";
            while (root != null && !Files.isRegularFile(root.resolve(certPath))) root = root.getParent();
            assertThat(root).as("test TLS fixture root").isNotNull();
            Path cert = root.resolve(certPath);
            Path key = Files.copy(root.resolve("libs/common/src/test/resources/tls/rotation-a-key.pem"),
                    host.services().resolve("speech-test-key.pem"));
            Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-------"));
            int grpcPort;
            try (var socket = new java.net.ServerSocket(0)) { grpcPort = socket.getLocalPort(); }
            var env = host.environment();
            auth.configure(env);
            env.put("AV_JWT_SECRET", secret);
            env.put("MEDIA_DEV_REQUEST_LEDGER", "postgresql");
            env.put("MEDIA_DEV_SPEECH_GRPC_PORT", Integer.toString(grpcPort));
            env.put("MEDIA_DEV_SPEECH_GRPC_TRUST_ROOTS", cert.toString());
            env.put("MEDIA_DEV_SPEECH_GRPC_SERVER_CERT", cert.toString());
            env.put("MEDIA_DEV_SPEECH_GRPC_SERVER_KEY", key.toString());
            launcher = startLauncher(host.classpath(), env, host.log());
            awaitReady(launcher, host.port(), host.log());
            String oidc = auth.token(java.util.List.of("media:artifact:create", "media:artifact:write",
                    "media:artifact:read", "media:project:dev:read", "media:project:dev:write"), 900);
            auth.selectWorkspaceContext(host.port(), oidc);
            String jwt = transportJwt(secret, auth.principal(), host.tenant());
            channel = io.grpc.Grpc.newChannelBuilderForAddress("localhost", grpcPort,
                    io.grpc.TlsChannelCredentials.newBuilder().trustManager(cert.toFile())
                            .keyManager(cert.toFile(), key.toFile()).build()).build();
            var request = SynthesizeRequest.newBuilder().setRequestId("grpc-stock-" + run)
                    .setTenantId(host.tenant()).setWorkspaceId(auth.workspace()).setVoiceId("af_heart")
                    .setText("A lawful stock voice.")
                    .setOptions(SynthesisOptions.newBuilder().setLanguage("en")).build();
            var first = readGrpcStream(channel, jwt, oidc, request, false);
            assertThat(first.replayed()).isFalse();
            var stored = storedArtifact(POSTGRES, host.tenant(), auth.principal(), first.artifactId());
            assertThat(stored.versionId()).isEqualTo(first.version());
            byte[] wav = s3Bytes(LOCALSTACK, host.bucket(), stored);
            assertThat(sha256(wav)).isEqualTo(first.sha256());
            try (var audio = javax.sound.sampled.AudioSystem.getAudioInputStream(new ByteArrayInputStream(wav))) {
                assertThat(audio.getFormat().getSampleRate()).isEqualTo(24_000);
                assertThat(audio.getFormat().getChannels()).isEqualTo(1);
                assertThat(first.pcm()).isEqualTo(audio.readAllBytes());
            }
            final ManagedChannel activeChannel = channel;
            for (int clients : new int[] {16, 64}) {
                var start = new CyclicBarrier(clients);
                try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
                    var results = new ArrayList<java.util.concurrent.Future<StreamReceipt>>();
                    for (int i = 0; i < clients; i++) results.add(callers.submit(() -> {
                        start.await(20, TimeUnit.SECONDS);
                        return readGrpcStream(activeChannel, jwt, oidc, request, false);
                    }));
                    for (var result : results) {
                        var replay = result.get(190, TimeUnit.SECONDS);
                        assertThat(replay.replayed()).isTrue();
                        assertThat(replay.artifactId()).isEqualTo(first.artifactId());
                        assertThat(replay.version()).isEqualTo(first.version());
                        assertThat(replay.sha256()).isEqualTo(first.sha256());
                        assertThat(replay.pcm()).isEqualTo(first.pcm());
                    }
                }
            }
            assertThat(countArtifacts(POSTGRES, host.tenant(), auth.principal(), "audio/wav")).isEqualTo(1);
            stopLauncher(launcher);
            launcher = startLauncher(host.classpath(), env, host.log());
            awaitReady(launcher, host.port(), host.log());
            auth.selectWorkspaceContext(host.port(), oidc);
            var recovered = readGrpcStream(channel, jwt, oidc, request, true);
            assertThat(recovered.replayed()).isTrue();
            assertThat(recovered.version()).isEqualTo(first.version());
            assertThat(recovered.pcm()).isEqualTo(first.pcm());
            Instant now = Instant.now();
            auth.reviseOwnerMembership(run, 2, Set.of(), now.minusSeconds(1), now.plusSeconds(600));
            var revoked = grpcStub(activeChannel, jwt, oidc).recoverStreamSynthesis(request);
            assertThatThrownBy(revoked::hasNext)
                    .isInstanceOfSatisfying(io.grpc.StatusRuntimeException.class,
                            failure -> assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED));
            assertThat(countArtifacts(POSTGRES, host.tenant(), auth.principal(), "audio/wav")).isEqualTo(1);
        } finally {
            if (channel != null) channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            cleanup(host, launcher, POSTGRES, LOCALSTACK);
        }
    }

    /** Compare each stream with the specific durable output requested by that client. */
    private static void verifyDistinctDelivery(ManagedChannel channel, String jwt, String oidc,
            java.util.List<DistinctStock> stocks, int offset, int clients, boolean recoveryOnly, Path launcherLog)
            throws Exception {
        var start = new CyclicBarrier(clients);
        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var results = new ArrayList<java.util.concurrent.Future<StreamReceipt>>();
            for (int i = 0; i < clients; i++) {
                var stock = stocks.get(offset + i);
                boolean recovery = recoveryOnly || i % 2 != 0;
                results.add(callers.submit(() -> {
                    start.await(20, TimeUnit.SECONDS);
                    return readGrpcStream(channel, jwt, oidc, stock.request(), recovery);
                }));
            }
            for (int i = 0; i < clients; i++) {
                var expected = stocks.get(offset + i).receipt();
                StreamReceipt actual;
                try {
                    actual = results.get(i).get(190, TimeUnit.SECONDS);
                } catch (java.util.concurrent.ExecutionException failure) {
                    // The fixture removes its private log on cleanup. Retain only the server's
                    // typed, message-free diagnostics in the failure report.
                    try (var lines = Files.lines(launcherLog)) {
                        var diagnostics = lines.filter(line -> line.contains("MEDIA_TTS_STREAM_FAILURE"))
                                .limit(8).map(line -> line.substring(line.indexOf("MEDIA_TTS_STREAM_FAILURE")))
                                .map(line -> line.substring(0, Math.min(line.length(), 300))).toList();
                        throw new AssertionError("Distinct stream failed at client " + i + " of " + clients
                                + "; server diagnostics=" + diagnostics, failure);
                    }
                }
                assertThat(actual.replayed()).as("request %s", stocks.get(offset + i).request().getRequestId()).isTrue();
                assertThat(actual.artifactId()).isEqualTo(expected.artifactId());
                assertThat(actual.version()).isEqualTo(expected.version());
                assertThat(actual.sha256()).isEqualTo(expected.sha256());
                assertThat(actual.pcm()).isEqualTo(expected.pcm());
            }
        }
    }

    /**
     * Generate 64 distinct outputs sequentially under the normal model admission, then exercise
     * concurrent delivery of 1, 16 and 64 distinct registered outputs. This measures stream
     * delivery and recovery, and makes no claim of simultaneous model inference.
     */
    @Test
    void distinctRealStockOutputsDeliverAndRecoverAtOneSixteenAndSixtyFourClients() throws Exception {
        exerciseDistinctStockOutputs(false);
    }

    /**
     * Fresh requests enter over mTLS in cohorts of 1, 16 and 64. The bounded server queue
     * serializes Kokoro inference. Each client receives its own durable output, followed by
     * concurrent delivery and restart/revocation checks.
     */
    @Test
    void concurrentFreshRealStockSynthesisAndRecoveryAtSixtyFourClients() throws Exception {
        exerciseDistinctStockOutputs(true);
    }

    private void exerciseDistinctStockOutputs(boolean concurrentFresh) throws Exception {
        var speech = new java.util.HashMap<>(kokoroEnvironment(modelRoot()));
        if (concurrentFresh) {
            // Keep the verified model loaded while retaining the provider's single inference permit.
            speech.put("MEDIA_KOKORO_WORKER", "true");
            speech.put("MEDIA_KOKORO_DEVICE", "cpu");
        }
        requireRealToolchain(speech);
        Host host = host("grpcdistinct", speech, POSTGRES, LOCALSTACK);
        host.environment().put("AV_RATE_LIMIT_MAX_CONCURRENT", "128");
        host.environment().put("AV_RATE_LIMIT_MAX_CONCURRENT_PER_TENANT", "64");
        host.environment().put("MEDIA_POSTGRES_POOL_SIZE", "16");
        String run = UUID.randomUUID().toString().replace("-", "");
        String secret = UUID.randomUUID() + "-" + UUID.randomUUID();
        Process launcher = null;
        ManagedChannel channel = null;
        // Each stock stream checks Shared before preparation, for each chunk and at finality.
        // This isolated load fixture retains rate limiting with a budget for all 81 deliveries.
        try (var auth = new MediaDevIssuerHeadlessAuthFixture(POSTGRES, host.services().resolve("shared-auth"),
                run, host.tenant(), "grpc-distinct-owner-" + run, Set.of("media.operation.synthesis.v1"), 10_000)) {
            Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
            String certPath = "libs/common/src/test/resources/tls/rotation-a-cert.pem";
            while (root != null && !Files.isRegularFile(root.resolve(certPath))) root = root.getParent();
            assertThat(root).as("test TLS fixture root").isNotNull();
            Path cert = root.resolve(certPath);
            Path key = Files.copy(root.resolve("libs/common/src/test/resources/tls/rotation-a-key.pem"),
                    host.services().resolve("speech-test-key.pem"));
            Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-------"));
            int grpcPort;
            try (var socket = new java.net.ServerSocket(0)) { grpcPort = socket.getLocalPort(); }
            var env = host.environment();
            auth.configure(env);
            if (concurrentFresh) {
                env.put("MEDIA_DEV_KOKORO_STREAM_WORKERS", "2");
                env.put("MEDIA_KOKORO_CPU_THREADS", "2");
            }
            env.put("AV_JWT_SECRET", secret);
            env.put("MEDIA_DEV_REQUEST_LEDGER", "postgresql");
            env.put("MEDIA_DEV_SPEECH_GRPC_PORT", Integer.toString(grpcPort));
            env.put("MEDIA_DEV_SPEECH_GRPC_TRUST_ROOTS", cert.toString());
            env.put("MEDIA_DEV_SPEECH_GRPC_SERVER_CERT", cert.toString());
            env.put("MEDIA_DEV_SPEECH_GRPC_SERVER_KEY", key.toString());
            launcher = startLauncher(host.classpath(), env, host.log());
            awaitReady(launcher, host.port(), host.log());
            String oidc = distinctOidc(auth);
            auth.selectWorkspaceContext(host.port(), oidc);
            String jwt = transportJwt(secret, auth.principal(), host.tenant());
            channel = io.grpc.Grpc.newChannelBuilderForAddress("localhost", grpcPort,
                    io.grpc.TlsChannelCredentials.newBuilder().trustManager(cert.toFile())
                            .keyManager(cert.toFile(), key.toFile()).build()).build();
            var stocks = new ArrayList<DistinctStock>();
            var requestIds = new java.util.HashSet<String>();
            var artifactIds = new java.util.HashSet<String>();
            var versions = new java.util.HashSet<String>();
            var hashes = new java.util.HashSet<String>();
            var liveReceipts = new ArrayList<StreamReceipt>();
            if (concurrentFresh) {
                int offset = 0;
                for (int clients : new int[] {1, 16, 64}) {
                    oidc = distinctOidc(auth);
                    jwt = transportJwt(secret, auth.principal(), host.tenant());
                    liveReceipts.addAll(liveDistinctSynthesis(channel, jwt, oidc, host.tenant(),
                            auth.workspace(), run, offset, clients));
                    offset += clients;
                }
            }
            int expectedOutputs = concurrentFresh ? 81 : 64;
            for (int i = 0; i < expectedOutputs; i++) {
                // Refresh credentials during serial generation, which can take substantially longer than a replay.
                if (!concurrentFresh && i % 2 == 0) {
                    oidc = distinctOidc(auth);
                    jwt = transportJwt(secret, auth.principal(), host.tenant());
                }
                var request = distinctRequest(host.tenant(), auth.workspace(), run, i);
                var first = concurrentFresh ? liveReceipts.get(i)
                        : readGrpcStream(channel, jwt, oidc, request, false);
                assertThat(first.replayed()).isFalse();
                assertThat(requestIds.add(request.getRequestId())).isTrue();
                assertThat(artifactIds.add(first.artifactId())).isTrue();
                assertThat(versions.add(first.version())).isTrue();
                assertThat(hashes.add(first.sha256())).isTrue();
                var stored = storedArtifact(POSTGRES, host.tenant(), auth.principal(), first.artifactId());
                assertThat(stored.versionId()).isEqualTo(first.version());
                byte[] wav = s3Bytes(LOCALSTACK, host.bucket(), stored);
                assertThat(sha256(wav)).isEqualTo(first.sha256());
                try (var audio = javax.sound.sampled.AudioSystem.getAudioInputStream(new ByteArrayInputStream(wav))) {
                    assertThat(audio.getFormat().getSampleRate()).isEqualTo(24_000);
                    assertThat(audio.getFormat().getChannels()).isEqualTo(1);
                    assertThat(first.pcm()).isEqualTo(audio.readAllBytes());
                }
                stocks.add(new DistinctStock(request, first));
            }
            oidc = distinctOidc(auth);
            jwt = transportJwt(secret, auth.principal(), host.tenant());
            try {
                int offset = 0;
                for (int clients : new int[] {1, 16, 64}) {
                    verifyDistinctDelivery(channel, jwt, oidc, stocks, concurrentFresh ? offset : 0,
                            clients, false, host.log());
                    offset += clients;
                }
            } catch (Exception | AssertionError failure) {
                throw new AssertionError("J04 Shared membership HTTP statuses " + auth.membershipStatusCounts(), failure);
            }
            assertThat(countArtifacts(POSTGRES, host.tenant(), auth.principal(), "audio/wav")).isEqualTo(expectedOutputs);
            stopLauncher(launcher);
            launcher = startLauncher(host.classpath(), env, host.log());
            awaitReady(launcher, host.port(), host.log());
            oidc = distinctOidc(auth);
            auth.selectWorkspaceContext(host.port(), oidc);
            jwt = transportJwt(secret, auth.principal(), host.tenant());
            try {
                if (concurrentFresh) {
                    int offset = 0;
                    for (int clients : new int[] {1, 16, 64}) {
                        verifyDistinctDelivery(channel, jwt, oidc, stocks, offset, clients, true, host.log());
                        offset += clients;
                    }
                } else {
                    verifyDistinctDelivery(channel, jwt, oidc, stocks, 0, 64, true, host.log());
                }
            } catch (Exception | AssertionError failure) {
                throw new AssertionError("J04 recovery Shared membership HTTP statuses "
                        + auth.membershipStatusCounts(), failure);
            }
            Instant now = Instant.now();
            auth.reviseOwnerMembership(run, 2, Set.of(), now.minusSeconds(1), now.plusSeconds(600));
            for (boolean recovery : new boolean[] {false, true}) {
                var stub = grpcStub(channel, jwt, oidc);
                var denied = recovery ? stub.recoverStreamSynthesis(stocks.getFirst().request())
                        : stub.streamSynthesize(stocks.getLast().request());
                assertThatThrownBy(denied::hasNext).isInstanceOfSatisfying(io.grpc.StatusRuntimeException.class,
                        failure -> assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED));
            }
            assertThat(countArtifacts(POSTGRES, host.tenant(), auth.principal(), "audio/wav")).isEqualTo(expectedOutputs);
        } finally {
            if (channel != null) channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            cleanup(host, launcher, POSTGRES, LOCALSTACK);
        }
    }

    @Test
    void isolatedSharedMembershipRateLimitRemainsEnforced(@org.junit.jupiter.api.io.TempDir Path directory)
            throws Exception {
        String run = UUID.randomUUID().toString().replace("-", "");
        try (var auth = new MediaDevIssuerHeadlessAuthFixture(POSTGRES, directory.resolve("shared-auth"),
                run, "tenant-j04-limit-" + run, "owner-j04-limit-" + run, Set.of(), 1)) {
            String token = distinctOidc(auth);
            String scope = "media.operation-slice.submit-job.v1";
            var first = auth.resolveMembership(token, scope);
            assertThat(first.statusCode()).isEqualTo(200);
            assertThat(JSON.readTree(first.body()).path("decision").asString()).isEqualTo("ALLOWED");
            assertThat(auth.resolveMembership(token, scope).statusCode()).isEqualTo(429);
            assertThat(auth.membershipStatusCounts()).contains("200=1", "429=1");
        }
    }

    /**
     * Read the actual NDJSON response incrementally and validate the transport cursor and final receipt.
     * A stream ending without the final receipt is never a successful synthesis.
     */
    private static StreamReceipt readSynthesisStream(HttpClient client, Host host, String token,
            String body, boolean replay) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + host.port()
                        + "/dev/v1/speech/syntheses/stream" + (replay ? "/replay" : "")))
                .timeout(Duration.ofMinutes(3))
                .header("Authorization", "Bearer " + token).header("X-Tenant-Id", host.tenant())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofLines());
        try (var lines = response.body()) {
            if (response.statusCode() != 200) {
                var detail = lines.limit(3).toList();
                if (response.statusCode() == 429 && detail.size() == 1
                        && "RENDER_CAPACITY_EXHAUSTED".equals(JSON.readTree(detail.getFirst())
                                .path("error").path("code").asString())) throw new CapacityRefused();
                throw new AssertionError("stream HTTP " + response.statusCode() + " " + detail);
            }
            assertThat(response.statusCode()).as("stream HTTP status").isEqualTo(200);
            assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
                    value -> assertThat(value).startsWith("application/x-ndjson"));
            var pcm = new ByteArrayOutputStream();
            var iterator = lines.iterator();
            int sequence = 0;
            JsonNode receipt = null;
            while (iterator.hasNext()) {
                JsonNode event = JSON.readTree(iterator.next());
                assertThat(receipt).as("no events after final receipt").isNull();
                if ("audio".equals(event.path("event").asString())) {
                    assertThat(event.path("sequence").asInt()).isEqualTo(sequence++);
                    assertThat(event.path("sampleStart").asLong()).isEqualTo(pcm.size() / 2);
                    assertThat(event.path("sampleRate").asInt()).isEqualTo(24_000);
                    assertThat(event.path("encoding").asString()).isEqualTo("PCM_S16LE_MONO");
                    byte[] chunk = Base64.getDecoder().decode(event.path("data").asString());
                    assertThat(chunk.length).isBetween(2, 16_384 * 2);
                    assertThat(chunk.length % 2).isZero();
                    pcm.write(chunk);
                } else {
                    assertThat(event.path("event").asString()).as("stream event").isEqualTo("final");
                    assertThat(sequence).isPositive();
                    assertThat(event.path("sampleRate").asInt()).isEqualTo(24_000);
                    assertThat(event.path("sampleCount").asLong()).isEqualTo(pcm.size() / 2);
                    receipt = event;
                }
            }
            assertThat(receipt).as("final receipt is required").isNotNull();
            assertThat(receipt.path("artifactId").asString()).isNotBlank();
            assertThat(receipt.path("artifactVersionId").asString()).isNotBlank();
            assertThat(receipt.path("sha256").asString()).matches("[0-9a-f]{64}");
            assertThat(receipt.path("replayed").asBoolean()).isEqualTo(replay);
            return new StreamReceipt(receipt.path("artifactId").asString(),
                    receipt.path("artifactVersionId").asString(), receipt.path("sha256").asString(),
                    pcm.toByteArray(), receipt.path("replayed").asBoolean());
        }
    }

    @Test
    void stockVoiceStreamsExactRegisteredPcmToOneSixteenAndSixtyFourClients() throws Exception {
        Map<String, String> speech = kokoroEnvironment(modelRoot());
        requireRealToolchain(speech);
        Host host = host("stream", speech, POSTGRES, LOCALSTACK);
        // Explicitly admit the measured concurrency in this isolated test host.
        host.environment().put("MEDIA_DEV_RENDER_MAX_CONCURRENT", "64");
        host.environment().put("MEDIA_DEV_RENDER_MAX_CONCURRENT_PER_TENANT", "64");
        // Match the provider's production default instead of the small fixture pool.
        host.environment().put("MEDIA_POSTGRES_POOL_SIZE", "16");
        System.out.println("STOCK_TTS_STREAM postgres_pool=16");
        Process launcher = null;
        try (var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(15)).build()) {
            launcher = startLauncher(host.classpath(), host.environment(), host.log());
            awaitReady(launcher, host.port());
            String token = devToken(host, host.owner());
            String body = JSON.writeValueAsString(Map.of("requestId", "stream-" + UUID.randomUUID(),
                    "text", SENTENCE, "voice", "af_heart", "locale", "en"));
            StreamReceipt first = readSynthesisStream(client, host, token, body, false);
            StoredArtifact stored = storedArtifact(POSTGRES, host.tenant(), host.owner(), first.artifactId());
            assertThat(stored.versionId()).isEqualTo(first.version());
            byte[] wav = s3Bytes(LOCALSTACK, host.bucket(), stored);
            assertThat(sha256(wav)).isEqualTo(first.sha256());
            try (var audio = javax.sound.sampled.AudioSystem.getAudioInputStream(new ByteArrayInputStream(wav))) {
                assertThat(audio.getFormat().getSampleRate()).isEqualTo(24_000);
                assertThat(audio.getFormat().getChannels()).isEqualTo(1);
                assertThat(audio.getFormat().getSampleSizeInBits()).isEqualTo(16);
                assertThat(first.pcm()).isEqualTo(audio.readAllBytes());
            }
            for (int clients : new int[] {16, 64}) {
                var start = new CyclicBarrier(clients);
                try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
                    var results = new ArrayList<java.util.concurrent.Future<StreamReceipt>>();
                    for (int i = 0; i < clients; i++) {
                        results.add(callers.submit(() -> {
                            start.await(20, TimeUnit.SECONDS);
                            return readSynthesisStream(client, host, token, body, true);
                        }));
                    }
                    for (var result : results) {
                        StreamReceipt replay = result.get(190, TimeUnit.SECONDS);
                        assertThat(replay.artifactId()).isEqualTo(first.artifactId());
                        assertThat(replay.version()).isEqualTo(first.version());
                        assertThat(replay.sha256()).isEqualTo(first.sha256());
                        assertThat(replay.pcm()).isEqualTo(first.pcm());
                    }
                }
                System.out.println("STOCK_TTS_STREAM clients=" + clients + " exact_replay=true");
            }
            assertThat(countArtifacts(POSTGRES, host.tenant(), host.owner(), "audio/wav")).isEqualTo(1);
        } finally {
            cleanup(host, launcher, POSTGRES, LOCALSTACK);
        }
    }

    @Test
    void stockVoiceConcurrentSynthesisReportsAdmissionAndFinalityAtOneSixteenAndSixtyFour() throws Exception {
        Map<String, String> speech = kokoroEnvironment(modelRoot());
        requireRealToolchain(speech);
        Host host = host("load", speech, POSTGRES, LOCALSTACK);
        // Limit real model processes to two. Each wave sends distinct requests through normal admission.
        host.environment().put("MEDIA_DEV_RENDER_MAX_CONCURRENT", "2");
        host.environment().put("MEDIA_DEV_RENDER_MAX_CONCURRENT_PER_TENANT", "2");
        Process launcher = null;
        try (var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(15)).build()) {
            launcher = startLauncher(host.classpath(), host.environment(), host.log());
            awaitReady(launcher, host.port());
            String token = devToken(host, host.owner());
            var artifactIds = new java.util.HashSet<String>();
            for (int clients : new int[] {1, 16, 64}) {
                var start = new CyclicBarrier(clients);
                int completed = 0, refused = 0, failed = 0;
                long deadline = System.nanoTime() + Duration.ofMinutes(4).toNanos();
                var callers = Executors.newVirtualThreadPerTaskExecutor();
                try {
                    var results = new ArrayList<java.util.concurrent.Future<StreamReceipt>>();
                    for (int i = 0; i < clients; i++) {
                        String body = JSON.writeValueAsString(Map.of("requestId", "load-" + UUID.randomUUID(),
                                "text", "A short stock voice check.", "voice", "af_heart", "locale", "en"));
                        results.add(callers.submit(() -> {
                            start.await(20, TimeUnit.SECONDS);
                            return readSynthesisStream(client, host, token, body, false);
                        }));
                    }
                    for (var result : results) {
                        try {
                            StreamReceipt receipt = result.get(Math.max(1, deadline - System.nanoTime()),
                                    TimeUnit.NANOSECONDS);
                            assertThat(artifactIds.add(receipt.artifactId())).as("distinct synthesis output").isTrue();
                            StoredArtifact stored = storedArtifact(POSTGRES, host.tenant(), host.owner(),
                                    receipt.artifactId());
                            assertThat(stored.versionId()).isEqualTo(receipt.version());
                            byte[] wav = s3Bytes(LOCALSTACK, host.bucket(), stored);
                            assertThat(sha256(wav)).isEqualTo(receipt.sha256());
                            try (var audio = javax.sound.sampled.AudioSystem.getAudioInputStream(
                                    new ByteArrayInputStream(wav))) {
                                assertThat(receipt.pcm()).isEqualTo(audio.readAllBytes());
                            }
                            completed++;
                        } catch (java.util.concurrent.ExecutionException failure) {
                            if (failure.getCause() instanceof CapacityRefused) refused++;
                            else { failed++; System.err.println("STOCK_TTS_STREAM failure=" + failure.getCause()); }
                        } catch (java.util.concurrent.TimeoutException timeout) {
                            failed++;
                            result.cancel(true);
                        }
                    }
                } finally {
                    callers.shutdownNow();
                }
                System.out.println("STOCK_TTS_SYNTHESIS clients=" + clients + " completed=" + completed
                        + " capacity_refused=" + refused + " failed_or_timed_out=" + failed);
                assertThat(completed).as("at least one real synthesis per wave").isPositive();
                assertThat(completed + refused + failed).isEqualTo(clients);
                assertThat(failed).as("unexpected failure or timeout").isZero();
            }
            assertThat(countArtifacts(POSTGRES, host.tenant(), host.owner(), "audio/wav"))
                    .isEqualTo(artifactIds.size());
        } finally {
            cleanup(host, launcher, POSTGRES, LOCALSTACK);
        }
    }

}
