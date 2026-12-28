"""Regenerate the service/operation index from an installed Apache-2.0 botocore."""
import gzip
import json
from pathlib import Path
import botocore

root = Path(botocore.__file__).parent / "data"
catalog = {}
for service in sorted(root.iterdir()):
    models = sorted(service.glob("*/service-2.json*"))
    if models:
        path = models[-1]
        read = gzip.open if path.suffix == ".gz" else open
        with read(path, "rt", encoding="utf8") as source:
            catalog[service.name] = sorted(json.load(source)["operations"])
out = Path(__file__).resolve().parents[1] / "src/main/resources/aws-operations.json"
out.write_text(json.dumps(catalog, separators=(",", ":"), sort_keys=True), encoding="utf8")
print(botocore.__version__, len(catalog))
