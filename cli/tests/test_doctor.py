import sys
import unittest
import io
from pathlib import Path
from unittest.mock import Mock
from urllib.error import HTTPError

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import prguard


class DoctorTests(unittest.TestCase):
    def test_public_api_works_without_credential_store(self):
        client = prguard.Client("http://localhost:8080")
        client.store.get = Mock(side_effect=PermissionError("access denied"))
        client.request = Mock(return_value=[])
        result = prguard.doctor(client)
        self.assertEqual(result["api"], "OK")
        self.assertIsNone(result["sessionStored"])
        self.assertEqual(result["credentialStore"], "CREDENTIAL_STORE_UNAVAILABLE")
        client.request.assert_called_once_with("GET", "analyses/projects", None)

    def test_private_api_still_requires_credential_access(self):
        client = prguard.Client("http://localhost:8080")
        client.store.get = Mock(side_effect=PermissionError("access denied"))
        client.http.open = Mock(side_effect=HTTPError(
            "http://localhost:8080", 401, "Unauthorized", {}, io.BytesIO(b'{"code":"AUTH_REQUIRED"}')))
        result = prguard.doctor(client)
        self.assertEqual(result["api"], "CREDENTIAL_STORE_UNAVAILABLE")
        self.assertIsNone(result["sessionStored"])


if __name__ == "__main__":
    unittest.main()
