package com.ghatana.media.runtime.internal;

import com.ghatana.governance.PolicyEngine;

/**
 * Internal Media composition hook for providers that consume the launcher-owned Shared policy engine.
 *
 * <p>The receiving adapter does not own or close the engine. A launcher configures each candidate once with the
 * exact snapshot version before readiness/selection; absent configuration must remain unavailable.</p>
 */
public interface MediaPolicyEngineAware {
    void configurePolicyEngine(PolicyEngine engine, String policyVersion);
}
