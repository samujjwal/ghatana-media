"""Model-free checks for Vision sidecar cancellation and image orientation."""
import http.client
import base64
import contextlib
import io
import importlib.util
import hashlib
import json
import pathlib
import sys
import threading
import tempfile
import types
import time
import unittest
import uuid
from unittest.mock import patch


SIDECAR_PATH = pathlib.Path(__file__).with_name("vision_sidecar.py")
SPEC = importlib.util.spec_from_file_location("vision_sidecar_under_test", SIDECAR_PATH)
sidecar = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = sidecar
SPEC.loader.exec_module(sidecar)

TOKEN = "test-token-for-local-sidecar-cancellation"


class LoadedModelIdentityTest(unittest.TestCase):
    def test_identity_binds_the_verified_manifest_bytes_only_after_load(self):
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            weights = b"fixture weights"
            (root / "weights").write_bytes(weights)
            manifest = {"modelId": "fixture", "spdxLicense": "MIT", "revision": "a" * 40,
                        "files": [{"path": "weights", "sha256": hashlib.sha256(weights).hexdigest()}]}
            raw = json.dumps(manifest).encode()
            (root / sidecar.MANIFEST_NAME).write_bytes(raw)
            verified = sidecar.verify_manifest(directory, "fixture", "MIT")
            self.assertIsNone(sidecar.loaded_model_identity(None, verified))
            (root / sidecar.MANIFEST_NAME).write_text("{}")
            self.assertEqual(sidecar.loaded_model_identity(object(), verified), {
                "modelId": "fixture", "revision": "a" * 40, "manifestSha256": hashlib.sha256(raw).hexdigest()})
            (root / "weights").write_bytes(b"changed")
            (root / sidecar.MANIFEST_NAME).write_bytes(raw)
            with self.assertRaisesRegex(RuntimeError, "digest mismatch"):
                sidecar.verify_manifest(directory, "fixture", "MIT")


