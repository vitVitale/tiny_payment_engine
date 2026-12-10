#!/usr/bin/env bash
# Schema-compatibility check (specs/20-testing-strategy.md §1, specs/00-engineering-baseline.md §9 and §14 step 2):
# the component suite of the last release runs against a database migrated by this commit's Flyway scripts, so a
# migration that breaks the release still running during a rolling deploy fails CI (24/7 rule).
#
# Needs the release tags (fetch-depth: 0) and Docker for the Testcontainers suites. The last release is the newest
# v<major>.<minor>.<patch> tag, as the release job creates them; SCHEMA_COMPAT_TAG names another tag, e.g. a scratch
# tag for a dry run.
#
# Every service of the release with Flyway scripts is checked. Its integration tests start their own PostgreSQL, and
# Flyway migrates it from this checkout's scripts instead of the release's: spring.flyway.locations, as a system
# property, overrides the service's own (classpath:db/migration, plus classpath:db/migration/messaging where the
# messaging library is a dependency, 00 §9). A service of the release that has lost its migrations here fails.
#
# The release is built into a local repository of its own (with ~/.m2 as a read-only tail): it has the same
# 0.1.0-SNAPSHOT version as this checkout, and its jars must not replace this checkout's in ~/.m2 or the CI cache.
set -euo pipefail

root=$(git rev-parse --show-toplevel)
tag=${SCHEMA_COMPAT_TAG:-$(git -C "$root" tag --list 'v*' --sort=-v:refname | grep -E '^v[0-9]+\.[0-9]+\.[0-9]+$' | head -n 1 || true)}

if [ -z "$tag" ]; then
  echo "Schema-compatibility check: no release tag yet, nothing to check"
  exit 0
fi
if ! git -C "$root" rev-parse --quiet --verify "refs/tags/$tag^{commit}" > /dev/null; then
  echo "Schema-compatibility check: no tag $tag" >&2
  exit 1
fi

release=$(mktemp -d)
cleanup() {
  git -C "$root" worktree remove --force "$release" > /dev/null 2>&1 || true
  rm -rf "$release"
  git -C "$root" worktree prune
}
trap cleanup EXIT
git -C "$root" worktree add --quiet --detach "$release" "$tag"

services=()
for dir in "$release"/services/*/; do
  service=$(basename "$dir")
  if [ -d "$dir/src/main/resources/db/migration" ]; then
    services+=("$service")
  else
    echo "Schema-compatibility check: $service of $tag has no migrations, nothing to check"
  fi
done
if [ ${#services[@]} -eq 0 ]; then
  echo "Schema-compatibility check: no service of $tag has migrations, nothing to check"
  exit 0
fi

commit=$(git -C "$root" rev-parse --short HEAD)
messaging="$root/libs/messaging/src/main/resources/db/migration/messaging"
repository=(-Dmaven.repo.local="$release/.m2/repository" -Dmaven.repo.local.tail="${MAVEN_LOCAL_REPOSITORY:-$HOME/.m2/repository}")
echo "Schema-compatibility check: the component suites of $tag run on the migrations of $commit (${services[*]})"
(cd "$release" && ./mvnw -B "${repository[@]}" install -DskipTests -Djacoco.skip=true)

failed=()
for service in "${services[@]}"; do
  migrations="$root/services/$service/src/main/resources/db/migration"
  if [ ! -d "$migrations" ]; then
    echo "Schema-compatibility check: $service has no migrations in $commit" >&2
    failed+=("$service")
    continue
  fi
  locations="filesystem:$migrations"
  if grep -q '<artifactId>messaging</artifactId>' "$release/services/$service/pom.xml"; then
    locations="$locations,filesystem:$messaging"
  fi
  echo "Schema-compatibility check: $service ($locations)"
  # the unit tests too: the consumer pact tests write the pacts the stub-conformance tests of the suite read
  if ! (cd "$release" && ./mvnw -B "${repository[@]}" verify -pl "services/$service" -Djacoco.skip=true \
      "-Dspring.flyway.locations=$locations"); then
    failed+=("$service")
  fi
done

if [ ${#failed[@]} -gt 0 ]; then
  echo "Schema-compatibility check: the component suite of $tag fails on the migrations of $commit: ${failed[*]}" >&2
  exit 1
fi
echo "Schema-compatibility check: passed against $tag"
