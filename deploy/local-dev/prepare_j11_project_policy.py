#!/usr/bin/env python3
"""Install the exact local policy for the authenticated J-11 project source."""
import argparse
import json
import os
from pathlib import Path

import prepare_j23_clip as project_policy
import stack
import transcode_policy as snapshots

CATALOG_ID = "media-verified-generated-j11-project-tracked-v1"
SHA = "54085bf0aa1ca7bc2c713b855e46191b781c87edecc00616dd5a67e6b7a6f532"


def make_snapshot(original, source, owner, project, catalog):
    if project.get("principal") != owner["principalId"] or project.get("workspace") != owner["workspaceId"]:
        raise stack.StackError("J-11 project belongs to another owner or workspace")
    return project_policy.make_snapshot(
        original, source, owner, project, catalog, catalog_id=CATALOG_ID, source_sha=SHA,
        license_id="CC0-1.0", rule_prefix="media-dev-j11-", label="J-11",
        version_prefix="media-local-j11-",
    )


def provision(state, shared, username, artifact, version):
    stack._check_execution_target(state, shared, pin=True)
    env = stack._env_values(state)
    snapshot = stack._owner_policy_snapshot_configuration(env)
    if snapshot is None:
        raise stack.StackError("an existing deployment policy snapshot is required")
    owner = stack._owner_workspace_request(state, username)
    source = snapshots.load_source(state, shared, artifact, version)
    # The existing authenticated client reads the actual project head and timeline.
    client_env = {**os.environ, "MEDIA_J11_OWNER_USERNAME": username,
                  "MEDIA_J11_SOURCE_ID": artifact, "MEDIA_J11_SOURCE_VERSION": version}
    stack._installed_owner_environment(state, client_env, "J11", prepare=True)
    result = stack._run(["node", "apps/media-experience-explorer/test/prepare-j11-project.mjs"],
                        cwd=stack.MEDIA_ROOT, env=client_env, timeout=120)
    project = json.loads(result.stdout)
    catalog = stack._load_json(stack.MEDIA_ROOT / "config/development/verified-source-license-catalog.json")
    policy = make_snapshot(stack._load_json(Path(snapshot[0])), source, owner, project, catalog)
    snapshots.install_snapshot(state, env, policy)
    print("Exact J-11 project source policy installed. Restart Media to activate it.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state-dir", required=True, type=Path)
    parser.add_argument("--shared-root", type=Path, default=stack.MEDIA_ROOT.parent / "ghatana-shared")
    parser.add_argument("--owner-username", required=True)
    parser.add_argument("artifact")
    parser.add_argument("version")
    args = parser.parse_args()
    try:
        provision(args.state_dir.resolve(), args.shared_root.resolve(), args.owner_username, args.artifact, args.version)
    except (stack.StackError, OSError, ValueError, KeyError) as error:
        parser.exit(1, "J-11 project policy provisioning failed: " + str(error) + "\n")


if __name__ == "__main__":
    main()
