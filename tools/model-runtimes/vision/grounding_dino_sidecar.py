"""Opt-in, loopback-only worker for the frozen DEV Grounding DINO candidate.

Uses the existing vision sidecar lifecycle, authorization and cancellation contract.
This worker does not grant production or OCI qualification.
"""
import argparse
import hashlib
import hmac
import json
import os
from pathlib import Path
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

# The launcher uses Python -I. Only import from this trusted, installed directory.
HERE = Path(__file__).resolve().parent
sys.dont_write_bytecode = True
sys.path.insert(0, str(HERE))
from vision_sidecar import ActiveOperations, DuplicateOperation, canonical_operation_id, decode_image

CONFIG = HERE.parents[2] / "config/qualification/grounding-dino-tiny-candidate.v1.json"
CAPPED_CONFIG = HERE.parents[2] / "config/qualification/grounding-dino-capped-query.v1.json"


def digest(path):
    result = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1 << 20), b""):
            result.update(block)
    return result.hexdigest()


PINS = {
    HERE / "grounding_dino.py": "ace976f48dfcb18d572bfb39278e1c6d34c534bc4012c5855deffb20bd3f7766",
    HERE / "grounding_dino_capped.py": "17d6e450b088dae2593394a760303fcace61e5d3808b2e6e263bbe3d6dd63453",
    CONFIG: "ca042ddae92977b2c0af258459f40cf968c19d05ee654127578200fdf4bb7bb0",
    CAPPED_CONFIG: "e3221dfa04e97a77ed39fe7557d37b23b1983ef8e3668747fe7bd43f87bd1875",
}
MAX_BODY = 44 * 1024 * 1024
ADDRESS_SPACE = 16 * 1024 ** 3


def verify_pins():
    for path, expected in PINS.items():
        if path.is_symlink() or not path.is_file() or digest(path) != expected:
            raise ValueError("CANDIDATE_DIGEST_MISMATCH")


def apply_resource_limits():
    """Fail closed when the worker cannot constrain its address space."""
    import resource
    _, hard = resource.getrlimit(resource.RLIMIT_AS)
    limit = ADDRESS_SPACE if hard == resource.RLIM_INFINITY else min(hard, ADDRESS_SPACE)
    if limit <= 0:
        raise ValueError("ADDRESS_SPACE_LIMIT_UNAVAILABLE")
    resource.setrlimit(resource.RLIMIT_AS, (limit, limit))
    os.environ["OMP_NUM_THREADS"] = "2"
    os.environ["MKL_NUM_THREADS"] = "2"
    os.environ["HF_HUB_OFFLINE"] = "1"
    os.environ["TRANSFORMERS_OFFLINE"] = "1"


def validate_request(request, vocabulary):
    if not isinstance(request, dict) or set(request) != {"imageBase64", "tasks", "targetClasses", "maxNewTokens"}:
        raise ValueError("INVALID_REQUEST_FIELDS")
    targets = request["targetClasses"]
    if (request["tasks"] != ["detect"] or not isinstance(targets, list) or len(targets) != 1
            or not isinstance(targets[0], str) or targets[0] not in vocabulary
            or type(request["maxNewTokens"]) is not int or request["maxNewTokens"] != 256
            or not isinstance(request["imageBase64"], str)):
        raise ValueError("INVALID_DETECTION_REQUEST")
    return targets[0]


class BoundedServer(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, *args, **kwargs):
        self.slots = threading.BoundedSemaphore(4)
        super().__init__(*args, **kwargs)

    def process_request(self, request, client_address):
        if not self.slots.acquire(blocking=False):
            self.shutdown_request(request)
            return
        try:
            super().process_request(request, client_address)
        except BaseException:
            self.slots.release()
            raise

    def process_request_thread(self, request, client_address):
        try:
            super().process_request_thread(request, client_address)
        finally:
            self.slots.release()


