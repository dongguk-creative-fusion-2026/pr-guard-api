"""Run the public cost command against two real commits and one fixed order."""
import argparse
import json
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory


CLI = Path(__file__).resolve().parents[1] / "prguard.py"
SCENARIO = '''
import json
import os
import sys
from urllib.request import Request, urlopen
from publisher import event_fields

order = {"summary": "s" * 60000, "details": "d" * 10000}
body = json.dumps({field: order[field] for field in event_fields})
message = {"QueueUrl": os.environ["PRGUARD_SQS_QUEUE_URL"], "MessageBody": body}
if "--sdk" in sys.argv:
    import boto3
    boto3.client("sqs").send_message(**message)
    if "--aws" in sys.argv:
        s3 = boto3.client("s3")
        fn = boto3.client("lambda")
        for field in event_fields:
            s3.put_object(Bucket="orders", Key=field, Body=order[field].encode())
            assert s3.get_object(Bucket="orders", Key=field)["Body"].read() == order[field].encode()
            fn.invoke(FunctionName="notify", InvocationType="Event", Payload=b"x" * 262145)
else:
    request = Request(os.environ["AWS_ENDPOINT_URL_SQS"], data=json.dumps(message).encode(),
                      headers={"X-Amz-Target": "AmazonSQS.SendMessage",
                               "Content-Type": "application/x-amz-json-1.0"})
    with urlopen(request, timeout=5) as response:
        assert json.load(response)["MessageId"]
'''


def demo(sdk, region, launcher=None, offline=False, aws=False):
    with TemporaryDirectory() as tmp:
        repo = Path(tmp)

        def git(*args):
            subprocess.run(["git", "-C", tmp, "-c", "user.name=Cost demo",
                            "-c", "user.email=demo@localhost", "-c", "commit.gpgSign=false",
                            *args], check=True, stdout=subprocess.DEVNULL)

        git("init", "-q")
        (repo / "scenario.py").write_text(SCENARIO, encoding="utf8")
        for fields in (["summary"], ["summary", "details"]):
            (repo / "publisher.py").write_text(f"event_fields = {fields!r}\n", encoding="utf8")
            git("add", ".")
            git("commit", "-qm", "Publish " + ", ".join(fields))
        command = [sys.executable, str(CLI)]
        if launcher:
            command = ["pwsh", "-NoProfile", "-File", str(launcher)] if launcher.suffix == ".ps1" else [str(launcher)]
        args = [*command, "cost", "--repo", tmp, "--base", "HEAD^",
                "--monthly-runs", "1000000", *(["--region", region] if region else ["--usd-per-million", "0.40"]),
                *(["--offline-prices"] if offline else []), "--", sys.executable, "scenario.py"]
        if sdk or aws:
            args.append("--sdk")
        if aws:
            args.append("--aws")
        report = json.loads(subprocess.check_output(args))
        sqs = report.get("sqsCost", report)
        assert sqs["base"]["sendCalls"] == sqs["head"]["sendCalls"] == 1
        assert sqs["base"]["requestUnits"] == 1 and sqs["head"]["requestUnits"] == 2
        assert sqs["projection"]["monthlyDeltaUnits"] == 1000000
        assert sqs["projection"]["engine"] == "CloudCostTree", sqs["projection"]
        if aws:
            services = report["awsCost"]["services"]
            assert services["S3"]["perScenario"]["s3Get"]["delta"] == 1
            assert services["Lambda"]["perScenario"]["lambdaRequestUnits"]["delta"] == 2
        if not region:
            assert sqs["projection"]["monthlyDeltaUSD"] == "0.40"
        print(json.dumps(report, indent=2))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sdk", action="store_true", help="Use installed boto3 for real SDK serialization")
    parser.add_argument("--region", help="Look up public AWS rates instead of using the fixture rate")
    parser.add_argument("--cli", type=Path, help="Use an installed PR Guard launcher")
    parser.add_argument("--offline-prices", action="store_true", help="Use the bundled regional catalog")
    parser.add_argument("--aws", action="store_true", help="Exercise SQS, S3, and Lambda with boto3")
    options = parser.parse_args()
    demo(options.sdk, options.region, options.cli, options.offline_prices, options.aws)
