#!/usr/bin/env python3
"""Export two locally pinned Whisper tiny ONNX candidates for review only.

No downloads or speech inputs are used. Synthetic tensor checks do not qualify
recognition quality, model rights, or a production provider.
"""

import argparse
import hashlib
import importlib.metadata
import io
import json
import os
from pathlib import Path
import platform
import shutil
import stat
import subprocess
import sys

HERE = Path(__file__).resolve()
ROOT = HERE.parents[2]
LOCK = HERE.with_name("whisper-onnx-toolchain.v1.json")
CATALOG = ROOT / "config/qualification/wave2-reference-candidates.v1.json"
MAX_CHECKPOINT_BYTES = 100_000_000
CANDIDATE = "stt-whisper-tiny-multilingual"


def digest(data):
    return hashlib.sha256(data).hexdigest()


def pinned_bytes(path, expected, limit):
    # Do not follow a final symlink or deserialize an unverified checkpoint.
    flags = os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK
    with os.fdopen(os.open(path, flags), "rb") as source:
        before = os.fstat(source.fileno())
        if not stat.S_ISREG(before.st_mode) or before.st_size > limit:
            raise ValueError("UNSAFE_OR_OVERSIZED_INPUT")
        data = source.read(limit + 1)
        after = os.fstat(source.fileno())
    if (before.st_dev, before.st_ino, before.st_size, before.st_mtime_ns, before.st_ctime_ns) != (
        after.st_dev, after.st_ino, after.st_size, after.st_mtime_ns, after.st_ctime_ns
    ) or len(data) != before.st_size or digest(data) != expected:
        raise ValueError("INPUT_DIGEST_OR_STABILITY_MISMATCH")
    return data


def pins():
    candidates = {entry["id"]: entry for entry in json.loads(CATALOG.read_text())["candidates"]}
    model = candidates[CANDIDATE]
    tokenizer = candidates["stt-whisper-multilingual-tokenizer"]
    if (model["status"] != "REVIEW_ONLY" or model["proposedUse"] != "LOCAL_EVALUATION"
            or model["sourceType"] != "PYTORCH_CHECKPOINT_NOT_ONNX"
            or tokenizer["status"] != "REVIEW_ONLY"):
        raise ValueError("CANDIDATE_NOT_REVIEW_ONLY")
    return model, tokenizer["artifactSha256"], model["compatibleOnnxExport"]["frontendAsset"]["sha256"]


def check_toolchain():
    lock = json.loads(LOCK.read_text())
    if platform.python_version() != lock["python"]:
        raise ValueError("PYTHON_VERSION_MISMATCH")
    for name, version in lock["packages"].items():
        if importlib.metadata.version(name) != version:
            raise ValueError("PACKAGE_VERSION_MISMATCH:" + name)
    import torch
    if torch.__version__ != lock["torchRuntimeVersion"]:
        raise ValueError("TORCH_RUNTIME_VERSION_MISMATCH")
    import whisper
    if digest(Path(whisper.__file__).with_name("model.py").read_bytes()) != lock["whisperModelSourceSha256"]:
        raise ValueError("WHISPER_MODEL_SOURCE_MISMATCH")