def make_handler(engine, token, vocabulary, identity):
    operations = ActiveOperations()
    inference_slot = threading.Lock()

    class Handler(BaseHTTPRequestHandler):
        timeout = 30

        def log_message(self, fmt, *args):
            pass

        def send_json(self, status, body):
            data = json.dumps(body, separators=(",", ":"), allow_nan=False).encode()
            try:
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                self.wfile.write(data)
            except (BrokenPipeError, ConnectionResetError, TimeoutError):
                pass

        def authorized(self):
            return hmac.compare_digest(self.headers.get("Authorization", ""), "Bearer " + token)

        def do_GET(self):
            if not self.authorized():
                return self.send_json(401, {"error": "UNAUTHORIZED"})
            if self.path != "/v1/health":
                return self.send_json(404, {"error": "NOT_FOUND"})
            return self.send_json(200, {"status": "UP", "groundingDino": identity})

        def do_DELETE(self):
            if not self.authorized():
                return self.send_json(401, {"error": "UNAUTHORIZED"})
            prefix = "/v1/operations/"
            operation = self.path[len(prefix):] if self.path.startswith(prefix) else None
            if not canonical_operation_id(operation):
                return self.send_json(400, {"error": "INVALID_OPERATION_ID"})
            return self.send_json(200, {"cancelRequested": operations.cancel(operation)})

        def do_POST(self):
            if not self.authorized():
                return self.send_json(401, {"error": "UNAUTHORIZED"})
            if self.path != "/v1/analyze":
                return self.send_json(404, {"error": "NOT_FOUND"})
            operation = self.headers.get("X-Ghatana-Operation-Id")
            try:
                event = operations.begin(operation)
            except DuplicateOperation:
                return self.send_json(409, {"error": "OPERATION_ALREADY_ACTIVE"})
            except ValueError:
                return self.send_json(400, {"error": "INVALID_OPERATION_ID"})

            def finish(status, body):
                if operations.finish(operation, event):
                    return self.send_json(409, {"error": "OPERATION_CANCELLED"})
                return self.send_json(status, body)

            try:
                try:
                    length = int(self.headers.get("Content-Length", "-1"))
                except ValueError:
                    length = -1
                if not 0 < length <= MAX_BODY:
                    return finish(413, {"error": "BODY_SIZE_INVALID"})
                # Bound decoding and native inference together. Cancellation is cooperative
                # and cannot interrupt a native model step.
                if not inference_slot.acquire(blocking=False):
                    return finish(503, {"error": "INFERENCE_BUSY"})
                try:
                    raw = self.rfile.read(length)
                    if len(raw) != length:
                        raise ValueError("TRUNCATED_BODY")
                    request = json.loads(raw)
                    label = validate_request(request, vocabulary)
                    image = decode_image(request["imageBase64"])
                    if event is not None and event.is_set():
                        return finish(409, {"error": "OPERATION_CANCELLED"})
                    predictions = engine.predict(image, label)
                    output = {"results": {"detect": predictions},
                              "imageSize": {"width": image.width, "height": image.height}}
                    return finish(200, output)
                finally:
                    inference_slot.release()
            except (ValueError, TypeError, UnicodeError):
                return finish(400, {"error": "INVALID_REQUEST"})
            except Exception:
                return finish(500, {"error": "INFERENCE_FAILED"})
            finally:
                operations.release(operation, event)

    return Handler


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, required=True)
    parser.add_argument("--models-root", required=True, help="directory of the pinned model files")
    args = parser.parse_args()
    if args.host != "127.0.0.1":
        sys.exit("LOOPBACK_REQUIRED")
    token = os.environ.get("GHATANA_VISION_SIDECAR_TOKEN", "")
    if len(token) < 24:
        sys.exit("TOKEN_REQUIRED")
    verify_pins()
    apply_resource_limits()
    from grounding_dino_capped import CappedGroundingDino
    engine = CappedGroundingDino(args.models_root)
    import torch
    torch.set_num_threads(2)
    config = json.loads(CONFIG.read_text())
    identity = {"modelId": config["modelId"], "revision": config["revision"],
                "fileSetSha256": config["fileSetSha256"],
                "candidateConfigSha256": PINS[CAPPED_CONFIG],
                "candidateRuntimeSha256": PINS[HERE / "grounding_dino_capped.py"],
                "baseRuntimeSha256": PINS[HERE / "grounding_dino.py"],
                "qualification": "DEV_ONLY"}
    with BoundedServer((args.host, args.port), make_handler(engine, token, config["classVocabulary"], identity)) as server:
        server.serve_forever()


if __name__ == "__main__":
    main()
