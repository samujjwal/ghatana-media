"""No-model tests for the frozen candidate's worker boundary."""
import concurrent.futures
import http.client
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import unittest
from types import SimpleNamespace
from unittest.mock import patch

import grounding_dino_sidecar as worker


class WorkerTest(unittest.TestCase):
    def setUp(self):
        self.fail = False
        self.entered = threading.Event()
        self.release = threading.Event()
        outer = self

        class Engine:
            def predict(self, image, label):
                outer.entered.set()
                if not outer.release.wait(5):
                    raise TimeoutError()
                if outer.fail:
                    raise RuntimeError("secret")
                return [{"label": label, "score": 0.9, "box": [0.1, 0.2, 0.4, 0.5]}]

        self.server = worker.BoundedServer(("127.0.0.1", 0),
                worker.make_handler(Engine(), "test-token", ["dog"], {"qualification": "DEV_ONLY"}))
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.decoder = patch.object(worker, "decode_image", return_value=SimpleNamespace(width=100, height=50))
        self.decoder.start()
        self.pool = concurrent.futures.ThreadPoolExecutor(max_workers=2)

    def tearDown(self):
        self.release.set()
        self.pool.shutdown(wait=True)
        self.server.shutdown()
        self.server.server_close()
        self.thread.join()
        self.decoder.stop()

    def request(self, method, path, data=None, auth=True, operation=None, headers=None):
        connection = http.client.HTTPConnection("127.0.0.1", self.server.server_port, timeout=5)
        h = {"Authorization": "Bearer test-token"} if auth else {}
        if operation:
            h["X-Ghatana-Operation-Id"] = operation
        h.update(headers or {})
        try:
            connection.request(method, path, body=json.dumps(data) if data is not None else None, headers=h)
            response = connection.getresponse()
            return response.status, json.loads(response.read())
        finally:
            connection.close()

    @staticmethod
    def payload():
        return {"imageBase64": "AA==", "tasks": ["detect"], "targetClasses": ["dog"], "maxNewTokens": 256}

    def test_pins_and_resource_failure_are_closed(self):
        worker.verify_pins()
        with patch.object(worker, "digest", return_value="wrong"):
            with self.assertRaisesRegex(ValueError, "CANDIDATE_DIGEST_MISMATCH"):
                worker.verify_pins()
        with patch("resource.getrlimit", return_value=(0, 0)):
            with self.assertRaisesRegex(ValueError, "ADDRESS_SPACE_LIMIT_UNAVAILABLE"):
                worker.apply_resource_limits()

    def test_isolated_python_startup_rejects_missing_model_before_loading(self):
        with tempfile.TemporaryDirectory() as directory:
            env = os.environ | {"GHATANA_VISION_SIDECAR_TOKEN": "test-token-longer-than-24-characters"}
            result = subprocess.run([sys.executable, "-I", str(Path(worker.__file__).resolve()),
                                     "--port", "0", "--models-root", directory],
                                    env=env, capture_output=True, text=True, timeout=10)
            self.assertNotEqual(0, result.returncode)
            self.assertIn("MODEL_FILE_SET_MISMATCH", result.stderr)

    def test_authentication_and_request_bounds(self):
        self.assertEqual(401, self.request("GET", "/v1/health", auth=False)[0])
        self.assertEqual("DEV_ONLY", self.request("GET", "/v1/health")[1]["groundingDino"]["qualification"])
        for change in ({"targetClasses": ["dog", "dog"]}, {"targetClasses": ["person"]},
                       {"tasks": ["caption"]}, {"maxNewTokens": True}, {"extra": 1}):
            self.assertEqual(400, self.request("POST", "/v1/analyze", self.payload() | change)[0])
        self.assertEqual(413, self.request("POST", "/v1/analyze", {},
                headers={"Content-Length": str(worker.MAX_BODY + 1)})[0])
        self.assertFalse(self.entered.is_set())

    def test_serialization_cancellation_and_recovery(self):
        op = "12345678-1234-1234-1234-123456789abc"
        pending = self.pool.submit(self.request, "POST", "/v1/analyze", self.payload(), True, op)
        self.assertTrue(self.entered.wait(2))
        self.assertEqual(503, self.request("POST", "/v1/analyze", self.payload())[0])
        self.assertEqual(409, self.request("POST", "/v1/analyze", self.payload(), operation=op)[0])
        self.assertTrue(self.request("DELETE", "/v1/operations/" + op)[1]["cancelRequested"])
        self.release.set()
        self.assertEqual((409, {"error": "OPERATION_CANCELLED"}), pending.result(timeout=3))
        status, body = self.request("POST", "/v1/analyze", self.payload())
        self.assertEqual(200, status)
        self.assertEqual({"width": 100, "height": 50}, body["imageSize"])

    def test_engine_failure_does_not_leak_content_and_slot_is_released(self):
        with patch.object(worker, "decode_image", side_effect=ValueError("secret")):
            status, body = self.request("POST", "/v1/analyze", self.payload())
            self.assertEqual((400, {"error": "INVALID_REQUEST"}), (status, body))
        self.release.set()
        self.fail = True
        self.assertEqual((500, {"error": "INFERENCE_FAILED"}),
                         self.request("POST", "/v1/analyze", self.payload()))
        self.fail = False
        self.assertEqual(200, self.request("POST", "/v1/analyze", self.payload())[0])


if __name__ == "__main__":
    unittest.main()
