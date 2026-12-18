"""Install a pinned, locally converted Whisper candidate for DEV only.

No downloads or authorization changes occur here. Inputs must already exist;
the destination must be a new directory under the private model root.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import tempfile

MODEL_KEY = "whisper-tiny-multilingual"
WEIGHTS = "a38bcb31dcd68cf7d9a630e2148ccf0656f95ac87c5bcbc4064a689f383b2059"
RUNTIME = "317a49f84b54d5bca8a55095bbc017496da557837d39c664178663f32bef1e5f"
RUNTIME_LIBRARIES = {
    "libwhisper.so.1": "3ecb833d5a340cc079ee3e9aeebc3819e719d9ee0edf6acd6a7f8e9baf698796",
    "libggml.so.0": "66926a3697d2b61046a74ee942a1a6ac6fe15be43aedc11dbbbfb879b9c6aa69",
    "libggml-base.so.0": "9d05bdeff4687f9fca1c1e21adb93598f5ba752c32420bbec4f44edcb571b99d",
    "libggml-cpu.so.0": "c19f2341b1c89a0116e583531640ab69f91827d0c1a5e3f58f07fba951541e1e",
    "ld-linux-x86-64.so.2": "8ca1a184ad6a9326fa2a9aca9b21e78ee73b74eaf2970ee92131e17b1ba531df",
    "libc.so.6": "84039e504775f21108120293af37094656c586ae974c9b9b13aae26463e4a476",
    "libm.so.6": "5b6e6e88a31ee02d3b4587bdfe7a116a4cb21b941b1b3af09d03ff59b2212cb0",
    "libstdc++.so.6": "131f4348936e57fe0dbc4aa5ea3cf6299795bee082349be9d5bd5adf595ca768",
    "libgcc_s.so.1": "e898b75d98406c52d1297317440c172d435f2f2d8edfe0cc067681a990923343",
    "libgomp.so.1": "c59c2608949603a69f768bd4e1867c00d8cf0801369b893bbcd36932d8e40046",
}
ABI_NAMES = {"ld-linux-x86-64.so.2", "libc.so.6", "libm.so.6", "libstdc++.so.6", "libgcc_s.so.1", "libgomp.so.1"}
ABI_ROOT = Path("/usr/lib/x86_64-linux-gnu")
ABI_NOTICES = {
    "NOTICE-ubuntu-glibc.txt": (Path("/usr/share/doc/libc6/copyright"), "c31d10900fdb95d1889005145a2205bb75e3bc018d3ec8265b81364901748e09"),
    "NOTICE-ubuntu-gcc.txt": (Path("/usr/share/doc/libgcc-s1/copyright"), "d7815dd2364180835891947d96d808878204dea45b8597602a7952332195fbea"),
    "LICENSE-LGPL-2.1.txt": (Path("/usr/share/common-licenses/LGPL-2.1"), "20e50fe7aae3e56378ebf0417d9de904f55a0e61e4df315333e632a4d3555d95"),
    "LICENSE-LGPL-3.txt": (Path("/usr/share/common-licenses/LGPL-3"), "e3a994d82e644b03a792a930f574002658412f62407f5fee083f2555c5f23118"),
    "LICENSE-GPL-3.txt": (Path("/usr/share/common-licenses/GPL-3"), "3972dc9744f6499f0f9b2dbf76696f2ae7ad8af9b23dde66d6af86c9dfb36986"),
}
OPENAI_LICENSE = "b5d65a59060e68c4ff940e1eddfa6f94b2d68fdf58ed7f4dd57721c997e35e9d"
CPP_LICENSE = "94f29bbed6a22c35b992c5c6ebf0e7c92f13b836b90f36f461c9cf2f0f1d010d"
SOURCE_REVISION = "86098128c0b4f24f0e2aa2994de830614b474227"
CPP_REVISION = "96ec4d9823e9d0211944172da35f9f29134af990"
CHECKPOINT = ("https://openaipublic.azureedge.net/main/whisper/models/"
              "65147644a518d12f04e32d6f3b26facc3f8dd46e5390956a9424a650c0ce22b9/tiny.pt")


def digest(path):
    h = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def prepare(root, model, executable, openai_license, cpp_license, candidate='tiny'):
    if candidate not in ('tiny', 'small'):
        raise ValueError('unknown Whisper candidate')
    small = candidate == 'small'
    model_key = 'whisper-small-multilingual' if small else MODEL_KEY
    weights = '80345e749f165c908a4790f13191894c57bae4681872495cf0f4c302639c8076' if small else WEIGHTS
    checkpoint = ('https://openaipublic.azureedge.net/main/whisper/models/'
                  '9ecf779972d90ba49c06d968637d720dd632c55bbf19d441fb42bf17a411e794/small.pt') if small else CHECKPOINT
    decision = ('Select the official multilingual Whisper Small checkpoint as the next recognition candidate '
                'if the existing Tiny model is responsible for the quality failure.') if small else 'Existing Whisper Tiny multilingual'
    evidence_path = 'config/qualification/whisper-small-spanish-development.v1.json'
    evidence_sha = '8f1706b32ee835e8177f4bf4b82a25be080c2e0d928fab2f2cc7c9b12340b1f2'
    if small and digest(Path(__file__).resolve().parents[2] / evidence_path) != evidence_sha:
        raise ValueError('Spanish development observation does not match its pin')
    root = root.resolve(strict=True)
    info = root.stat()
    repository = Path(__file__).resolve().parents[2]
    if (not root.is_dir() or root.is_relative_to(repository) or info.st_uid != os.getuid()
            or info.st_mode & 0o077 or (root / "models").is_symlink() or (root / "runtimes").is_symlink()):
        raise ValueError("use an owner-only model root outside the repository")
    if not os.access(executable, os.X_OK):
        raise ValueError("runtime is not executable")
    inputs = [(model, weights), (executable, RUNTIME), (openai_license, OPENAI_LICENSE),
              (cpp_license, CPP_LICENSE)]
    for path, pin in inputs:
        if path.is_symlink() or not path.is_file() or digest(path) != pin:
            raise ValueError(f"input does not match its pinned digest: {path}")
    libraries = {}
    runtime_source = executable.parent.resolve(strict=True)
    for name, pin in RUNTIME_LIBRARIES.items():
        source_dir = ABI_ROOT.resolve(strict=True) if name in ABI_NAMES else runtime_source
        path = (source_dir / name).resolve(strict=True)
        if path.parent != source_dir or not path.is_file() or digest(path) != pin:
            raise ValueError(f"runtime library does not match its pinned digest: {name}")
        libraries[name] = path
    for name, (path, pin) in ABI_NOTICES.items():
        if not path.is_file() or digest(path) != pin:
            raise ValueError(f"runtime license notice does not match its pin: {name}")
    target = root / "models" / model_key
    runtime_target = root / "runtimes" / "whisper-tiny-v1"
    if target.exists() or target.is_symlink() or runtime_target.is_symlink():
        raise ValueError("destination already exists; inspect it before replacing it")
    reuse_runtime = small and runtime_target.is_dir()
    if runtime_target.exists() and not reuse_runtime:
        raise ValueError("destination already exists; inspect it before replacing it")
    if reuse_runtime:
        pins = {"whisper-cli": RUNTIME, **RUNTIME_LIBRARIES}
        if {path.name for path in runtime_target.iterdir()} != set(pins):
            raise ValueError('existing runtime has unexpected files')
        for name, pin in pins.items():
            path = runtime_target / name
            if path.is_symlink() or not path.is_file() or digest(path) != pin:
                raise ValueError('existing runtime does not match its pin')
    target.parent.mkdir(parents=True, exist_ok=True)
    runtime_target.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".whisper-tiny-", dir=root) as temp:
        stage = Path(temp) / "model"
        stage.mkdir(mode=0o700)
        runtime_stage = Path(temp) / "runtime"
        runtime_stage.mkdir(mode=0o700)
        for source, name, pin in [(executable, "whisper-cli", RUNTIME),
                                  *((path, name, RUNTIME_LIBRARIES[name]) for name, path in libraries.items())]:
            dest = runtime_stage / name
            shutil.copyfile(source, dest)
            dest.chmod(0o500 if name in ("whisper-cli", "ld-linux-x86-64.so.2") else 0o400)
            if digest(dest) != pin:
                raise ValueError("runtime changed while copying")
        files = []
        for source, name, role, pin in [(model, f"ggml-{candidate}.bin", "WEIGHTS", weights),
                                       (openai_license, "LICENSE-openai-whisper.txt", "LICENSE", OPENAI_LICENSE),
                                       (cpp_license, "LICENSE-whisper.cpp.txt", "LICENSE", CPP_LICENSE),
                                       *((path, name, "LICENSE", pin) for name, (path, pin) in ABI_NOTICES.items())]:
            dest = stage / name
            shutil.copyfile(source, dest)
            dest.chmod(0o600)
            if digest(dest) != pin:
                raise ValueError("input changed while copying")
            files.append({"role": role, "path": name, "sha256": pin, "sizeBytes": dest.stat().st_size})
        manifest = {
            "schema": "ghatana.media.local-model-manifest.v1", "modelKey": model_key,
            "modality": "SPEECH_TO_TEXT", "modelId": f"openai/whisper-{candidate} multilingual (local ggml conversion)",
            "source": {"url": checkpoint, "revision": SOURCE_REVISION}, "files": files,
            "license": {"spdx": "MIT", "licenseSourceUrl": f"https://raw.githubusercontent.com/openai/whisper/{SOURCE_REVISION}/LICENSE",
                        "verifiedOn": "2026-12-16"},
            "ownerDecision": {"date": "2026-12-16", "quote": decision, "licenseStatement": "MIT"},
            "attribution": {"noticeRequired": True, "notice": "Whisper (c) 2022 OpenAI, MIT; whisper.cpp (c) The ggml authors, MIT. The private Linux runtime includes glibc and GCC libraries; preserve the included Ubuntu copyright and license notices."},
            "admission": {"scope": "DEV_ONLY_ARTIFACT_IDENTITY_AND_LICENSE_ONLY", "productionEligible": False},
            "verifiedLanguages": ["en", "es"] if small else ["en"],
            "runtime": {"name": "whisper.cpp", "version": "v1.9.6", "revision": CPP_REVISION,
                        "executableSha256": RUNTIME, "librarySha256": RUNTIME_LIBRARIES},
            "provenance": {"checkpointSha256": checkpoint.split("/")[-2],
                           "runtimeAbi": "Ubuntu amd64 glibc 2.43-2ubuntu2.8; GCC runtime 16-20260322-1ubuntu1.1",
                           "runtimeAbiLicenses": "glibc LGPL-2.1-or-later; GCC runtime GPL-3.0-or-later with GCC Runtime Library Exception",
                           "conversionScriptSha256": "e874333f95c52725c23541b39e71594e01442a2a687c96e2e882493c45b887a2",
                           "pilotObservationScope": "HISTORICAL_PINNED_ARTIFACT_ONLY",
                           "currentHostQualification": "NOT_RUN",
                           "pilotProgram": "scripts/qualification/whisper-librispeech-pilot.py",
                           "pilotScope": "ENGLISH_READ_SPEECH_PREFIX_PILOT_ONLY",
                           "pilotPrefixSha256": "a3f15328f137c47d3135902a104e894daaaef89c4560eb7177d76a1d382a2094",
                           "pilotSelectionSha256": "704d86c1dd19b8aeb2cfcdd9016fb11e59511a5e0dc3dc5a52dfceb0a9379880",
                           "pilotClips": 24, "wordErrors": 32, "referenceWords": 533,
                           "characterErrors": 57, "referenceCharacters": 2912,
                           "pilotInferenceSecondsIncludingModelLoadsApprox": 51.04,
                           "qualification": "NOT_QUALIFIED"}
        }
        if small:
            manifest["languageAdmissions"] = [{"language": "es", "ownerDecisionDate": "2026-12-16",
                "ownerDecisionQuote": decision, "evidencePath": evidence_path, "evidenceSha256": evidence_sha}]
            manifest["provenance"] = {"checkpointSha256": checkpoint.split("/")[-2],
                "conversionScriptSha256": "e874333f95c52725c23541b39e71594e01442a2a687c96e2e882493c45b887a2",
                "developmentObservation": evidence_path, "developmentObservationSha256": evidence_sha,
                "qualification": "NOT_QUALIFIED", "productionEligible": False}
        manifest_file = stage / "manifest.json"
        manifest_file.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
        manifest_file.chmod(0o600)
        if not reuse_runtime:
            runtime_stage.rename(runtime_target)
        try:
            stage.rename(target)
        except OSError:
            if not reuse_runtime:
                shutil.rmtree(runtime_target)
            raise
    return target


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("root", "model", "executable", "openai-license", "cpp-license"):
        parser.add_argument("--" + name, type=Path, required=True)
    parser.add_argument("--candidate", choices=("tiny", "small"), default="tiny")
    args = parser.parse_args()
    print(prepare(args.root, args.model, args.executable, args.openai_license, args.cpp_license, args.candidate))
