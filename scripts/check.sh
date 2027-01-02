#!/usr/bin/env bash
# The checks of this repository (make check, and GitHub Actions):
# shell scripts, the library's tests, and the Jenkins settings.
set -euo pipefail
cd "$(dirname "$0")/.."

echo "== Shell scripts"
shellcheck --external-sources --source-path=SCRIPTDIR scripts/*.sh resources/*.sh

echo "== Library and jobs"
groovy test/run.groovy

echo "== Jenkins settings"
python3 - <<'PY'
import yaml
with open("jenkins/jenkins.yaml") as f:
    config = yaml.safe_load(f)
for key in ("jenkins", "credentials", "unclassified", "jobs"):
    assert key in config, f"jenkins.yaml has no {key}"
ids = [next(iter(c.values()))["id"] for c in config["credentials"]["system"]["domainCredentials"][0]["credentials"]]
assert ids == ["agent", "github", "server", "vercel", "atrium-database", "neon"], ids
print("jenkins.yaml: ok")
PY
if docker compose version >/dev/null 2>&1; then
  JENKINS_PASSWORD=x JENKINS_AGENT_KEY=x CI_GITHUB_USER=x CI_GITHUB_TOKEN=x DEPLOY_KEY=x ATRIUM_VERCEL_TOKEN=x ATRIUM_DATABASE_URL=x ATRIUM_NEON_API_KEY=x JENKINS_AGENT_PUBLIC_KEY=x \
    docker compose -f jenkins/compose.yaml config --quiet
  echo "compose.yaml: ok"
fi
echo "All checks passed."
