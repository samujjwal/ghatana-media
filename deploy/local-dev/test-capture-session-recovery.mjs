import test from 'node:test';
import assert from 'node:assert/strict';
import { checkReceipt } from './capture-session-recovery.mjs';

test('accepts only the exact committed frame position', () => {
  const receipt = { disposition: 'ACKNOWLEDGED', sequence: 0, sourceCursor: '1000', sessionVersion: 2 };
  checkReceipt(receipt, 0, 1000);
  for (const change of [{ disposition: 'UNKNOWN' }, { sequence: 1 }, { sourceCursor: '1001' },
    { sessionVersion: 0 }, { sessionVersion: '2' }]) {
    assert.throws(() => checkReceipt({ ...receipt, ...change }, 0, 1000));
  }
});
