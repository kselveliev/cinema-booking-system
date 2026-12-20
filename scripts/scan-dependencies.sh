#!/usr/bin/env bash
# Dependency vulnerability scan: Maven resolves the real dependency graph into a CycloneDX SBOM (all modules,
# including test scope), and OSV-Scanner checks it. Scanning pom.xml files directly is incomplete for this
# repository: OSV cannot resolve the internal SNAPSHOT module 'common', so it silently skips transitive dependencies.
set -euo pipefail
cd "$(dirname "$0")/.."
./mvnw -q -B org.cyclonedx:cyclonedx-maven-plugin:2.9.3:makeAggregateBom \
  -DoutputFormat=json -DoutputName=bom.cdx -DincludeTestScope=true
docker run --rm -v "$PWD:/src:ro" ghcr.io/google/osv-scanner:v2.8.0 \
  scan source --config /src/osv-scanner.toml -L /src/target/bom.cdx.json
