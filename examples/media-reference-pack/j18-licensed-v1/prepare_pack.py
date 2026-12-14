#!/usr/bin/env python3
"""Prepare licensed J18 source candidates from verified BBB and Kenney assets.

This writes exact-source development assets and provenance only. It does not
register Media rights, create a project, approve the attribution overlay, or
claim J18 acceptance.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import shutil
import subprocess
from pathlib import Path


ROOT = Path(__file__).resolve().parent
REPO = ROOT.parents[2]
BBB_A = REPO / "test-fixtures/journeys/J-19/big-buck-bunny-360p-02401-02448"
BBB_B = REPO / "test-fixtures/journeys/J-19/calibration-big-buck-bunny-360p-04801-04848"
KENNEY_JINGLES = REPO / "examples/media-reference-pack/j07-licensed-kenney-v1"
KENNEY_DIGITAL = REPO / "examples/media-reference-pack/j17-licensed-kenney-v1"

BBB_ATTRIBUTION = (
    "Big Buck Bunny, © copyright 2008, Blender Foundation / www.bigbuckbunny.org. "
    "Licensed under Creative Commons Attribution 3.0 Unported. "
    "Source frames: https://media.xiph.org/BBB/BBB-360-png/. "
    "Changes: selected source-frame excerpts were retimed to 12 fps, resampled to "
    "constant 25 fps, and encoded as H.264/AVC with no source audio. Descriptive "
    "WebVTT cues were authored for these excerpts."
)
J18_PROCESSING_PURPOSES = ["media.project.source-asset.attach", "media.recording.render"]


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def run(args: list[str], timeout: int = 600) -> str:
    completed = subprocess.run(args, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                               text=True, timeout=timeout, check=False)
    if completed.returncode != 0:
        raise RuntimeError(f"command exited {completed.returncode}: {' '.join(args[:3])}\n"
                           f"{completed.stdout[-4000:]}")
    return completed.stdout


def read_json(path: Path) -> dict[str, object]:
    value = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(value, dict):
        raise ValueError(f"expected an object: {path}")
    return value


def verify_sha(path: Path, expected: str) -> None:
    actual = sha256(path)
    if actual != expected:
        raise ValueError(f"source digest mismatch for {path}: {actual}")


def bbb_source(pack: Path) -> dict[str, object]:
    manifest_path = pack / "provenance.json"
    manifest = read_json(manifest_path)
    source = manifest["source"]
    if not isinstance(source, dict) or source.get("creator") != "Blender Foundation":
        raise ValueError(f"unexpected BBB source provenance in {manifest_path}")
    license_info = source.get("license")
    if not isinstance(license_info, dict) or license_info.get("shortName") != "CC BY 3.0":
        raise ValueError(f"unexpected BBB license in {manifest_path}")
    frames = source.get("frames")
    if not isinstance(frames, list) or len(frames) != 48:
        raise ValueError(f"expected 48 source frames in {manifest_path}")
    source_manifest = pack / "SOURCE_SHA256SUMS"
    return {
        "manifestPath": str(manifest_path.relative_to(REPO)),
        "manifestSha256": sha256(manifest_path),
        "sourceSequenceUrl": source["sourceSequenceUrl"],
        "creatorLicenseStatementUrl": license_info["creatorLicenseStatementUrl"],
        "licenseUrl": license_info["url"],
        "sourceOwner": "Blender Foundation",
        "publisher": "Xiph.org",
        "licenseId": "CC-BY-3.0",
        "licenseVersion": "3.0 Unported",
        "selectedFrameNumbersInclusive": source["selectedFrameNumbersInclusive"],
        "frameSha256s": [item["sha256"] for item in frames],
        "sourceChecksumManifest": str(source_manifest.relative_to(REPO)),
        "sourceChecksumManifestSha256": sha256(source_manifest),
        "attribution": BBB_ATTRIBUTION,
        "evidence": str((pack / "ATTRIBUTION.txt").relative_to(REPO)),
        "evidenceSha256": sha256(pack / "ATTRIBUTION.txt"),
    }


def kenney_source(pack: Path, source_name: str, license_name: str, pack_name: str) -> dict[str, object]:
    source = pack / "sources" / source_name
    license_file = pack / "sources" / license_name
    if not source.is_file() or not license_file.is_file():
        raise FileNotFoundError(source if not source.is_file() else license_file)
    manifest_path = pack / "manifest.json"
    manifest = read_json(manifest_path)
    if pack_name == "music-jingles":
        upstream = manifest.get("upstream")
        license_info = manifest.get("license")
        if not isinstance(upstream, dict) or not isinstance(license_info, dict):
            raise ValueError(f"missing upstream/CC0 provenance in {manifest_path}")
        expected_source_sha = upstream.get("upstreamFileSha256")
        source_url = upstream.get("url")
        source_owner = "Kenney Vleugels"
        publisher = "Kenney"
        version = license_info.get("version")
    else:
        licenses = manifest.get("licenses")
        stems = manifest.get("stems")
        if not isinstance(licenses, list) or not isinstance(stems, list):
            raise ValueError(f"missing Kenney pack provenance in {manifest_path}")
        license_info = next((item for item in licenses if item.get("pack") == pack_name), None)
        stem = next((item for item in stems if item.get("source", {}).get("asset") == source_name), None)
        if not isinstance(license_info, dict) or not isinstance(stem, dict):
            raise ValueError(f"missing exact source/license declaration for {source_name}")
        expected_source_sha = stem["source"]["fileSha256"]
        source_url = stem["source"]["sourceUrl"]
        source_owner = "Kenney Vleugels"
        publisher = "Kenney"
        version = license_info.get("version")
    if license_info.get("id") != "CC0-1.0":
        raise ValueError(f"expected CC0-1.0 for {pack_name}")
    verify_sha(source, str(expected_source_sha))
    return {
        "sourcePath": str(source.relative_to(REPO)),
        "sourceSha256": sha256(source),
        "sourceOwner": source_owner,
        "publisher": publisher,
        "sourceUrl": source_url,
        "assetName": source_name,
        "licenseId": "CC0-1.0",
        "licenseVersion": str(version),
        "licenseEvidencePath": str(license_file.relative_to(REPO)),
        "licenseEvidenceSha256": sha256(license_file),
        "catalogPurpose": "media.recording.render",
    }


def probe(ffprobe: str, path: Path) -> dict[str, object]:
    result = run([
        ffprobe, "-v", "error", "-show_entries",
        "format=duration:stream=codec_name,width,height,avg_frame_rate,nb_frames,color_space,color_transfer,color_primaries,color_range,sample_rate,channels",
        "-of", "json", str(path),
    ], timeout=60)
    parsed = json.loads(result)
    return parsed


def file_record(path: Path, role: str, license_record: dict[str, object], ffprobe: str,
                catalog_entry_id: str) -> dict[str, object]:
    return {
        "path": path.name,
        "role": role,
        "proposedCatalogEntryId": catalog_entry_id,
        "bytes": path.stat().st_size,
        "sha256": sha256(path),
        "license": license_record,
        "probe": probe(ffprobe, path),
        "allowedProcessingPurposes": J18_PROCESSING_PURPOSES,
        "registration": "NOT_PERFORMED",
    }


def encode_video(ffmpeg: str, source: Path, output: Path) -> None:
    run([
        ffmpeg, "-hide_banner", "-loglevel", "error", "-nostdin", "-y",
        "-i", str(source),
        "-vf", "setpts=2*PTS,fps=25,scale=out_color_matrix=bt709:out_range=tv,format=yuv420p,"
              "setparams=colorspace=bt709:color_primaries=bt709:color_trc=bt709:range=tv",
        "-an", "-t", "4", "-frames:v", "100", "-fps_mode", "cfr",
        "-c:v", "libx264", "-preset", "medium", "-crf", "20", "-pix_fmt", "yuv420p",
        "-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709",
        "-color_range", "tv", "-threads", "1", "-x264-params", "threads=1",
        "-movflags", "+faststart", str(output),
    ])


def encode_audio(ffmpeg: str, source: Path, output: Path) -> None:
    run([
        ffmpeg, "-hide_banner", "-loglevel", "error", "-nostdin", "-y",
        "-stream_loop", "-1", "-i", str(source),
        "-af", "aresample=48000,apad=whole_len=384000,atrim=end_sample=384000",
        "-ar", "48000", "-ac", "2", "-c:a", "pcm_s16le", str(output),
    ])


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ffmpeg", required=True, help="path to FFmpeg")
    parser.add_argument("--ffprobe", required=True, help="path to FFprobe")
    parser.add_argument("--output-dir", type=Path, default=ROOT / "prepared",
                        help="new or empty directory for the source candidates")
    args = parser.parse_args()
    ffmpeg = shutil.which(args.ffmpeg)
    ffprobe = shutil.which(args.ffprobe)
    if not ffmpeg or not ffprobe:
        parser.error("--ffmpeg and --ffprobe must be executable binaries")

    output = args.output_dir.expanduser().resolve()
    if output.exists() and (not output.is_dir() or any(output.iterdir())):
        parser.error("--output-dir must not exist or must be empty")
    output.mkdir(parents=True, exist_ok=True)

    bbb_a = bbb_source(BBB_A)
    bbb_b = bbb_source(BBB_B)
    jingles = kenney_source(KENNEY_JINGLES, "music-jingles-preview.ogg",
                            "kenney-music-jingles-LICENSE.txt", "music-jingles")
    digital = kenney_source(KENNEY_DIGITAL, "twoTone1.ogg",
                            "kenney-digital-audio-LICENSE.txt", "digital-audio")

    video_sources = [
        ("video-a.mp4", BBB_A / "prepared/big-buck-bunny-02401-02448-24fps-ffv1.mkv", bbb_a,
         "media.verified-license.j18.video-a.v1",
         "Big Buck Bunny source excerpt, frames 02401-02448"),
        ("video-b.mp4", BBB_B / "prepared/big-buck-bunny-04801-04848-24fps-ffv1.mkv", bbb_b,
         "media.verified-license.j18.video-b.v1",
         "Big Buck Bunny source excerpt, frames 04801-04848"),
    ]
    files: list[dict[str, object]] = []
    for filename, source, license_record, catalog_entry_id, role in video_sources:
        destination = output / filename
        encode_video(ffmpeg, source, destination)
        files.append(file_record(destination, role, license_record, ffprobe, catalog_entry_id))

    audio_sources = [
        ("music-jingle.wav", KENNEY_JINGLES / "sources/music-jingles-preview.ogg", jingles,
         "media.verified-license.j18.music-jingle.v1",
         "Kenney CC0 music-jingle excerpt, looped to 8 seconds"),
        ("digital-tone.wav", KENNEY_DIGITAL / "sources/twoTone1.ogg", digital,
         "media.verified-license.j18.digital-tone.v1",
         "Kenney CC0 nonhuman synthesized tone, looped to 8 seconds; no voice or human recording"),
    ]
    for filename, source, license_record, catalog_entry_id, role in audio_sources:
        destination = output / filename
        encode_audio(ffmpeg, source, destination)
        files.append(file_record(destination, role, license_record, ffprobe, catalog_entry_id))

    captions = output / "captions.vtt"
    captions.write_text(
        "WEBVTT\n\n"
        "00:00:00.000 --> 00:00:04.000\n"
        "A white rabbit pauses among grass and flowers as another animal watches from a branch.\n\n"
        "00:00:04.000 --> 00:00:08.000\n"
        "An orange animal reaches toward a purple butterfly beside a tree while smaller animals watch.\n",
        encoding="utf-8",
    )
    bbb_caption_license = {
        "licenseId": "CC-BY-3.0",
        "licenseVersion": "3.0 Unported",
        "sourceOwner": "Blender Foundation",
        "publisher": "Xiph.org",
        "sourceUrls": [bbb_a["sourceSequenceUrl"], bbb_b["sourceSequenceUrl"]],
        "sourceChecksumManifestSha256s": [bbb_a["sourceChecksumManifestSha256"],
                                            bbb_b["sourceChecksumManifestSha256"]],
        "upstreamAssetSha256": hashlib.sha256(
            (str(bbb_a["sourceChecksumManifestSha256"]) + str(bbb_b["sourceChecksumManifestSha256"])).encode("ascii")
        ).hexdigest(),
        "upstreamFrameSha256s": [*bbb_a["frameSha256s"], *bbb_b["frameSha256s"]],
        "requiredAttribution": BBB_ATTRIBUTION,
        "authorship": "Original descriptive caption wording authored by this preparation script; not represented as owner-authored or verbatim dialogue.",
        "allowedProcessingPurposes": J18_PROCESSING_PURPOSES,
        "registration": "NOT_PERFORMED",
    }
    files.append({
        "path": captions.name,
        "role": "Two original descriptive WebVTT cues; not a dialogue transcript",
        "proposedCatalogEntryId": "media.verified-license.j18.descriptive-vtt.v1",
        "bytes": captions.stat().st_size,
        "sha256": sha256(captions),
        "license": bbb_caption_license,
        "allowedProcessingPurposes": J18_PROCESSING_PURPOSES,
        "registration": "NOT_PERFORMED",
    })

    generator_path = Path(__file__).resolve()
    manifest = {
        "schemaVersion": "ghatana.media.reference-pack.j18-licensed.v1",
        "packId": "J18-LICENSED-BBB-KENNEY-v1",
        "purpose": "J18 source candidates prepared from publisher-declared public licenses",
        "sourceRightsStatus": "PUBLISHER_LICENSE_BASIS_VERIFIED; EXACT_MEDIA_REGISTRATION_NOT_PERFORMED",
        "canonicalArtifactIds": False,
        "projectCreated": False,
        "ownerAuthorization": "NOT_ASSERTED",
        "humanVoiceOrRecording": "NONE",
        "audioRoleNotice": "Both Kenney inputs are nonhuman music/electronic sound and must not be labelled or represented as human narration. Use only in a profile-approved music/effect role.",
        "files": files,
        "ownerAuthoredOverlay": {
            "requiredBy": ".product-experience/decision-log.md#PXD-299",
            "status": "NOT_PROVIDED",
            "reason": "The project owner must supply the exact immutable attribution PNG and authorize its current PROCESSING use. This pack does not generate or substitute owner artwork.",
        },
        "attribution": {
            "bigBuckBunny": BBB_ATTRIBUTION,
            "kenney": "Kenney (Kenney Vleugels); CC0-1.0. Attribution is optional and no endorsement is implied.",
        },
        "transformations": {
            "bbbVideo": "Each selected 48-frame lossless excerpt was slowed to 12 fps, resampled by frame duplication to 25 fps, and encoded as 640x360 H.264/AVC at CRF 20 with BT.709 limited-range tags; no BBB audio was used.",
            "kenneyAudio": "The selected CC0 Ogg clips were looped to 8 seconds and decoded to 48 kHz stereo PCM16 WAV.",
            "captions": "Two original descriptive cues were authored from the selected visual excerpts. They are not dialogue or voice transcription.",
        },
        "sourceManifests": {
            "bbb02401": {"path": str((BBB_A / "provenance.json").relative_to(REPO)),
                          "sha256": bbb_a["manifestSha256"]},
            "bbb04801": {"path": str((BBB_B / "provenance.json").relative_to(REPO)),
                          "sha256": bbb_b["manifestSha256"]},
            "kenneyJingles": {"path": str((KENNEY_JINGLES / "manifest.json").relative_to(REPO)),
                               "sha256": sha256(KENNEY_JINGLES / "manifest.json")},
            "kenneyDigital": {"path": str((KENNEY_DIGITAL / "manifest.json").relative_to(REPO)),
                              "sha256": sha256(KENNEY_DIGITAL / "manifest.json")},
            "generator": {"path": str(generator_path.relative_to(REPO)), "sha256": sha256(generator_path)},
        },
        "catalogPurposeProposal": {
            "existingJ07Scopes": ["audio.restore"],
            "existingJ17Scopes": ["master.mix", "media.deliver.transcode"],
            "newJ18EntriesOnly": J18_PROCESSING_PURPOSES,
            "note": "This proposal is not an authority record; source registration must use the existing verified-license workflow.",
        },
        "acceptance": "PREPARED_ONLY; J18_RENDER_BLOCKED_ON_OWNER_AUTHORED_OV1_NARRATION_AND_CURRENT_OWNER_RUNTIME_POLICY",
    }
    (output / "ATTRIBUTION.txt").write_text(
        "Big Buck Bunny, © copyright 2008, Blender Foundation / www.bigbuckbunny.org.\n"
        "Licensed under CC BY 3.0 Unported: https://creativecommons.org/licenses/by/3.0/legalcode\n"
        "Source frames hosted by Xiph.org: https://media.xiph.org/BBB/BBB-360-png/\n\n"
        "Changes: two 48-frame source excerpts were retimed to 12 fps, resampled to 25 fps, "
        "encoded as H.264/AVC, paired with Kenney CC0 audio, and given original descriptive VTT cues.\n"
        "Kenney CC0 inputs: Music Jingles and Digital Audio. Kenney (Kenney Vleugels); "
        "no endorsement is implied.\n\n"
        "No human voice or recording is included. No owner-authored ov-1 artwork, owner approval, "
        "Media rights registration, canonical artifact identity, or J18 acceptance is claimed.\n",
        encoding="utf-8",
    )
    manifest["attributionFileSha256"] = sha256(output / "ATTRIBUTION.txt")
    (output / "manifest.json").write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n",
                                           encoding="utf-8")
    print(output / "manifest.json")


if __name__ == "__main__":
    main()
