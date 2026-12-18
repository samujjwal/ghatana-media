import test from 'node:test';
import assert from 'node:assert/strict';
import { checkReceipt, checkCommittedReceipt, connectCheckpointed } from './capture-session-recovery.mjs';

test('accepts only the exact committed frame position', () => {
  const receipt = { disposition: 'ACKNOWLEDGED', sequence: 0, sourceCursor: '1000', sessionVersion: 2 };
  checkReceipt(receipt, 0, 1000);
  for (const change of [{ disposition: 'UNKNOWN' }, { sequence: 1 }, { sourceCursor: '1001' },
    { sessionVersion: 0 }, { sessionVersion: '2' }]) {
    assert.throws(() => checkReceipt({ ...receipt, ...change }, 0, 1000));
  }
});

test('reconciles exact committed positions without accepting a regressed session', () => {
  const previous = { disposition: 'ACKNOWLEDGED', sequence: 2, sourceCursor: '1002', sessionVersion: 4 };
  checkCommittedReceipt({ ...previous, sessionVersion: 7 }, previous, 2, 1002);
  for (const change of [{ sequence: 3 }, { sourceCursor: '1003' }, { disposition: 'UNKNOWN' },
    { sessionVersion: 3 }]) {
    assert.throws(() => checkCommittedReceipt({ ...previous, ...change }, previous, 2, 1002));
  }
});

test('checkpoints connect before dispatch and preserves ambiguity on failure', async () => {
  const state = { pending: null };
  const writes = [];
  const persist = async value => { writes.push(value.pending); };
  assert.equal(await connectCheckpointed(state, persist, async () => {
    assert.deepEqual(writes, ['connect']);
    return 'connected';
  }), 'connected');
  assert.deepEqual(writes, ['connect', null]);
  await assert.rejects(connectCheckpointed(state, persist, async () => { throw new Error('lost response'); }));
  assert.equal(state.pending, 'connect');
  await assert.rejects(connectCheckpointed(state, persist, async () => { throw new Error('must not dispatch'); }),
    /manual recovery/u);
});

test('does not dispatch connect if its checkpoint cannot be persisted', async () => {
  let dispatched = false;
  await assert.rejects(connectCheckpointed({ pending: null }, async () => { throw new Error('disk'); },
    async () => { dispatched = true; }), /disk/u);
  assert.equal(dispatched, false);
});
