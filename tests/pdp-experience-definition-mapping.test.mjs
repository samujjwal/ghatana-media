import assert from 'node:assert/strict';
import test from 'node:test';
import { readFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import { resolveExperienceDefinitionSemantics } from '../scripts/lib/media-experience-definition-mapping.mjs';

const toolsRequire = createRequire(new URL('../../ghatana-tools/package.json', import.meta.url));
const { parse } = toolsRequire('yaml');
const [actionRegistry, recoveryRegistry, taxonomy] = await Promise.all([
  readFile('.product-experience/pdp-3-product-experience/action-registry.yaml', 'utf8').then(parse),
  readFile('.product-experience/pdp-3-product-experience/recovery-finality-contracts.yaml', 'utf8').then(parse),
  readFile('.product-experience/pdp-3-product-experience/public-effect-finality-taxonomy.yaml', 'utf8').then(parse),
]);

test('PDP-3 typed action semantics project only exact owner definitions', () => {
  const result = resolveExperienceDefinitionSemantics(actionRegistry.actions, recoveryRegistry.contracts, taxonomy);
  assert.equal(actionRegistry.actions.length, 151);
  assert.equal(result.effects.length, 149, 'bounded PXD-078 plus exact PXD-281/PXD-285 candidates project with enum reversibility dispositions');
  assert.equal(result.finality.length, 149, 'bounded PXD-078 plus exact PXD-281/PXD-285 candidates project with enum confirmation/undoability dispositions');
  assert.equal(result.unmappedPublicActions.length, 2, 'the exact Shared identity handoffs remain unmapped');
  assert.deepEqual(result.explicitUnadmittedExternalOwnerActions.sort(), [
    'media.action.select-identity-confirmed-workspace', 'media.action.start-upstream-identity-handoff',
  ], 'Shared identity actions retain their explicit external-owner role without a fabricated Media effect');
  assert.deepEqual(result.unmappedApplicableActions, [], 'explicit external-owner roles are not applicable Media effect/finality gaps');
  assert.equal(result.effects.length + result.unmappedPublicActions.length, 151,
    'every current root action is either mapped or remains explicitly unmapped');
  assert.ok(!result.conditionalActions.includes('media.action.begin-artifact-upload'), 'conditional enum values are representable without boolean coercion');
  assert.ok(!result.conditionalActions.includes('media.action.request-transcription'));
  assert.ok(!result.effectRefsByAction.has('media.action.attach-source-asset') || result.effectRefsByAction.get('media.action.attach-source-asset').length === 1);

  const actionsById = new Map([...actionRegistry.actions, ...(actionRegistry.ownerDefinedActions ?? [])].map((action) => [action.id, action]));
  for (const effect of result.effects) {
    const actionRef = taxonomy.records.find((record) => `${record.id}.effect` === effect.id)?.actionRef;
    const action = actionsById.get(actionRef) ?? [...actionsById.values()].find((candidate) => candidate.actionDefinitionSemantics?.publicEffect?.id === effect.id);
    assert.ok(action, `${effect.id} has an exact source action`);
    if (action.actionDefinitionSemantics.publicEffect) {
      assert.deepEqual(effect, action.actionDefinitionSemantics.publicEffect, 'historical public records retain their exact IDs and values');
    } else {
      assert.equal(typeof effect.reversibilityDisposition, 'string');
      assert.equal('reversible' in effect, false);
    }
  }
  for (const entry of result.finality) {
    const action = actionsById.get(entry.actionRef);
    assert.ok(action, `${entry.id} has an exact source action`);
    if (action.actionDefinitionSemantics.publicFinality) assert.deepEqual(entry, action.actionDefinitionSemantics.publicFinality, 'historical public records retain their exact IDs and values');
    else {
      assert.equal(typeof entry.confirmationDisposition, 'string');
      assert.equal(typeof entry.undoabilityDisposition, 'string');
      assert.equal('undoable' in entry, false);
      assert.equal('confirmationRequired' in entry, false);
    }
    if (action.actionDefinitionSemantics.typedDefinition.confirmationDisposition === 'REQUIRED') assert.ok(action.confirmation?.trim());
  }
  assert.deepEqual(result.effects.filter(({ id }) => !id.startsWith('media.public-taxonomy.')).map(({ id }) => id).sort(), [
    'media.effect.attach-source-version', 'media.effect.create-empty-project', 'media.effect.register-caption-version',
  ]);
});

test('PDP-3 typed action mapping rejects stale decision, effect, role, and operation identities', () => {
  const clone = () => structuredClone(actionRegistry.actions);
  const reject = (mutate, pattern) => {
    const actions = clone();
    mutate(actions);
    assert.throws(() => resolveExperienceDefinitionSemantics(actions, recoveryRegistry.contracts, taxonomy), pattern);
  };
  reject((actions) => { actions[0].actionDefinitionSemantics.typedDefinition.ownerDefinitionDecisionRef = 'PXD-999'; }, /typed action definition mismatch/u);
  reject((actions) => { actions[0].actionDefinitionSemantics.typedDefinition.effect = 'invented-effect'; }, /typed action definition mismatch/u);
  reject((actions) => { actions[0].actionDefinitionSemantics.typedDefinition.semanticRole = 'DOMAIN_OPERATION'; }, /typed action definition mismatch/u);
  reject((actions) => { const semantics = actions.find((action) => action.id === 'media.action.attach-source-asset').actionDefinitionSemantics; semantics.operationRef = 'media.operation-slice.inspect-artifact'; semantics.typedDefinition.operationRef = 'media.operation-slice.inspect-artifact'; }, /unlinked exact operation|historical decision scope drift/u);
  reject((actions) => {
    const action = actions.find((entry) => ['CONDITIONAL', 'UNKNOWN'].includes(entry.actionDefinitionSemantics.typedDefinition.reversibilityDisposition));
    action.actionDefinitionSemantics.publicEffect = { id: 'bad', name: 'bad', kind: 'state-change', description: 'bad', reversible: false };
  }, /conditional boolean coercion|unbounded historical public record/u);
});

test('PXD-285 reconciliation action mirrors its exact current P3 definition and P1 v2 command', () => {
  const source = actionRegistry.actions.find((action) => action.id === 'media.action.reconcile-job-outcome');
  assert.ok(source);
  const project = (action) => resolveExperienceDefinitionSemantics(
    [action], recoveryRegistry.contracts, taxonomy);
  const projected = project(source);
  assert.equal(projected.effects.length, 1);
  assert.equal(projected.finality.length, 1);

  for (const [label, mutate] of [
    ['guards', (action) => { action.actionDefinitionSemantics.typedDefinition.applicabilityGuards.push('invented-guard'); }],
    ['effect', (action) => { action.actionDefinitionSemantics.typedDefinition.effect = 'invented-effect'; }],
    ['finality', (action) => { action.actionDefinitionSemantics.typedDefinition.finality = 'invented-finality'; }],
    ['failure recovery', (action) => { action.actionDefinitionSemantics.typedDefinition.failureRecovery = 'invented-recovery'; }],
    ['P1 operation version', (action) => { action.actionDefinitionSemantics.typedDefinition.canonicalOperationBindings.operationVersion = 1; }],
  ]) {
    const altered = structuredClone(source);
    mutate(altered);
    assert.throws(() => project(altered), /typed action definition mismatch/u, label);
  }
});

test('PXD-280 maps failure independently from same-request recovery', () => {
  const source = actionRegistry.actions.find((action) => action.id === 'media.action.restore-observed-project-revision');
  assert.ok(source);
  assert.notEqual(source.failure, source.recovery);
  assert.equal(source.actionDefinitionSemantics.typedDefinition.failureRecovery, source.failure);
  assert.equal(source.actionDefinitionSemantics.sourceEnvelope.failure, source.failure);
  assert.doesNotThrow(() => resolveExperienceDefinitionSemantics([source], recoveryRegistry.contracts, taxonomy));

  const stale = structuredClone(source);
  stale.actionDefinitionSemantics.typedDefinition.failureRecovery = stale.recovery;
  assert.throws(() => resolveExperienceDefinitionSemantics([stale], recoveryRegistry.contracts, taxonomy),
    /typed action definition mismatch/u);
});

test('PDP-3 external-owner exceptions fail closed when the exact role, no-mutation, or non-admission boundary drifts', () => {
  const clone = () => structuredClone(taxonomy);
  const reject = (mutate) => {
    const altered = clone();
    mutate(altered.records.find((record) => record.actionRef === 'media.action.select-identity-confirmed-workspace'));
    assert.throws(() => resolveExperienceDefinitionSemantics(actionRegistry.actions, recoveryRegistry.contracts, altered),
      /invalid explicit unadmitted external-owner role/u);
  };
  reject((record) => { record.domainOperationDisposition = 'EXACT_OPERATION_REFERENCE'; });
  reject((record) => { record.operationRefs.push('media.operation.forged'); });
  reject((record) => { record.runtimeAdmission = 'ADMITTED'; });
  reject((record) => { record.sourceEnvelopeFacts.domainObjectRefs.push('media.domain.project'); });
  reject((record) => { record.publicFinalityCandidate = { confirmationDisposition: 'REQUIRED', undoabilityDisposition: 'NOT_REVERSIBLE' }; });
});
