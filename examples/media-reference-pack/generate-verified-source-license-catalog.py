#!/usr/bin/env python3
"""Generate the DEV source-license catalog from the exact prepared-media manifests."""

from __future__ import annotations

import hashlib
import json
from pathlib import Path
import sys


ROOT = Path(__file__).resolve().parent
REPO = ROOT.parent.parent
J06 = REPO / "test-fixtures/journeys/J-06/tears-of-steel-cross-modal-v1"
J06_GENERATED = ROOT / "j06-generated-grounded-v1"
J11_GENERATED = ROOT / "j11-generated-tracked-v1"
J11_PROJECT = ROOT / "j11-generated-project-tracked-v1"
J28_GENERATED = ROOT / "j28-generated-sphere-v1"
J07 = ROOT / "j07-licensed-kenney-v1"
J17 = ROOT / "j17-licensed-kenney-v1"
J18 = ROOT / "j18-licensed-v1"
J18_GENERATED = ROOT / "j18-generated-creative-v1"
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
    preparation_manifest: Path, required_attribution: str = "", requires_human_consent: bool | None = None,
) -> dict[str, object]:
    record: dict[str, object] = {
        "allowedProcessingPurposes": purposes,
        "catalogVersion": catalog_version,
        "expiresAt": CATALOG_ENTRY_EXPIRY,
        "id": entry_id,
        **({"requiresHumanConsent": requires_human_consent} if requires_human_consent is not None else {}),
        "licenseId": license_id,
        "licenseVersion": license_version,
        "preparedArtifactSha256": prepared_sha,
        "publisher": publisher,
        "requiredAttribution": required_attribution,
        "scope": "PROCESSING",
        "sourceOwner": source_owner,
        "sourceUrl": source_url,
        **({"upstreamArchiveSha256": archive_sha} if archive_sha else {}),
        "upstreamAssetSha256": source_asset_sha,
        "upstreamFileSha256s": source_file_shas,
        "verificationEvidenceRef": evidence_ref,
        "verificationEvidenceSha256": evidence_sha,
        "preparationManifestRef": "repo:" + preparation_manifest.relative_to(REPO).as_posix(),
        "preparationManifestSha256": sha256(preparation_manifest),
    }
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
            preparation_manifest=J07 / "manifest.json",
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
            preparation_manifest=J17 / "manifest.json",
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
            preparation_manifest=prepared / "manifest.json",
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
    # The no-human-consent classification applies only to these reviewed silent clips.
    reviewed = {
        "losslessReference": ("reference", "36105a975fb0fc2f0bd932e0ab2e33a6a39ccab6febfd6b5782676e7b15f61e3"),
        "degradedSource": ("degraded-source", "f8130cdbccae06da5267122719ad1a919fbbcb461f1334bd396c4599f4bf7e43"),
    }
    if manifest["preparedInputs"].keys() != reviewed.keys():
        raise ValueError("unexpected J-19 source roles")
    for input_name, (role, digest) in reviewed.items():
        item = manifest["preparedInputs"][input_name]
        if item["sha256"] != digest:
            raise ValueError("unreviewed J-19 grounding source")
        verify_digest(J19 / item["file"], digest)
        result.append(entry(
            preparation_manifest=J19 / "provenance.json",
            entry_id=f"blender-big-buck-bunny-j19-{role}", source_owner="Blender Foundation",
            publisher="Xiph.org", license_id="CC-BY-3.0", license_version="3.0 Unported",
            catalog_version="1.3", requires_human_consent=False,
            source_url=source["sourceSequenceUrl"], source_asset_sha=source_manifest_sha256,
            source_file_shas=sorted(set(source_files)), archive_sha="", prepared_sha=item["sha256"],
            evidence_ref=(license_info["creatorLicenseStatementUrl"]
                          + ";repo:test-fixtures/journeys/J-19/big-buck-bunny-360p-02401-02448/ATTRIBUTION.txt"),
            evidence_sha=sha256(evidence), purposes=["video.optimize", "video.enhance", "video.compare", "grounded-answer"],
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
        preparation_manifest=J08 / "provenance.json",
        entry_id="blender-big-buck-bunny-j08-restoration-source",
        source_owner="Blender Foundation", publisher="Xiph.org",
        license_id="CC-BY-3.0", license_version="3.0 Unported", catalog_version="1.0",
        source_url=source["sourceSequenceUrl"],
        source_asset_sha=source["upstreamManifest"]["sha256"],
        source_file_shas=sorted(set(source["upstreamFrameSha256s"])), archive_sha="",
        prepared_sha=prepared["sha256"],
        evidence_ref=(license_info["creatorLicenseStatementUrl"]
                      + ";repo:test-fixtures/journeys/J-08/big-buck-bunny-360p-02401-02448-restoration/ATTRIBUTION.txt"),
        evidence_sha=sha256(evidence),
        purposes=["video.enhance", "video.compare"],
        required_attribution=evidence.read_text(encoding="utf-8").strip(),
    )]


