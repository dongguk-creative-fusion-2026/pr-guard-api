"""Compare SQS sends made by a repeatable scenario in two local Git revisions."""
import argparse
from decimal import Decimal, InvalidOperation
import hashlib
import io
import json
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import sys
import tarfile
from tempfile import TemporaryDirectory
from urllib.request import urlopen
from aws_usage import comparison


# The runner owns the recorder. Installed CLI bundles contain it beside this module.
if not Path(__file__).with_name("sqs_capture.py").is_file():
    sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "runner"))
from sqs_capture import capture


def git(repo, *args):
    result = subprocess.run(["git", "-C", str(repo), *args], capture_output=True)
    if result.returncode:
        raise ValueError(result.stderr.decode(errors="replace").strip())
    return result.stdout.decode().strip()


def measure(repo, commit, directory, command):
    git(repo, "clone", "--quiet", "--local", "--no-checkout", "--", str(repo), str(directory))
    git(directory, "checkout", "--quiet", "--detach", commit)
    return {"commit": commit, **capture(directory, command)}


def add_parser(commands, common):
    parser = commands.add_parser("cost", parents=[common],
                                 help="두 Git 커밋에서 SQS·S3·Lambda 사용량과 비용 비교")
    parser.add_argument("--repo", type=Path, default=Path.cwd())
    parser.add_argument("--base", required=True, help="기준 Git 커밋")
    parser.add_argument("--head", default="HEAD")
    pricing_options(parser)
    parser.add_argument("scenario", nargs=argparse.REMAINDER,
                        help="-- 뒤에 테스트 명령과 인수. 기본 .prguard/aws-cost-scenario/run.sh (기존 SQS 경로도 지원)")


def pricing_options(parser):
    parser.add_argument("--monthly-runs", type=int, help="이 시나리오의 예상 월 실행 횟수")
    pricing = parser.add_mutually_exclusive_group()
    pricing.add_argument("--usd-per-million", help="해당 리전·요금 구간의 요청 100만 단위당 USD")
    pricing.add_argument("--region", help="AWS 공개 요금표에서 Standard 큐의 리전별 구간 요금 조회")
    parser.add_argument("--offline-prices", action="store_true", help="--region과 함께 번들에 포함된 가격표 사용")
    parser.add_argument("--lambda-memory-mb", type=int, help="선택: 두 버전의 공통 Lambda 메모리(MB), x86 온디맨드")
    parser.add_argument("--lambda-base-billed-ms", type=int, help="기준 버전의 호출당 가정 청구 시간(ms)")
    parser.add_argument("--lambda-head-billed-ms", type=int, help="변경 버전의 호출당 가정 청구 시간(ms)")
    parser.add_argument("--s3-retention-days", type=int, help="선택: 실행마다 생성하는 고유 Standard 객체의 보관 일수")



def linux_container_runtime():
    if not shutil.which("docker"):
        return False
    try:
        info = subprocess.run(["docker", "info", "--format", "{{.OSType}}"], capture_output=True,
                              text=True, timeout=10)
        return info.returncode == 0 and info.stdout.strip() == "linux"
    except (OSError, subprocess.TimeoutExpired):
        return False


def docker_engine(binary):
    # Build from a closed two-file context. No project files, AWS credentials,
    # network or registry image are needed to execute a packaged quote.
    program = binary.read_bytes()
    recipe = b'FROM scratch\nCOPY --chmod=0555 engine /engine\nUSER 65532:65532\nENTRYPOINT ["/engine"]\n'
    tag = "prguard-cost-engine:" + hashlib.sha256(recipe + program).hexdigest()
    inspect = subprocess.run(["docker", "image", "inspect", "--format", "{{.Id}}", tag],
                             capture_output=True, text=True, timeout=15)
    if inspect.returncode == 0:
        image = inspect.stdout.strip()
    else:
        context = io.BytesIO()
        with tarfile.open(fileobj=context, mode="w") as bundle:
            for name, data in (("Dockerfile", recipe), ("engine", program)):
                member = tarfile.TarInfo(name)
                member.size = len(data)
                bundle.addfile(member, io.BytesIO(data))
        built = subprocess.run(["docker", "build", "--network=none", "-q", "-t", tag, "-"],
                               input=context.getvalue(), capture_output=True, timeout=90)
        if built.returncode:
            raise ValueError("Docker cost engine build failed: " + built.stderr.decode(errors="replace")[-1200:])
        image = built.stdout.decode().strip()
    if not re.fullmatch(r"sha256:[0-9a-f]{64}", image):
        raise ValueError("Docker returned an invalid cost engine image ID")
    return ["docker", "run", "--rm", "-i", "--network=none", "--read-only", "--cap-drop=ALL",
            "--security-opt=no-new-privileges", "--tmpfs", "/tmp:rw,noexec,nosuid,size=8m,mode=1777", image]


