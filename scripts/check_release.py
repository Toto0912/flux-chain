#!/usr/bin/env python3
import json
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET

root = Path(__file__).resolve().parents[1]
version = (root / "VERSION").read_text(encoding="utf-8").strip()
if not (re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+(?:-[0-9A-Za-z.-]+)?", version)):
    raise SystemExit("Invalid release version")
if not ((root / "vite-frontend/pnpm-lock.yaml").is_file()):
    raise SystemExit("Missing frontend dependency lockfile")
package = json.loads((root / "vite-frontend/package.json").read_text(encoding="utf-8"))
if not (package["version"] == version):
    raise SystemExit("Frontend and application versions differ")
pom = ET.parse(root / "springboot-backend/pom.xml").getroot()
if not (pom.find("{http://maven.apache.org/POM/4.0.0}version").text == version):
    raise SystemExit("Backend and application versions differ")
for name in ["panel_install.sh", "install.sh"]:
    if not (f'RELEASE_VERSION="{version}"' in (root / name).read_text(encoding="utf-8")):
        raise SystemExit("Installer version differs: " + name)
if not (f'nodeAgentVersion = "{version}"' in (root / "go-gost/version.go").read_text(encoding="utf-8")):
    raise SystemExit("Node version differs")
if not (f'FluxChain v{version}' in (root / "springboot-backend/src/main/resources/banner.txt").read_text(encoding="utf-8")):
    raise SystemExit("Backend banner version differs")
for name in ["docker-compose-v4.yml", "docker-compose-v6.yml"]:
    text = (root / name).read_text(encoding="utf-8")
    for component in ["backend", "frontend"]:
        if not (f'ghcr.io/toto0912/flux-chain-{component}:{version}' in text):
            raise SystemExit("Compose version differs: " + name)
if not (f'/releases/download/v{version}/install.sh' in (root / "springboot-backend/src/main/java/com/admin/service/impl/NodeServiceImpl.java").read_text(encoding="utf-8")):
    raise SystemExit("Node installer URL version differs")
if len(sys.argv) > 1:
    if not (sys.argv[1] == "v" + version):
        raise SystemExit("Tag and application versions differ")
print("PASS release version consistency:", version)
