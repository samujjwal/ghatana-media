package com.ghatana.media.common;

import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

import java.util.logging.Logger;

/** Shared ONNX optimization and CUDA fallback for Media model adapters. */
public final class OnnxSessionConfiguration {
    private OnnxSessionConfiguration() { }

    public static void configure(OrtSession.SessionOptions options, int intraOpThreads,
                                 boolean useGpu, Logger logger, String engine) throws OrtException {
        options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
        if (intraOpThreads > 0) {
            options.setIntraOpNumThreads(intraOpThreads);
        }
        if (useGpu) {
            try {
                options.addCUDA(0);
                logger.info("CUDA execution provider enabled for " + engine);
            } catch (OrtException unavailable) {
                logger.warning("CUDA not available for " + engine + ", using CPU: " + unavailable.getMessage());
            }
        }
    }
}
