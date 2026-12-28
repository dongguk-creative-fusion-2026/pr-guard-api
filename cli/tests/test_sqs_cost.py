import sys
import unittest
from collections import Counter
from argparse import Namespace
from io import BytesIO
import json
from unittest.mock import patch
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "runner"))
from sqs_capture import message_size_and_digest, summarize
from sqs_cost import engine_quote, project, regional_projection


class SendCostTest(unittest.TestCase):
    def test_round_each_call_at_exact_boundary(self):
        report = summarize(Counter({65536: 2, 65537: 1, 1: 2}))
        self.assertEqual(report["requestUnits"], 6)
        self.assertEqual(report["sendCalls"], 5)

    def test_payload_counts_utf8_and_decoded_binary(self):
        size, reply = message_size_and_digest({
            "MessageBody": "한", "MessageAttributes": {"key": {"DataType": "Binary", "BinaryValue": "AQI="}},
            "MessageSystemAttributes": {"AWSTraceHeader": {"DataType": "String", "StringValue": "ignored"}}})
        self.assertEqual(size, 3 + 3 + 6 + 2)
        self.assertIn("MD5OfMessageAttributes", reply)

    def test_over_limit(self):
        with self.assertRaises(ValueError):
            message_size_and_digest({"MessageBody": "x" * 1048577})

    def test_empty_capture(self):
        self.assertEqual(summarize(Counter())["sendCalls"], 0)

    def test_price_tier_crossing_and_decrease(self):
        def tier(start, end, rate):
            return {"unit": "Requests", "appliesTo": [], "beginRange": start, "endRange": end,
                    "pricePerUnit": {"USD": rate}}
        catalog = {"publicationDate": "fixture", "products": {"sku": {"attributes": {
            "queueType": "Standard", "regionCode": "us-east-1"}}},
            "terms": {"OnDemand": {"sku": {"offer": {"priceDimensions": {
                "first": tier(0, "100", "0.02"), "second": tier(100, "Inf", "0.01")}}}}}}
        with patch("sqs_cost.urlopen", return_value=BytesIO(json.dumps(catalog).encode())):
            result = regional_projection("us-east-1", 110, 90)
        self.assertEqual(result["monthlyDeltaUSD"], "-0.30")
        self.assertEqual(result["engineVersion"], "v0.2.50")

    def test_bundled_seoul_catalog_uses_actual_volume_tiers(self):
        quote = engine_quote("ap-northeast-2", 100_000_000_000, 100_001_000_000)
        self.assertEqual(quote["engine"], "CloudCostTree")
        self.assertEqual(quote["monthlyDeltaUSD"], "0.35")
        self.assertIn("v0.2.50", quote["catalogUrl"])

    def test_zero_volume_and_subcent_amounts(self):
        result = engine_quote("ap-northeast-2", 0, 1)
        self.assertEqual(result["monthlyBaseUSD"], "0.00")
        self.assertEqual(result["monthlyDeltaUSD"], "0.0000004")

    def test_snapshot_rejects_unknown_region(self):
        with self.assertRaisesRegex(ValueError, "no SQS snapshot"):
            engine_quote("zz-test-7", 1, 2)

    def test_price_failure_preserves_measured_units(self):
        args = Namespace(region="us-east-1", monthly_runs=150)
        with patch("sqs_cost.urlopen", side_effect=OSError("offline")):
            result = project(args, None, 3, 1)
        self.assertEqual(result["monthlyDeltaUnits"], -300)
        self.assertEqual(result["pricingStatus"], "UNAVAILABLE")
        self.assertNotIn("monthlyDeltaUSD", result)


if __name__ == "__main__":
    unittest.main()
