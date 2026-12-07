package com.ghatana.media.stt.engine.native_whisper;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.fail;

/** Opt-in checks for JNI bridge entry points that do not require a Whisper model. */
class WhisperJniRuntimeSmokeTest {
    private static final String ENABLED_PROPERTY = "media.whisper.nativeSmoke.enabled";
    private static final String ADAPTER_CLASS =
            "com.ghatana.media.stt.engine.native_whisper.WhisperCppAdapter";

    @Test
    void bridgeHandlesInvalidModelAndContextAndCancellationWithoutInference(@TempDir Path tempDir)
            throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean(ENABLED_PROPERTY),
                "Set -D" + ENABLED_PROPERTY + "=true with the built native package on java.library.path");

        Class<?> adapter = Class.forName(ADAPTER_CLASS);
        Method initFromFile = nativeMethod(adapter, "whisper_init_from_file", String.class);
        Method free = nativeMethod(adapter, "whisper_free", long.class);
        Method full = nativeMethod(adapter, "whisper_full",
                long.class, float[].class, String.class, long.class, boolean.class);
        Method newCancellation = nativeMethod(adapter, "whisper_new_cancellation");
        Method cancel = nativeMethod(adapter, "whisper_cancel", long.class);
        Method freeCancellation = nativeMethod(adapter, "whisper_free_cancellation", long.class);

        long invalidModel = (long) initFromFile.invoke(null, tempDir.resolve("missing-model.bin").toString());
        assertThat(invalidModel).isZero();

        free.invoke(null, 0L);
        try {
            cancel.invoke(null, 0L);
            fail("Expected a zero native cancellation handle to be rejected");
        } catch (InvocationTargetException failure) {
            assertThat(failure.getCause())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("native cancellation handle is required");
        }

        long cancellation = (long) newCancellation.invoke(null);
        assertThat(cancellation).isNotEqualTo(0L);
        try {
            cancel.invoke(null, cancellation);
            try {
                full.invoke(null, 0L, new float[0], "en", cancellation, false);
                fail("Expected a missing native context to be rejected");
            } catch (InvocationTargetException failure) {
                assertThat(failure.getCause())
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("Whisper model context is not initialized");
            }
        } finally {
            freeCancellation.invoke(null, cancellation);
        }
    }

    @Test
    void opaqueHandlesRejectInvalidStaleAndCrossKindUse() throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean(ENABLED_PROPERTY),
                "Set -D" + ENABLED_PROPERTY + "=true with the built native package on java.library.path");

        Class<?> adapter = Class.forName(ADAPTER_CLASS);
        Method full = nativeMethod(adapter, "whisper_full",
                long.class, float[].class, String.class, long.class, boolean.class);
        Method free = nativeMethod(adapter, "whisper_free", long.class);
        Method newCancellation = nativeMethod(adapter, "whisper_new_cancellation");
        Method cancel = nativeMethod(adapter, "whisper_cancel", long.class);
        Method freeCancellation = nativeMethod(adapter, "whisper_free_cancellation", long.class);

        long cancellation = (long) newCancellation.invoke(null);
        assertThat(cancellation).isPositive();
        try {
            // Releasing an ID through the other handle kind must not remove it.
            free.invoke(null, cancellation);
            cancel.invoke(null, cancellation);

            // A cancellation ID is not a valid model context ID.
            try {
                full.invoke(null, cancellation, new float[0], "en", cancellation, false);
                fail("Expected a cancellation handle to be rejected as a model context");
            } catch (InvocationTargetException failure) {
                assertThat(failure.getCause())
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("Whisper model context is not initialized");
            }
        } finally {
            freeCancellation.invoke(null, cancellation);
            freeCancellation.invoke(null, cancellation);
            free.invoke(null, cancellation);
        }

        assertThatThrownBy(() -> cancel.invoke(null, cancellation))
                .isInstanceOf(InvocationTargetException.class)
                .hasCauseInstanceOf(IllegalArgumentException.class)
                .rootCause()
                .hasMessage("native cancellation handle is required");
        assertThatThrownBy(() -> cancel.invoke(null, Long.MAX_VALUE))
                .isInstanceOf(InvocationTargetException.class)
                .hasCauseInstanceOf(IllegalArgumentException.class)
                .rootCause()
                .hasMessage("native cancellation handle is required");

        // Invalid and already-released IDs are harmless on void release calls.
        free.invoke(null, Long.MAX_VALUE);
        freeCancellation.invoke(null, Long.MAX_VALUE);
    }

    private static Method nativeMethod(Class<?> adapter, String name, Class<?>... parameters)
            throws NoSuchMethodException {
        Method method = adapter.getDeclaredMethod(name, parameters);
        method.setAccessible(true);
        return method;
    }
}