class QwenCpuProfileTest(unittest.TestCase):
    def test_scoped_grounded_observations_require_exact_offered_bindings(self):
        prompt = ("Evidence IDs and observations:\n"
                  "T0 [0.00-1.00s] speech: spoken-only\n"
                  "F0 [0.50s] frame caption: frame-only\n"
                  "D0 [0.50s] on-screen text: screen-only\n\n"
                  "Question: What is said and visible?\n"
                  "For each requested modality, select one supporting evidence ID and write a brief factual "
                  "claim of at most 8 words. If unsupported, select no ID.")
        groups = {"speech": ["T0"], "frame": ["F0"], "screen": ["D0"]}
        question, observations = sidecar.grounded_observations(prompt, groups)
        self.assertEqual(question, "What is said and visible?")
        self.assertEqual(observations["frame"], [{"id": "F0", "time": "0.50s", "kind": "frame caption", "text": "frame-only"}])
        negative = prompt.replace("0.00-1.00s", "-1.00--0.25s").replace("0.50s", "-0.50s")
        _, negative_observations = sidecar.grounded_observations(negative, groups)
        self.assertEqual(negative_observations["speech"][0]["time"], "-1.00--0.25s")
        self.assertEqual(negative_observations["frame"][0]["time"], "-0.50s")
        for invalid in (prompt.replace("F0 [", "X0 ["), prompt.replace("frame caption", "speech"),
                        prompt.replace("T0 [0.00-1.00s]", "T0 [0.00s]"),
                        prompt.replace("\n\nQuestion:", "\nT0 [0.00-1.00s] speech: duplicate\n\nQuestion:"),
                        prompt.replace("screen-only", "x" * 181), prompt.replace("frame-only", "bad\x00text"),
                        prompt.replace("D0 [0.50s] on-screen text: screen-only\n", "")):
            with self.assertRaises(ValueError):
                sidecar.grounded_observations(invalid, groups)

    class CharacterTokenizer:
        eos_token_id = 0

        def get_vocab(self):
            return {chr(c): c for c in range(1, 128)}

        def encode(self, value, **kwargs):
            return [ord(c) for c in value]

        def decode(self, values, **kwargs):
            return ''.join(chr(c) for c in values)

    def test_evidence_constraint_selects_only_exact_ids_or_abstains(self):
        tokenizer = self.CharacterTokenizer()
        constraint = sidecar.EvidenceIdConstraint(tokenizer, ["T1", "T10", "F0.O0"], 7)
        encode = tokenizer.encode
        self.assertIn(ord('"'), constraint.allowed_tokens([]))
        self.assertIn(ord(']'), constraint.allowed_tokens([]))
        self.assertIsNone(constraint.allowed_tokens(encode('"T10"],"text":"')))
        self.assertIsNone(constraint.allowed_tokens(encode('"F0.O0"],"text":"claim')))
        self.assertEqual(constraint.allowed_tokens(encode('],"text":""}')), [0])
        self.assertFalse(sidecar.GroundedClaimComplete.complete('"T0"],"text":"partial'))
        self.assertTrue(sidecar.GroundedClaimComplete.complete('"T0"],"text":"a fact"}'))
        with self.assertRaises(ValueError):
            constraint.allowed_tokens(encode('"T2'))
        with self.assertRaises(ValueError):
            sidecar.EvidenceIdConstraint(types.SimpleNamespace(eos_token_id=0, get_vocab=lambda: {},
                encode=lambda *a, **kw: [1], decode=lambda *a, **kw: "different"), ["T0"], 1)
        for invalid in ({"speech": ["T0", "T0"]}, {"frame": ["bad id"]}, {"other": ["T0"]},
                        {"speech": []}, {"speech": ["T0"], "screen": ["T0"]}):
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                sidecar.grounded_evidence_groups(invalid)

    def test_evidence_constraint_accepts_alternate_token_boundaries_without_new_ids(self):
        class MergedTokenizer(self.CharacterTokenizer):
            merges = {'"T': 1001, '],"': 1002}

            def get_vocab(self):
                return {**super().get_vocab(), **self.merges}

            def encode(self, value, **kwargs):
                result = []
                while value:
                    merge = next((s for s in self.merges if value.startswith(s)), None)
                    if merge:
                        result.append(self.merges[merge])
                        value = value[len(merge):]
                    else:
                        result.append(ord(value[0]))
                        value = value[1:]
                return result

            def decode(self, values, **kwargs):
                reverse = {v: k for k, v in self.merges.items()}
                return ''.join(reverse[v] if v in reverse else chr(v) for v in values)

        tokenizer = MergedTokenizer()
        constraint = sidecar.EvidenceIdConstraint(tokenizer, ["T0"], 0)
        # Synthetic logits prefer a standalone quote. The old whole-suffix
        # encoding masked it out, forcing the lower-scoring abstention token.
        logits = {ord('"'): 9, 1001: 2, ord(']'): 1, 1002: 5}
        allowed = constraint.allowed_tokens([])
        self.assertEqual(max(allowed, key=lambda token: logits.get(token, -100)), ord('"'))
        split = [ord('"'), ord('T'), ord('0')] + tokenizer.encode('"],"text":"')
        self.assertIsNone(constraint.allowed_tokens(split))
        self.assertIsNone(constraint.allowed_tokens(tokenizer.encode('"T0"],"text":"')))
        self.assertEqual(constraint.allowed_tokens([ord(']')] + tokenizer.encode(',"text":""}')), [0])
        with self.assertRaisesRegex(ValueError, "invalid grounded evidence"):
            constraint.allowed_tokens(tokenizer.encode('"T9'))

    def test_grounded_generation_uses_model_text_and_selected_ids_and_honors_abstention(self):
        tokenizer = self.CharacterTokenizer()
        calls = []
        image_inputs = []
        class Inputs(dict):
            def to(self, device):
                return self
        class Output:
            def __init__(self, text):
                self.text = text
            def __getitem__(self, key):
                return self.text
        class Processor:
            def __init__(self):
                self.tokenizer = tokenizer
            def apply_chat_template(self, messages, **kwargs):
                calls.append(messages[0]["content"][-1]["text"])
                return "prompt"
            def __call__(self, **kwargs):
                image_inputs.append("images" in kwargs)
                return Inputs(input_ids=types.SimpleNamespace(shape=(1, 5)))
            def batch_decode(self, tokens, **kwargs):
                return [tokens]
        class Model:
            def generate(self, **kwargs):
                constraint = kwargs["logits_processor"][0]
                value = {'speech': ('"T0"],"text":"a spoken fact"}', False),
                         'frame': ('"F0"],"text":"a visible fact"}', False),
                         'screen': ('],"text":""}', True)}[('speech', 'frame', 'screen')[len(calls) - 1]][0]
                structure = value[:value.index('"text":"') + len('"text":"')]
                if value.startswith(']'):
                    structure = value
                constraint.allowed_tokens(tokenizer.encode(structure))
                self.budget = kwargs["max_new_tokens"]
                return Output(value)
        model = Model()
        engine = sidecar.Engines("f", "q", "cpu", 1024, "fp32")
        engine._qwen = (model, Processor())
        with patch.dict(sys.modules, {"torch": types.SimpleNamespace(inference_mode=contextlib.nullcontext)}):
            result = json.loads(engine.ask_grounded(object(), "question", 112,
                {"speech": ["T0"], "frame": ["F0"], "screen": ["D0"]}))
        self.assertEqual(result["claims"], [{"evidence": ["T0"], "text": "a spoken fact"},
                                           {"evidence": ["F0"], "text": "a visible fact"}])
        self.assertEqual(model.budget, 37)
        self.assertEqual(len(calls), 3)
        for prompt, kind, evidence_id in zip(calls, ("speech", "frame", "screen"), ("T0", "F0", "D0")):
            self.assertIn(f"Requested modality: {kind}. Available evidence IDs: {evidence_id}.", prompt)
            self.assertIn("If none supports the answer, select no ID", prompt)
        calls.clear()
        image_inputs.clear()
        prompt = ("Evidence IDs and observations:\n"
                  "T0 [0.00-1.00s] speech: spoken-only\n"
                  "F0 [0.50s] frame caption: frame-only\n"
                  "D0 [0.50s] on-screen text: screen-only\n\n"
                  "Question: What is said and visible?\n"
                  "For each requested modality, select one supporting evidence ID and write a brief factual "
                  "claim of at most 8 words. If unsupported, select no ID.")
        with patch.dict(sys.modules, {"torch": types.SimpleNamespace(inference_mode=contextlib.nullcontext)}):
            scoped = json.loads(engine.ask_grounded(object(), prompt, 112,
                {"speech": ["T0"], "frame": ["F0"], "screen": ["D0"]}, modality_scoped=True))
        self.assertEqual(scoped, result)
        self.assertEqual(image_inputs, [False, False, False])
        for actual, own, other in zip(calls, ("spoken-only", "frame-only", "screen-only"),
                                      (("frame-only", "screen-only"), ("spoken-only", "screen-only"),
                                       ("spoken-only", "frame-only"))):
            self.assertIn(own, actual)
            self.assertTrue(all(value not in actual for value in other))
            self.assertIn("partial answer", actual)
            self.assertIn("select no ID and leave text empty", actual)

    def test_grounded_prefill_slices_only_generated_tokens(self):
        seen = {}
        class Inputs(dict):
            def to(self, device):
                return self
        class Output:
            def __getitem__(self, index):
                seen["slice"] = index
                return "generated-tokens"
        class Processor:
            def apply_chat_template(self, *args, **kwargs):
                return "assistant-prompt\n"
            def __call__(self, **kwargs):
                seen["text"] = kwargs["text"]
                return Inputs(input_ids=types.SimpleNamespace(shape=(1, 7)))
            def batch_decode(self, tokens, **kwargs):
                seen["tokens"] = tokens
                return ['blue","evidence":["T0"]}]}']
        class Model:
            def generate(self, **kwargs):
                seen["budget"] = kwargs["max_new_tokens"]
                return Output()
        engine = sidecar.Engines("f", "q", "cpu", 1024, "fp32")
        engine._qwen = (Model(), Processor())
        with patch.dict(sys.modules, {"torch": types.SimpleNamespace(inference_mode=contextlib.nullcontext)}):
            result = engine.ask(object(), "question", 112, response_format="grounded-claims-v2")
        self.assertEqual(seen["text"], ['assistant-prompt\n{"claims":[{"text":"'])
        self.assertEqual(seen["slice"], (slice(None), slice(7, None)))
        self.assertEqual(seen["tokens"], "generated-tokens")
        self.assertEqual(seen["budget"], 112)
        self.assertEqual(json.loads(result), {"claims": [{"text": "blue", "evidence": ["T0"]}]})
        with self.assertRaises(ValueError):
            engine.ask(object(), "question", 112, response_format="unknown")

    @unittest.skipUnless(sys.platform.startswith("linux"), "Linux resource limits")
    def test_optional_linux_address_space_ceiling_never_raises_existing_limits(self):
        import resource
        cap = 48 * 1024 ** 3
        with patch.object(sidecar.sys, "platform", "linux"), \
                patch.object(resource, "getrlimit", return_value=(resource.RLIM_INFINITY, resource.RLIM_INFINITY)), \
                patch.object(resource, "setrlimit") as set_limit:
            sidecar.limit_qwen_address_space(48)
            set_limit.assert_called_once_with(resource.RLIMIT_AS, (cap, cap))
        with patch.object(sidecar.sys, "platform", "linux"), \
                patch.object(resource, "getrlimit", return_value=(1024, 2048)), \
                patch.object(resource, "setrlimit") as set_limit:
            sidecar.limit_qwen_address_space(48)
            set_limit.assert_called_once_with(resource.RLIMIT_AS, (1024, 2048))
        with self.assertRaises(ValueError):
            sidecar.limit_qwen_address_space(49)
        with patch.object(sidecar.sys, "platform", "darwin"), self.assertRaises(ValueError):
            sidecar.limit_qwen_address_space(48)

    def test_fp32_uses_pinned_local_weights_without_quantization(self):
        calls = []
        model = types.SimpleNamespace(eval=lambda: "model")
        transformers = types.SimpleNamespace(
            AutoProcessor=types.SimpleNamespace(from_pretrained=lambda *a, **kw: "processor"),
            Qwen2_5_VLForConditionalGeneration=types.SimpleNamespace(
                from_pretrained=lambda *a, **kw: calls.append((a, kw)) or model))
        torch = types.SimpleNamespace(float32="float32")
        with patch.dict(sys.modules, {"torch": torch, "transformers": transformers}), \
                patch.object(sidecar, "verify_manifest", return_value={"verified": True}) as verify:
            engine = sidecar.Engines("florence", "qwen", "cpu", 1024, "fp32")
            self.assertEqual(engine.load_qwen(), ("model", "processor"))
            self.assertEqual(engine.load_qwen(), ("model", "processor"))
            verify.assert_called_once_with("qwen", "Qwen/Qwen2.5-VL-7B-Instruct", "Apache-2.0")
            self.assertEqual(calls, [(("qwen",), {"local_files_only": True, "device_map": {"": "cpu"},
                                                   "dtype": "float32", "low_cpu_mem_usage": True})])
            self.assertEqual(engine.qwen_execution_profile(), "qwen-cpu-fp32")

    def test_fp32_requires_cpu_and_unknown_profiles_fail_closed(self):
        for device, profile in (("cuda:0", "fp32"), ("cpu", "other")):
            with self.subTest(device=device, profile=profile), self.assertRaises(ValueError):
                sidecar.Engines("florence", "qwen", device, 1024, profile)
        self.assertEqual(sidecar.Engines("f", "q", "cpu", 1024).qwen_execution_profile(), "qwen-nf4")