def export_worker(args):
    check_toolchain()
    model_pin, tokenizer_pin, mel_pin = pins()
    checkpoint = pinned_bytes(args.checkpoint, model_pin["artifactSha256"], MAX_CHECKPOINT_BYTES)
    pinned_bytes(args.tokenizer, tokenizer_pin, 2_000_000)
    pinned_bytes(args.mel_filters, mel_pin, 100_000)

    import numpy as np
    import onnx
    import onnxruntime as ort
    from onnxruntime.quantization import QuantType, quantize_dynamic
    import torch
    from whisper.model import ModelDimensions, Whisper, disable_sdpa

    torch.set_num_threads(1)
    torch.set_num_interop_threads(1)
    torch.manual_seed(0)
    state = torch.load(io.BytesIO(checkpoint), map_location="cpu", weights_only=True)
    model = Whisper(ModelDimensions(**state["dims"]))
    model.load_state_dict(state["model_state_dict"], strict=True)
    model.eval()
    del checkpoint, state

    class Encoder(torch.nn.Module):
        def __init__(self, whisper):
            super().__init__()
            self.encoder = whisper.encoder

        def forward(self, mel):
            return self.encoder(mel)

    class Decoder(torch.nn.Module):
        def __init__(self, whisper):
            super().__init__()
            self.decoder = whisper.decoder

        def forward(self, tokens, encoded):
            return self.decoder(tokens, encoded)

    encoder, decoder = Encoder(model).eval(), Decoder(model).eval()
    generator = torch.Generator().manual_seed(7361)
    mel = torch.randn((1, 80, 3000), generator=generator)
    tokens = torch.tensor([[50258, 50259, 50359, 50363]], dtype=torch.long)
    output = Path(args.output)
    output.mkdir(mode=0o700)
    options = ort.SessionOptions()
    options.intra_op_num_threads = 1
    options.inter_op_num_threads = 1
    options.graph_optimization_level = ort.GraphOptimizationLevel.ORT_DISABLE_ALL
    float_outputs = {}
    with torch.inference_mode(), disable_sdpa():
        encoded = encoder(mel)
        logits = decoder(tokens, encoded)
        specs = (
            ("encoder", encoder, (mel,), ["mel"], ["encoded"],
             {"mel": {0: "batch"}, "encoded": {0: "batch"}}),
            ("decoder", decoder, (tokens, encoded), ["tokens", "encoded"], ["logits"],
             {"tokens": {0: "batch", 1: "token_sequence"}, "encoded": {0: "batch"},
              "logits": {0: "batch", 1: "token_sequence"}}),
        )
        for role, module, inputs, input_names, output_names, axes in specs:
            float_file = output / (role + ".float.onnx")
            target = output / (role + ".onnx")
            torch.onnx.export(module, inputs, str(float_file), input_names=input_names,
                              output_names=output_names, dynamic_axes=axes,
                              opset_version=17, dynamo=False, do_constant_folding=True)
            onnx.checker.check_model(str(float_file))
            float_session = ort.InferenceSession(str(float_file), sess_options=options,
                                                 providers=["CPUExecutionProvider"])
            feed = ({"mel": mel.numpy()} if role == "encoder" else
                    {"tokens": tokens.numpy(), "encoded": encoded.numpy()})
            float_output = float_session.run(None, feed)[0]
            reference = encoded.numpy() if role == "encoder" else logits.numpy()
            if not np.allclose(float_output, reference, rtol=1e-3, atol=1e-3):
                raise ValueError("FLOAT_EXPORT_PARITY_FAILED:" + role + ":" +
                                 str(float(np.max(np.abs(float_output - reference)))))
            if role == "decoder":
                short_reference = decoder(tokens[:, :2], encoded).numpy()
                short_output = float_session.run(None, {"tokens": tokens[:, :2].numpy(),
                                                        "encoded": encoded.numpy()})[0]
                if not np.allclose(short_output, short_reference, rtol=1e-3, atol=1e-3):
                    raise ValueError("FLOAT_DYNAMIC_TOKEN_PARITY_FAILED")
            float_outputs[role] = float(np.max(np.abs(float_output - reference)))
            del float_session, float_output
            quantize_dynamic(str(float_file), str(target), weight_type=QuantType.QInt8,
                             op_types_to_quantize=["MatMul", "Gemm"], per_channel=False)
            target.chmod(0o600)
            onnx.checker.check_model(str(target))
            float_file.unlink()

    def session(role, suffix=""):
        return ort.InferenceSession(str(output / (role + suffix + ".onnx")),
                                    sess_options=options, providers=["CPUExecutionProvider"])

    # Compare the exported graphs with the pinned PyTorch implementation using
    # deterministic synthetic features. Also exercise a different token length.
    enc_session, dec_session = session("encoder"), session("decoder")
    q_encoded = enc_session.run(None, {"mel": mel.numpy()})[0]
    q_logits = dec_session.run(None, {"tokens": tokens.numpy(), "encoded": q_encoded})[0]
    short_tokens = tokens[:, :2].numpy()
    short_logits = dec_session.run(None, {"tokens": short_tokens, "encoded": q_encoded})[0]
    batch_mel = np.repeat(mel.numpy(), 2, axis=0)
    batch_encoded = enc_session.run(None, {"mel": batch_mel})[0]
    batch_logits = dec_session.run(None, {"tokens": np.repeat(short_tokens, 2, axis=0),
                                          "encoded": batch_encoded})[0]
    reference_encoded, reference_logits = encoded.numpy(), logits.numpy()
    if (q_encoded.shape != reference_encoded.shape or q_logits.shape != reference_logits.shape
        or short_logits.shape != (1, 2, model.dims.n_vocab)
        or batch_encoded.shape != (2, *reference_encoded.shape[1:])
        or batch_logits.shape != (2, 2, model.dims.n_vocab)
        or not all(np.isfinite(a).all() for a in (q_encoded, q_logits, short_logits, batch_encoded, batch_logits))):
        raise ValueError("SYNTHETIC_ONNX_OUTPUT_INVALID")
    return {
        "syntheticOnly": True,
        "quantizedParityQualified": False,
        "alternateBatchSize": int(batch_encoded.shape[0]),
        "floatEncoderMaxAbsoluteError": float_outputs["encoder"],
        "floatDecoderMaxAbsoluteError": float_outputs["decoder"],
        "encoderMaxAbsoluteError": float(np.max(np.abs(q_encoded - reference_encoded))),
        "decoderMaxAbsoluteError": float(np.max(np.abs(q_logits - reference_logits))),
        "decoderTop1Matches": int(np.sum(np.argmax(q_logits, axis=-1) == np.argmax(reference_logits, axis=-1))),
        "decoderPositions": int(tokens.numel()),
        "alternateTokenLength": int(short_logits.shape[1]),
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--checkpoint", required=True, type=Path)
    parser.add_argument("--tokenizer", required=True, type=Path)
    parser.add_argument("--mel-filters", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--worker", action="store_true", help=argparse.SUPPRESS)
    args = parser.parse_args()
    if args.worker:
        print(json.dumps(export_worker(args), sort_keys=True))
        return

    output = args.output.absolute()
    parent = output.parent
    parent_stat = parent.lstat()
    if (parent.is_relative_to(ROOT) or not stat.S_ISDIR(parent_stat.st_mode) or parent_stat.st_uid != os.getuid()
            or parent_stat.st_mode & 0o022 or parent.resolve() != parent):
        raise ValueError("OUTPUT_PARENT_MUST_BE_PRIVATE_CANONICAL_DIRECTORY")
    output.mkdir(mode=0o700)  # Refuse to overwrite existing output.
    try:
        model, tokenizer, mel = pins()
        lock_hash = digest(LOCK.read_bytes())
        converter = {"name": "export-whisper-tiny-onnx", "version": "1",
                     "sourceRevision": digest(HERE.read_bytes()), "dependencyLockSha256": lock_hash,
                     "argv": ["export-whisper-tiny-onnx", "--opset=17", "--quantization=dynamic-int8"]}
        environment = {"python": platform.python_version(),
                       "platform": platform.system() + "-" + platform.machine(),
                       "dependencyLockSha256": lock_hash}
        env = dict(os.environ, OMP_NUM_THREADS="1", OPENBLAS_NUM_THREADS="1",
                   MKL_NUM_THREADS="1", CUDA_VISIBLE_DEVICES="", PYTHONHASHSEED="0")
        runs, checks = [], []
        for run_id in ("run-a", "run-b"):
            run_path = output / run_id
            command = [sys.executable, str(HERE), "--worker", "--checkpoint", str(args.checkpoint),
                       "--tokenizer", str(args.tokenizer), "--mel-filters", str(args.mel_filters),
                       "--output", str(run_path)]
            process = subprocess.run(command, env=env, capture_output=True, text=True, check=False, timeout=180)
            if process.returncode:
                raise RuntimeError("EXPORT_WORKER_FAILED:" + process.stderr[-4000:])
            checks.append(json.loads(process.stdout))
            artifacts = []
            for role in ("encoder", "decoder"):
                path = run_path / (role + ".onnx")
                with path.open("rb") as stream:
                    sha256 = hashlib.file_digest(stream, "sha256").hexdigest()
                artifacts.append({"role": role, "path": f"{run_id}/{role}.onnx",
                                  "sha256": sha256, "sizeBytes": path.stat().st_size})
            runs.append({"id": run_id, "converter": converter, "environment": environment,
                         "artifacts": artifacts})
        if checks[0] != checks[1] or any(
            (a["sha256"], a["sizeBytes"]) != (b["sha256"], b["sizeBytes"])
            for a, b in zip(runs[0]["artifacts"], runs[1]["artifacts"])
        ):
            raise ValueError("INDEPENDENT_EXPORTS_DISAGREE")
        manifest = {
            "schemaVersion": "ghatana.media.whisper-onnx-export-manifest.v1",
            "candidateId": CANDIDATE, "status": "REVIEW_ONLY", "admissionClaim": "NONE",
            "sourceCheckpoint": {"url": model["upstreamUrl"], "sha256": model["artifactSha256"],
                                 "format": "PYTORCH_CHECKPOINT_NOT_ONNX"},
            "frontend": {"tokenizerSha256": tokenizer, "melFiltersSha256": mel},
            "exportConfig": {"architecture": "whisper-tiny-split", "opset": "17",
                             "quantization": "dynamic-int8", "dynamicAxes": ["batch", "token_sequence"]},
            "runs": runs,
        }
        (output / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
        (output / "synthetic-check.json").write_text(json.dumps(checks[0], indent=2) + "\n")
        print(json.dumps({"status": "REVIEW_ONLY", "runs": 2, "synthetic": checks[0]}))
    except BaseException:
        shutil.rmtree(output)
        raise


if __name__ == "__main__":
    main()