def frame_entries() -> list[dict[str, object]]:
    manifest = json.loads((J19 / "provenance.json").read_text(encoding="utf-8"))
    source = manifest["source"]
    license_info = source["license"]
    evidence = J19 / "ATTRIBUTION.txt"
    frames = {item["sourceFrameNumber"]: item for item in source["frames"]}

    def frame_entry(number: int, identifier: str, version: str, purposes: list[str], changes: str):
        frame = frames[number]
        verify_digest(J19 / frame["file"], frame["sha256"])
        attribution = (
            f"{source['title']} frame {number:05d}; {license_info['attribution']}. "
            f"Source frame from Xiph.org: {source['sourceSequenceUrl']}. "
            f"Licensed under CC BY 3.0: {license_info['url']}. Changes made: {changes}"
        )
        return entry(
            preparation_manifest=J19 / "provenance.json", entry_id=identifier,
            source_owner="Blender Foundation", publisher="Xiph.org", license_id="CC-BY-3.0",
            license_version="3.0 Unported", catalog_version=version,
            source_url=source["sourceSequenceUrl"], source_asset_sha=sha256(J19 / "SOURCE_SHA256SUMS"),
            source_file_shas=[frame["sha256"]], archive_sha="", prepared_sha=frame["sha256"],
            evidence_ref=(license_info["creatorLicenseStatementUrl"]
                          + ";repo:test-fixtures/journeys/J-19/big-buck-bunny-360p-02401-02448/ATTRIBUTION.txt"),
            evidence_sha=sha256(evidence), purposes=purposes, required_attribution=attribution,
        )

    return [
        frame_entry(2401, "blender-big-buck-bunny-j10-reference-frame-02401", "1.4",
                    ["media.project.source-asset.attach", "reference-scene.set", "reference-scene.run"],
                    "source PNG was resized and composited into deterministic authored-template scenes; "
                    "the template/version and seed are recorded in the scene-run provenance."),
        frame_entry(2402, "blender-big-buck-bunny-storyboard-frame-02402", "1.0",
                    ["media.project.source-asset.attach", "media.project.render"],
                    "the source PNG is used unchanged as the storyboard input; the renderer resizes and "
                    "composites it according to the persisted scene plan, with the exact plan version, "
                    "source version, operation, and transformation recorded in output provenance."),
    ]


def j06_entries() -> list[dict[str, object]]:
    path = J06 / "provenance.json"
    manifest = json.loads(path.read_text(encoding="utf-8"))
    work = manifest["work"]
    use = manifest["permittedUse"]
    if use["scope"] != "PROCESSING" or use["purposes"] != ["grounded-answer"]:
        raise ValueError("J-06 must preserve the local grounding-only scope")
    video, subtitles = work["sourceFiles"]
    if video["role"] != "video" or subtitles["role"] != "official-English-subtitles":
        raise ValueError("unexpected J-06 source roles")
    prepared = manifest["preparedArtifact"]
    verify_digest(J06 / prepared["path"], prepared["sha256"])
    verify_digest(J06 / "sources" / subtitles["fileName"], subtitles["sha256"])
    evidence = J06 / use["rightsEvidenceFile"]
    attribution = (
        f"{work['title']} © {work['year']} {work['sourceOwner']}. Licensed under CC BY 3.0 Unported. "
        f"Source: {video['url']} and official English subtitles {subtitles['url']}. "
        "Changes: concatenated the 00:00:21–00:00:45 dialogue excerpt with the complete 00:09:58–00:11:51 "
        "closing credit sequence; burned in the matching official subtitle cues; resized 1280×534 to 960×400; "
        "encoded H.264/AAC; retained source audio only for the dialogue excerpt. The complete credit sequence "
        "and its CC BY 3.0 card are retained. Local DEV technical verification only; no claim of Ghatana "
        "ownership or performer commercial/production rights."
    )
    record = entry(
        preparation_manifest=path, entry_id="blender-tears-of-steel-j06-cross-modal-source",
        source_owner=work["sourceOwner"], publisher=work["publisher"], license_id=work["license"]["id"],
        license_version=work["license"]["version"], source_url=video["url"], source_asset_sha=video["sha256"],
        source_file_shas=[video["sha256"], subtitles["sha256"]], archive_sha="", prepared_sha=prepared["sha256"],
        evidence_ref="repo:" + evidence.relative_to(REPO).as_posix(), evidence_sha=sha256(evidence),
        purposes=use["purposes"], requires_human_consent=True, required_attribution=attribution,
    )
    return [record]


