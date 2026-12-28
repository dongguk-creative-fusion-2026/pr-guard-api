"""Build a compact API-to-meter index from the regional AWS Price List Bulk API."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import csv
from decimal import Decimal
import io
import json
from pathlib import Path
import re
from urllib.error import HTTPError
from urllib.request import urlopen

ROOT = Path(__file__).resolve().parents[1]
ORIGIN = "https://pricing.us-east-1.amazonaws.com"
INDEX = ORIGIN + "/offers/v1.0/aws/index.json"
# SDK endpoint names that differ from AWS billing service codes.
ALIASES = {"elbv2":"AWSELB","kms":"awskms", "sqs":"AWSQueueService", "servicediscovery":"AWSCloudMap",
           "logs":"AmazonCloudWatch", "bedrockruntime":"AmazonBedrockService",
           "ssm":"AWSSystemsManager","appconfigdata":"AWSSystemsManager","geomaps":"AmazonLocationService",
           "geoplaces":"AmazonLocationService","georoutes":"AmazonLocationService","location":"AmazonLocationService",
           "stepfunctions":"AmazonStates", "events":"AWSEvents", "ce":"AWSCostExplorer"}
# Billing sometimes groups APIs under a shared usage type instead of naming the operation.
# These are meter identifiers, never prices. Match the entire regional usage type.
METERS = {
    "ce":dict.fromkeys(["GetCostAndUsage","GetCostForecast","GetDimensionValues","GetTags"],"APIRequest"),
    "ssm":dict.fromkeys(["GetOpsItem","DescribeOpsItems","UpdateOpsItem"],"OC-API-Requests-Tier1"),
    "appconfigdata":{"GetLatestConfiguration":"AppConfig-Requests"},
    "s3": {"PutObject":"Requests-Tier1", "GetObject":"Requests-Tier2","HeadObject":"Requests-Tier2"},
    "lambda":{"Invoke":"Request"}, "sqs":{"SendMessage":"Requests-RBP"},
    "sns":{"Publish":"Requests-Tier1"}, "kms":{"GenerateDataKey":"KMS-Requests"},
    "secretsmanager":dict.fromkeys(["GetSecretValue","DescribeSecret","ListSecrets","ListSecretVersionIds"],
                                  "AWSSecretsManagerAPIRequest"),
    "servicediscovery":{"DiscoverInstances":"Cloud-Map-API-Calls",
                        "DiscoverInstancesRevision":"Cloud-Map-DIR-API-Calls"},
}
CALL_UNITS = {"request","requests","api request","api requests","api calls","apicall","cloudmapapicall","configuration requests"}

def compact(s):
    return re.sub("[^a-z0-9]", "", s.lower())

def capacity_meter(row,service):
    if row["Unit"]!="Hrs" or row.get("Location Type")!="AWS Region":
        return None
    usage = re.sub(r"^[A-Z]+[0-9]+-", "", row["usageType"])
    kind = row.get("Instance Type","")
    if service=="ec2":
        if usage=="NatGateway-Hours" and row["operation"]=="NatGateway":
            return "CreateNatGateway · Zonal NAT"
        if usage=="BoxUsage:"+kind and row["operation"]=="RunInstances" and row["Tenancy"]=="Shared" and row["Operating System"]=="Linux":
            return f"RunInstances · {kind} · Linux/UNIX 공용 온디맨드 기준"
    if service=="rds":
        engine={"PostgreSQL":"postgres","MySQL":"mysql","MariaDB":"mariadb"}.get(row.get("Database Engine"))
        mode=row.get("Deployment Option")
        if engine and (mode,usage) in {("Single-AZ","InstanceUsage:"+kind),("Multi-AZ","Multi-AZUsage:"+kind)}:
            return f"CreateDBInstance · {kind} · {engine} · {mode}"
    return None

def extract(stream, ops, service, region):
    reader = csv.reader(stream)
    metadata = {}
    for header in reader:
        if header and header[0] == "SKU":
            break
        if len(header) == 2:
            metadata[header[0]] = header[1]
    else:
        raise ValueError("missing AWS CSV header")
    by_op = {}
    units = set()
    selectors = METERS.get(service,{})
    recurring = {}
    for values in reader:
        r = dict(zip(header,values))
        if (r.get("TermType") != "OnDemand" or r.get("Currency") != "USD"
                or r.get("Region Code") != region or r["usageType"].startswith("Global-")):
            continue
        unit = r["Unit"]
        units.add(unit)
        operation = r.get("operation","")
        resource = capacity_meter(r,service) if service in {"ec2","rds"} else None
        if service=="secretsmanager" and unit=="Secrets" and re.fullmatch(r"(?:[A-Z0-9]+-)?AWSSecretsManager-Secrets",r["usageType"]):
            resource = "StoredSecret"
        if service=="elbv2" and unit=="Hrs" and operation=="LoadBalancing:Application" and re.fullmatch(r"(?:[A-Z]+[0-9]+-)?LoadBalancerUsage",r["usageType"]):
            resource = "ApplicationLoadBalancer"
        if resource and Decimal(r["StartingRange"])==0 and r["EndingRange"]=="Inf":
            recurring.setdefault(resource,[]).append({"rate":r["PricePerUnit"],"rateCode":r["RateCode"],"unit":unit})
        if service in {"ec2","rds"}:
            continue
        matches = {operation} if operation in ops and not selectors else set()
        for op, meter in selectors.items():
            if re.fullmatch(r"(?:[A-Z0-9]+-|"+re.escape(region)+r"-)?"+re.escape(meter),r["usageType"]):
                matches.add(op)
        for op in matches:
            by_op.setdefault(op,{}).setdefault(r["SKU"],[]).append(r)
    result = {}
    for op, skus in by_op.items():
        dims = [d for rows in skus.values() for d in rows]
        entry = {"skuCount":len(skus),"units":sorted({d["Unit"] for d in dims})}
        if len(skus)==1 and all(d["Unit"].lower() in CALL_UNITS for d in dims):
            paid = [d for d in dims if Decimal(d["PricePerUnit"])>0]
            if paid and all(d.get("PricePerUnit") and Decimal(d["PricePerUnit"]) >= 0 for d in dims):
                first = min(paid,key=lambda d:Decimal(d["StartingRange"]))
                # Publish the gross first paid tier. The consumer checks the upper bound.
                entry.update(price=first["PricePerUnit"],end=first["EndingRange"],sku=first["SKU"],
                             rateCode=first["RateCode"],usage=first["usageType"])
        result[op]=entry
    return {"date":metadata["Publication Date"],"version":metadata["Version"],"units":sorted(units),"operations":result,
            "recurring":{name:rates[0] for name,rates in recurring.items() if len(rates)==1}}

def build(region, sdk, index):
    names = {compact(re.sub("^(Amazon|AWS)", "", name, flags=re.I)):name for name in index}
    jobs = [(compact(s), ALIASES.get(compact(s), names.get(compact(s))), set(ops)) for s,ops in sdk.items()]
    def fetch(job):
        service, code, ops = job
        if not code or code not in index:
            return service,None
        if code=="AmazonSageMaker":
            return service,{"offer":code,"units":[],"operations":{}}
        base = f"{ORIGIN}/offers/v1.0/aws/{code}/"
        try:
            with urlopen(base+f"current/{region}/index.csv",timeout=45) as response:
                data=extract(io.TextIOWrapper(response,encoding="utf-8-sig",newline=""),ops,service,region)
        except HTTPError as e:
            if e.code == 404: return service,None
            raise
        data.update(offer=code,url=base+f"{data['version']}/{region}/index.csv")
        return service,data
    with ThreadPoolExecutor(max_workers=10) as pool:
        return {s:d for s,d in pool.map(fetch,jobs) if d}

if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("--region", default="us-east-1")
    parser.add_argument("--sdk",type=Path,default=ROOT/"src/main/resources/aws-operations.json")
    parser.add_argument("--output",type=Path,required=True)
    args=parser.parse_args()
    if not re.fullmatch("[a-z]{2}(?:-[a-z0-9]+)+-[0-9]+",args.region): parser.error("invalid region")
    with urlopen(INDEX,timeout=30) as res: index=json.load(res)["offers"]
    data=build(args.region,json.loads(args.sdk.read_text()),index)
    tmp=args.output.with_suffix(".tmp")
    tmp.write_text(json.dumps({"region":args.region,"services":data},ensure_ascii=False,separators=(",",":")),encoding="utf8")
    tmp.replace(args.output)
    print(args.region,len(data),"offers",sum("price" in op for v in data.values() for op in v["operations"].values()),"priced operations")
