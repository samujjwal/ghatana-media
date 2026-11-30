from __future__ import annotations

import json
import os

import pytest

from document_intelligence.errors import WorkerError
from document_intelligence.operations import FileOutcomeStore, OperationOutcome, OperationRegistry, OperationState

GENERATION_A = "a" * 32
GENERATION_B = "b" * 32


def _abruptly_stop_during_file_write(directory, action):
    """Simulate a worker killed after a partial write but before publication."""
    pid = os.fork()
    if pid == 0:  # pragma: no cover - assertions run in the parent
        real_fdopen = os.fdopen

        class PartialWriter:
            def __init__(self, handle):
                self.handle = handle

            def __enter__(self):
                return self

            def __exit__(self, *_exc):
                self.handle.close()

            def write(self, payload):
                self.handle.write(payload[:max(1, len(payload) // 2)])
                self.handle.flush()
                os._exit(73)

            def flush(self):
                self.handle.flush()

            def fileno(self):
                return self.handle.fileno()

        import document_intelligence.operations as operations

        operations.os.fdopen = lambda fd, mode: PartialWriter(real_fdopen(fd, mode))
        try:
            action(FileOutcomeStore(directory))
        except BaseException:
            os._exit(94)
        os._exit(0)
    _, status = os.waitpid(pid, 0)
    assert os.WIFEXITED(status)
    assert os.WEXITSTATUS(status) == 73


@pytest.mark.asyncio
async def test_cancelled_operation_id_cannot_be_reused_until_finish():
    registry = OperationRegistry()
    operation = await registry.begin("same-id", "provider", 1000, GENERATION_A)
    assert await registry.cancel("same-id", GENERATION_A)
    assert operation.state is OperationState.CANCEL_REQUESTED
    with pytest.raises(WorkerError) as rejected:
        await registry.begin("same-id", "provider", 1000, GENERATION_B)
    assert rejected.value.code == "INVALID_REQUEST"

    await registry.finish(operation)
    replacement = await registry.begin("same-id", "provider", 1000, GENERATION_B)
    assert replacement is not operation
    assert replacement.state is OperationState.ACTIVE


@pytest.mark.asyncio
async def test_stale_finish_cannot_terminate_reused_operation_generation():
    registry = OperationRegistry()
    old = await registry.begin("same-id", "provider", 1000, GENERATION_A)
    await registry.finish(old)
    current = await registry.begin("same-id", "provider", 1000, GENERATION_B)

    await registry.finish(old)

    assert registry.get("same-id") is current
    assert current.state is OperationState.ACTIVE
    await registry.finish(current)


@pytest.mark.asyncio
async def test_cancellation_that_overtakes_submission_is_applied_to_matching_generation():
    registry = OperationRegistry()

    assert await registry.cancel("same-id", GENERATION_B)
    operation = await registry.begin("same-id", "provider", 1000, GENERATION_B)

    assert operation.state is OperationState.CANCEL_REQUESTED
    assert operation.token.cancelled


@pytest.mark.asyncio
async def test_expired_pre_submission_cancellation_is_pruned_before_begin():
    registry = OperationRegistry(retention_seconds=0)

    assert await registry.cancel("same-id", GENERATION_A)
    operation = await registry.begin("same-id", "provider", 1000, GENERATION_A)

    assert operation.state is OperationState.ACTIVE
    assert not operation.token.cancelled


@pytest.mark.asyncio
async def test_stale_cancel_cannot_cancel_new_generation_after_operation_id_reuse():
    registry = OperationRegistry()
    previous = await registry.begin("same-id", "provider", 1000, GENERATION_A)
    await registry.finish(previous)
    current = await registry.begin("same-id", "provider", 1000, GENERATION_B)

    assert not await registry.cancel("same-id", GENERATION_A)

    assert registry.get("same-id") is current
    assert current.state is OperationState.ACTIVE
    assert not current.token.cancelled

    assert await registry.cancel("same-id", GENERATION_B)
    assert current.state is OperationState.CANCEL_REQUESTED
    assert current.token.cancelled


@pytest.mark.asyncio
async def test_completed_generation_cannot_be_reused_during_retention_window():
    registry = OperationRegistry(retention_seconds=60)
    previous = await registry.begin("same-id", "provider", 1000, GENERATION_A)
    await registry.finish(previous)
    replacement = await registry.begin("same-id", "provider", 1000, GENERATION_B)
    await registry.finish(replacement)

    assert not await registry.cancel("same-id", GENERATION_A)
    assert not await registry.cancel("same-id", GENERATION_B)
    with pytest.raises(WorkerError) as rejected:
        await registry.begin("same-id", "provider", 1000, GENERATION_A)
    assert rejected.value.code == "INVALID_REQUEST"


@pytest.mark.skipif(not hasattr(os, "fork"), reason="abrupt process-exit fixture requires POSIX fork")
def test_abrupt_partial_claim_write_never_exposes_claim_destination(tmp_path):
    directory = tmp_path / "claims"
    store = FileOutcomeStore(directory)
    claim_path = store._claim_path("claim-op", GENERATION_A)

    _abruptly_stop_during_file_write(
        directory,
        lambda child_store: child_store.claim("claim-op", GENERATION_A, "worker-a"),
    )

    # The process died with a partial staged file, but the final claim path
    # remained absent. A restarted worker can claim and publish complete JSON.
    assert not claim_path.exists()
    token = FileOutcomeStore(directory).claim("claim-op", GENERATION_A, "worker-b")
    assert token is not None
    assert FileOutcomeStore(directory).claim_is_current("claim-op", GENERATION_A, "worker-b", token)
    claim_value = json.loads(claim_path.read_text())
    assert claim_value["operationId"] == "claim-op"
    assert claim_value["operationGeneration"] == GENERATION_A
    assert claim_value["ownerId"] == "worker-b"
    assert claim_value["fencingToken"] == token
    assert isinstance(claim_value["expiresAt"], float)


@pytest.mark.skipif(not hasattr(os, "fork"), reason="abrupt process-exit fixture requires POSIX fork")
def test_abrupt_partial_outcome_write_never_exposes_outcome_destination(tmp_path):
    directory = tmp_path / "outcomes"
    store = FileOutcomeStore(directory)
    outcome = OperationOutcome(
        "outcome-op", GENERATION_B, "SUCCEEDED", {"result": {"text": "complete"}}, 200,
    )
    outcome_path = store._path(outcome.operation_id, outcome.operation_generation)

    _abruptly_stop_during_file_write(
        directory,
        lambda child_store: child_store.put_if_absent(outcome),
    )

    # A restarted worker sees no committed outcome and can safely publish it.
    assert not outcome_path.exists()
    restarted = FileOutcomeStore(directory)
    assert restarted.get(outcome.operation_id, outcome.operation_generation) is None
    assert restarted.put_if_absent(outcome)
    replay = restarted.get(outcome.operation_id, outcome.operation_generation)
    assert replay == outcome
