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
J18 = ROOT / "j18-licensed-v1"
J19 = REPO / "test-fixtures/journeys/J-19/big-buck-bunny-360p-02401-02448"
J08 = REPO / "test-fixtures/journeys/J-08/big-buck-bunny-360p-02401-02448-restoration"
OUTPUT = REPO / "config/development/verified-source-license-catalog.json"
CATALOG_VERSION = "1.0"
CATALOG_ENTRY_EXPIRY = "2099-12-31T23:59:59Z"
J18_PURPOSES = ["media.project.source-asset.attach", "media.recording.render"]


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def verify_digest(path: Path, expected: str) -> None:
    actual = sha256(path)
    if actual != expected:
        raise ValueError(f"source digest mismatch for {path.relative_to(REPO)}: {actual}")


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
            evidence_sha=sha256(evidence), purposes=["master.mix", "media.deliver.transcode"],
        ))
    return result


def j18_entries() -> list[dict[str, object]]:
    prepared = J18 / "prepared"
    manifest = json.loads((prepared / "manifest.json").read_text(encoding="utf-8"))
    if manifest.get("packId") != "J18-LICENSED-BBB-KENNEY-v1":
        raise ValueError("unexpected J-18 licensed pack")
    if not str(manifest.get("acceptance", "")).startswith("PREPARED_ONLY;"):
        raise ValueError("J-18 candidates must remain PREPARED_ONLY")
    if manifest.get("sourceRightsStatus") != (
            "PUBLISHER_LICENSE_BASIS_VERIFIED; EXACT_MEDIA_REGISTRATION_NOT_PERFORMED"):
        raise ValueError("J-18 pack must not claim exact media registration")
    if manifest.get("ownerAuthoredOverlay", {}).get("status") != "NOT_PROVIDED":
        raise ValueError("J-18 pack must not substitute the owner-authored ov-1 source")
    proposal = manifest.get("catalogPurposeProposal", {})
    if proposal.get("existingJ07Scopes") != ["audio.restore"]:
        raise ValueError("J-18 catalog proposal must preserve the narrow J-07 restoration scope")
    if proposal.get("existingJ17Scopes") != ["master.mix", "media.deliver.transcode"]:
        raise ValueError("J-18 catalog proposal must preserve the current exact J-17 stem scopes")
    if proposal.get("newJ18EntriesOnly") != J18_PURPOSES:
        raise ValueError("J-18 catalog proposal must use only the canonical J-18 attach/render purposes")

    source_manifests = manifest["sourceManifests"]
    pinned_sources = {}
    pinned_source_paths = {}
    for name, source in source_manifests.items():
        source_path = REPO / source["path"]
        verify_digest(source_path, source["sha256"])
        if name != "generator":
            pinned_sources[name] = json.loads(source_path.read_text(encoding="utf-8"))
            pinned_source_paths[name] = source_path

    def verify_bbb_frames(name: str) -> list[str]:
        source = pinned_sources[name]["source"]
        source_directory = pinned_source_paths[name].parent
        frame_shas = []
        for frame in source["frames"]:
            verify_digest(source_directory / frame["file"], frame["sha256"])
            frame_shas.append(frame["sha256"])
        return frame_shas

    expected_files = {
        "video-a.mp4", "video-b.mp4", "music-jingle.wav", "digital-tone.wav", "captions.vtt",
    }
    files = manifest["files"]
    if {item["path"] for item in files} != expected_files or len(files) != len(expected_files):
        raise ValueError("J-18 source pack must contain only the five approved licensed candidates")

    result = []
    for item in files:
        prepared_path = prepared / item["path"]
        verify_digest(prepared_path, item["sha256"])
        if item.get("registration") != "NOT_PERFORMED":
            raise ValueError(f"J-18 candidate claims an unperformed registration: {item['path']}")
        if item.get("allowedProcessingPurposes") != J18_PURPOSES:
            raise ValueError(f"J-18 candidate has unexpected processing purposes: {item['path']}")

        license_info = item["license"]
        if license_info.get("allowedProcessingPurposes", J18_PURPOSES) != J18_PURPOSES:
            raise ValueError(f"J-18 license metadata has unexpected purposes: {item['path']}")
        license_id = license_info["licenseId"]
        license_version = license_info["licenseVersion"]
        required_attribution = license_info.get("attribution", license_info.get("requiredAttribution", ""))
        if license_id == "CC0-1.0":
            source_path = REPO / license_info["sourcePath"]
            evidence_path = REPO / license_info["licenseEvidencePath"]
            source_sha = license_info["sourceSha256"]
            evidence_sha = license_info["licenseEvidenceSha256"]
            verify_digest(source_path, source_sha)
            verify_digest(evidence_path, evidence_sha)
            source_owner = license_info["sourceOwner"]
            publisher = license_info["publisher"]
            source_url = license_info["sourceUrl"]
            source_file_shas = [source_sha]
            evidence_ref = f"repo:{license_info['licenseEvidencePath']}"
            source_asset_sha = source_sha
            archive_sha = ""
            if source_owner != "Kenney Vleugels" or publisher != "Kenney":
                raise ValueError(f"unexpected Kenney source identity: {item['path']}")
            if item["path"] == "music-jingle.wav":
                upstream = pinned_sources["kenneyJingles"]["upstream"]
                license_manifest = pinned_sources["kenneyJingles"]["license"]
                if (upstream["upstreamFileSha256"] != source_sha
                        or upstream["url"] != source_url
                        or license_manifest["id"] != license_id
                        or license_manifest["version"] != license_version
                        or license_manifest["licenseTextSha256"] != evidence_sha):
                    raise ValueError("J-18 music-jingle metadata differs from the pinned Kenney source manifest")
            else:
                digital = pinned_sources["kenneyDigital"]
                matching_stems = [stem for stem in digital["stems"]
                                  if stem["source"]["asset"] == license_info["assetName"]]
                matching_licenses = [item for item in digital["licenses"]
                                     if item["pack"] == "digital-audio"]
                if (len(matching_stems) != 1 or len(matching_licenses) != 1
                        or matching_stems[0]["source"]["fileSha256"] != source_sha
                        or matching_stems[0]["source"]["sourceUrl"] != source_url
                        or matching_licenses[0]["id"] != license_id
                        or matching_licenses[0]["version"] != license_version
                        or matching_licenses[0]["licenseTextSha256"] != evidence_sha):
                    raise ValueError("J-18 digital-tone metadata differs from the pinned Kenney source manifest")
        elif license_id == "CC-BY-3.0":
            if item["path"] == "captions.vtt":
                source_files = license_info["upstreamFrameSha256s"]
                source_file_shas = sorted(set(source_files))
                source_asset_sha = license_info["upstreamAssetSha256"]
                source_urls = license_info["sourceUrls"]
                if not source_urls or len(set(source_urls)) != 1:
                    raise ValueError("J-18 captions must identify one exact BBB source sequence")
                source_url = source_urls[0]
                source_owner = license_info["sourceOwner"]
                publisher = license_info["publisher"]
                attribution_file = prepared / "ATTRIBUTION.txt"
                evidence_sha = manifest["attributionFileSha256"]
                verify_digest(attribution_file, evidence_sha)
                evidence_ref = ("https://peach.blender.org/about/;repo:"
                                "examples/media-reference-pack/j18-licensed-v1/prepared/ATTRIBUTION.txt")
                archive_sha = ""
                source_checksum_shas = license_info["sourceChecksumManifestSha256s"]
                first_source = pinned_sources["bbb02401"]["source"]
                second_source = pinned_sources["bbb04801"]["source"]
                exact_frame_shas = [*verify_bbb_frames("bbb02401"), *verify_bbb_frames("bbb04801")]
                checksum_paths = [
                    REPO / "test-fixtures/journeys/J-19/big-buck-bunny-360p-02401-02448/SOURCE_SHA256SUMS",
                    REPO / "test-fixtures/journeys/J-19/calibration-big-buck-bunny-360p-04801-04848/SOURCE_SHA256SUMS",
                ]
                exact_checksum_shas = [
                    sha256(path) for path in checksum_paths
                ]
                if source_file_shas != sorted(set(exact_frame_shas)) or source_checksum_shas != exact_checksum_shas:
                    raise ValueError("J-18 caption provenance differs from the pinned BBB source frames")
                expected_aggregate = hashlib.sha256(
                    (str(source_checksum_shas[0]) + str(source_checksum_shas[1])).encode("ascii")
                ).hexdigest()
                if source_asset_sha != expected_aggregate:
                    raise ValueError("J-18 caption upstream aggregate digest is inconsistent")
            else:
                source_key = "bbb02401" if item["path"] == "video-a.mp4" else "bbb04801"
                bbb_source = pinned_sources[source_key]["source"]
                if (license_info["selectedFrameNumbersInclusive"] != bbb_source["selectedFrameNumbersInclusive"]
                        or license_info["frameSha256s"] != verify_bbb_frames(source_key)
                        or license_info["sourceSequenceUrl"] != bbb_source["sourceSequenceUrl"]
                        or license_info["sourceChecksumManifestSha256"]
                        != sha256(REPO / license_info["sourceChecksumManifest"])):
                    raise ValueError(f"J-18 video provenance differs from pinned BBB source frames: {item['path']}")
                source_url = license_info["sourceSequenceUrl"]
                source_owner = license_info["sourceOwner"]
                publisher = license_info["publisher"]
                source_asset_sha = license_info["sourceChecksumManifestSha256"]
                source_file_shas = sorted(set(license_info["frameSha256s"]))
                checksum_manifest = REPO / license_info["sourceChecksumManifest"]
                verify_digest(checksum_manifest, source_asset_sha)
                evidence_path = REPO / license_info["evidence"]
                evidence_sha = license_info["evidenceSha256"]
                verify_digest(evidence_path, evidence_sha)
                evidence_ref = (license_info["creatorLicenseStatementUrl"]
                                + ";repo:" + license_info["evidence"])
                archive_sha = ""
            if source_owner != "Blender Foundation" or publisher != "Xiph.org":
                raise ValueError(f"unexpected Big Buck Bunny source identity: {item['path']}")
            if not required_attribution or "Blender Foundation" not in required_attribution:
                raise ValueError(f"J-18 CC BY input lacks required attribution: {item['path']}")
        else:
            raise ValueError(f"unsupported J-18 license: {license_id}")

        result.append(entry(
            entry_id=item["proposedCatalogEntryId"], source_owner=source_owner, publisher=publisher,
            license_id=license_id, license_version=license_version, catalog_version="1.0",
            source_url=source_url, source_asset_sha=source_asset_sha, source_file_shas=source_file_shas,
            archive_sha=archive_sha, prepared_sha=item["sha256"], evidence_ref=evidence_ref,
            evidence_sha=evidence_sha, purposes=J18_PURPOSES, required_attribution=required_attribution,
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
    entries = [*j07_entries(), *j17_entries(), *j18_entries(), *j19_entries(), *j08_entries(), *j10_entries()]
    OUTPUT.parent.mkdir(parents=True, exist_ok=True)
    OUTPUT.write_text(json.dumps({"schemaVersion": 1, "entries": entries}, indent=2, sort_keys=True) + "\n",
                      encoding="utf-8")


if __name__ == "__main__":
    main()