def jpeg_with_orientation(orientation):
    from PIL import Image

    image = Image.new("RGB", (80, 60))
    colors = (
        ((0, 0, 40, 30), (255, 0, 0)),
        ((40, 0, 80, 30), (0, 255, 0)),
        ((0, 30, 40, 60), (0, 0, 255)),
        ((40, 30, 80, 60), (255, 255, 0)),
    )
    for (left, top, right, bottom), color in colors:
        for y in range(top, bottom):
            for x in range(left, right):
                image.putpixel((x, y), color)
    exif = Image.Exif()
    exif[274] = orientation
    encoded = io.BytesIO()
    image.save(encoded, format="JPEG", quality=100, subsampling=0, exif=exif)
    return encoded.getvalue()


def oriented_point(orientation, x, y, width, height):
    if orientation == 1:
        return x, y
    if orientation == 2:
        return width - 1 - x, y
    if orientation == 3:
        return width - 1 - x, height - 1 - y
    if orientation == 4:
        return x, height - 1 - y
    if orientation == 5:
        return y, x
    if orientation == 6:
        return height - 1 - y, x
    if orientation == 7:
        return height - 1 - y, width - 1 - x
    if orientation == 8:
        return y, width - 1 - x
    raise AssertionError("test orientation must be in the EXIF range")