def j18_generated_entries() -> list[dict[str, object]]:
    manifest_path = J18_GENERATED / "manifest.json"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    if (manifest["schemaVersion"] != "ghatana.media.j18-generated-creative.v1"
            or manifest["scope"] != "DEV_ONLY_MACHINE_AUTHORED_ALTERNATIVE"
            or manifest["ownerAuthored"] is not False or manifest["satisfiesPxd299OwnerOverlay"] is not False
            or manifest["voice"]["modelId"] != "hexgrad/Kokoro-82M"
            or manifest["voice"]["spdxLicense"] != "Apache-2.0" or manifest["voice"]["cloning"] is not False
            or manifest["generator"]["path"] != "prepare-j18-generated-credit.py"
            or manifest["sourcePack"]["path"] != "examples/media-reference-pack/j18-licensed-v1/prepared/manifest.json"):
        raise ValueError("unexpected J-18 generated creative provenance")
    generator = ROOT / manifest["generator"]["path"]
    source_manifest = J18 / "prepared/manifest.json"
    verify_digest(generator, manifest["generator"]["sha256"])
    verify_digest(source_manifest, manifest["sourcePack"]["sha256"])
    files = {item["path"]: item for item in manifest["files"]}
    if len(manifest["files"]) != 2 or set(files) != {"generated-credit.png", "stock-narration.wav"}:
        raise ValueError("unexpected J-18 generated creative files")
    for name, item in files.items():
        path = J18_GENERATED / name
        verify_digest(path, item["sha256"])
        if path.stat().st_size != item["sizeBytes"]:
            raise ValueError("unexpected J-18 generated creative size")
    license_path = J18_GENERATED / "LICENSE.txt"
    result = []
    for name, role, attribution in (
        ("generated-credit.png", "credit", "Machine-authored attribution for Big Buck Bunny, Blender Foundation, "
         "CC BY 3.0. The source excerpts were retimed and edited. This is not owner-authored ov-1 artwork."),
        ("stock-narration.wav", "narration", "Synthetic narration uses hexgrad/Kokoro-82M stock voice af_heart, "
         "Apache-2.0. No human performance or voice cloning is claimed."),
    ):
        result.append(entry(
            preparation_manifest=manifest_path, entry_id=f"media-verified-generated-j18-{role}-v1",
            source_owner="Ghatana Media development generator", publisher="Ghatana Media",
            license_id="CC0-1.0", license_version="1.0",
            source_url="https://github.com/samujjwal/ghatana-media/blob/main/examples/media-reference-pack/j18-generated-creative-v1/manifest.json",
            source_asset_sha=sha256(manifest_path),
            source_file_shas=[sha256(generator), sha256(source_manifest)], archive_sha="",
            prepared_sha=files[name]["sha256"], evidence_ref="repo:" + license_path.relative_to(REPO).as_posix(),
            evidence_sha=sha256(license_path), purposes=J18_PURPOSES, requires_human_consent=False,
            required_attribution=attribution,
        ))
    transcript = J18_GENERATED / "stock-narration.txt"
    if transcript.read_bytes() != manifest["speechInterval"]["text"].encode("utf-8"):
        raise ValueError("J-18 stock narration transcript differs from the generated manifest")
    result.append(entry(
        preparation_manifest=manifest_path, entry_id="media-verified-generated-j18-narration-script-v1",
        source_owner="Ghatana Media development generator", publisher="Ghatana Media",
        license_id="CC0-1.0", license_version="1.0",
        source_url="https://github.com/samujjwal/ghatana-media/blob/main/examples/media-reference-pack/j18-generated-creative-v1/manifest.json",
        source_asset_sha=sha256(manifest_path), source_file_shas=[sha256(generator), sha256(source_manifest)], archive_sha="",
        prepared_sha=sha256(transcript), evidence_ref="repo:" + license_path.relative_to(REPO).as_posix(),
        evidence_sha=sha256(license_path), purposes=["media.project.source-asset.attach", "media.recording.render"],
        requires_human_consent=False,
        required_attribution="Original generated J-18 narration text. The named source attributions remain applicable.",
    ))
    return result


def j03_generated_entry() -> list[dict[str, object]]:
    directory = ROOT / "j03-generated-stock-v1"
    manifest_path = directory / "manifest.json"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    if (manifest["schemaVersion"] != "ghatana.media.j03-generated-stock.v1"
            or manifest["origin"] != "LOSSLESS_CROP_OF_SYNTHETIC_STOCK_SPEECH"
            or manifest["humanConsent"] != "NOT_APPLICABLE" or manifest["voice"]["cloning"] is not False
            or manifest["voice"]["spdxLicense"] != "Apache-2.0"
            or manifest["source"]["path"] != "j18-generated-creative-v1/stock-narration.wav"
            or manifest["file"]["path"] != "stock-speech.wav"):
        raise ValueError("unexpected J-03 generated stock provenance")
    generator = ROOT / "prepare-j03-stock-speech.py"
    source = J18_GENERATED / "stock-narration.wav"
    verify_digest(generator, manifest["generator"]["sha256"])
    verify_digest(source, manifest["source"]["sha256"])
    verify_digest(J18_GENERATED / "manifest.json", manifest["source"]["manifestSha256"])
    output = directory / "stock-speech.wav"
    verify_digest(output, manifest["file"]["sha256"])
    if output.stat().st_size != manifest["file"]["sizeBytes"]:
        raise ValueError("unexpected J-03 generated stock size")
    license_path = J18_GENERATED / "LICENSE.txt"
    return [entry(
        preparation_manifest=manifest_path, entry_id="media-verified-generated-j03-stock-speech-v1",
        source_owner="Ghatana Media development generator", publisher="Ghatana Media",
        license_id="CC0-1.0", license_version="1.0",
        source_url="https://github.com/samujjwal/ghatana-media/blob/main/examples/media-reference-pack/j03-generated-stock-v1/manifest.json",
        source_asset_sha=sha256(manifest_path), source_file_shas=[sha256(generator), sha256(source)], archive_sha="",
        prepared_sha=manifest["file"]["sha256"], evidence_ref="repo:" + license_path.relative_to(REPO).as_posix(),
        evidence_sha=sha256(license_path), purposes=["transcription", "caption-correction"], requires_human_consent=False,
        required_attribution="Lossless crop of synthetic Kokoro-82M stock voice af_heart (Apache-2.0); "
                             "no human performance or voice cloning is claimed.",
    )]