def engine_quote(region, base_units, head_units, tiers=None):
    system = {"win32": "windows", "darwin": "darwin", "linux": "linux"}.get(sys.platform)
    architecture = {"amd64": "amd64", "x86_64": "amd64", "arm64": "arm64",
                    "aarch64": "arm64"}.get(platform.machine().lower())
    native_windows = Path(__file__).with_name(f"cost-engine-windows-{architecture}.exe")
    runtime = "linux" if system == "windows" else system
    binary = Path(__file__).with_name(f"cost-engine-{runtime}-{architecture}")
    source = Path(__file__).with_name("costengine")
    if system == "windows" and native_windows.is_file():
        command, cwd = [str(native_windows)], native_windows.parent
    elif system == "windows" and (binary.is_file() or linux_container_runtime()):
        if not binary.is_file() and (source / "go.sum").is_file():
            binary = source.parents[1] / "build" / "cost-engine" / binary.name
            binary.parent.mkdir(parents=True, exist_ok=True)
            build = subprocess.run(["go", "build", "-trimpath", "-buildvcs=false", "-mod=readonly",
                                    "-o", str(binary), "."], cwd=source, capture_output=True, timeout=120,
                                   env={**os.environ, "CGO_ENABLED": "0", "GOOS": runtime, "GOARCH": architecture})
            if build.returncode:
                raise ValueError("cost engine build failed: " + build.stderr.decode(errors="replace")[-800:])
        command, cwd = docker_engine(binary), binary.parent
    elif binary.is_file():
        command, cwd = [str(binary)], binary.parent
    elif (source / "go.sum").is_file() and (source / "main.go").is_file():
        command, cwd = ["go", "run", "-mod=readonly", "."], source
    else:
        raise ValueError("CloudCostTree engine is unavailable for this platform")
    payload = {"region": region, "base": base_units, "head": head_units, "tiers": tiers}
    try:
        proc = subprocess.run(command, cwd=cwd, input=json.dumps(payload), capture_output=True,
                              encoding="utf8", timeout=120)
    except subprocess.TimeoutExpired as exc:
        raise ValueError("CloudCostTree engine timed out") from exc
    if proc.returncode:
        raise ValueError(proc.stderr.strip() or "CloudCostTree engine failed")
    result = json.loads(proc.stdout)
    base, head = Decimal(result["monthlyBaseUSD"]), Decimal(result["monthlyHeadUSD"])
    for key, amount in (("monthlyBaseUSD", base), ("monthlyHeadUSD", head), ("monthlyDeltaUSD", head-base)):
        result[key] = format(amount, ".2f") if amount == amount.quantize(Decimal(".01")) else format(amount, "f")
    return result


def regional_projection(region, base_units, head_units):
    url = f"https://pricing.us-east-1.amazonaws.com/offers/v1.0/aws/AWSQueueService/current/{region}/index.json"
    with urlopen(url, timeout=15) as response:
        catalog = json.load(response)
    tiers = []
    for sku, product in catalog["products"].items():
        attrs = product["attributes"]
        if attrs.get("queueType") != "Standard" or attrs.get("regionCode") != region:
            continue
        for offer in catalog["terms"]["OnDemand"][sku].values():
            for dim in offer["priceDimensions"].values():
                if dim["unit"] == "Requests" and not dim["appliesTo"]:
                    tiers.append((int(dim["beginRange"]), Decimal(dim["endRange"]),
                                  Decimal(dim["pricePerUnit"]["USD"])))
    tiers.sort()
    boundary = 0
    for start, end, rate in tiers:
        if start != boundary or end <= start or not rate.is_finite() or rate < 0:
            raise ValueError("unexpected regional pricing tiers")
        boundary = end
    if boundary != Decimal("Infinity"):
        raise ValueError("regional price list incomplete")

    # CloudCostTree uses the same tier structure for volume and byte ladders.
    ladder = [{"up_to_gb": 0 if end.is_infinite() else int(end), "price_per_gb": float(rate)}
              for _, end, rate in tiers]
    return {"pricingModel": "scenario-only gross standard send charges before free tier and discounts",
            "region": region, "catalogUrl": url, "publicationDate": catalog["publicationDate"],
            **engine_quote(region, base_units, head_units, ladder)}


