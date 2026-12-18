import React from "react";
import {
  DEV_PROVIDER_LABELS, DevProviderCatalogHostError, describeDevProviderFailure, describeDevProviderReason,
  describeDevProviderState, diffDevProviderStates, parseDevProviderCatalog, shortDigest,
  type DevProviderCatalogPort, type DevProviderCatalogView, type DevProviderEntry, type DevProviderFailure,
} from "./devProviderCatalog";

export interface DevProviderStatusPanelProps {
  readonly catalog: DevProviderCatalogPort;
  /** Live refresh period in milliseconds; defaults to 5000 and is clamped to at least 1000. */
  readonly refreshIntervalMs?: number;
  /** Start with live refresh on (default true). */
  readonly live?: boolean;
}

const asHost = (error: unknown): DevProviderCatalogHostError => error instanceof DevProviderCatalogHostError ? error
  : new DevProviderCatalogHostError("INVALID_RESPONSE", 200, error instanceof Error ? error.message : "Invalid response.");

const staleAt = (view: DevProviderCatalogView, now: number): boolean => {
  const checked = Date.parse(view.checkedAt);
  return view.cacheTtlSeconds <= 0 || checked > now || checked + view.cacheTtlSeconds * 1000 <= now;
};

const label = (provider: DevProviderEntry): string => DEV_PROVIDER_LABELS[provider.providerId] ?? provider.providerId;

/**
 * DEV_ONLY provider readiness. Every row shows the observed state as text (never colour alone), the stable reason code
 * with a plain explanation, the licence, the device the provider actually reported and the last check time. Nothing is
 * shown as ready unless the host says READY; a failed refresh keeps the last view but marks it stale. Production
 * eligibility is shown as "No" (the DEV catalog never asserts it). "Ready" is neither a quality nor a rights claim.
 */
export function DevProviderStatusPanel(props: DevProviderStatusPanelProps): React.ReactElement {
  const [binding, setBinding] = React.useState({ catalog: props.catalog, revision: 0 });
  if (binding.catalog !== props.catalog) {
    setBinding({ catalog: props.catalog, revision: binding.revision + 1 });
  }
  return <ProviderStatusObservation key={binding.revision} {...props} />;
}

