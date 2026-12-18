#!/usr/bin/env node
/**
 * v1 process provider for the language-neutral closure provider protocol.
 * Provider semantics remain in Verification Planner; this file only exposes
 * its read-only discovery result over the stable request/result boundary.
 */
import { discoverPhysicalSurfaces } from '@ghatana/verification-planner/discovery';
import { closureContentFingerprint } from '@ghatana/evidence-contracts/closure-fingerprint';

let input = '';
process.stdin.on('data', (chunk) => { input += chunk; });
process.stdin.on('end', () => {
  try {
    const request = JSON.parse(input);
    const root = request.input?.repositoryRoot ?? process.cwd();
    const { input: _input, ...identity } = request;
    const sourceWorkEvents = [];
    const output = discoverPhysicalSurfaces(root, {
      onSourceWork: (event) => sourceWorkEvents.push(event),
    });
    // Observation events carry per-call counter increments; consumers only
    // aggregate counters per name. Fold identical (authority, scope, counter
    // set) observations into one summed event so telemetry size is bounded by
    // scope vocabulary rather than probe count.
    const folded = new Map();
    for (const event of sourceWorkEvents) {
      const observedCounters = [...event.observedCounters].sort();
      const key = JSON.stringify([event.authority, event.scope, event.status, event.exact, observedCounters]);
      const existing = folded.get(key);
      if (!existing) {
        folded.set(key, { ...event, counters: { ...event.counters }, observedCounters });
        continue;
      }
      for (const name of event.observedCounters) existing.counters[name] = (existing.counters[name] ?? 0) + event.counters[name];
    }
    const aggregatedEvents = [...folded.values()];
    const outputFingerprint = closureContentFingerprint(output);
    const telemetryExtension = {
      schemaVersion: 'ghatana.physical-discovery-telemetry',
      coverage: 'PARTIAL',
      outputFingerprint,
      inventoryReceipt: output.inventoryReceipt,
      materialReadReceipt: output.materialReadReceipt,
      events: aggregatedEvents,
    };
    telemetryExtension.telemetryFingerprint = closureContentFingerprint(telemetryExtension);
    // The ProcessHost redactor deliberately bounds per-record carry to 4 KiB.
    // Keep this potentially large discovery envelope valid while streaming it
    // as bounded line records; the launcher parses the complete JSON value.
    process.stdout.write(`${JSON.stringify({
      ...identity,
      schemaVersion: 'closure-provider-result',
      status: 'SUCCEEDED',
      resultFingerprint: outputFingerprint,
      output,
      extensions: {
        'ghatana.physical-discovery.telemetry.v1': telemetryExtension,
      },
    }, null, 2)}\n`);
  } catch (error) {
    process.stderr.write(`${error.stack ?? error.message}\n`);
    process.exitCode = 1;
  }
});
