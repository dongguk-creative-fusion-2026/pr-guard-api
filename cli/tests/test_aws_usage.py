import json
from argparse import Namespace
from decimal import Decimal
from pathlib import Path
import sys
import unittest
from urllib.request import Request, urlopen

ROOT = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(ROOT / "runner"), str(ROOT / "cli")]
from aws_capture import aws_endpoint, empty_usage
from aws_usage import comparison


class AwsUsageTest(unittest.TestCase):
    def test_s3_overwrite_and_seeded_object(self):
        usage = empty_usage()
        with aws_endpoint("s3", usage, {"s3Objects": {"b/seed": "abc"}}) as endpoint:
            for key, data in (("seed", b"updated"), ("new", b"a"), ("new", b"xyz")):
                with urlopen(Request(endpoint + "/b/" + key, data=data, method="PUT")):
                    pass
            with urlopen(endpoint + "/b/new") as response:
                self.assertEqual(response.read(), b"xyz")
            with urlopen(Request(endpoint + "/b/new", method="HEAD")) as response:
                self.assertEqual(response.headers["Content-Length"], "3")
        self.assertEqual((usage["s3Put"], usage["s3Get"], usage["s3Head"]), (3, 1, 1))
        self.assertEqual((usage["s3UploadedBytes"], usage["s3NewObjectBytes"]), (11, 3))

    def test_async_billing_boundaries_and_synchronous_fixture(self):
        usage = empty_usage()
        with aws_endpoint("lambda", usage, {"lambdaResponses": {"action": {"ok": True}}}) as endpoint:
            url = endpoint + "/2015-03-31/functions/action/invocations"
            for size in (262144, 262145, 327680, 327681, 1048576):
                with urlopen(Request(url, data=b"x" * size, headers={"X-Amz-Invocation-Type": "Event"})) as res:
                    self.assertEqual(res.status, 202)
            with urlopen(Request(url, data=b"{}")) as res:
                self.assertEqual(json.load(res), {"ok": True})
        self.assertEqual((usage["lambdaSync"], usage["lambdaAsync"], usage["lambdaRequestUnits"]), (1, 5, 22))

    def test_optional_compute_and_storage(self):
        args = Namespace(region="ap-northeast-2", monthly_runs=30, offline_prices=True, s3_retention_days=30,
                         lambda_memory_mb=512, lambda_base_billed_ms=100, lambda_head_billed_ms=200)
        a, b = empty_usage(), empty_usage()
        b.update(s3Put=1, s3NewObjectBytes=1024**3, lambdaSync=1, lambdaRequestUnits=1)
        report = comparison({"requestUnits": 0, "awsUsage": a}, {"requestUnits": 0, "awsUsage": b}, args)
        lines = report["services"]
        self.assertEqual(lines["SQS"]["status"], "NO_CALLS_OBSERVED")
        for service, key, quantity in [("S3", "storage", 30), ("Lambda", "duration", 3)]:
            component = lines[service]["projection"]["components"][key]
            self.assertEqual(Decimal(component["head"]["quantity"]), quantity)
        self.assertGreater(Decimal(report["monthlyDeltaUSDForCoveredCharges"]), 0)
        legacy = comparison({"requestUnits": 0}, {"requestUnits": 0, "awsUsage": b}, args)
        self.assertEqual(legacy["status"], "MISSING_EVIDENCE")
        self.assertNotIn("monthlyDeltaUSDForCoveredCharges", legacy)


if __name__ == "__main__":
    unittest.main()