def compare(args):
    command = args.scenario[1:] if args.scenario[:1] == ["--"] else args.scenario
    rate = validate_pricing(args)
    repo = args.repo.resolve()
    revisions = {label: git(repo, "rev-parse", "--verify", "--end-of-options", ref + "^{commit}")
                 for label, ref in (("base", args.base), ("head", args.head))}
    evidence = {"kind": "caller-supplied command"}
    if not command:
        generic = ".prguard/aws-cost-scenario"
        path = generic if any(git(repo, "ls-tree", c, "--", generic + "/run.sh") for c in revisions.values()) else ".prguard/sqs-scenario"
        trees = {}
        for label, commit in revisions.items():
            listing = git(repo, "ls-tree", commit, "--", path + "/run.sh")
            if not listing or not listing.startswith(("100644 blob ", "100755 blob ")):
                return {"status": "MISSING_EVIDENCE", "commits": revisions, "missing": label + ":" + path + "/run.sh"}
            trees[label] = git(repo, "rev-parse", commit + ":" + path)
        if trees["base"] != trees["head"]:
            return {"status": "SCENARIO_CHANGED", "commits": revisions, "scenarioTrees": trees}
        evidence = {"kind": "committed scenario", "tree": trees["base"], "path": path}
        bash = "bash"
        if sys.platform == "win32":
            git_bash = Path(shutil.which("git")).resolve().parents[1] / "bin" / "bash.exe"
            if git_bash.is_file():
                bash = str(git_bash)
        command = [bash, path + "/run.sh"]
    with TemporaryDirectory(prefix="prguard-cost-") as tmp:
        runs = {label: measure(repo, commit, Path(tmp) / label, command)
                for label, commit in revisions.items()}
    delta = runs["head"]["requestUnits"] - runs["base"]["requestUnits"]
    observed = any(run["sendCalls"] for run in runs.values())
    report = {"service": "SQS", "operation": "SendMessage", "queueType": "standard",
              "status": "MEASURED" if observed else "NO_SENDS_OBSERVED", **runs, "scenario": evidence,
              "deltaUnitsPerScenario": delta if observed else None,
              "pricingSource": "https://aws.amazon.com/sqs/pricing/"}
    if observed and args.monthly_runs is not None:
        report["projection"] = project(args, rate, runs["base"]["requestUnits"], runs["head"]["requestUnits"])
    aws = comparison(runs["base"], runs["head"], args, report.get("projection"))
    if any(aws["services"][s]["status"] == "MEASURED" for s in ("S3", "Lambda")):
        return {"service": "AWS", "status": aws["status"], "commits": revisions, "scenario": evidence,
                "awsCost": aws, "sqsCost": report}
    report["awsCost"] = aws
    return report


def validate_pricing(args):
    if args.s3_retention_days is not None and (not args.region or args.s3_retention_days < 1):
        raise ValueError("S3 storage projection needs --region and positive retention days")
    assumptions = (args.lambda_memory_mb, args.lambda_base_billed_ms, args.lambda_head_billed_ms)
    if any(v is not None for v in assumptions):
        if (not args.region or None in assumptions or not 128 <= args.lambda_memory_mb <= 10240
                or min(assumptions[1:]) < 1 or max(assumptions[1:]) > 900000):
            raise ValueError("Lambda compute needs a region, memory (128–10240 MB), and both billed durations (1–900000 ms)")
    if args.offline_prices and not args.region:
        raise ValueError("supply --region with --offline-prices")
    if args.monthly_runs is not None and args.monthly_runs < 0:
        raise ValueError("monthly-runs must be nonnegative")
    if args.region and (not re.fullmatch(r"[a-z]{2}(?:-[a-z0-9]+)+-\d+", args.region) or args.monthly_runs is None):
        raise ValueError("supply a valid AWS region together with monthly-runs")
    try:
        rate = Decimal(args.usd_per_million) if args.usd_per_million is not None else None
    except InvalidOperation as exc:
        raise ValueError("invalid USD rate") from exc
    if rate is not None and (not rate.is_finite() or rate < 0 or args.monthly_runs is None):
        raise ValueError("supply a nonnegative finite USD rate together with monthly-runs")
    return rate


def project(args, rate, base_units, head_units):
    monthly_base = base_units * args.monthly_runs
    monthly_head = head_units * args.monthly_runs
    units = monthly_head - monthly_base
    projection = {"monthlyScenarioRuns": args.monthly_runs, "monthlyDeltaUnits": units}
    try:
        if rate is not None:
            quote = engine_quote("custom", monthly_base, monthly_head,
                                 [{"up_to_gb": 0, "price_per_gb": float(rate / 1000000)}])
            projection.update(pricingModel="user-supplied flat rate", usdPerMillion=str(rate), **quote)
        elif args.region and getattr(args, "offline_prices", False):
            projection.update(pricingModel="bundled regional gross standard send prices", region=args.region,
                              **engine_quote(args.region, monthly_base, monthly_head))
        elif args.region:
            projection.update(regional_projection(args.region, monthly_base, monthly_head))
    except (OSError, KeyError, InvalidOperation, ValueError, subprocess.TimeoutExpired) as exc:
        projection.update(pricingStatus="UNAVAILABLE", pricingError=str(exc))
        if args.region:
            projection["region"] = args.region
    return projection