def j06_generated_entries() -> list[dict[str, object]]:
    manifest_path = J06_GENERATED / "manifest.json"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    if (manifest["schemaVersion"] != "ghatana.media.j06-generated-grounded.v1"
            or manifest["origin"] != "ORIGINAL_PROGRAMMATIC_GEOMETRY_AND_SYNTHETIC_STOCK_SPEECH"
            or manifest["thirdPartyVisualContent"] != "NONE" or manifest["visualHumanLikeness"] != "NONE"
            or manifest["voice"]["cloning"] is not False or manifest["voice"]["spdxLicense"] != "Apache-2.0"):
        raise ValueError("unexpected J-06 generated source provenance")
    files = {item["path"]: item["sha256"] for item in manifest["files"]}
    if set(files) != {"sources/narration.wav", "prepared/j06-grounded-geometry.mp4"}:
        raise ValueError("unexpected J-06 generated source files")
    for name, digest in files.items():
        verify_digest(J06_GENERATED / name, digest)
    verify_digest(ROOT / manifest["generator"]["path"], manifest["generator"]["sha256"])
    license_path = J06_GENERATED / "LICENSE.txt"
    return [entry(
        preparation_manifest=manifest_path, entry_id="media-verified-generated-j06-grounded-v1",
        source_owner="Ghatana Media development generator", publisher="Ghatana Media",
        license_id="CC0-1.0", license_version="1.0",
        source_url="https://github.com/samujjwal/ghatana-media/blob/main/examples/media-reference-pack/j06-generated-grounded-v1/manifest.json",
        source_asset_sha=sha256(manifest_path), source_file_shas=[files["sources/narration.wav"],
            manifest["generator"]["sha256"]], archive_sha="", prepared_sha=files["prepared/j06-grounded-geometry.mp4"],
        evidence_ref="repo:" + license_path.relative_to(REPO).as_posix(), evidence_sha=sha256(license_path),
        purposes=["grounded-answer"], requires_human_consent=False,
        required_attribution="Generated by the Ghatana Media development generator. Synthetic narration uses "
            "hexgrad/Kokoro-82M stock voice af_heart, Apache-2.0. See the preparation manifest for exact provenance.",
    )]


def j06_recorder_entries() -> list[dict[str, object]]:
    # Reuse the exact generated source and stock narration with a separate recorder scope.
    original, = j06_generated_entries()
    manifest_path = J06_GENERATED / "manifest.json"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    files = {item["path"]: item["sha256"] for item in manifest["files"]}
    transcript = J06_GENERATED / "sources/narration.txt"
    if transcript.read_bytes() != " ".join(scene["speech"] for scene in manifest["scenes"]).encode("utf-8"):
        raise ValueError("J-06 stock narration transcript differs from the generated manifest")
    license_path = J06_GENERATED / "LICENSE.txt"
    return [entry(
        preparation_manifest=manifest_path, entry_id=f"media-verified-generated-j06-recorder-{role}-v1",
        source_owner=original["sourceOwner"], publisher=original["publisher"],
        license_id="CC0-1.0", license_version="1.0", source_url=original["sourceUrl"],
        source_asset_sha=original["upstreamAssetSha256"], source_file_shas=original["upstreamFileSha256s"],
        archive_sha="", prepared_sha=digest, evidence_ref="repo:" + license_path.relative_to(REPO).as_posix(),
        evidence_sha=sha256(license_path), purposes=J18_PURPOSES, requires_human_consent=False,
        required_attribution=original["requiredAttribution"],
    ) for role, digest in (
        ("video", files["prepared/j06-grounded-geometry.mp4"]),
        ("narration", files["sources/narration.wav"]), ("script", sha256(transcript)),
    )]


