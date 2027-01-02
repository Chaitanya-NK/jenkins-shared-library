#!/usr/bin/env bash
# The shared Jenkins on your own machine:
#   jenkins.sh secrets         type in its secrets, or replace one (stored in AWS)
#   jenkins.sh import SECRET   copy the secrets of an older Jenkins, e.g. rehearsal/ci
#   jenkins.sh up              start it, or apply new settings
#   jenkins.sh stop            stop it, and keep its data
#   jenkins.sh key             print the public key that every server must know
set -euo pipefail
cd "$(dirname "$0")/.."
# shellcheck source=../settings.env
. settings.env
secrets=(JENKINS_PASSWORD JENKINS_AGENT_KEY CI_GITHUB_USER CI_GITHUB_TOKEN DEPLOY_KEY ATRIUM_VERCEL_TOKEN ATRIUM_DATABASE_URL ATRIUM_NEON_API_KEY)
if [[ "${1:-}" != with-* ]]; then
  unset "${secrets[@]}" # only the values in AWS count
fi

public_key() { # of a private key
  local file
  file="$(umask 077 && mktemp)"
  printf '%s\n' "$1" >"$file"
  ssh-keygen -y -f "$file" || return 1
  rm -f "$file"
}

new_key() {
  local folder
  folder="$(mktemp -d)"
  ssh-keygen -q -t ed25519 -N '' -C "$1" -f "$folder/key" || return 1
  cat "$folder/key"
  rm -rf "$folder"
}

enter_secrets() {
  local names=() have value
  have="$(scripts/secrets.sh list "$SECRET_ID")"
  is_new() { ! grep -qx "$1" <<<"$have"; }

  echo "Nothing shows while you type a password or a token. Enter keeps the old value."
  read -rp "Your GitHub login: " value
  if [ -n "$value" ]; then
    export CI_GITHUB_USER="$value"
    names+=(CI_GITHUB_USER)
  fi
  read -rsp "The GitHub token for Jenkins (classic, repo + write:packages): " value
  echo
  if [ -n "$value" ]; then
    export CI_GITHUB_TOKEN="$value"
    names+=(CI_GITHUB_TOKEN)
  fi
  read -rsp "A password for the Jenkins user \"admin\", 12 characters or more: " value
  echo
  if [ -n "$value" ]; then
    if [ "${#value}" -lt 12 ]; then
      echo "This password is too short. Nothing is saved." >&2
      return 1
    fi
    export JENKINS_PASSWORD="$value"
    names+=(JENKINS_PASSWORD)
  fi
  if is_new JENKINS_AGENT_KEY; then
    JENKINS_AGENT_KEY="$(new_key jenkins-agent)"
    export JENKINS_AGENT_KEY
    names+=(JENKINS_AGENT_KEY)
  fi
  if is_new DEPLOY_KEY; then
    DEPLOY_KEY="$(new_key jenkins-deploy)"
    export DEPLOY_KEY
    names+=(DEPLOY_KEY)
  fi
  read -rsp "Atrium: a Vercel token (vercel.com/account/settings/tokens, scope: its team): " value
  echo
  if [ -n "$value" ]; then
    export ATRIUM_VERCEL_TOKEN="$value"
    names+=(ATRIUM_VERCEL_TOKEN)
  fi
  if is_new ATRIUM_DATABASE_URL; then
    read -rp "Atrium: copy the database owner's connection string from atrium/prod now? [Y/n] " value
  else
    read -rp "Atrium: copy the database owner's connection string from atrium/prod again? [y/N] " value
  fi
  if [[ "$value" =~ ^[Yy] ]] || { [ -z "$value" ] && is_new ATRIUM_DATABASE_URL; }; then
    ATRIUM_DATABASE_URL="$(atrium_database_url)" || return 1
    export ATRIUM_DATABASE_URL
    names+=(ATRIUM_DATABASE_URL)
  fi
  read -rsp "Atrium: a Neon API key (project-scoped, for the atrium project): " value
  echo
  if [ -n "$value" ]; then
    export ATRIUM_NEON_API_KEY="$value"
    names+=(ATRIUM_NEON_API_KEY)
  fi
  if [ "${#names[@]}" -gt 0 ]; then
    scripts/secrets.sh push "$SECRET_ID" "${names[@]}"
  fi
}

