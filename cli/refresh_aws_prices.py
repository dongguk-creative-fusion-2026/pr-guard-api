"""Refresh the regional S3/Lambda rate snapshot used by --offline-prices."""
from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
from aws_usage import GROUPS, public_rates

if __name__ == "__main__":
    cli = Path(__file__).resolve().parent
    regions = json.loads((cli / "costengine/sqs-catalog.json").read_text(encoding="utf8"))["regions"]
    def fetch(region):
        return region, {service: public_rates(service, region) for service in GROUPS}
    with ThreadPoolExecutor(max_workers=8) as pool:
        catalog = dict(pool.map(fetch, regions))
    target = cli / "aws-request-prices.json"
    temporary = target.with_suffix(".tmp")
    temporary.write_text(json.dumps(catalog, indent=2) + "\n", encoding="utf8")
    temporary.replace(target)