def j11_generated_entries() -> list[dict[str, object]]:
    manifest_path = J11_GENERATED / "manifest.json"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    if (manifest["schemaVersion"] != "ghatana.media.j11-generated-tracked.v1"
            or manifest["origin"] != "ORIGINAL_PROGRAMMATIC_GEOMETRY"
            or manifest["license"] != "CC0-1.0" or manifest["output"]["audio"] is not False
            or manifest["derivation"]["operation"] != "Lossless video stream copy, remove audio and metadata."):
        raise ValueError("unexpected J-11 generated source provenance")
    source = (J11_GENERATED / manifest["source"]["path"]).resolve()
    output = J11_GENERATED / manifest["output"]["path"]
    verify_digest(source, manifest["source"]["sha256"])
    verify_digest(output, manifest["output"]["sha256"])
    if output.stat().st_size != manifest["output"]["sizeBytes"]:
        raise ValueError("unexpected J-11 video size")
    original_manifest = (J11_GENERATED / manifest["source"]["manifest"]).resolve()
    original = json.loads(original_manifest.read_text(encoding="utf-8"))
    if (original["origin"] != "ORIGINAL_PROGRAMMATIC_GEOMETRY_AND_SYNTHETIC_STOCK_SPEECH"
            or original["thirdPartyVisualContent"] != "NONE" or original["visualHumanLikeness"] != "NONE"
            or not any(f["path"] == "prepared/j06-grounded-geometry.mp4"
                       and f["sha256"] == manifest["source"]["sha256"] for f in original["files"])):
        raise ValueError("unexpected J-11 original visual provenance")
    license_path = J11_GENERATED / "LICENSE.txt"
    return [entry(
        preparation_manifest=manifest_path, entry_id="media-verified-generated-j11-tracked-v1",
        source_owner="Ghatana Media development generator", publisher="Ghatana Media",
        license_id="CC0-1.0", license_version="1.0",
        source_url="https://github.com/samujjwal/ghatana-media/blob/main/examples/media-reference-pack/j11-generated-tracked-v1/manifest.json",
        source_asset_sha=sha256(original_manifest),
        source_file_shas=[manifest["source"]["sha256"], sha256(J11_GENERATED / manifest["derivation"]["script"])],
        archive_sha="", prepared_sha=manifest["output"]["sha256"],
        evidence_ref="repo:" + license_path.relative_to(REPO).as_posix(), evidence_sha=sha256(license_path),
        purposes=["vision.track", "vision.roi", "region.edit", "region.undo", "region.project"],
        requires_human_consent=False,
        required_attribution="Original programmatic geometry generated for Ghatana Media development. "
            "The video-only derivative preserves the source frames and timestamps. See its manifest for provenance.",
    )]


def j11_project_entries() -> list[dict[str, object]]:
    manifest_path = J11_PROJECT / "manifest.json"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    if (manifest["schemaVersion"] != "ghatana.media.j11-project-tracked.v1"
            or manifest["origin"] != "ORIGINAL_PROGRAMMATIC_GEOMETRY"
            or manifest["license"] != "CC0-1.0" or manifest["output"]["audio"] is not False
            or manifest["derivation"]["operation"] != "Lossless video stream copy with a scenario title."):
        raise ValueError("unexpected J-11 project source provenance")
    source = (J11_PROJECT / manifest["source"]["path"]).resolve()
    original_manifest = (J11_PROJECT / manifest["source"]["manifest"]).resolve()
    original = json.loads(original_manifest.read_text(encoding="utf-8"))
    if (original["schemaVersion"] != "ghatana.media.j11-generated-tracked.v1"
            or original["license"] != "CC0-1.0" or original["output"]["sha256"] != manifest["source"]["sha256"]):
        raise ValueError("unexpected J-11 project original provenance")
    verify_digest(source, manifest["source"]["sha256"])
    output = J11_PROJECT / manifest["output"]["path"]
    verify_digest(output, manifest["output"]["sha256"])
    if output.stat().st_size != manifest["output"]["sizeBytes"]:
        raise ValueError("unexpected J-11 project source size")
    license_path = J11_PROJECT / "LICENSE.txt"
    return [entry(
        preparation_manifest=manifest_path, entry_id="media-verified-generated-j11-project-tracked-v1",
        source_owner="Ghatana Media development generator", publisher="Ghatana Media",
        license_id="CC0-1.0", license_version="1.0",
        source_url="https://github.com/samujjwal/ghatana-media/blob/main/examples/media-reference-pack/j11-generated-project-tracked-v1/manifest.json",
        source_asset_sha=sha256(original_manifest),
        source_file_shas=[manifest["source"]["sha256"], sha256(J11_PROJECT / manifest["derivation"]["script"])],
        archive_sha="", prepared_sha=manifest["output"]["sha256"],
        evidence_ref="repo:" + license_path.relative_to(REPO).as_posix(), evidence_sha=sha256(license_path),
        purposes=["vision.track", "vision.roi", "region.edit", "region.undo", "region.project",
                  "media.project.source-asset.attach"], requires_human_consent=False,
        required_attribution="Original CC0 programmatic geometry. The project derivative adds a container title "
            "and preserves decoded frames and timestamps. See the preparation manifest for provenance.",
    )]



