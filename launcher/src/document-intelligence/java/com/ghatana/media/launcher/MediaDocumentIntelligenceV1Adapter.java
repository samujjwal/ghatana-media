package com.ghatana.media.launcher;

import com.ghatana.audio.video.vision.scenetext.DocumentIntelligenceException;
import com.ghatana.audio.video.vision.scenetext.DocumentIntelligenceV1;
import dev.ghatana.documentintelligence.client.DocumentIntelligenceClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Thin mapping layer over the published Document Intelligence Java client. */
final class MediaDocumentIntelligenceV1Adapter implements DocumentIntelligenceV1 {
    private final DocumentIntelligenceClient client;
    private final DocumentIntelligenceClient.Scope catalogScope;

    MediaDocumentIntelligenceV1Adapter(DocumentIntelligenceClient client,
                                       DocumentIntelligenceClient.Scope catalogScope) {
        this.client = Objects.requireNonNull(client, "client");
        this.catalogScope = Objects.requireNonNull(catalogScope, "catalogScope");
    }

    @Override
    public ProviderCatalog providers(Cancellation cancellation) throws DocumentIntelligenceException {
        return providers(new Scope(catalogScope.tenantId(), catalogScope.principalId()), cancellation);
    }

    @Override
    public ProviderCatalog providers(Scope scope, Cancellation cancellation) throws DocumentIntelligenceException {
        if (cancellation.isCancelled()) throw DocumentIntelligenceException.of(DocumentIntelligenceException.Kind.CANCELLED);
        try {
            DocumentIntelligenceClient.ProviderCatalog catalog = client.providers(clientScope(scope), Duration.ofSeconds(10));
            if (cancellation.isCancelled()) throw DocumentIntelligenceException.of(DocumentIntelligenceException.Kind.CANCELLED);
            List<ProviderEntry> providers = catalog.providers().stream().map(provider -> new ProviderEntry(
                    provider.providerRef(), provider.providerVersion(), provider.modelRef(), provider.modelVersion(),
                    provider.mediaTypes(), provider.languages(), provider.languageModelIdentities().stream()
                            .map(identity -> new LanguageModelIdentity(identity.language(), identity.modelRef(),
                                    identity.modelVersion())).toList(),
                    provider.promotionStatus(), provider.loaded(), provider.ready())).toList();
            return new ProviderCatalog(DocumentIntelligenceV1.PROTOCOL_VERSION,
                    catalog.workerCapabilityVersion().orElse(""), providers);
        } catch (DocumentIntelligenceClient.ClientException failure) {
            throw clientFailure(failure.code(), failure.retryable());
        }
    }

    @Override
    public ParsedDocument parse(ParseRequest request, Cancellation cancellation) throws DocumentIntelligenceException {
        throw new IllegalStateException("authenticated caller and source bindings are required for Document Intelligence parse");
    }

    @Override
    public ParsedDocument parse(ParseRequest request, Scope scope, SourceBinding source,
                                Cancellation cancellation) throws DocumentIntelligenceException {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(source, "source");
        if (cancellation.isCancelled()) throw DocumentIntelligenceException.of(DocumentIntelligenceException.Kind.CANCELLED);
        DocumentIntelligenceClient.Scope clientScope = clientScope(scope);
        Runnable removeCancellationListener = cancellation.onCancel(() -> client.cancel(clientScope, request.operationId()));
        try {
            DocumentIntelligenceClient.SourceBinding clientSource = new DocumentIntelligenceClient.SourceBinding(
                    scope.tenantId(), scope.principalId(), source.sourceRef(), source.sourceVersion(), source.sha256());
            DocumentIntelligenceClient.ParseRequest clientRequest = new DocumentIntelligenceClient.ParseRequest(
                    clientScope, clientSource, request.operationId(), request.operationGeneration(),
                    request.providerRef(), request.mediaType(), request.languageHint().orElse(null),
                    Duration.ofMillis(request.timeoutMs()), request.limits(), request.bytes());
            DocumentIntelligenceClient.OperationResult result = client.parse(clientRequest);
            if (result == null || !request.operationId().equals(result.operationId())
                    || !request.operationGeneration().equals(result.operationGeneration())) {
                throw DocumentIntelligenceException.of(DocumentIntelligenceException.Kind.UNKNOWN_OUTCOME);
            }
            if (cancellation.isCancelled() || result.state() == DocumentIntelligenceClient.State.CANCELLED) {
                throw DocumentIntelligenceException.of(DocumentIntelligenceException.Kind.CANCELLED);
            }
            if (result.state() == DocumentIntelligenceClient.State.UNKNOWN) {
                throw DocumentIntelligenceException.of(DocumentIntelligenceException.Kind.UNKNOWN_OUTCOME);
            }
            if (result.state() == DocumentIntelligenceClient.State.FAILED) {
                throw clientFailure(result.failureCode(), result.retryable());
            }
            return parsedDocument(result.parsedDocument());
        } catch (DocumentIntelligenceClient.ClientException failure) {
            throw clientFailure(failure.code(), failure.retryable());
        } catch (IllegalArgumentException invalidRequest) {
            throw DocumentIntelligenceException.of(DocumentIntelligenceException.Kind.INVALID_RESPONSE);
        } finally {
            removeCancellationListener.run();
        }
    }

    @Override
    public boolean cancel(String operationId, String operationGeneration) {
        return false;
    }

