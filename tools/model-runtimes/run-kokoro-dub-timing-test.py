#!/usr/bin/env python3
"""Run the opt-in real timing test with a disposable current-worker manifest.

The installed model files are linked, never rewritten. The scratch directory must
be on the same filesystem as the installed model. Set JAVA_HOME for Gradle.
"""
import argparse
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--shared-root", type=Path, default=Path.home() / ".local/share/ghatana-media")
    parser.add_argument("--alignment-only", action="store_true", help="run only the real Spanish Whisper alignment test")
    parser.add_argument("--authorized-dub-only", action="store_true", help="run the real authorized Spanish dub HTTP integration test")
    parser.add_argument("--render-only", action="store_true", help="run only the real Kokoro authored-face render and activity diagnostic")
    parser.add_argument("--j16-animated-only", action="store_true", help="preflight and run the real J16 animated journey")
    args = parser.parse_args()
    if sum((args.alignment_only, args.authorized_dub_only, args.render_only, args.j16_animated_only)) > 1:
        parser.error("select at most one focused test")
    if args.j16_animated_only:
        required = ("MEDIA_DEV_J16_RECORDER_IMAGE", "MEDIA_DEV_J16_RECORDER_FFMPEG_SHA256",
                    "MEDIA_DEV_J16_RECORDER_FFPROBE_SHA256", "MEDIA_DEV_RENDER_FFMPEG",
                    "MEDIA_DEV_RENDER_FFPROBE", "MEDIA_DEV_J16_WHISPER_SMALL_ROOT")
        missing = [name for name in required if not os.environ.get(name, "").strip()]
        if missing:
            parser.error("J16 requires explicit protected recorder and speech inputs: " + ", ".join(missing))
        if (os.environ.get("MEDIA_DEV_J16_LOCAL_OIDC") != "true"
                and not os.environ.get("MEDIA_DEV_LICENSE_SOURCE_CATALOG_FILE", "").strip()):
            parser.error("J16 requires the local OIDC fixture or an explicit license source catalog")
    repo = Path(__file__).resolve().parents[2]
    shared = args.shared_root.resolve()
    source = shared / "models/kokoro-82m"
    manifest = json.loads((source / "manifest.json").read_text())
    with tempfile.TemporaryDirectory(prefix=".media-current-kokoro.", dir=repo) as temporary:
        root = Path(temporary)
        target = root / "models/kokoro-82m"
        target.mkdir(parents=True)
        for entry in manifest["files"]:
            relative = Path(entry["path"])
            if relative.is_absolute() or ".." in relative.parts or (source / relative).is_symlink():
                raise ValueError("unsafe model file path")
            (target / relative).parent.mkdir(parents=True, exist_ok=True)
            os.link(source / relative, target / relative)
        (root / "runtimes").symlink_to(shared / "runtimes", target_is_directory=True)
        runtime = manifest["runtime"]
        command = [sys.executable, "-I", str(repo / "tools/model-runtimes/make_manifest.py"),
                   "--model-root", str(target), "--key", manifest["modelKey"], "--modality", manifest["modality"],
                   "--model-id", manifest["modelId"], "--source-url", manifest["source"]["url"],
                   "--revision", manifest["source"]["revision"], "--spdx", manifest["license"]["spdx"],
                   "--license-source-url", manifest["license"]["licenseSourceUrl"], "--notice", manifest["attribution"]["notice"],
                   "--voice-cloning", manifest["voiceCloning"], "--runtime-name", runtime["name"],
                   "--runtime-version", runtime["version"], "--runtime-exe", str(repo / "tools/model-runtimes/kokoro_synth.py"),
                   "--runtime-worker", str(repo / "tools/model-runtimes/kokoro_worker.py"),
                   "--out", str(target / "manifest.json"), "--evidence-root", str(repo)]
        if manifest["attribution"]["noticeRequired"]:
            command.append("--notice-required")
        for entry in manifest["files"]:
            command.extend(["--file", entry["role"] + ":" + entry["path"]])
        for language in manifest["verifiedLanguages"]:
            command.extend(["--language", language])
        for admission in manifest.get("languageAdmissions", []):
            command.extend(["--language-admission", admission["language"] + "=" + str(repo / admission["evidencePath"])])
        subprocess.run(command, check=True)
        generated = json.loads((target / "manifest.json").read_text())
        for key in ("files", "ownerDecision", "languageAdmissions", "verifiedLanguages", "voiceCloning"):
            if generated.get(key) != manifest.get(key):
                raise ValueError("isolated manifest differs from installed " + key)
        environment = dict(os.environ, MEDIA_DEV_KOKORO_TIMING_ROOT=str(root), MEDIA_DEV_KOKORO_SHARED_ROOT=str(shared))
        if args.j16_animated_only:
            # The J16 OCI fixture mounts the repository and the selected model root.
            # Keep the vision models in the shared read-only cache and use the
            # current-worker manifest only for Kokoro.
            environment.update(MEDIA_LOCAL_MODEL_ROOT=str(root),
                               MEDIA_LOCAL_VISION_MODELS_ROOT=str(shared / "models"),
                               MEDIA_DEV_LICENSE_EVIDENCE_ROOT=str(repo))
            project = ":services:media:integration-tests:test"
            fixture = "com.ghatana.media.integration.MediaDevTranslatedDubbedVideoIT."
            gradle = [str(repo / "gradlew"), project, "-Pghatana.media.compositeScope=FOCUSED",
                      "-Pghatana.media.focusedModules=runtime-integration", "--offline", "--max-workers=1", "--no-daemon"]
            preflight = subprocess.run([*gradle, "--tests", fixture + "protectedRecorderOciPreflight"],
                                       cwd=repo, env=environment)
            if preflight.returncode:
                return preflight.returncode
            return subprocess.run([*gradle, "--tests", fixture + "authorizedSpanishDubRendersThePinnedAnimatedFace"],
                                  cwd=repo, env=environment).returncode
        tasks = ([":services:media:launcher:test", "--tests", "com.ghatana.media.launcher.MediaDevKokoroDubTimingLiveTest.realWorkerProjectsEnglishWordsAndRendersSpanishPredictedMouths"]
                 if args.render_only else [":services:media:launcher:test", "--tests", "com.ghatana.media.launcher.MediaDevTranslationDubbingHttpTest.realAuthorizedSpanishDubRegistersBoundWordEstimates"]
                 if args.authorized_dub_only else [":services:media:modules:speech:stt-service:test", "--tests", "com.ghatana.stt.local.WhisperWordAlignmentTest",
                  ":services:media:launcher:test", "--tests", "com.ghatana.media.launcher.MediaDevKokoroDubTimingLiveTest.realSpanishWordSegmentsBindExactStockAudioAndItsResampling",
                  "--tests", "com.ghatana.media.launcher.MediaDevDubWordTimingTest"]
                 if args.alignment_only else [":services:media:launcher:test", "--tests", "com.ghatana.media.launcher.MediaDevKokoroDubTimingLiveTest.realWorkerProjectsEnglishWordsAndRendersSpanishPredictedMouths",
                                              "--tests", "com.ghatana.media.launcher.MediaDevDubFaceRendererTest"])
        return subprocess.run([
            str(repo / "gradlew"), *tasks,
            "-Pghatana.media.compositeScope=FOCUSED", "-Pghatana.media.focusedModules=runtime-integration",
            "--offline", "--max-workers=1", "--no-daemon"], cwd=repo, env=environment).returncode


if __name__ == "__main__":
    sys.exit(main())
