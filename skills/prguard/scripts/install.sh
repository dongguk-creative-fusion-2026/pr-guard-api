#!/bin/sh
set -eu
root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
. "$root/manifest.sh"
[ "$target" = posix ] || { echo "This bundle targets $target" >&2; exit 1; }
parent="${XDG_DATA_HOME:-$HOME/.local/share}/prguard"
dir="$parent/$sha256"
mkdir -p "$parent"
if [ ! -x "$dir/prguard" ]; then
    tmp=$(mktemp -d "$parent/install.XXXXXX")
    trap 'rm -rf "$tmp"' EXIT
    if [ -n "$url" ]; then curl -fsSL "$url" -o "$tmp/cli.zip"; else cp "$root/assets/cli.zip" "$tmp/cli.zip"; fi
    python3 - "$tmp" "$sha256" <<'PY'
import hashlib, pathlib, sys, zipfile
root = pathlib.Path(sys.argv[1])
data = root / "cli.zip"
if hashlib.sha256(data.read_bytes()).hexdigest() != sys.argv[2]:
    sys.exit("PR Guard checksum mismatch")
with zipfile.ZipFile(data) as files:
    files.extractall(root / "cli")
PY
    python3 -m venv "$tmp/cli/venv"
    "$tmp/cli/venv/bin/python" -m pip install 'keyring==25.7.0' >&2
    cat > "$tmp/cli/prguard" <<'SH'
#!/bin/sh
dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
exec "$dir/venv/bin/python" "$dir/prguard.py" "$@"
SH
    chmod 700 "$tmp/cli/prguard"
    chmod 700 "$tmp"/cli/cost-engine-*
    python3 -c 'import os,sys; src,dst=sys.argv[1:]; os.rename(src,dst) if not os.path.isdir(dst) else None' "$tmp/cli" "$dir"
fi
printf '%s\n' "$dir/prguard"