class VisionSidecarImageOrientationTest(unittest.TestCase):
    def test_exif_orientations_one_through_eight_match_oriented_raster_contract(self):
        from PIL import Image

        sample_points = ((20, 15), (60, 15), (20, 45), (60, 45))
        width, height = 80, 60
        for orientation in range(1, 9):
            with self.subTest(orientation=orientation):
                encoded = jpeg_with_orientation(orientation)
                base = Image.open(io.BytesIO(encoded)).convert("RGB")
                actual = sidecar.decode_image(base64.b64encode(encoded).decode("ascii"))
                expected_size = (height, width) if orientation >= 5 else (width, height)
                self.assertEqual(actual.size, expected_size)
                for x, y in sample_points:
                    self.assertEqual(
                        actual.getpixel(oriented_point(orientation, x, y, width, height)),
                        base.getpixel((x, y)),
                        f"encoded pixel {(x, y)} must map through EXIF orientation {orientation}",
                    )

    def test_exif_orientation_outside_one_through_eight_fails_closed(self):
        for orientation in (0, 9):
            with self.subTest(orientation=orientation):
                encoded = jpeg_with_orientation(orientation)
                with self.assertRaisesRegex(ValueError, "invalid EXIF orientation"):
                    sidecar.decode_image(base64.b64encode(encoded).decode("ascii"))


