#!/usr/bin/env python3
"""Generate the DEV source-license catalog from the exact prepared-media manifests."""

from __future__ import annotations

import hashlib
import json
from pathlib import Path


ROOT = Path(__file__).resolve().parent
REPO = ROOT.parent.parent
J07 = ROOT / "j07-licensed-kenney-v1"
J17 = ROOT / "j17-licensed-kenney-v1"
J19 = REPO / "test-fixtures/journeys/J-19/big-buck-bunny-360p-02401-02448"
J08 = REPO / "test-fixtures/journeys/J-08/big-buck-bunny-360p-02401-02448-restoration"
OUTPUT = REPO / "config/development/verified-source-license-catalog.json"
CATALOG_VERSION = "1.0"
CATALOG_ENTRY_EXPIRY = "2099-12-31T23:59:59Z"


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def entry(
    *, entry_id: str, source_owner: str, publisher: str, license_id: str, license_version: str,
    catalog_version: str = CATALOG_VERSION,
    source_url: str, source_asset_sha: str, source_file_shas: list[str], archive_sha: str,
    prepared_sha: str, evidence_ref: str, evidence_sha: str, purposes: list[str],
    required_attribution: str = "",
) -> dict[str, object]:
    record: dict[str, object] = {
        "id": entry_id,
        "catalogVersion": catalog_version,
        "sourceOwner": source_owner,
        "publisher": publisher,
        "licenseId": license_id,
        "licenseVersion": license_version,
        "sourceUrl": source_url,
        "upstreamAssetSha256": source_asset_sha,
        "upstreamFileSha256s": sorted(set(source_file_shas)),
        "preparedArtifactSha256": prepared_sha,
        "verificationEvidenceRef": evidence_ref,
        "verificationEvidenceSha256": evidence_sha,
        "requiredAttribution": required_attribution,
        "scope": "PROCESSING",
        "allowedProcessingPurposes": purposes,
        "expiresAt": CATALOG_ENTRY_EXPIRY,
    }
    if archive_sha:
        record["upstreamArchiveSha256"] = archive_sha
    return record


def j07_entries() -> list[dict[str, object]]:
    manifest = json.loads((J07 / "manifest.json").read_text(encoding="utf-8"))
    upstream = manifest["upstream"]
    license_info = manifest["license"]
    evidence = J07 / license_info["licenseTextPath"]
    source_sha = upstream["upstreamFileSha256"]
    result = []
    for item in manifest["files"]:
        result.append(entry(
            entry_id=f"kenney-music-jingles-j07-{Path(item['path']).stem}",
            source_owner="Kenney Vleugels", publisher="Kenney", license_id=license_info["id"],
            license_version=license_info["version"], source_url=upstream["url"],
            source_asset_sha=source_sha, source_file_shas=[source_sha],
            archive_sha=upstream.get("archiveSha256", ""), prepared_sha=item["sha256"],
            evidence_ref=f"repo:examples/media-reference-pack/{J07.name}/{license_info['licenseTextPath']}",
            evidence_sha=sha256(evidence), purposes=["audio.restore"],
        ))
    return result


def j17_entries() -> list[dict[str, object]]:
    manifest = json.loads((J17 / "manifest.json").read_text(encoding="utf-8"))
    licenses = {item["pack"]: item for item in manifest["licenses"]}
    result = []
    for stem in manifest["stems"]:
        source = stem["source"]
        license_info = licenses[source["pack"]]
        evidence = J17 / license_info["licenseTextPath"]
        result.append(entry(
            entry_id=f"kenney-{source['pack']}-j17-{stem['role']}",
            source_owner="Kenney Vleugels", publisher="Kenney", license_id=license_info["id"],
            license_version=license_info["version"], source_url=source["sourceUrl"],
            source_asset_sha=source["fileSha256"],
            source_file_shas=[source["fileSha256"]],
            archive_sha=license_info.get("archiveSha256", ""), prepared_sha=stem["sha256"],
            evidence_ref=f"repo:examples/media-reference-pack/{J17.name}/{license_info['licenseTextPath']}",
            evidence_sha=sha256(evidence), purposes=["master.mix"],
        ))
    return result