    @Override
    public boolean cancel(Scope scope, String operationId, String operationGeneration) {
        DocumentIntelligenceClient.OperationResult result = client.cancel(clientScope(scope), operationId);
        return result != null && result.state() == DocumentIntelligenceClient.State.CANCELLED
                && Objects.equals(operationGeneration, result.operationGeneration());
    }

    private static DocumentIntelligenceClient.Scope clientScope(Scope scope) {
        return new DocumentIntelligenceClient.Scope(scope.tenantId(), scope.principalId());
    }

    private static DocumentIntelligenceException clientFailure(String code, boolean retryable) {
        String safeCode = code == null ? "UNKNOWN_OUTCOME" : code;
        DocumentIntelligenceException.Kind kind = switch (safeCode) {
            case "CANCELLED" -> DocumentIntelligenceException.Kind.CANCELLED;
            case "TIMEOUT" -> DocumentIntelligenceException.Kind.TIMEOUT;
            case "DEADLINE_EXCEEDED" -> DocumentIntelligenceException.Kind.DEADLINE_EXCEEDED;
            case "INVALID_RESPONSE" -> DocumentIntelligenceException.Kind.INVALID_RESPONSE;
            case "SOURCE_TOO_LARGE", "LIMIT_EXCEEDED" -> DocumentIntelligenceException.Kind.SOURCE_TOO_LARGE;
            case "UNKNOWN_OUTCOME", "OPERATION_IN_PROGRESS", "OPERATION_UNKNOWN" ->
                    DocumentIntelligenceException.Kind.UNKNOWN_OUTCOME;
            case "PROVIDER_UNAVAILABLE", "UNAVAILABLE", "AUTHENTICATION_UNAVAILABLE" ->
                    DocumentIntelligenceException.Kind.UNAVAILABLE;
            default -> DocumentIntelligenceException.Kind.WORKER_ERROR;
        };
        return new DocumentIntelligenceException(kind, kind == DocumentIntelligenceException.Kind.WORKER_ERROR
                ? safeCode : null, retryable);
    }

    private static ParsedDocument parsedDocument(Map<String, Object> response) throws DocumentIntelligenceException {
        try {
            String protocol = string(response, "protocolVersion");
            String operationId = string(response, "operationId");
            String providerRef = string(response, "providerRef");
            Map<?, ?> provenanceRow = object(response.get("providerProvenance"));
            Provenance provenance = new Provenance(string(provenanceRow, "providerRef"),
                    string(provenanceRow, "providerVersion"), optionalString(provenanceRow, "modelRef"),
                    optionalString(provenanceRow, "modelVersion"));
            List<Page> pages = new ArrayList<>();
            for (Object rawPage : array(response.get("pages"))) {
                Map<?, ?> page = object(rawPage);
                List<Block> blocks = new ArrayList<>();
                for (Object rawBlock : array(page.get("blocks"))) {
                    Map<?, ?> block = object(rawBlock);
                    List<Line> lines = new ArrayList<>();
                    for (Object rawLine : array(block.get("lines"))) {
                        Map<?, ?> line = object(rawLine);
                        lines.add(new Line(string(line, "lineId"), string(line, "text"),
                                box(object(line.get("boundingRegion"))), optionalDouble(line, "confidence"),
                                optionalString(line, "languageTag")));
                    }
                    blocks.add(new Block(string(block, "blockId"), string(block, "kind"),
                            box(object(block.get("boundingRegion"))), lines));
                }
                pages.add(new Page(integer(page, "pageNumber"), blocks, array(page.get("tables")).size()));
            }
            return new ParsedDocument(protocol, operationId, providerRef, provenance, pages);
        } catch (RuntimeException malformed) {
            throw DocumentIntelligenceException.of(DocumentIntelligenceException.Kind.INVALID_RESPONSE);
        }
    }

    private static Map<?, ?> object(Object value) {
        if (!(value instanceof Map<?, ?> map)) throw new IllegalArgumentException("response object is missing");
        return map;
    }

    private static List<?> array(Object value) {
        if (!(value instanceof List<?> list)) throw new IllegalArgumentException("response array is missing");
        return list;
    }

    private static String string(Map<?, ?> object, String key) {
        Object value = object.get(key);
        if (!(value instanceof String text) || text.isBlank()) throw new IllegalArgumentException("response text is missing");
        return text;
    }

    private static Optional<String> optionalString(Map<?, ?> object, String key) {
        Object value = object.get(key);
        if (value == null) return Optional.empty();
        if (!(value instanceof String text) || text.isBlank()) throw new IllegalArgumentException("response text is invalid");
        return Optional.of(text);
    }

    private static Optional<Double> optionalDouble(Map<?, ?> object, String key) {
        Object value = object.get(key);
        if (value == null) return Optional.empty();
        if (!(value instanceof Number number) || !Double.isFinite(number.doubleValue())) {
            throw new IllegalArgumentException("response number is invalid");
        }
        return Optional.of(number.doubleValue());
    }

    private static int integer(Map<?, ?> object, String key) {
        Object value = object.get(key);
        if (!(value instanceof Number number) || number.intValue() != number.doubleValue()) {
            throw new IllegalArgumentException("response integer is invalid");
        }
        return number.intValue();
    }

    private static Box box(Map<?, ?> value) {
        return new Box(number(value, "x"), number(value, "y"), number(value, "width"), number(value, "height"));
    }

    private static double number(Map<?, ?> object, String key) {
        Object value = object.get(key);
        if (!(value instanceof Number number) || !Double.isFinite(number.doubleValue())) {
            throw new IllegalArgumentException("response coordinate is invalid");
        }
        return number.doubleValue();
    }
}