def j28_generated_entries() -> list[dict[str, object]]:
    manifest_path = J28_GENERATED / "manifest.json"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    if (manifest["schemaVersion"] != "ghatana.media.j28-generated-sphere.v1"
            or manifest["origin"] != "ORIGINAL_PROGRAMMATIC_SPHERE" or manifest["license"] != "CC0-1.0"
            or manifest["thirdPartyVisualContent"] != "NONE" or manifest["visualHumanLikeness"] != "NONE"
            or manifest["output"]["projection"] != "EQUIRECTANGULAR" or manifest["output"]["audio"] is not False):
        raise ValueError("unexpected J-28 generated source provenance")
    output = J28_GENERATED / manifest["output"]["path"]
    generator = J28_GENERATED / "prepare.py"
    license_path = J28_GENERATED / "LICENSE.txt"
    verify_digest(output, manifest["output"]["sha256"])
    verify_digest(generator, manifest["generatorSha256"])
    if output.stat().st_size != manifest["output"]["sizeBytes"]:
        raise ValueError("unexpected J-28 video size")
    return [entry(
        preparation_manifest=manifest_path, entry_id="media-verified-generated-j28-sphere-v1",
        source_owner="Ghatana Media development generator", publisher="Ghatana Media",
        license_id="CC0-1.0", license_version="1.0",
        source_url="https://github.com/samujjwal/ghatana-media/blob/main/examples/media-reference-pack/j28-generated-sphere-v1/manifest.json",
        source_asset_sha=sha256(manifest_path), source_file_shas=[sha256(generator)],
        archive_sha="", prepared_sha=manifest["output"]["sha256"],
        evidence_ref="repo:" + license_path.relative_to(REPO).as_posix(), evidence_sha=sha256(license_path),
        purposes=["media.spatial.export", "media.interactive.demo"], requires_human_consent=False,
        required_attribution="Original programmatic nonhuman equirectangular panorama generated for Ghatana Media development.",
    )]


def j16_generated_entries() -> list[dict[str, object]]:
    result = []
    project_entries = []
    for version in (1, 2):
        directory = ROOT / f"j16-generated-stock-v{version}"
        manifest_path = directory / "manifest.json"
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        if (manifest["schemaVersion"] != f"ghatana.media.j16-stock-source.v{version}"
                or manifest["humanConsent"] != "NOT_APPLICABLE"
                or manifest["source"]["sha256"] != "635b236f3eb05dbe1e5fcf81114df0d3c3388091bcf4ac68ec8183b4485bddef"):
            raise ValueError("unexpected J-16 stock source provenance")
        for name, digest in manifest["files"].items():
            verify_digest(directory / name, digest)
        verify_digest(ROOT / ("prepare-j16-stock-source.py" if version == 1 else
                              "prepare-j16-stock-source-v2.py"), manifest["generatorSha256"])
        license_path = J18_GENERATED / "LICENSE.txt"
        for role, name, purposes, attribution in (
            ("speech", "stock-speech.wav", ["transcription", "media.dev.translation.translate.v1",
                "media.dev.translation.revise.v1", "media.dev.dub.create.v1", "media.dev.dub.mux.v1"],
             "Silence-padded derivative of synthetic Kokoro-82M stock voice af_heart (Apache-2.0); "
             "no human performance or voice cloning is claimed."),
            ("video", "source.mp4", ["media.dev.dub.mux.v1"],
             "Programmatically authored title card with synthetic Kokoro-82M stock voice af_heart (Apache-2.0); "
             "no human performance or voice cloning is claimed."),
        ):
            if version == 2 and role == "speech":
                continue  # The exact same audio remains covered by the immutable v1 entry.
            result.append(entry(
                preparation_manifest=manifest_path, entry_id=f"media-verified-generated-j16-stock-{role}-v{version}",
                source_owner="Ghatana Media development generator", publisher="Ghatana Media",
                license_id="CC0-1.0", license_version="1.0",
                source_url=f"https://github.com/samujjwal/ghatana-media/blob/main/examples/media-reference-pack/{directory.name}/manifest.json",
                source_asset_sha=sha256(manifest_path),
                source_file_shas=[manifest["files"][name], manifest["generatorSha256"]], archive_sha="",
                prepared_sha=manifest["files"][name], evidence_ref="repo:" + license_path.relative_to(REPO).as_posix(),
                evidence_sha=sha256(license_path), purposes=purposes, requires_human_consent=False,
                required_attribution=attribution,
            ))
            if (version, role) in ((1, "speech"), (2, "video")):
                # Separate immutable catalog identities admit the additional local project-render use.
                project_entry = dict(result[-1])
                project_entry["id"] = f"media-verified-generated-j16-stock-{role}-project-v{version}"
                project_entry["allowedProcessingPurposes"] = [*purposes, "media.project.source-asset.attach", "media.project.render"]
                project_entries.append(project_entry)
    return [*result, *project_entries]