class FakeImage:
    width = 2
    height = 2
    size = (2, 2)


class FakeEngines:
    def __init__(self):
        self.lock = threading.Lock()
        self.device = "cpu"
        self._florence = None
        self._qwen = None
        self.florence_manifest = None
        self.qwen_manifest = None
        self.entered = threading.Event()
        self.allow_return = threading.Event()
        self.hold = False
        self.calls = 0

    def device_info(self):
        return {"kind": "CPU", "name": "test", "torch": "fake"}

    def qwen_execution_profile(self):
        return "qwen-nf4"

    @staticmethod
    def _check_cancelled(cancel_event):
        if cancel_event is not None and cancel_event.is_set():
            raise sidecar.OperationCancelled()

    def _run(self):
        self.calls += 1
        self.entered.set()
        if self.hold:
            self.allow_return.wait(2)

    def analyze(self, image, tasks, max_new_tokens, cancel_event=None):
        self._run()
        return {"caption": "synthetic result"}

    def ask(self, image, question, max_new_tokens, cancel_event=None):
        self._run()
        return "synthetic answer"

    def translate(self, text, source, target, max_new_tokens, cancel_event=None):
        self._run()
        return "synthetic translation"


class FakeResponse:
    def __init__(self, status, body):
        self.status = status
        self.body = body


