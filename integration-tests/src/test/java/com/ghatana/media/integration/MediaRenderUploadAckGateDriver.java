package com.ghatana.media.integration;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverPropertyInfo;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

/** Test-only JDBC driver that blocks after one exact canonical caption upload commit. */
public final class MediaRenderUploadAckGateDriver implements Driver {
    private static final String MARKER_ENV = "MEDIA_RENDER_UPLOAD_ACK_GATE_MARKER";
    private static final String REQUEST_ID_ENV = "MEDIA_RENDER_UPLOAD_ACK_GATE_REQUEST_ID";
    private static final String RENDER_SCHEMA = "media.recorder.canonical-render-output.v1";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final AtomicBoolean GATED = new AtomicBoolean();

    private final Driver delegate;
    private final Path marker;
    private final String targetRequestId;

    public MediaRenderUploadAckGateDriver() {
        try {
            delegate = (Driver) Class.forName("org.postgresql.Driver").getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("PostgreSQL JDBC driver is unavailable to the render upload gate", failure);
        }
        String markerValue = System.getenv(MARKER_ENV);
        targetRequestId = System.getenv(REQUEST_ID_ENV);
        if (markerValue == null || markerValue.isBlank() || targetRequestId == null || targetRequestId.isBlank()) {
            throw new IllegalStateException(MARKER_ENV + " and " + REQUEST_ID_ENV
                    + " are required when the test JDBC driver is selected");
        }
        marker = Path.of(markerValue);
    }

    @Override
    public Connection connect(String url, Properties properties) throws SQLException {
        Connection connection = delegate.connect(url, properties);
        if (connection == null) return null;
        AtomicReference<CompletedUploadIdentity> completedUploadWrite = new AtomicReference<>();
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                    if (method.getName().equals("prepareStatement") && args != null && args.length > 0
                            && args[0] instanceof String sql && isCompletedUploadUpdate(sql)) {
                        PreparedStatement statement = (PreparedStatement) invoke(method, connection, args);
                        AtomicReference<String> tenantId = new AtomicReference<>();
                        AtomicReference<String> uploadId = new AtomicReference<>();
                        return Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(),
                                new Class<?>[] {PreparedStatement.class}, (statementProxy, statementMethod,
                                        statementArgs) -> {
                                    Object result = invoke(statementMethod, statement, statementArgs);
                                    if (statementMethod.getName().equals("setString")
                                            && statementArgs != null && statementArgs.length == 2
                                            && statementArgs[0] instanceof Integer index
                                            && statementArgs[1] instanceof String value) {
                                        if (index == 6) tenantId.set(value);
                                        if (index == 7) uploadId.set(value);
                                    } else if (statementMethod.getName().equals("clearParameters")) {
                                        tenantId.set(null);
                                        uploadId.set(null);
                                    }
                                    if (isSuccessfulExecute(statementMethod.getName())) {
                                        String completedTenant = tenantId.get();
                                        String completedUpload = uploadId.get();
                                        if (completedTenant == null || completedUpload == null) {
                                            throw new SQLException(
                                                    "completed upload update is missing its exact row identity");
                                        }
                                        completedUploadWrite.set(
                                                new CompletedUploadIdentity(completedTenant, completedUpload));
                                    }
                                    return result;
                                });
                    }
                    if (method.getName().equals("commit")) {
                        invoke(method, connection, args);
                        CompletedUploadIdentity completed = completedUploadWrite.getAndSet(null);
                        if (completed != null) gateAfterCommittedTargetVtt(connection, completed);
                        return null;
                    }
                    if (method.getName().equals("rollback")) completedUploadWrite.set(null);
                    return invoke(method, connection, args);
                });
    }

    private void gateAfterCommittedTargetVtt(Connection connection, CompletedUploadIdentity completed)
            throws SQLException {
        if (GATED.get()) return;
        CompletedCaptionUpload upload = findCommittedTargetCaptionUpload(connection, completed, targetRequestId);
        if (upload == null || !GATED.compareAndSet(false, true)) return;
        try {
            Files.createDirectories(marker.toAbsolutePath().getParent());
            Files.writeString(marker, JSON.writeValueAsString(java.util.Map.of(
                    "state", "POSTGRES_COMMITTED_RETURNED",
                    "requestId", targetRequestId,
                    "tenantId", upload.tenantId(),
                    "uploadId", upload.uploadId(),
                    "artifactId", upload.artifactId())), StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new SQLException("could not signal the committed caption upload gate", failure);
        }
        try {
            awaitLauncherTermination();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new SQLException("committed caption upload gate was interrupted before launcher termination", interrupted);
        }
    }

    private static CompletedCaptionUpload findCommittedTargetCaptionUpload(
            Connection connection, CompletedUploadIdentity completed, String requestId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT tenant_id,upload_id,artifact_id,content_type,metadata_json FROM media_upload_sessions "
                        + "WHERE tenant_id=? AND upload_id=? AND status='COMPLETED'")) {
            statement.setString(1, completed.tenantId());
            statement.setString(2, completed.uploadId());
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next() || !"text/vtt".equals(rows.getString("content_type"))) return null;
                final JsonNode metadata;
                try {
                    metadata = JSON.readTree(rows.getString("metadata_json"));
                } catch (RuntimeException malformed) {
                    throw new SQLException("completed caption upload metadata is malformed", malformed);
                }
                if (!requestId.equals(metadata.path("requestId").asString())) return null;
                if (!RENDER_SCHEMA.equals(metadata.path("renderSchema").asString())
                        || metadata.path("jobId").asString().isBlank()
                        || metadata.path("outputSlotRef").asString().isBlank()
                        || !"CAPTION_WEBVTT_SIDECAR".equals(
                                metadata.path("companionArtifact").path("kind").asString())) {
                    throw new SQLException("target caption upload lacks canonical render companion metadata");
                }
                String artifactId = rows.getString("artifact_id");
                if (artifactId == null || artifactId.isBlank()) {
                    throw new SQLException("committed target caption upload has no artifact receipt");
                }
                return new CompletedCaptionUpload(rows.getString("tenant_id"), rows.getString("upload_id"), artifactId);
            }
        }
    }

    private static boolean isCompletedUploadUpdate(String sql) {
        String normalized = sql.toLowerCase(java.util.Locale.ROOT).replaceAll("\\s+", " ").trim();
        return normalized.startsWith("update media_upload_sessions set status='completed'");
    }

    private static boolean isSuccessfulExecute(String method) {
        return method.equals("execute") || method.equals("executeUpdate") || method.equals("executeLargeUpdate");
    }

    private static void awaitLauncherTermination() throws InterruptedException {
        while (true) Thread.sleep(60_000);
    }

    private static Object invoke(java.lang.reflect.Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    private record CompletedCaptionUpload(String tenantId, String uploadId, String artifactId) { }
    private record CompletedUploadIdentity(String tenantId, String uploadId) { }

    @Override public boolean acceptsURL(String url) throws SQLException { return delegate.acceptsURL(url); }
    @Override public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) throws SQLException {
        return delegate.getPropertyInfo(url, info);
    }
    @Override public int getMajorVersion() { return delegate.getMajorVersion(); }
    @Override public int getMinorVersion() { return delegate.getMinorVersion(); }
    @Override public boolean jdbcCompliant() { return delegate.jdbcCompliant(); }
    @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException {
        return delegate.getParentLogger();
    }
}