def j13_generated_entries() -> list[dict[str, object]]:
    directory = ROOT / 'j13-generated-rig-v1'
    manifest_path, evidence = directory / 'manifest.json', directory / 'LICENSE.txt'
    manifest = json.loads(manifest_path.read_text(encoding='utf-8'))
    if (manifest['schemaVersion'] != 'ghatana.media.j13-generated-rig.v1'
            or manifest['license'] != 'CC0-1.0' or manifest['thirdPartyContent'] != 'NONE'):
        raise ValueError('unexpected J13 generated source provenance')
    verify_digest(directory / 'generate.py', manifest['generatorSha256'])
    verify_digest(evidence, manifest['licenseSha256'])
    for item in manifest['files']:
        verify_digest(directory / item['path'], item['sha256'])
    files = [item['sha256'] for item in manifest['files']]
    return [entry(
        preparation_manifest=manifest_path, entry_id=f'media-verified-generated-j13-{role}-v1',
        source_owner='Ghatana Media development generator', publisher='Ghatana Media',
        license_id='CC0-1.0', license_version='1.0',
        source_url='https://github.com/samujjwal/ghatana-media/blob/main/examples/media-reference-pack/j13-generated-rig-v1/manifest.json',
        source_asset_sha=sha256(manifest_path), source_file_shas=files, archive_sha='', prepared_sha=item['sha256'],
        evidence_ref='repo:' + evidence.relative_to(REPO).as_posix(), evidence_sha=sha256(evidence),
        purposes=['media.project.source-asset.attach', 'media.project.render', 'media.spatial.export'],
        requires_human_consent=False,
        required_attribution='Original programmatic geometry and tile generated for Ghatana Media development. See the preparation manifest.',
    ) for role, item in zip(('rig', 'tile'), manifest['files'], strict=True)]


def j16_animated_entries() -> list[dict[str, object]]:
    # The separately authored face and stock speech have explicit CC0 dedications. New catalog identities
    # authorize the additional local transformation without altering any existing license record.
    directory = ROOT / "j16-animated-stock-v3"
    manifest_path, evidence = directory / "manifest.json", directory / "LICENSE.txt"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    if (manifest["schemaVersion"] != "ghatana.media.j16-animated-stock-source.v3"
            or manifest["humanConsent"] != "NOT_APPLICABLE"
            or manifest["source"]["pcmSha256"] != "1ce6942625a39df70e2663907111cc661a542127fa86a67abfd55a888e7d5fbe"):
        raise ValueError("unexpected J16 animated source provenance")
    verify_digest(directory / "source.mp4", manifest["videoSha256"])
    verify_digest(ROOT / "prepare-j16-animated-source-v3.py", manifest["generatorSha256"])
    face = entry(preparation_manifest=manifest_path,
        entry_id="media-verified-generated-j16-animated-video-project-v3",
        source_owner="Ghatana Media development generator", publisher="Ghatana Media",
        license_id="CC0-1.0", license_version="1.0",
        source_url="https://github.com/samujjwal/ghatana-media/blob/main/examples/media-reference-pack/j16-animated-stock-v3/manifest.json",
        source_asset_sha=sha256(manifest_path), source_file_shas=[manifest["videoSha256"], manifest["source"]["pcmSha256"]],
        archive_sha="", prepared_sha=manifest["videoSha256"], evidence_ref="repo:" + evidence.relative_to(REPO).as_posix(),
        evidence_sha=sha256(evidence), purposes=["media.dev.dub.mux.v1", "media.project.source-asset.attach",
            "media.project.render"], requires_human_consent=False,
        required_attribution="Original programmatic vector face animated from the exact synthetic Kokoro-82M af_heart stock PCM; no human performance or voice cloning is claimed.")
    directory = ROOT / "j16-animated-stock-v4"
    manifest_path, evidence = directory / "manifest.json", directory / "LICENSE.txt"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    if manifest["schemaVersion"] != "ghatana.media.j16-animated-stock-source.v4" or manifest["license"] != "CC0-1.0":
        raise ValueError("unexpected J16 animation source provenance")
    verify_digest(ROOT / "prepare-j16-animated-source-v4.py", manifest["generatorSha256"])
    for name, digest in manifest["files"].items():
        verify_digest(directory / name, digest)
    records = []
    for name, role, purposes in (
        ("source.mp4", "face", ["media.dev.dub.animate.v1"]),
        ("stock-speech.wav", "speech", ["transcription", "media.dev.translation.translate.v1",
            "media.dev.translation.revise.v1", "media.dev.dub.create.v1", "media.dev.dub.mux.v1",
            "media.dev.dub.animate.v1"]),
    ):
        records.append(entry(preparation_manifest=manifest_path,
            entry_id=f"media-verified-generated-j16-animation-{role}-v4",
            source_owner="Ghatana Media development generator", publisher="Ghatana Media",
            license_id="CC0-1.0", license_version="1.0",
            source_url="https://github.com/samujjwal/ghatana-media/blob/main/examples/media-reference-pack/j16-animated-stock-v4/manifest.json",
            source_asset_sha=sha256(manifest_path),
            source_file_shas=[manifest["files"][name], manifest["generatorSha256"]],
            archive_sha="", prepared_sha=manifest["files"][name],
            evidence_ref="repo:" + evidence.relative_to(REPO).as_posix(), evidence_sha=sha256(evidence),
            purposes=purposes, requires_human_consent=False,
            required_attribution="Original programmatic vector face and synthetic Kokoro-82M stock speech; "
                "container-only transformation. No human performance or voice cloning is claimed."))
    return [face, *records]