function ProviderStatusObservation({ catalog, refreshIntervalMs = 5000, live: initialLive = true }: DevProviderStatusPanelProps): React.ReactElement {
  const id = React.useId();
  const [view, setView] = React.useState<DevProviderCatalogView | null>(null);
  const [expiredView, setExpiredView] = React.useState<DevProviderCatalogView | null>(null);
  const [failure, setFailure] = React.useState<DevProviderFailure | null>(null);
  const [live, setLive] = React.useState(initialLive);
  const [loading, setLoading] = React.useState(false);
  const [announce, setAnnounce] = React.useState("");
  const previous = React.useRef<DevProviderCatalogView | null>(null);
  const inFlight = React.useRef(false);
  const mounted = React.useRef(true);
  const period = Math.max(1000, refreshIntervalMs);
  const hostProviders = view?.hostReadiness.state === "OBSERVED" ? view.hostReadiness.processingProviders : undefined;

  const refresh = React.useCallback(async (): Promise<void> => {
    if (inFlight.current) return;
    inFlight.current = true;
    setLoading(true);
    try {
      const response = await catalog.get();
      if (response.status !== 200) throw new DevProviderCatalogHostError("INVALID_RESPONSE", response.status, "Unexpected success status.");
      const next = parseDevProviderCatalog(response.body);
      if (!mounted.current) return;
      const now = Date.now();
      if (previous.current && Date.parse(next.checkedAt) < Date.parse(previous.current.checkedAt)) {
        throw new DevProviderCatalogHostError("INVALID_RESPONSE", 200, "Provider observation moved backwards.");
      }
      const staleObservation = staleAt(next, now);
      const changes = staleObservation ? [] : diffDevProviderStates(previous.current, next);
      // A stale or future-dated response must not become the baseline for later recovery.
      if (!staleObservation) previous.current = next;
      setView(next);
      setFailure(null);
      setAnnounce("");
      if (changes.length > 0) {
        setAnnounce(changes.map((c) => `${DEV_PROVIDER_LABELS[c.providerId] ?? c.providerId} changed from ${c.from} to ${c.to}`).join(". ") + ".");
      }
    } catch (error) {
      if (!mounted.current) return;
      const hostError = asHost(error);
      if (hostError.status === 401 || hostError.status === 403) {
        previous.current = null;
        setView(null);
        setAnnounce("");
      }
      setFailure(describeDevProviderFailure(hostError));
    } finally {
      inFlight.current = false;
      if (mounted.current) setLoading(false);
    }
  }, [catalog]);

  React.useEffect(() => {
    mounted.current = true;
    void refresh();
    return () => { mounted.current = false; };
  }, [refresh]);

  React.useEffect(() => {
    if (!live) return undefined;
    const timer = setInterval(() => { void refresh(); }, period);
    return () => clearInterval(timer);
  }, [live, period, refresh]);

  React.useEffect(() => {
    if (!view) return undefined;
    const now = Date.now();
    const deadline = Date.parse(view.checkedAt) + view.cacheTtlSeconds * 1000;
    if (staleAt(view, now)) {
      setExpiredView(view);
      return undefined;
    }
    const expiry = setTimeout(() => setExpiredView(view), deadline - now);
    return () => clearTimeout(expiry);
  }, [view]);

  const expired = view !== null && (expiredView === view || staleAt(view, Date.now()));
  const stale = view !== null && (failure !== null || expired);
  const message = failure
    ? `${failure.code}: ${failure.text}${view ? " Showing the last observation, which is stale." : ""}`
    : expired ? `The last observation from ${view.checkedAt} is stale. Refresh to check current readiness.`
    : view ? `Observed ${view.checkedAt}${live ? `; refreshing about every ${Math.round(period / 1000)} s` : "; live refresh is off"}.` : loading ? "Checking the local providers…" : "Not checked yet.";

  return <section aria-labelledby={`${id}-title`} className="dev-provider-status" data-stale={stale ? "true" : "false"}>
    <h2 id={`${id}-title`}>Local providers · DEV_ONLY</h2>
    <aside role="note"><p>Readiness is observed on this host from manifest digest checks and live probes of each process, port or binary; it is never read from configuration. It is not a quality, rights, approval or production-eligibility claim. Media never substitutes a different model when a provider is down{view?.fallbackPolicy ? `: ${view.fallbackPolicy}` : ""}.</p></aside>

    <div className="ps-controls">
      <button type="button" onClick={() => { void refresh(); }} disabled={loading}>Refresh now</button>
      <label htmlFor={`${id}-live`}><input id={`${id}-live`} type="checkbox" checked={live} onChange={(e) => setLive(e.currentTarget.checked)} /> Live refresh</label>
    </div>
    <p id="provider-status" role={failure ? "alert" : "status"} aria-live={failure ? "assertive" : "polite"} data-tone={failure ? "error" : "idle"}>{message}</p>

    {view && <section aria-label="Runtime host readiness">
      <h3>Runtime host readiness</h3>
      {stale || view.hostReadiness.state === "UNAVAILABLE" ? <p>Unknown · current runtime decision unavailable.</p> :
        <dl>
          <dt>Startup</dt><dd>{view.hostReadiness.startupReady ? "Ready" : "Not ready"}</dd>
          <dt>Core execution</dt><dd>{view.hostReadiness.coreExecutionReady ? "Ready" : "Not ready"}</dd>
          <dt>Full product</dt><dd>{view.hostReadiness.fullProductReady ? "Ready" : "Not ready"}</dd>
        </dl>}
      {!stale && view.hostReadiness.state === "OBSERVED" && <section aria-label="Host processing providers">
        <h4>Host processing providers</h4>
        {hostProviders?.state !== "OBSERVED" ? <p>Unknown · provider selection observations unavailable.</p>
          : hostProviders.providers.length === 0 ? <p>No processing providers are configured on this host.</p>
          : <ul>{hostProviders.providers.map((provider) => <li key={provider.providerId}>
            <strong>{provider.providerId}</strong> · {provider.capabilities.join(", ") || "No capabilities"}
            <br />Ready: {provider.ready ? "Yes" : "No"} · Host usable: {provider.usable ? "Yes" : "No"}
            <br />Production eligibility declared: {provider.productionEligible ? "Yes" : "No"} · Boundary: {provider.boundary}
          </li>)}</ul>}
        <p>Host selection observations do not establish caller rights or future availability.</p>
      </section>}
    </section>}

    {view && <table aria-label="Local provider readiness" id="provider-table">
      <caption className="ps-sr-only">Observed readiness of each local provider</caption>
      <thead><tr><th scope="col">Provider</th><th scope="col">State</th><th scope="col">Reason</th><th scope="col">Licence</th><th scope="col">Device</th><th scope="col">Checked</th></tr></thead>
      <tbody>{view.providers.map((provider) => <tr key={provider.providerId} data-provider-id={provider.providerId} data-state={stale ? "UNKNOWN" : provider.state}>
        <th scope="row">{label(provider)}<br /><span className="ps-kind">{provider.kind.replaceAll("_", " ").toLowerCase()}</span></th>
        <td>{stale
          ? <strong className="ps-state" data-state="UNKNOWN">UNKNOWN</strong>
          : <><strong className="ps-state" data-state={provider.state} title={describeDevProviderState(provider.state)}>{provider.state.replace("_", " ")}</strong><span className="ps-sr-only"> {describeDevProviderState(provider.state)}</span></>}</td>
        <td>{stale ? "Last observation: " : ""}<code>{provider.reason}</code>{provider.detail ? <> <code>{provider.detail}</code></> : null}<br />{describeDevProviderReason(provider.reason)}</td>
        <td>{provider.licenseSpdx ?? "unknown"}{provider.noticeRequired ? " · notice required" : ""}</td>
        <td>{provider.deviceReported ? `${provider.deviceKind}${provider.deviceName ? ` · ${provider.deviceName}` : ""}` : "not reported"}</td>
        <td><time dateTime={provider.lastCheckedAt}>{provider.lastCheckedAt}</time></td>
      </tr>)}</tbody>
    </table>}

    {view && <div className="ps-details">{view.providers.map((provider) => <details key={provider.providerId} data-provider-id={provider.providerId}>
      <summary>{label(provider)}: model, licence notice, digests and languages</summary>
      <dl>
        <dt>Model</dt><dd>{provider.modelId ?? "none"}{provider.revision ? ` @ ${provider.revision}` : ""}</dd>
        {provider.targetClass !== null && <><dt>Configured detection target</dt>
          <dd>{stale ? "Unknown · refresh required" : provider.targetClass}</dd></>}
        <dt>Artifact admission</dt><dd>{provider.artifactAdmission ?? "not reported"}</dd>
        <dt>Quality qualification</dt><dd>{stale ? "Unknown · refresh required" : provider.qualityQualification ?? "not reported"}</dd>
        {provider.autoLanguageQualified !== null && <>
          <dt>Qualified speech languages at observation</dt><dd>{stale ? "Unknown · refresh required" : provider.qualifiedLanguageTags.join(", ") || "none"}</dd>
          <dt>Automatic language detection</dt><dd>{stale ? "Unknown · refresh required" : provider.autoLanguageQualified ? "Qualified" : "Not qualified"}</dd>
          {!stale && provider.qualityQualificationValidUntil && <><dt>Earliest qualification expiry</dt>
            <dd><time dateTime={provider.qualityQualificationValidUntil}>{provider.qualityQualificationValidUntil}</time></dd></>}
        </>}
        {provider.modelLoaded !== null && <><dt>Model load state</dt><dd>{stale ? "Unknown · refresh required" : provider.modelLoaded ? "Loaded" : "Not loaded"}</dd></>}
        <dt>Production eligible</dt><dd>{provider.productionEligible ? "Yes" : "No"}</dd>
        <dt>Verified languages</dt><dd>{provider.verifiedLanguages.length ? provider.verifiedLanguages.join(", ") : "none listed"}</dd>
        <dt>Voice inventory</dt><dd>{provider.voices.length ? provider.voices.join(", ") : "none"}</dd>
        {provider.stockSynthesisPolicy !== null && <><dt>DEV stock synthesis policy</dt><dd>
          {stale ? "Unknown · refresh required" : provider.stockSynthesisPolicy === "UNAVAILABLE" ? "Unavailable"
            : `Compatible voices: ${provider.stockSynthesisPolicyCompatibleVoices.join(", ") || "none"}. Current actor and workspace authorization is still required.`}
        </dd></>}
        {provider.voiceCloning !== null && <><dt>Voice cloning</dt><dd>{provider.voiceCloning}</dd></>}
        <dt>Digests</dt><dd>{Object.keys(provider.digests).length ? Object.entries(provider.digests).map(([name, value]) => <span key={name} className="ps-digest"><code title={value}>{name}: {shortDigest(value)}</code> </span>) : "none"}</dd>
        <dt>Licence notice</dt><dd>{provider.licenseNotice ?? "none"}</dd>
      </dl>
    </details>)}</div>}
    <p className="ps-sr-only" role="status" aria-live="polite" data-testid="provider-announcement">{stale ? "" : announce}</p>
  </section>;
}
