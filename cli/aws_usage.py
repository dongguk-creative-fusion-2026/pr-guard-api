"""Price the observed AWS operations at regional on-demand list rates."""
from decimal import Decimal
from functools import lru_cache
import json
import re
from pathlib import Path
from urllib.request import urlopen


GROUPS = {
    "S3": ("AmazonS3", {"put": "S3-API-Tier1", "read": "S3-API-Tier2", "storage": None}),
    "Lambda": ("AWSLambda", {"request": "AWS-Lambda-Requests", "duration": "AWS-Lambda-Duration"}),
}


@lru_cache(maxsize=96)
def public_rates(service, region):
    code, groups = GROUPS[service]
    url = f"https://pricing.us-east-1.amazonaws.com/offers/v1.0/aws/{code}/current/{region}/index.json"
    with urlopen(url, timeout=20) as response:
        catalog = json.load(response)
    rates = {}
    for key, group in groups.items():
        rows = []
        for sku, product in catalog["products"].items():
            attrs = product["attributes"]
            if attrs.get("regionCode") != region or attrs.get("group") != group or attrs["usagetype"].startswith("Global-"):
                continue
            meter = {"put": "Requests-Tier1", "read": "Requests-Tier2", "request": "Request",
                     "duration": "Lambda-GB-Second", "storage": "TimedStorage-ByteHrs"}[key]
            if not re.fullmatch(r"(?:[A-Z0-9]+-)?" + meter, attrs["usagetype"]):
                continue
            if key == "storage" and attrs.get("volumeType") != "Standard":
                continue
            dims = [v for offer in catalog["terms"]["OnDemand"].get(sku, {}).values()
                    for v in offer["priceDimensions"].values() if not v.get("appliesTo")]
            rows.extend((int(v["beginRange"]), v["endRange"], v["pricePerUnit"]["USD"]) for v in dims)
        boundary = Decimal(0)
        for start, end, price in sorted(rows):
            if start != boundary or Decimal(end) <= start or Decimal(price) < 0:
                raise ValueError(f"ambiguous {region} {service} {key} rate")
            boundary = Decimal(end)
        if boundary != Decimal("Infinity"):
            raise ValueError(f"missing {region} {service} {key} rate")
        rates[key] = sorted(rows)
    return {"publicationDate": catalog["publicationDate"], "catalogUrl": url, "rates": rates}


def charge(quantity, ladder):
    return sum(max(0, min(quantity, Decimal(end)) - start) * Decimal(price) for start, end, price in ladder)


def price_service(service, base, head, args):
    if args.offline_prices:
        snapshot = json.loads(Path(__file__).with_name("aws-request-prices.json").read_text(encoding="utf8"))
        data = snapshot[args.region][service]
    else:
        data = public_rates(service, args.region)
    qty = args.monthly_runs
    costs = {}
    components = {}
    for side, use in (("Base", base), ("Head", head)):
        meters = {}
        if service == "S3":
            meters.update(put=use["s3Put"] * qty, read=(use["s3Get"] + use["s3Head"]) * qty)
            if args.s3_retention_days is not None:
                meters["storage"] = Decimal(use["s3NewObjectBytes"]) * qty * args.s3_retention_days / (30 * 1024**3)
        else:
            meters["request"] = use["lambdaRequestUnits"] * qty
            if args.lambda_memory_mb is not None:
                ms = getattr(args, f"lambda_{side.lower()}_billed_ms")
                meters["duration"] = Decimal(use["lambdaSync"] + use["lambdaAsync"]) * qty * args.lambda_memory_mb * ms / 1024000
        costs[side] = Decimal(0)
        for key, quantity in meters.items():
            amount = charge(quantity, data["rates"][key])
            unit = {"duration": "GB-second", "storage": "GB-month"}.get(key, "request")
            row = components.setdefault(key, {"unit": unit})
            row[side.lower()] = {"quantity": str(quantity), "USD": str(amount)}
            costs[side] += amount
    result = {"monthlyBaseUSD": str(costs["Base"]), "monthlyHeadUSD": str(costs["Head"]),
              "monthlyDeltaUSD": str(costs["Head"] - costs["Base"]), "region": args.region,
              "monthlyScenarioRuns": qty, "catalogUrl": data["catalogUrl"], "publicationDate": data["publicationDate"],
              "components": components, "rateSource": "bundled AWS Price List" if args.offline_prices else "AWS Price List"}
    if service == "Lambda" and args.lambda_memory_mb is not None:
        result["computeAssumptions"] = {"architecture": "x86_64", "memoryMB": args.lambda_memory_mb,
            "baseBilledMsPerInvoke": args.lambda_base_billed_ms, "headBilledMsPerInvoke": args.lambda_head_billed_ms}
    if service == "S3" and args.s3_retention_days is not None:
        result["storageAssumptions"] = {"retentionDays": args.s3_retention_days, "daysPerMonth": 30,
            "model": "steady state; each run creates distinct new Standard objects; no versioning"}
    return result


def comparison(base, head, args, sqs_projection=None):
    lines = {}
    total = Decimal(0)
    complete = True
    for service, keys in (("SQS", ("requestUnits",)), ("S3", ("s3Put", "s3Get", "s3Head", "s3UploadedBytes", "s3NewObjectBytes")),
                          ("Lambda", ("lambdaSync", "lambdaAsync", "lambdaRequestUnits"))):
        a, b = (base, head) if service == "SQS" else (base.get("awsUsage"), head.get("awsUsage"))
        if a is None or b is None:
            lines[service] = {"status": "MISSING_EVIDENCE"}
            complete = False
            continue
        counts = {k: {"base": a[k], "head": b[k], "delta": b[k] - a[k]} for k in keys}
        observed = any(a[k] or b[k] for k in keys)
        line = {"status": "MEASURED" if observed else "NO_CALLS_OBSERVED", "perScenario": counts}
        lines[service] = line
        if not observed:
            continue
        if service == "S3":
            line["coverage"] = "Standard PutObject, GetObject, HeadObject requests" + (
                " and assumed new-object retention" if args.s3_retention_days is not None else "; storage retention unmeasured")
        if service == "Lambda":
            line["coverage"] = ("Invoke requests and assumed x86 on-demand execution duration"
                                if args.lambda_memory_mb is not None else "Invoke requests only; execution duration unmeasured")
        if service == "SQS" and sqs_projection:
            line["projection"] = sqs_projection
        elif service != "SQS" and args.region and args.monthly_runs is not None:
            try:
                line["projection"] = price_service(service, a, b, args)
            except (KeyError, ValueError, OSError, ArithmeticError) as exc:
                line["projection"] = {"pricingStatus": "UNAVAILABLE", "pricingError": str(exc)}
        money = line.get("projection", {}).get("monthlyDeltaUSD")
        if money is None:
            complete = False
        else:
            total += Decimal(money)
    measured = any(x["status"] == "MEASURED" for x in lines.values())
    missing = any(x["status"] == "MISSING_EVIDENCE" for x in lines.values())
    result = {"status": "MEASURED" if measured else ("MISSING_EVIDENCE" if missing else "NO_CALLS_OBSERVED"), "services": lines}
    if complete and measured:
        result["monthlyDeltaUSDForCoveredCharges"] = str(total)
    return result
