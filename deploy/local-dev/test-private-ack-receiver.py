import hashlib
import hmac
import importlib.util
import json
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer
from pathlib import Path

spec = importlib.util.spec_from_file_location("private_ack", Path(__file__).with_name("private-ack-receiver.py"))
ack = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ack)


class ReceiverTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        root = Path(self.temp.name)
        self.data = root / "data"
        self.data.mkdir(mode=0o700)
        self.credential = root / "credential"
        self.signing = root / "signing"
        for path, value in ((self.credential, "test-upload-credential"), (self.signing, "test-signing-key-00001")):
            path.write_text(value)
            path.chmod(0o600)
        self.start()

    def start(self):
        receiver = ack.Receiver(self.data, "test-receiver", self.credential, self.signing)
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), receiver.handler())
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def stop(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join()

    def tearDown(self):
        self.stop()
        self.temp.cleanup()

    def request(self, part=None, offset=0, whole=b"abcdef", credential="test-upload-credential"):
        key = "a" * 64
        nonce = "b" * 32
        path = "/v1/objects/" + key
        headers = {"Authorization": "Bearer " + credential, "X-Ack-Nonce": nonce}
        if part is not None:
            path += "/parts?offset=" + str(offset)
            headers.update({"X-Part-Sha256": ack.digest(part), "X-Object-Size": str(len(whole)),
                            "X-Object-Sha256": ack.digest(whole)})
        request = urllib.request.Request("http://127.0.0.1:" + str(self.server.server_port) + path,
                                         data=part, headers=headers, method="PUT" if part is not None else "GET")
        with urllib.request.urlopen(request, timeout=5) as response:
            body = response.read()
            expected = hmac.new(self.signing.read_bytes(), body, hashlib.sha256).hexdigest()
            self.assertEqual(response.headers["X-Ack-Signature"], "v1=" + expected)
            result = json.loads(body)
            self.assertEqual((result["objectKey"], result["nonce"], result["identity"]),
                             (key, nonce, "test-receiver"))
            return result

    def test_durable_parts_replay_and_revocation(self):
        self.assertEqual(self.request()["state"], "ABSENT")
        self.assertEqual(self.request(b"abc")["nextOffset"], 3)
        self.assertEqual(self.request(b"abc")["nextOffset"], 3)
        with self.assertRaises(urllib.error.HTTPError) as failure:
            self.request(b"xyz")
        self.assertEqual(failure.exception.code, 409)
        failure.exception.close()
        self.stop()
        self.start()
        self.assertEqual(self.request()["receivedBytes"], 3)
        self.request(b"def", 3)
        complete = self.request()
        self.assertEqual((complete["state"], complete["sha256"]), ("COMPLETE", ack.digest(b"abcdef")))
        self.credential.write_text("revoked-new-credential")
        with self.assertRaises(urllib.error.HTTPError) as failure:
            self.request()
        self.assertEqual(failure.exception.code, 401)
        failure.exception.close()
        self.assertEqual(self.request(credential="revoked-new-credential")["ackId"], complete["ackId"])

    def test_wrong_final_digest_never_becomes_complete(self):
        self.request(b"abc")
        with self.assertRaises(urllib.error.HTTPError) as failure:
            self.request(b"xyz", 3)
        failure.exception.close()
        self.assertEqual(self.request()["receivedBytes"], 3)
        self.request(b"def", 3)
        self.assertEqual(self.request()["state"], "COMPLETE")


if __name__ == "__main__":
    unittest.main()
