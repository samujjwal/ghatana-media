package com.ghatana.audio.video.vision.scenetext;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Consumer-side view of the frozen {@code document-intelligence.v1} protocol
 * (Ghatana {@code services/document-intelligence/contracts/protocol-v1.md}).
 *
 * <p>Document Intelligence is the only OCR executor (MDI-001/PDP0-003-D4). These
 * types mirror the published wire shape only so a Java consumer can call it; they
 * are not a second OCR contract and must not grow fields DI does not publish.
 *
 * @doc.type interface
 * @doc.purpose DI v1 OCR client seam for Media Vision scene-text (VIS-09)
 * @doc.layer product
 * @doc.pattern Port
 */
public interface DocumentIntelligenceV1 {

    String PROTOCOL_VERSION = "document-intelligence.v1";
    String WORKER_CAPABILITY_VERSION = "document-intelligence-worker.v1";
    int MAX_PROVIDERS = 256;
    int MAX_PAGES = 500;
    /** Keep block traversal bounded by the scene-text consumer's observation ceiling. */
    int MAX_BLOCKS_PER_PAGE = 5_000;
    int MAX_LINES_PER_BLOCK = 2_000;

    /** {@code GET /v1/providers}. */
    ProviderCatalog providers(Cancellation cancellation) throws DocumentIntelligenceException;

    /** Scoped public-client read; implementations that need an authenticated transport should override this. */
    default ProviderCatalog providers(Scope scope, Cancellation cancellation) throws DocumentIntelligenceException {
        return providers(cancellation);
    }

    /** {@code POST /v1/parse} with multipart {@code metadata} + opaque {@code file}. */
    ParsedDocument parse(ParseRequest request, Cancellation cancellation) throws DocumentIntelligenceException;

    /** Scoped public-client parse with an exact derived image binding; the binding is local to the client. */
    default ParsedDocument parse(ParseRequest request, Scope scope, SourceBinding source,
                                 Cancellation cancellation) throws DocumentIntelligenceException {
        return parse(request, cancellation);
    }

    /** {@code DELETE /v1/operations/{operationId}}; true only for a validated cancellation acknowledgment. */
    boolean cancel(String operationId, String operationGeneration);

    /** Scoped cancellation for clients that retain operation scope locally. */
    default boolean cancel(Scope scope, String operationId, String operationGeneration) {
        return cancel(operationId, operationGeneration);
    }

    record Scope(String tenantId, String principalId) {
        public Scope {
            tenantId = required(tenantId, "tenantId");
            principalId = required(principalId, "principalId");
        }
    }

    /** Local source binding for exact cropped bytes; rights remain with Media's source authority. */
    record SourceBinding(String sourceRef, String sourceVersion, String sha256) {
        public SourceBinding {
            sourceRef = required(sourceRef, "sourceRef");
            sourceVersion = required(sourceVersion, "sourceVersion");
            if (sha256 == null || !sha256.matches("sha256:[a-f0-9]{64}")) {
                throw new IllegalArgumentException("sha256 must be canonical");
            }
        }
    }

    record ProviderCatalog(String protocolVersion, String workerCapabilityVersion, List<ProviderEntry> providers) {
        public ProviderCatalog {
            providers = boundedCopy(providers, MAX_PROVIDERS, "providers");
        }
    }

    record ProviderEntry(String providerRef, String providerVersion, Optional<String> modelRef,
                         Optional<String> modelVersion, List<String> mediaTypes, List<String> supportedLanguages,
                         List<LanguageModelIdentity> languageModelIdentities,
                         String promotionStatus, boolean loaded, boolean ready) {
        public ProviderEntry {
            mediaTypes = List.copyOf(mediaTypes);
            supportedLanguages = List.copyOf(supportedLanguages);
            languageModelIdentities = List.copyOf(languageModelIdentities);
        }

        public ProviderEntry(String providerRef, String providerVersion, Optional<String> modelRef,
                             Optional<String> modelVersion, List<String> mediaTypes, List<String> supportedLanguages,
                             String promotionStatus, boolean loaded, boolean ready) {
            this(providerRef, providerVersion, modelRef, modelVersion, mediaTypes, supportedLanguages, List.of(),
                    promotionStatus, loaded, ready);
        }
    }

    record LanguageModelIdentity(String language, String modelRef, String modelVersion) { }

