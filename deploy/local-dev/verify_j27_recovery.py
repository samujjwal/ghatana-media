#!/usr/bin/env python3
"""Read back the existing real FFmpeg interruption and reconciliation for J-27.

The J-20 driver held the provider after its durable commit, restarted Media and
required OUTCOME_UNKNOWN before reconciling. Reuse that exact job and receipt;
this verifier never submits, retries or changes a job.
"""
import argparse
import json
from pathlib import Path
import re

import stack


def check_archive(state):
    receipt = stack._load_json(state / "transcode-j20-recovery-result.json")
    job_id = receipt["jobId"]
    if not re.fullmatch(r"[a-f0-9-]{36}", job_id):
        raise stack.StackError("invalid original recovery job")
    matches = []
    for path in state.glob("transcode-promotion-*.json"):
        promotion = stack._load_json(path)
        outcomes = promotion.get("old", {}).get("outcomes", {})
        held = outcomes.get("transcode-j20-held.json", {})
        if held.get("jobId") == job_id:
            matches.append((promotion, outcomes))
    if len(matches) != 1:
        raise stack.StackError("the original interrupted job has no unique archive")
    promotion, outcomes = matches[0]
    held = outcomes["transcode-j20-held.json"]
    final = outcomes["transcode-j20-result.json"]
    command = outcomes["transcode-j20-recovery-command.json"]
    target = stack._load_json(state / "target.json")
    if (promotion.get("targetBindingRef") != target["targetBindingRef"]
            or held.get("status") != "RUNNING" or final.get("status") != "COMPLETED"
            or held.get("jobType") != "TRANSCODE" or held.get("providerId") != "local-ffmpeg-transcode"
            or any(held.get(k) != final.get(k) for k in
                   ("jobId", "requestId", "requestFingerprint", "tenantId", "principalId", "artifactId", "providerId"))
            or held.get("tenantId") != "media-local" or receipt.get("outcome") != "SUCCEEDED"
            or receipt.get("originalSubmissionFingerprint") != held.get("requestFingerprint")
            or receipt.get("requestId") != command.get("requestId") or len(receipt.get("outputs", [])) != 1
            or not receipt.get("reconciliationReceiptRef")):
        raise stack.StackError("interrupted job and recovery receipt differ")
    return target, held, receipt


def verify(state, shared):
    stack._check_execution_target(state, shared)
    target, held, receipt = check_archive(state)
    job_id = held["jobId"]  # validated before use in SQL
    query = f"""SELECT json_build_object(
      'jobId',j.job_id,'requestId',j.request_id,'principal',j.principal_id,'artifact',j.artifact_id,
      'status',j.status,'provider',j.provider_id,'fingerprint',j.request_fingerprint,
      'attempts',(SELECT count(*) FROM media_processing_attempts a WHERE a.tenant_id=j.tenant_id AND a.job_id=j.job_id),
      'successes',(SELECT count(*) FROM media_processing_attempts a WHERE a.tenant_id=j.tenant_id AND a.job_id=j.job_id
                    AND a.state='SUCCEEDED' AND a.provider_id='local-ffmpeg-transcode'),
      'receipt',l.reconciliation_receipt_ref,'reconcileRequest',l.reconciliation_request_id,
      'originalFingerprint',l.original_submission_fingerprint,'ledgerOutcome',l.outcome,
      'terminal',l.terminal_readback_ref IS NOT NULL,'rights',l.current_rights_decision_ref IS NOT NULL,
      'package',l.package_registration_receipt_ref IS NOT NULL,'providerReceipt',l.provider_receipt_ref IS NOT NULL)
      FROM media_processing_jobs j JOIN media_job_reconciliation_ledger l
        ON l.tenant_id=j.tenant_id AND l.job_id=j.job_id AND l.principal_id=j.principal_id
       AND l.original_submit_request_id=j.request_id
      WHERE j.tenant_id='media-local' AND j.job_id='{job_id}'"""
    try:
        observed = json.loads(stack._psql(state, shared, target["mediaDatabase"], query))
    except (TypeError, ValueError) as error:
        raise stack.StackError("the original reconciliation is missing or ambiguous") from error
    pairs = (("jobId", "jobId"), ("requestId", "requestId"), ("principal", "principalId"),
             ("artifact", "artifactId"), ("provider", "providerId"), ("fingerprint", "requestFingerprint"))
    if (any(observed[a] != held[b] for a, b in pairs) or observed["status"] != "COMPLETED"
            or observed["attempts"] != 1 or observed["successes"] != 1 or observed["ledgerOutcome"] != "COMPLETED"
            or observed["receipt"] != receipt["reconciliationReceiptRef"]
            or observed["reconcileRequest"] != receipt["requestId"]
            or observed["originalFingerprint"] != receipt["originalSubmissionFingerprint"]
            or not all(observed[k] for k in ("terminal", "rights", "package", "providerReceipt"))):
        raise stack.StackError("durable recovery does not match the original job and single provider attempt")
    return job_id


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state", required=True, type=Path)
    parser.add_argument("--shared", type=Path, default=stack.MEDIA_ROOT.parent / "ghatana-shared")
    args = parser.parse_args()
    try:
        print("Verified original J-27 recovery job: " + verify(args.state.resolve(), args.shared.resolve()))
    except (stack.StackError, OSError, ValueError, KeyError) as error:
        parser.exit(1, "J-27 recovery verification failed: " + str(error) + "\n")
