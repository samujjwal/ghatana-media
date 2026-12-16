package com.ghatana.media.launcher;

import java.sql.SQLException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MediaSceneGraphBindingDiagnosticTest {
    @Test
    void reportsOnlyFixedStageAndExceptionTypesWithoutPrivateData() {
        var failure = new IllegalStateException("private graph", new SQLException("private source", "23505"));
        assertThat(MediaHttpHandler.sceneGraphBindingFailureSummary("append", failure))
                .isEqualTo("DEV SceneGraph binding failed stage=append type=IllegalStateException cause=SQLException sqlState=23505");
        var malformed = new IllegalStateException("private", new SQLException("private", "private"));
        assertThat(MediaHttpHandler.sceneGraphBindingFailureSummary("revision", malformed))
                .endsWith("sqlState=none").doesNotContain("private");
    }
}
