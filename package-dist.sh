#!/usr/bin/env bash
# Build the console host, its plugin bundles, and the target-node agent.
# Usage: ./package-dist.sh [-o] [-DskipTests] [other Maven options]
set -euo pipefail

PACKAGE_ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
PACKAGE_MAVEN="${MAVEN_BIN:-mvn}"
PACKAGE_DIST="$PACKAGE_ROOT/target/distribution"

"$PACKAGE_MAVEN" -f "$PACKAGE_ROOT/remote-plugin/pom.xml" "$@" package
"$PACKAGE_MAVEN" -f "$PACKAGE_ROOT/pom.xml" "$@" package

rm -rf -- "$PACKAGE_DIST"
mkdir -p -- "$PACKAGE_DIST/plugins" "$PACKAGE_DIST/bootstrap-plugins" "$PACKAGE_DIST/self-update" "$PACKAGE_DIST/scripts"
cp -- "$PACKAGE_ROOT/console-host/target/quick-deploy-console.jar" "$PACKAGE_DIST/"
cp -- "$PACKAGE_ROOT/console-api/target/quick-deploy-api-client.jar" "$PACKAGE_DIST/"
cp -- "$PACKAGE_ROOT/.agents/skills/quick-deploy/scripts/quick-deploy.ps1" "$PACKAGE_DIST/scripts/"
cp -- "$PACKAGE_ROOT/remote-plugin/target/quick-deploy-remote-plugin.jar" "$PACKAGE_DIST/plugins/"
for PACKAGE_FEATURE in deploy database git-mirror files; do
  cp -- "$PACKAGE_ROOT/$PACKAGE_FEATURE-plugin/target/$PACKAGE_FEATURE-plugin-bundle.zip" \
    "$PACKAGE_DIST/bootstrap-plugins/$PACKAGE_FEATURE.zip"
done
cp -- "$PACKAGE_ROOT/self-update/start-console.sh" "$PACKAGE_ROOT/self-update/project-config.example.json" "$PACKAGE_DIST/self-update/"
cp -- "$PACKAGE_ROOT/start.sh" "$PACKAGE_DIST/start.sh"
cp -- "$PACKAGE_ROOT/README.md" "$PACKAGE_DIST/README.md"
chmod +x "$PACKAGE_DIST/start.sh" "$PACKAGE_DIST/self-update/start-console.sh"
tar -czf "$PACKAGE_ROOT/target/quick-deploy-distribution.tar.gz" -C "$PACKAGE_DIST" .
printf 'Distribution: %s\nArchive: %s\n' "$PACKAGE_DIST" "$PACKAGE_ROOT/target/quick-deploy-distribution.tar.gz"
