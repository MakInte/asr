#!/bin/sh
# Downloads the caption eval's photos (Wikimedia Commons, freely licensed: each one's author and licence is in
# cases.jsonl) into images/, and checks each against the sha256 its labels were written for. The photos aren't
# committed. A generic User-Agent; nothing about who runs it is sent.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
mkdir -p "$here/images"
python3 -I - "$here" <<'EOF'
import hashlib, json, sys, urllib.request
from pathlib import Path
here = Path(sys.argv[1])
for line in (here / "cases.jsonl").read_text().splitlines():
    c = json.loads(line)
    dest = here / "images" / c["file"]
    if not (dest.exists() and hashlib.sha256(dest.read_bytes()).hexdigest() == c["sha256"]):
        req = urllib.request.Request(c["thumb"], headers={"User-Agent": "rscribe-eval/0.1"})
        with urllib.request.urlopen(req, timeout=60) as r:
            dest.write_bytes(r.read())
    ok = hashlib.sha256(dest.read_bytes()).hexdigest() == c["sha256"]
    print(c["id"], "ok" if ok else "SHA256 DIFFERS (Commons re-rendered the thumbnail?)")
EOF
