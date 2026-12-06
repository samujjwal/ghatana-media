package com.ghatana.media.provider.aws;

import com.ghatana.audio.video.infrastructure.messaging.MediaLifecycleOutboxRelay;
import com.ghatana.core.async.AsyncOperation;
import com.ghatana.messaging.DeliveryOutcome;
import com.ghatana.messaging.EventBusPort;
import com.ghatana.messaging.EventEnvelope;
import com.ghatana.messaging.EventSubscription;
import com.ghatana.messaging.outbox.OutboxPublisherDiagnostics;
import com.ghatana.messaging.util.AsyncOperations;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.core.sync.RequestBody;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.function.Function;

/** Child relay used to kill the actual publisher after LocalStack S3 durably accepts an event. */
public final class MediaOutboxPublisherCrashWorker {
    private static final tools.jackson.databind.ObjectMapper MAPPER = JsonMapper.builder()
            .addModules(tools.jackson.databind.cfg.MapperBuilder.findModules()).build();

    private MediaOutboxPublisherCrashWorker() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 5) {
            throw new IllegalArgumentException("attempt log, marker, owner, clock millis and block flag are required");
        }
        Path attempts = Path.of(args[0]);
        Path acceptedMarker = Path.of(args[1]);
        String owner = args[2];
        Instant observedAt = Instant.ofEpochMilli(Long.parseLong(args[3]));
        boolean blockAfterAccept = Boolean.parseBoolean(args[4]);
        String bucket = requiredEnvironment("MEDIA_OUTBOX_DESTINATION_BUCKET");

        try (PostgresqlMediaOutboxPublicationSource source = new PostgresqlMediaOutboxPublicationSource();
             S3Client destination = destinationClient();
             MediaLifecycleOutboxRelay relay = new MediaLifecycleOutboxRelay(
                     source, new S3EventDestination(destination, bucket, attempts, acceptedMarker,
                             blockAfterAccept), owner, 1, Duration.ofSeconds(5),
                     OutboxPublisherDiagnostics.NOOP, Clock.fixed(observedAt, ZoneOffset.UTC))) {
            var result = AsyncOperations.toFuture(relay.runOnce()).join();
            if (result.claimedEvents() != 1 || result.publishedEvents() != 1) {
                throw new IllegalStateException("expected one accepted relay event, got " + result);
            }
        }
    }

    static String objectKey(String eventId) {
        if (eventId == null || eventId.isBlank() || eventId.length() > 255) {
            throw new IllegalArgumentException("event ID is invalid");
        }
        return "media-lifecycle/outbox/" + eventId;
    }

    private static S3Client destinationClient() {
        return S3Client.builder()
                .endpointOverride(java.net.URI.create(requiredEnvironment("MEDIA_S3_ENDPOINT")))
                .region(Region.of(requiredEnvironment("MEDIA_S3_REGION")))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        requiredEnvironment("MEDIA_OUTBOX_ACCESS"),
                        requiredEnvironment("MEDIA_OUTBOX_SECRET"))))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build();
    }

    private static String requiredEnvironment(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException(name + " is required");
        return value;
    }

    private static final class S3EventDestination implements EventBusPort {
        private final S3Client client;
        private final String bucket;
        private final Path attempts;
        private final Path marker;
        private final boolean blockAfterAccept;

        private S3EventDestination(S3Client client, String bucket, Path attempts, Path marker,
                boolean blockAfterAccept) {
            this.client = client;
            this.bucket = bucket;
            this.attempts = attempts;
            this.marker = marker;
            this.blockAfterAccept = blockAfterAccept;
        }

        @Override
        public <T> AsyncOperation<Void> publish(String topic, EventEnvelope<T> envelope) {
            try {
                if (!MediaLifecycleOutboxRelay.TOPIC.equals(topic)) {
                    throw new IllegalArgumentException("Unexpected lifecycle topic");
                }
                String eventId = envelope.id();
                byte[] payload = MAPPER.writeValueAsBytes(envelope.payload());
                String fingerprint = sha256(payload);
                append(attempts, eventId);
                String key = objectKey(eventId);
                if (!alreadyAccepted(key, eventId, fingerprint)) {
                    client.putObject(PutObjectRequest.builder().bucket(bucket).key(key)
                                    .contentType("application/json")
                                    .metadata(Map.of("event-id", eventId, "payload-sha256", fingerprint))
                                    .build(), RequestBody.fromBytes(payload));
                }
                if (blockAfterAccept) {
                    write(marker, "ACCEPTED:" + eventId);
                    // Parent kills this JVM after the S3 object is durable but before publish()
                    // returns, so the PostgreSQL delivery ACK remains unknown.
                    new CountDownLatch(1).await();
                }
                return AsyncOperation.success(null);
            } catch (Exception failure) {
                return AsyncOperation.failure(failure);
            }
        }

        private boolean alreadyAccepted(String key, String eventId, String fingerprint) {
            try {
                var existing = client.headObject(HeadObjectRequest.builder().bucket(bucket).key(key).build());
                if (!eventId.equals(existing.metadata().get("event-id"))
                        || !fingerprint.equals(existing.metadata().get("payload-sha256"))) {
                    throw new IllegalStateException("Destination event key was reused with different content");
                }
                return true;
            } catch (S3Exception missing) {
                if (missing.statusCode() == 404) return false;
                throw missing;
            }
        }

        @Override
        public <T> AsyncOperation<EventSubscription> subscribeAsync(
                String topic, String consumerGroup,
                Function<EventEnvelope<T>, AsyncOperation<DeliveryOutcome>> handler) {
            return AsyncOperation.failure(new UnsupportedOperationException("test destination has no consumer"));
        }

        @Override public AsyncOperation<Void> unsubscribe(String topic, String consumerGroup) {
            return AsyncOperation.success(null);
        }
        @Override public AsyncOperation<Boolean> isHealthy() { return AsyncOperation.success(true); }

        private static void append(Path path, String value) throws IOException {
            Files.createDirectories(path.toAbsolutePath().getParent());
            try (FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
                ByteBuffer bytes = StandardCharsets.UTF_8.encode(value + System.lineSeparator());
                while (bytes.hasRemaining()) channel.write(bytes);
                channel.force(true);
            }
        }

        private static void write(Path path, String value) throws IOException {
            Files.createDirectories(path.toAbsolutePath().getParent());
            try (FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                ByteBuffer bytes = StandardCharsets.UTF_8.encode(value);
                while (bytes.hasRemaining()) channel.write(bytes);
                channel.force(true);
            }
        }

        private static String sha256(byte[] value) throws Exception {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        }
    }
}