    record ParseRequest(String operationId, String operationGeneration, String providerRef, String mediaType,
                        Optional<String> languageHint, long timeoutMs, Map<String, Integer> limits, byte[] bytes) {
        public ParseRequest {
            Objects.requireNonNull(operationId, "operationId");
            Objects.requireNonNull(operationGeneration, "operationGeneration");
            Objects.requireNonNull(providerRef, "providerRef");
            Objects.requireNonNull(mediaType, "mediaType");
            limits = Map.copyOf(limits);
            bytes = bytes.clone();
        }

        @Override
        public byte[] bytes() {
            return bytes.clone();
        }
    }

    record Provenance(String providerRef, String providerVersion, Optional<String> modelRef, Optional<String> modelVersion) { }

    /** Normalized [0,1] region relative to the submitted image. */
    record Box(double x, double y, double width, double height) { }

    record Line(String lineId, String text, Box boundingRegion, Optional<Double> confidence, Optional<String> languageTag) { }

    record Block(String blockId, String kind, Box boundingRegion, List<Line> lines) {
        public Block {
            lines = boundedCopy(lines, MAX_LINES_PER_BLOCK, "lines");
        }
    }

    record Page(int pageNumber, List<Block> blocks, int tableCount) {
        public Page {
            blocks = boundedCopy(blocks, MAX_BLOCKS_PER_PAGE, "blocks");
        }
    }

    record ParsedDocument(String protocolVersion, String operationId, String providerRef, Provenance providerProvenance,
                          List<Page> pages) {
        public ParsedDocument {
            pages = boundedCopy(pages, MAX_PAGES, "pages");
        }
    }

    private static <T> List<T> boundedCopy(List<T> values, int maximum, String name) {
        Objects.requireNonNull(values, name);
        int declaredSize = values.size();
        if (declaredSize < 0 || declaredSize > maximum) {
            throw new IllegalArgumentException(name + " exceeds the document-intelligence.v1 limit of " + maximum);
        }
        List<T> copy = new ArrayList<>(declaredSize);
        Iterator<T> iterator = values.iterator();
        while (copy.size() < maximum && iterator.hasNext()) {
            copy.add(iterator.next());
        }
        if (iterator.hasNext()) {
            throw new IllegalArgumentException(name + " exceeds the document-intelligence.v1 limit of " + maximum);
        }
        return List.copyOf(copy);
    }

    private static String required(String value, String name) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " is required");
        return value;
    }

    /**
     * Cooperative cancellation; listeners fire once, immediately if already cancelled.
     * Cancellation attempts every registered listener and rethrows the first unchecked
     * callback failure only after the listener registry has been cleared.
     */
    final class Cancellation {
        private final java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        private final java.util.List<ListenerRegistration> listeners =
                new java.util.concurrent.CopyOnWriteArrayList<>();

        public static Cancellation none() {
            return new Cancellation();
        }

        public void cancel() {
            if (cancelled.compareAndSet(false, true)) {
                // Each registration arbitrates its own fire/remove race. Keep callback
                // invocation outside any registry lock, and release captured closures once
                // the cancellation snapshot has been delivered.
                Throwable callbackFailure = null;
                try {
                    for (ListenerRegistration registration : listeners) {
                        try {
                            registration.fire();
                        } catch (RuntimeException | Error failure) {
                            if (callbackFailure == null) {
                                callbackFailure = failure;
                            } else if (callbackFailure != failure) {
                                callbackFailure.addSuppressed(failure);
                            }
                        }
                    }
                } finally {
                    listeners.clear();
                }
                if (callbackFailure instanceof RuntimeException runtimeFailure) {
                    throw runtimeFailure;
                }
                if (callbackFailure instanceof Error errorFailure) {
                    throw errorFailure;
                }
            }
        }

        public boolean isCancelled() {
            return cancelled.get();
        }

        public Runnable onCancel(Runnable listener) {
            ListenerRegistration registration = new ListenerRegistration(listener);
            listeners.add(registration);
            if (cancelled.get()) {
                try {
                    registration.fire();
                } finally {
                    listeners.remove(registration);
                }
            }
            return () -> {
                listeners.remove(registration);
                registration.remove();
            };
        }

        private static final class ListenerRegistration {
            private static final int PENDING = 0;
            private static final int FIRED = 1;
            private static final int REMOVED = 2;
            private final Runnable listener;
            private final java.util.concurrent.atomic.AtomicInteger state =
                    new java.util.concurrent.atomic.AtomicInteger(PENDING);

            private ListenerRegistration(Runnable listener) {
                this.listener = Objects.requireNonNull(listener, "listener");
            }

            private void fire() {
                if (state.compareAndSet(PENDING, FIRED)) listener.run();
            }

            private void remove() {
                state.compareAndSet(PENDING, REMOVED);
            }
        }
    }
}