class VisionSidecarCancellationTest(unittest.TestCase):
    def setUp(self):
        self.engines = FakeEngines()
        self.server = sidecar.ThreadingHTTPServer(
            ("127.0.0.1", 0), sidecar.make_handler(self.engines, TOKEN))
        self.server.daemon_threads = True
        self.server_thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.server_thread.start()
        self.address = self.server.server_address
        self.image_patch = patch.object(sidecar, "decode_image", return_value=FakeImage())
        self.image_patch.start()

    def tearDown(self):
        self.engines.allow_return.set()
        self.image_patch.stop()
        self.server.shutdown()
        self.server.server_close()
        self.server_thread.join(timeout=2)

    def request(self, method, path, body=None, token=TOKEN, operation_id=None):
        connection = http.client.HTTPConnection(*self.address, timeout=3)
        headers = {"Authorization": "Bearer " + token, "Content-Type": "application/json"}
        if operation_id is not None:
            headers[sidecar.OPERATION_ID_HEADER] = operation_id
        data = None if body is None else json.dumps(body).encode("utf-8")
        connection.request(method, path, body=data, headers=headers)
        response = connection.getresponse()
        result = FakeResponse(response.status, response.read())
        connection.close()
        return result

    def test_warm_qwen_is_explicit_authenticated_cpu_only_and_source_free(self):
        path = "/v1/warmup/qwen"
        with patch.object(self.engines, "load_qwen", create=True) as load:
            self.assertEqual(self.request("GET", "/v1/health").status, 200)
            self.assertEqual(self.request("GET", path).status, 404)
            self.assertEqual(self.request("POST", path, token="wrong").status, 401)
            self.assertEqual(self.request("POST", path, self.analyze_body()).status, 400)
            self.assertEqual(self.request("POST", path + "?options=1").status, 404)
            self.engines.device = "cuda:0"
            self.assertEqual(self.request("POST", path).status, 404)
            load.assert_not_called()

    def test_warm_qwen_is_single_flight_and_does_not_block_health(self):
        path = "/v1/warmup/qwen"
        def load_qwen():
            self.engines.entered.set()
            self.engines.allow_return.wait(3)
            self.engines._qwen = object()

        results = []
        with patch.object(self.engines, "load_qwen", side_effect=load_qwen, create=True) as load:
            worker = threading.Thread(target=lambda: results.append(self.request("POST", path)))
            worker.start()
            try:
                self.assertTrue(self.engines.entered.wait(2))
                self.assertEqual(self.request("POST", path).status, 409)
                self.assertFalse(json.loads(self.request("GET", "/v1/health").body)["qwenLoaded"])
            finally:
                self.engines.allow_return.set()
                worker.join(timeout=3)
            self.assertEqual(results[0].status, 200)
            self.assertEqual(json.loads(results[0].body), {"qwenLoaded": True})
            self.assertEqual(self.request("POST", path).status, 200)
            self.assertTrue(json.loads(self.request("GET", "/v1/health").body)["qwenLoaded"])
            load.assert_called_once_with()
            self.assertEqual(self.engines.calls, 0)

    def test_warm_qwen_busy_or_failed_never_reports_success_or_leaks_failure_details(self):
        path = "/v1/warmup/qwen"
        with patch.object(self.engines, "load_qwen", side_effect=RuntimeError("private"), create=True) as load:
            with self.engines.lock:
                self.assertEqual(self.request("POST", path).status, 409)
            load.assert_not_called()
            failure = self.request("POST", path)
            self.assertEqual(failure.status, 503)
            self.assertEqual(json.loads(failure.body), {"error": "MODEL_LOAD_FAILED"})
            self.assertFalse(self.engines.lock.locked())
            self.assertFalse(json.loads(self.request("GET", "/v1/health").body)["qwenLoaded"])

    def test_warm_florence_is_authenticated_source_free_and_cpu_only(self):
        path = "/v1/warmup/florence"
        with patch.object(self.engines, "load_florence", create=True) as load:
            self.assertEqual(self.request("GET", path).status, 404)
            self.assertEqual(self.request("POST", path, token="wrong").status, 401)
            self.assertEqual(self.request("POST", path, self.analyze_body()).status, 400)
            self.assertEqual(self.request("POST", path + "?options=1").status, 404)
            self.engines.device = "cuda:0"
            self.assertEqual(self.request("POST", path).status, 404)
            load.assert_not_called()

    def test_warm_florence_is_single_flight_and_does_not_run_inference(self):
        path = "/v1/warmup/florence"
        def load_florence():
            self.engines.entered.set()
            self.engines.allow_return.wait(3)
            self.engines._florence = object()

        results = []
        with patch.object(self.engines, "load_florence", side_effect=load_florence, create=True) as load:
            worker = threading.Thread(target=lambda: results.append(self.request("POST", path)))
            worker.start()
            try:
                self.assertTrue(self.engines.entered.wait(2))
                self.assertEqual(self.request("POST", path).status, 409)
                self.assertFalse(json.loads(self.request("GET", "/v1/health").body)["floren2Loaded"])
            finally:
                self.engines.allow_return.set()
                worker.join(timeout=3)
            self.assertEqual(results[0].status, 200)
            self.assertEqual(json.loads(results[0].body), {"florenceLoaded": True})
            self.assertEqual(self.request("POST", path).status, 200)
            load.assert_called_once_with()
            self.assertEqual(self.engines.calls, 0)

    def test_warm_florence_failure_is_redacted_and_releases_lock(self):
        path = "/v1/warmup/florence"
        with patch.object(self.engines, "load_florence", side_effect=RuntimeError("private"), create=True) as load:
            with self.engines.lock:
                self.assertEqual(self.request("POST", path).status, 409)
            load.assert_not_called()
            response = self.request("POST", path)
            self.assertEqual(response.status, 503)
            self.assertEqual(json.loads(response.body), {"error": "MODEL_LOAD_FAILED"})
            self.assertFalse(self.engines.lock.locked())
            self.assertFalse(json.loads(self.request("GET", "/v1/health").body)["floren2Loaded"])

    @staticmethod
    def analyze_body():
        return {"imageBase64": "test-image", "tasks": ["caption"], "maxNewTokens": 1}

    def start_post(self, operation_id=None):
        result = {}
        done = threading.Event()

        def run():
            try:
                result["response"] = self.request(
                    "POST", "/v1/analyze", self.analyze_body(), operation_id=operation_id)
            except BaseException as failure:
                result["failure"] = failure
            finally:
                done.set()

        thread = threading.Thread(target=run, daemon=True)
        thread.start()
        return thread, done, result

    def test_cancel_requires_auth_and_never_creates_unknown_state(self):
        operation_id = str(uuid.uuid4())
        denied = self.request("DELETE", "/v1/operations/" + operation_id, token="wrong-token")
        unknown = self.request("DELETE", "/v1/operations/" + operation_id)

        self.assertEqual(denied.status, 401)
        self.assertEqual(unknown.status, 404)
        self.assertEqual(json.loads(unknown.body), {"error": "OPERATION_NOT_FOUND"})
        self.assertEqual(self.engines.calls, 0)

    def test_cancelled_active_inference_returns_no_partial_result(self):
        self.engines.hold = True
        operation_id = str(uuid.uuid4())
        _, done, result = self.start_post(operation_id)
        self.assertTrue(self.engines.entered.wait(1), "synthetic operation did not enter the engine")

        cancelled = self.request("DELETE", "/v1/operations/" + operation_id)
        self.engines.allow_return.set()

        self.assertTrue(done.wait(2), "cancelled POST did not finish")
        self.assertEqual(cancelled.status, 202)
        self.assertEqual(json.loads(cancelled.body), {"state": "CANCEL_REQUESTED"})
        response = result["response"]
        self.assertEqual(response.status, 409)
        self.assertEqual(json.loads(response.body), {"error": "OPERATION_CANCELLED"})
        self.assertNotIn("results", json.loads(response.body))

    def test_cancel_while_waiting_for_serial_engine_lock_skips_dispatch(self):
        self.engines.lock.acquire()
        operation_id = str(uuid.uuid4())
        _, done, result = self.start_post(operation_id)
        try:
            deadline = time.monotonic() + 2
            while True:
                cancellation = self.request("DELETE", "/v1/operations/" + operation_id)
                if cancellation.status == 202:
                    break
                self.assertEqual(cancellation.status, 404)
                self.assertLess(time.monotonic(), deadline, "operation was not registered before timeout")
                time.sleep(0.01)
        finally:
            self.engines.lock.release()

        self.assertTrue(done.wait(2), "cancelled lock waiter did not finish")
        response = result["response"]
        self.assertEqual(response.status, 409)
        self.assertEqual(json.loads(response.body), {"error": "OPERATION_CANCELLED"})
        self.assertEqual(self.engines.calls, 0)

    def test_duplicate_active_operation_id_is_refused_and_headerless_caller_still_works(self):
        self.engines.hold = True
        operation_id = str(uuid.uuid4())
        _, done, first = self.start_post(operation_id)
        self.assertTrue(self.engines.entered.wait(1), "first synthetic operation did not enter the engine")

        duplicate = self.request("POST", "/v1/analyze", self.analyze_body(), operation_id=operation_id)
        self.assertEqual(duplicate.status, 409)
        self.assertEqual(json.loads(duplicate.body), {"error": "OPERATION_ALREADY_ACTIVE"})
        self.request("DELETE", "/v1/operations/" + operation_id)
        self.engines.allow_return.set()
        self.assertTrue(done.wait(2))
        self.assertEqual(first["response"].status, 409)

        self.engines.hold = False
        self.engines.entered.clear()
        compatible = self.request("POST", "/v1/analyze", self.analyze_body())
        self.assertEqual(compatible.status, 200)
        self.assertEqual(json.loads(compatible.body)["results"], {"caption": "synthetic result"})

    def test_operation_id_must_be_canonical_uuid(self):
        invalid = self.request("POST", "/v1/analyze", self.analyze_body(), operation_id="NOT-A-UUID")
        self.assertEqual(invalid.status, 400)
        self.assertEqual(json.loads(invalid.body), {"error": "INVALID_OPERATION_ID"})
        self.assertEqual(self.engines.calls, 0)

    def test_transformers_criterion_observes_cancellation_between_decode_steps(self):
        class FakeInputIds:
            shape = (2, 1)
            device = "cpu"

        class FakeTorch:
            bool = object()

            @staticmethod
            def full(shape, value, dtype, device):
                return [value for _ in range(shape[0])]

        class FakeStoppingCriteria:
            pass

        class FakeStoppingCriteriaList(list):
            pass

        fake_transformers = types.SimpleNamespace(
            StoppingCriteria=FakeStoppingCriteria,
            StoppingCriteriaList=FakeStoppingCriteriaList)
        cancel_event = threading.Event()
        with patch.dict(sys.modules, {"torch": FakeTorch, "transformers": fake_transformers}):
            criteria = sidecar.Engines._stopping_criteria(cancel_event)
            self.assertEqual(criteria[0](FakeInputIds(), None), [False, False])
            cancel_event.set()
            self.assertEqual(criteria[0](FakeInputIds(), None), [True, True])

    def test_cancelled_analyze_does_not_import_torch_or_load_model(self):
        engines = sidecar.Engines("unused-florence", "unused-qwen", "cpu", 1024)
        cancel_event = threading.Event()
        cancel_event.set()
        with patch.dict(sys.modules, {"torch": None}), patch.object(engines, "load_florence") as load_model:
            with self.assertRaises(sidecar.OperationCancelled):
                engines.analyze(FakeImage(), ["caption"], 1, cancel_event)
        load_model.assert_not_called()


if __name__ == "__main__":
    unittest.main()
