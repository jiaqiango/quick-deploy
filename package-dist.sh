#!/usr/bin/env bash
# Build the console and its independently runnable remote plugin.
# Usage: ./package-dist.sh [-o] [-DskipTests] [other Maven options]
set -euo pipefail

PACKAGE_ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
PACKAGE_MAVEN="${MAVEN_BIN:-mvn}"
PACKAGE_DIST="$PACKAGE_ROOT/target/distribution"

"$PACKAGE_MAVEN" -f "$PACKAGE_ROOT/remote-plugin/pom.xml" "$@" package
"$PACKAGE_MAVEN" -f "$PACKAGE_ROOT/pom.xml" "$@" package

PACKAGE_APP=""
for PACKAGE_CANDIDATE in "$PACKAGE_ROOT"/target/quick-deploy-*.jar; do
  case "$PACKAGE_CANDIDATE" in
    *-sources.jar | *-javadoc.jar) continue ;;
  esac
  [ -f "$PACKAGE_CANDIDATE" ] || continue
  if [ -n "$PACKAGE_APP" ]; then
    echo "More than one console JAR found; run mvn clean before packaging." >&2
    exit 1
  fi
  PACKAGE_APP="$PACKAGE_CANDIDATE"
done
[ -n "$PACKAGE_APP" ] || { echo "Console JAR not found." >&2; exit 1; }

rm -rf -- "$PACKAGE_DIST"
mkdir -p -- "$PACKAGE_DIST/plugins"
cp -- "$PACKAGE_APP" "$PACKAGE_DIST/"
cp -- "$PACKAGE_ROOT/remote-plugin/target/quick-deploy-remote-plugin.jar" "$PACKAGE_DIST/plugins/"
mkdir -p -- "$PACKAGE_DIST/self-update"
cp -- "$PACKAGE_ROOT/self-update/start-console.sh" "$PACKAGE_ROOT/self-update/project-config.example.json" "$PACKAGE_DIST/self-update/"
cp -- "$PACKAGE_ROOT/start.sh" "$PACKAGE_DIST/start.sh"
cp -- "$PACKAGE_ROOT/README.md" "$PACKAGE_DIST/README.md"
chmod +x "$PACKAGE_DIST/start.sh" "$PACKAGE_DIST/self-update/start-console.sh"
tar -czf "$PACKAGE_ROOT/target/quick-deploy-distribution.tar.gz" -C "$PACKAGE_DIST" .
printf 'Distribution: %s\nArchive: %s\n' "$PACKAGE_DIST" "$PACKAGE_ROOT/target/quick-deploy-distribution.tar.gz"