# DATABASE_URL from Atrium's own secret, read with the same AWS sign-in as Jenkins' secrets.
atrium_database_url() {
  local config="${JENKINS_AWS_CONFIG_FILE:-}" url
  [ -z "$config" ] || export AWS_CONFIG_FILE="${config/#\~/$HOME}"
  url="$(aws --profile "${JENKINS_AWS_PROFILE:-atrium-infra}" --region "$AWS_REGION" \
    secretsmanager get-secret-value --secret-id atrium/prod --query SecretString --output text |
    jq -r '.DATABASE_URL // empty')" || true
  if [[ "$url" != postgres* ]]; then
    echo "Couldn't read DATABASE_URL from atrium/prod. Nothing is saved." >&2
    return 1
  fi
  printf '%s' "$url"
}

# Waits until Jenkins answers, logged in as admin. The password goes to curl on stdin, never on
# its command line.
jenkins_ready() {
  local url="http://localhost:${JENKINS_PORT:-18081}"
  for _ in $(seq 150); do
    if printf 'user = "admin:%s"\n' "$JENKINS_PASSWORD" | curl --config - --fail --silent --output /dev/null "$url/api/json"; then
      return 0
    fi
    sleep 2
  done
  echo "Jenkins did not answer within five minutes: docker compose -f jenkins/compose.yaml logs controller" >&2
  return 1
}

# Folders in projects.txt (and the Smoke tests job) that Jenkins doesn't show. Jenkins makes a new project's jobs while it
# is still starting, and then loads the jobs it found on disk before they existed, so the new
# ones are on disk but missing until the next start.
missing_projects() {
  local url="http://localhost:${JENKINS_PORT:-18081}" folder code
  while read -r folder _; do
    [[ -z "$folder" || "$folder" == \#* ]] && continue
    code="$(printf 'user = "admin:%s"\n' "$JENKINS_PASSWORD" |
      curl --config - --silent --output /dev/null --write-out '%{http_code}' "$url/job/$folder/api/json")"
    [ "$code" = 200 ] || echo "$folder"
  done <jenkins/projects.txt
  for folder in smoke-tests security-sweep housekeeping credential-check; do
    code="$(printf 'user = "admin:%s"\n' "$JENKINS_PASSWORD" |
      curl --config - --silent --output /dev/null --write-out '%{http_code}' "$url/job/$folder/api/json")"
    [ "$code" = 200 ] || echo "$folder"
  done
}

case "${1:-}" in
  secrets) enter_secrets ;;
  import)
    source_id="${2:?Name the secret to copy from, such as rehearsal/ci}"
    scripts/secrets.sh run "$source_id" -- scripts/jenkins.sh with-import
    ;;
  up) scripts/secrets.sh run "$SECRET_ID" -- scripts/jenkins.sh with-up ;;
  key) scripts/secrets.sh run "$SECRET_ID" -- scripts/jenkins.sh with-key ;;
  with-import)
    names=()
    for name in "${secrets[@]}"; do
      if [ -n "${!name:-}" ]; then names+=("$name"); fi
    done
    [ "${#names[@]}" -gt 0 ] || { echo "That secret has none of: ${secrets[*]}" >&2 && exit 1; }
    scripts/secrets.sh push "$SECRET_ID" "${names[@]}"
    ;;
  with-up)
    JENKINS_AGENT_PUBLIC_KEY="$(public_key "${JENKINS_AGENT_KEY:?run make secrets first}")"
    export JENKINS_AGENT_PUBLIC_KEY
    docker compose -f jenkins/compose.yaml up --build --detach --remove-orphans
    jenkins_ready
    missing="$(missing_projects)"
    if [ -n "$missing" ]; then
      echo "New in projects.txt: $(echo "$missing" | xargs). Jenkins loads them on its next start, so it restarts once."
      docker compose -f jenkins/compose.yaml restart controller
      jenkins_ready
      missing="$(missing_projects)"
      [ -z "$missing" ] || { echo "Still missing after a restart: $(echo "$missing" | xargs)" >&2 && exit 1; }
    fi
    echo "Jenkins starts at http://jenkins.localhost:${JENKINS_PORT:-18081}. The user is \"admin\"."
    ;;
  with-key) public_key "${DEPLOY_KEY:?run make secrets first}" ;;
  stop)
    docker ps --quiet --filter label=com.docker.compose.project=shared-jenkins | xargs --no-run-if-empty docker stop
    ;;
  *) sed -n '2,7s/^# \{0,1\}//p' "$0" && exit 1 ;;
esac