def j19_entries() -> list[dict[str, object]]:
    manifest = json.loads((J19 / "provenance.json").read_text(encoding="utf-8"))
    source = manifest["source"]
    license_info = source["license"]
    evidence = J19 / "ATTRIBUTION.txt"
    source_checksums = J19 / "SOURCE_SHA256SUMS"
    # Preserve the checksum manifest digest as the sequence-level asset digest; file hashes list only BBB PNG frames.
    source_manifest_sha256 = sha256(source_checksums)
    source_files = [frame["sha256"] for frame in source["frames"]]
    required_attribution = (
        f"{source['title']} excerpt; {license_info['attribution']}. "
        f"Source frames: {source['sourceSequenceUrl']}. Licensed under CC BY 3.0: {license_info['url']}. "
        "Changes made: selected frames 02401-02448 assembled without audio into a 2-second reference; "
        "the reference was encoded losslessly as FFV1 in Matroska; "
        "the degraded source was encoded as H.264/AVC at CRF 32."
    )
    result = []
    for input_name, item in manifest["preparedInputs"].items():
        role = "reference" if input_name == "losslessReference" else "degraded-source"
        result.append(entry(
            entry_id=f"blender-big-buck-bunny-j19-{role}", source_owner="Blender Foundation",
            publisher="Xiph.org", license_id="CC-BY-3.0", license_version="3.0 Unported",
            catalog_version="1.2",
            source_url=source["sourceSequenceUrl"], source_asset_sha=source_manifest_sha256,
            source_file_shas=source_files, archive_sha="", prepared_sha=item["sha256"],
            evidence_ref=(license_info["creatorLicenseStatementUrl"]
                          + ";repo:test-fixtures/journeys/J-19/big-buck-bunny-360p-02401-02448/ATTRIBUTION.txt"),
            evidence_sha=sha256(evidence), purposes=["video.optimize", "video.enhance", "video.compare"],
            required_attribution=required_attribution,
        ))
    return result


def j08_entries() -> list[dict[str, object]]:
    manifest = json.loads((J08 / "provenance.json").read_text(encoding="utf-8"))
    source = manifest["source"]
    license_info = source["license"]
    evidence = J08 / "ATTRIBUTION.txt"
    prepared = manifest["preparedInputs"]["degradedSource"]
    return [entry(
        entry_id="blender-big-buck-bunny-j08-restoration-source",
        source_owner="Blender Foundation", publisher="Xiph.org",
        license_id="CC-BY-3.0", license_version="3.0 Unported", catalog_version="1.0",
        source_url=source["sourceSequenceUrl"],
        source_asset_sha=source["upstreamManifest"]["sha256"],
        source_file_shas=source["upstreamFrameSha256s"], archive_sha="",
        prepared_sha=prepared["sha256"],
        evidence_ref=(license_info["creatorLicenseStatementUrl"]
                      + ";repo:test-fixtures/journeys/J-08/big-buck-bunny-360p-02401-02448-restoration/ATTRIBUTION.txt"),
        evidence_sha=sha256(evidence),
        purposes=["video.enhance", "video.compare"],
        required_attribution=evidence.read_text(encoding="utf-8").strip(),
    )]


def j10_entries() -> list[dict[str, object]]:
    manifest = json.loads((J19 / "provenance.json").read_text(encoding="utf-8"))
    source = manifest["source"]
    license_info = source["license"]
    frame = next(item for item in source["frames"] if item["sourceFrameNumber"] == 2401)
    evidence = J19 / "ATTRIBUTION.txt"
    source_checksums = J19 / "SOURCE_SHA256SUMS"
    required_attribution = (
        f"{source['title']} frame 02401; {license_info['attribution']}. "
        f"Source frame from Xiph.org: {source['sourceSequenceUrl']}. "
        f"Licensed under CC BY 3.0: {license_info['url']}. "
        "Changes made: source PNG was resized and composited into deterministic authored-template scenes; "
        "the template/version and seed are recorded in the scene-run provenance."
    )
    return [entry(
        entry_id="blender-big-buck-bunny-j10-reference-frame-02401",
        source_owner="Blender Foundation", publisher="Xiph.org", license_id="CC-BY-3.0",
        license_version="3.0 Unported", catalog_version="1.3",
        source_url=source["sourceSequenceUrl"], source_asset_sha=sha256(source_checksums),
        source_file_shas=[frame["sha256"]], archive_sha="", prepared_sha=frame["sha256"],
        evidence_ref=(license_info["creatorLicenseStatementUrl"]
                      + ";repo:test-fixtures/journeys/J-19/big-buck-bunny-360p-02401-02448/ATTRIBUTION.txt"),
        evidence_sha=sha256(evidence), purposes=["reference-scene.set", "reference-scene.run"],
        required_attribution=required_attribution,
    )]


def main() -> None:
    entries = [*j07_entries(), *j17_entries(), *j19_entries(), *j08_entries(), *j10_entries()]
    OUTPUT.parent.mkdir(parents=True, exist_ok=True)
    OUTPUT.write_text(json.dumps({"schemaVersion": 1, "entries": entries}, indent=2, sort_keys=True) + "\n",
                      encoding="utf-8")


if __name__ == "__main__":
    main()