def open_images_entries() -> list[dict[str, object]]:
    sys.path.insert(0, str(REPO / 'scripts/qualification'))
    import open_images_license
    pack = open_images_license.PACK
    evidence_path = pack / 'license-admission.json'
    evidence = open_images_license.verify_local(pack)
    result = []
    for image in evidence['records']:
        attribution = (f"{image['title']} by {image['author']}, {image['originalPage']}; "
                       "CC BY 2.0 https://creativecommons.org/licenses/by/2.0/; "
                       "Open Images CVDF validation JPEG resized and re-encoded by the distributor. "
                       "No further image changes. Annotations: Google LLC, Open Images V7, CC BY 4.0 "
                       "https://creativecommons.org/licenses/by/4.0/.")
        result.append(entry(
            preparation_manifest=pack / 'manifest.json', entry_id='open-images-vision-' + image['imageId'],
            source_owner=image['author'], publisher='Flickr / Open Images CVDF distribution',
            license_id='CC-BY-2.0', license_version='2.0', source_url=image['originalPage'],
            source_asset_sha=image['sha256'], source_file_shas=[image['sha256']], archive_sha='',
            prepared_sha=image['sha256'], evidence_ref='repo:' + evidence_path.relative_to(REPO).as_posix(),
            evidence_sha=sha256(evidence_path), purposes=['vision.analyze'], required_attribution=attribution,
            requires_human_consent=False,
        ))
    return result


def open_images_tracking_entry() -> dict[str, object]:
    sys.path.insert(0, str(REPO / 'scripts/qualification'))
    import open_images_license
    source_pack = ROOT / 'open-images-vision-development-v1'
    evidence_path = source_pack / 'license-admission.json'
    evidence = open_images_license.verify_local(source_pack)
    image = next(record for record in evidence['records'] if record['imageId'] == '268f2cec5f170637')
    pack = ROOT / 'open-images-dog-tracking-dev-v1'
    manifest_path = pack / 'manifest.json'
    manifest = json.loads(manifest_path.read_text(encoding='utf-8'))
    source = manifest['source']
    if (manifest['schemaVersion'] != 'ghatana.media.open-images-dog-tracking-dev.v1'
            or manifest['scope'] != 'LOCAL_VISION_TRACKING_DEVELOPMENT_ONLY'
            or source['imageId'] != image['imageId'] or source['title'] != image['title']
            or source['author'] != image['author'] or source['sourceUrl'] != image['originalPage']
            or source['license'] != image['license'] or source['licenseUrl'] != open_images_license.LICENSE
            or source['imageSha256'] != image['sha256']
            or source['sourceManifestSha256'] != sha256(source_pack / 'manifest.json')
            or source['publisherEvidenceSha256'] != sha256(evidence_path)):
        raise ValueError('Open Images tracking source binding mismatch')
    rebuild = manifest['rebuild']
    if (rebuild['script'] != 'scripts/qualification/prepare-open-images-dog-tracking-dev.py'
            or rebuild['scriptSha256'] != sha256(REPO / rebuild['script'])
            or set(manifest['files']) != {'video.mp4', 'gold.json'}):
        raise ValueError('Open Images tracking rebuild binding mismatch')
    for name, digest in manifest['files'].items():
        verify_digest(pack / name, digest)
    return entry(
        preparation_manifest=manifest_path, entry_id='open-images-dog-tracking-268f2cec5f170637-v1',
        source_owner=image['author'], publisher='Flickr / Open Images CVDF distribution',
        license_id='CC-BY-2.0', license_version='2.0', source_url=image['originalPage'],
        source_asset_sha=image['sha256'], source_file_shas=[image['sha256']], archive_sha='',
        prepared_sha=manifest['files']['video.mp4'],
        evidence_ref='repo:' + evidence_path.relative_to(REPO).as_posix(), evidence_sha=sha256(evidence_path),
        purposes=['vision.track'], requires_human_consent=False,
        required_attribution=(f"{image['title']} by {image['author']}, {image['originalPage']}; "
            'CC BY 2.0 https://creativecommons.org/licenses/by/2.0/. '
            'Resized and translated on a dark canvas and encoded as H.264 video. '
            'Gold annotations: Google LLC, Open Images V7, CC BY 4.0 '
            'https://creativecommons.org/licenses/by/4.0/.'),
    )


def main() -> None:
    animated = j16_animated_entries()
    entries = [*j07_entries(), *j17_entries(), *j18_entries(), *j19_entries(), *j08_entries(),
               *frame_entries(), *j06_entries(), *j06_generated_entries(), *j06_recorder_entries(), *j11_generated_entries(), *j11_project_entries(), *j28_generated_entries(),
               *j18_generated_entries(), *j03_generated_entry(), *j16_generated_entries(), *open_images_entries(),
               animated[0], *j13_generated_entries(), *animated[1:], open_images_tracking_entry()]
    OUTPUT.parent.mkdir(parents=True, exist_ok=True)
    OUTPUT.write_text(json.dumps({"entries": entries, "schemaVersion": 2}, indent=2, ensure_ascii=False) + "\n",
                      encoding="utf-8")


if __name__ == "__main__":
    main()
