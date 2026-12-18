import fs from 'node:fs';
import path from 'node:path';

/**
 * The product-definition obligations are stored as deterministic shards so that
 * every consumer source stays below the Lifecycle conformance scanner's 4 MiB
 * per-file limit. Shard identity is the closure phase (stable key) plus a
 * sequence number; within a phase, obligations are ordered by source file and
 * then by prior order, and packed into shards without splitting a source file
 * unless that single file alone exceeds the shard budget.
 */
export const OBLIGATION_BASE = 'config/closure/media-product-definition';
export const OBLIGATION_SHARD_DIRECTORY = `${OBLIGATION_BASE}/obligations`;
export const LEGACY_OBLIGATIONS_PATH = `${OBLIGATION_BASE}/obligations.json`;
export const OBLIGATION_SHARD_BYTE_BUDGET = 3 * 1024 * 1024;
export const OBLIGATION_SHARD_BYTE_LIMIT = 4 * 1024 * 1024;

const stable = (value) => `${JSON.stringify(value, null, 2)}\n`;

export function obligationShardPaths(root) {
  const directory = path.join(root, OBLIGATION_SHARD_DIRECTORY);
  if (!fs.existsSync(directory)) return [];
  return fs.readdirSync(directory).filter((name) => name.endsWith('.json')).sort()
    .map((name) => `${OBLIGATION_SHARD_DIRECTORY}/${name}`);
}

/** Repository-relative files that together hold the obligations (shards, else the legacy single file). */
export function obligationSourcePaths(root) {
  const shards = obligationShardPaths(root);
  if (shards.length) return shards;
  return fs.existsSync(path.join(root, LEGACY_OBLIGATIONS_PATH)) ? [LEGACY_OBLIGATIONS_PATH] : [];
}

export function readProductDefinitionObligations(root) {
  const paths = obligationSourcePaths(root);
  if (!paths.length) throw new Error(`No product-definition obligations under ${OBLIGATION_SHARD_DIRECTORY} or ${LEGACY_OBLIGATIONS_PATH}`);
  // Callers see one array in identity order, independent of how it is sharded on disk.
  return paths.flatMap((relative) => JSON.parse(fs.readFileSync(path.join(root, relative), 'utf8')))
    .sort((left, right) => (left.id < right.id ? -1 : left.id > right.id ? 1 : 0));
}

const phaseOf = (item) => item.phaseSemantics?.applicableIn?.[0] ?? 'unphased';
const sourceFileOf = (item) => (item.extensions?.['media-source']?.sourceRef ?? '').split('#')[0];
const phaseSlug = (phaseId) => (phaseId.split('.')[1] ?? phaseId).replace(/[^a-z0-9-]/gu, '-');
const itemBytes = (item) => Buffer.byteLength(JSON.stringify([item], null, 2)) - 5 + 1;

/** Deterministic partition: Map of repository-relative shard path to its obligation array. */
export function shardProductDefinitionObligations(obligations, budget = OBLIGATION_SHARD_BYTE_BUDGET) {
  const byPhase = new Map();
  obligations.forEach((item, index) => {
    const phase = phaseOf(item);
    if (!byPhase.has(phase)) byPhase.set(phase, []);
    byPhase.get(phase).push({ item, index });
  });
  const shards = new Map();
  for (const phase of [...byPhase.keys()].sort()) {
    const rows = byPhase.get(phase).sort((left, right) => {
      const a = sourceFileOf(left.item), b = sourceFileOf(right.item);
      return a < b ? -1 : a > b ? 1 : left.index - right.index;
    });
    const groups = [];
    for (const row of rows) {
      const file = sourceFileOf(row.item);
      if (!groups.length || groups.at(-1).file !== file) groups.push({ file, rows: [] });
      groups.at(-1).rows.push(row.item);
    }
    let current = [], size = 0, sequence = 0;
    const flush = () => {
      if (!current.length) return;
      sequence += 1;
      shards.set(`${OBLIGATION_SHARD_DIRECTORY}/${phaseSlug(phase)}-${String(sequence).padStart(2, '0')}.json`, current);
      current = []; size = 0;
    };
    for (const group of groups) {
      const groupBytes = group.rows.reduce((sum, item) => sum + itemBytes(item), 0);
      if (current.length && size + groupBytes > budget) flush();
      for (const item of group.rows) {
        const bytes = itemBytes(item);
        if (current.length && size + bytes > budget) flush();
        current.push(item); size += bytes;
      }
    }
    flush();
  }
  for (const [relative, rows] of shards) {
    if (Buffer.byteLength(stable(rows)) >= OBLIGATION_SHARD_BYTE_LIMIT) throw new Error(`Obligation shard ${relative} would reach the ${OBLIGATION_SHARD_BYTE_LIMIT}-byte conformance limit`);
  }
  return shards;
}
