package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.*;
import com.ghatana.stt.local.LocalSpeechException;
import com.ghatana.stt.local.PcmWav;
import com.ghatana.stt.provider.LocalWhisperCppSttProvider;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Isolated development streaming adapter. Each ACK follows actual local Whisper processing. */
final class MediaDevWhisperStreamProvider implements MediaStreamingProvider {
    static final String ID = "whisper-cpp-dev-stream";
    static final String LANGUAGE_KEY = "dev.speech.language";
    static final String MODEL_BINDING_KEY = "dev.speech.model-configuration-sha256";
    private final LocalWhisperCppSttProvider whisper;
    private final Object lifecycle = new Object();
    private final Set<CompletableFuture<StreamAck>> pending = new HashSet<>();
    private volatile boolean closed;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(2), task -> {
                Thread thread = new Thread(task, "media-dev-whisper-stream");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());

    MediaDevWhisperStreamProvider(LocalWhisperCppSttProvider whisper) { this.whisper = whisper; }

    static java.util.Optional<MediaDevWhisperStreamProvider> from(Map<String, String> environment) {
        if (!"true".equalsIgnoreCase(environment.get("MEDIA_DEV_SPEECH_STREAM_ENABLED"))) {
            return java.util.Optional.empty();
        }
        LocalWhisperCppSttProvider whisper = LocalWhisperCppSttProvider.fromEnvironment(environment);
        if (whisper == null) return java.util.Optional.empty();
        if (!whisper.ready()) {
            whisper.close();
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(new MediaDevWhisperStreamProvider(whisper));
    }

    @Override public String providerId() { return ID; }
    @Override public Set<StreamKind> capabilities() { return Set.of(StreamKind.AUDIO); }
    @Override public boolean ready() { return !closed && whisper.ready(); }
    @Override public boolean productionEligible() { return false; }
    @Override public int priority() { return Integer.MAX_VALUE - 1; }
    @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
    @Override public String processingRegion() { return "local"; }
    @Override public ProviderDataRetention providerDataRetention() { return ProviderDataRetention.NONE; }

    String modelBinding() { return whisper.streamConfigurationDigest(); }

    boolean matchesModelBinding(Map<String, Object> metadata) {
        String current = modelBinding();
        return current.matches("[0-9a-f]{64}") && current.equals(metadata.get(MODEL_BINDING_KEY));
    }

    @Override public CompletableFuture<StreamAck> accept(StreamContext context, StreamFrame frame) {
        var session = context.session();
        String language = (String) session.metadata().get(LANGUAGE_KEY);
        if (session.streamKind() != StreamKind.AUDIO || !ID.equals(session.providerId())
                || session.sourceRef() == null || !session.sourceRef().startsWith("artifact:")
                || !"pcm-16000".equals(session.clockDomainRef())
                || !"transcription".equals(context.governanceContext().purpose())
                || language == null || !language.matches("[a-z]{2,3}") || !ready()
                || !matchesModelBinding(session.metadata())
                || !whisper.install().manifest().verifiedLanguages().contains(language)) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("invalid DEV speech stream"));
        }
        byte[] pcm = frame.payload();
        if (frame.endOfStream()) {
            if (pcm.length != 0) return CompletableFuture.failedFuture(new IllegalArgumentException("invalid EOS"));
            return CompletableFuture.completedFuture(new StreamAck(frame.sequence(), 0, false));
        }
        if (pcm.length == 0 || pcm.length % 2 != 0 || pcm.length > MediaDevSpeechStream.FRAME_BYTES) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("invalid PCM frame"));
        }
        var result = new CompletableFuture<StreamAck>();
        synchronized (lifecycle) {
            if (closed) return CompletableFuture.failedFuture(new IllegalStateException("DEV speech stream provider closed"));
            pending.add(result);
            try {
                worker.execute(() -> {
                    try {
                        if (result.isDone()) return;
                        StreamAck ack = transcribe(context, frame, pcm, language, result);
                        synchronized (lifecycle) {
                            if (closed || Thread.currentThread().isInterrupted()) {
                                throw new IllegalStateException("DEV speech stream provider closed");
                            }
                            result.complete(ack);
                        }
                    } catch (Throwable failure) {
                        result.completeExceptionally(failure);
                        if (failure instanceof Error error) throw error;
                    } finally {
                        synchronized (lifecycle) { pending.remove(result); }
                    }
                });
            } catch (RejectedExecutionException failure) {
                pending.remove(result);
                result.completeExceptionally(failure);
            }
        }
        return result;
    }

    private StreamAck transcribe(StreamContext context, StreamFrame frame, byte[] pcm, String language,
                                 CompletableFuture<StreamAck> result)
            throws LocalSpeechException {
        context.cancellation().throwIfCancelled();
        short[] samples = new short[pcm.length / 2];
        ByteBuffer input = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < samples.length; i++) samples[i] = input.getShort();
        var runner = whisper.runner();
        if (runner == null) throw new IllegalStateException("local Whisper unavailable");
        runner.transcribe(PcmWav.encode(new PcmWav.Pcm(samples, MediaDevSpeechStream.SAMPLE_RATE)),
                language, Duration.ofSeconds(30),
                () -> result.isCancelled() || context.cancellation().cancelled() || Thread.currentThread().isInterrupted());
        context.cancellation().throwIfCancelled();
        return new StreamAck(frame.sequence(), 0, false);
    }

    @Override public void close() {
        Set<CompletableFuture<StreamAck>> outstanding;
        synchronized (lifecycle) {
            if (closed) return;
            closed = true;
            worker.shutdownNow();
            outstanding = Set.copyOf(pending);
            pending.clear();
        }
        // shutdownNow removes queued tasks without running their completion handlers.
        outstanding.forEach(result -> result.completeExceptionally(
                new IllegalStateException("DEV speech stream provider closed")));
        whisper.close();
    }
}
