#!/usr/bin/env bash
# Checks one of Jenkins' credentials, without printing it. The Credential check job runs it
# (vars/credentialPipeline.groovy), with the credential in the environment:
#   credentials.sh github               GITHUB_USER, GITHUB_TOKEN: accepted, has the scopes
#                                       the pipelines need, and when it expires
#   credentials.sh vercel               VERCEL_TOKEN: accepted, and when it expires
#   credentials.sh database NAME        DATABASE_URL: connects (select current_user; reads no data)
#   credentials.sh neon PROJECT         NEON_API_KEY: may read the Neon project PROJECT
#   credentials.sh server REPO SITE     SERVER_KEY (a file): logs in to SITE as SERVER_USER,
#                                       checked against REPO's deploy/server/known_hosts (read
#                                       with GITHUB_TOKEN). A repository without one has no
#                                       server of its own.
# Exit 0: fine. 3: fine, but it expires within WARN_DAYS (14) days. 4: nothing to check (no
# server). 1: it doesn't work. The one line it prints goes to RESULT too.
set -euo pipefail
warn_days="${WARN_DAYS:-14}"
result="${RESULT:-/dev/null}"
scratch="$(mktemp -d)"
trap 'rm -rf "$scratch"' EXIT

say() {
  echo "$1"
  echo "$1" >"$result"
}
fail() {
  say "$1"
  exit 1
}

# curl with the token in a header that never shows on a command line. Prints the HTTP status.
call() { # token, url, then more curl options
  local token="$1" url="$2"
  shift 2
  printf 'header = "Authorization: Bearer %s"\n' "$token" |
    curl --config - --silent --max-time 30 --output "$scratch/body" --write-out '%{http_code}' "$@" "$url" || true # 000: no answer
}

# Ends with fine, or expiring soon, for a date that date(1) understands.
expires() { # what, date
  local when days
  when="$(date -d "$2" +%s)"
  days=$(((when - $(date +%s)) / 86400))
  if [ "$when" -le "$(date +%s)" ]; then
    fail "$1: expired on $(date -d "@$when" +%F)"
  elif [ "$days" -lt "$warn_days" ]; then
    say "$1: works, but expires on $(date -d "@$when" +%F), in $days days"
    exit 3
  fi
  say "$1: works, expires on $(date -d "@$when" +%F), in $days days"
}

github() {
  local status login scopes expiry missing=()
  status="$(call "$GITHUB_TOKEN" https://api.github.com/user --dump-header "$scratch/headers" \
    --header 'Accept: application/vnd.github+json')"
  [ "$status" = 200 ] || fail "GitHub token: rejected (HTTP $status)"
  login="$(jq -r '.login // "?"' "$scratch/body")"
  [ "${login,,}" = "${GITHUB_USER,,}" ] || fail "GitHub token: belongs to $login, but the credential's username is $GITHUB_USER"
  # Classic tokens list their scopes; the registry takes no other kind.
  scopes="$(sed -n 's/^x-oauth-scopes: *//Ip' "$scratch/headers" | tr -d '\r')"
  for scope in repo write:packages; do
    [[ ", $scopes," == *", $scope,"* ]] || missing+=("$scope")
  done
  [ "${#missing[@]}" -eq 0 ] || fail "GitHub token ($login): works, but lacks ${missing[*]} (it has: ${scopes:-no scopes})"
  expiry="$(sed -n 's/^github-authentication-token-expiration: *//Ip' "$scratch/headers" | tr -d '\r')"
  if [ -z "$expiry" ]; then
    say "GitHub token ($login): works, never expires"
  else
    expires "GitHub token ($login)" "$expiry"
  fi
}

vercel() {
  local status name expiry
  # "current" is the token this request was made with.
  status="$(call "$VERCEL_TOKEN" https://api.vercel.com/v5/user/tokens/current)"
  if [ "$status" = 403 ]; then # a token that may not read token details: at least, is it valid?
    status="$(call "$VERCEL_TOKEN" https://api.vercel.com/v2/user)"
    [ "$status" = 200 ] || fail "Vercel token: rejected (HTTP $status)"
    say "Vercel token: works (it may not read its own expiry date)"
    return
  fi
  [ "$status" = 200 ] || fail "Vercel token: rejected (HTTP $status)"
  name="$(jq -r '.token.name // "unnamed"' "$scratch/body")"
  expiry="$(jq -r '.token.expiresAt // empty' "$scratch/body")"
  if [ -z "$expiry" ]; then
    say "Vercel token ($name): works, never expires"
  else
    expires "Vercel token ($name)" "@$((expiry / 1000))"
  fi
}

# psql runs in the builds' Docker: the agent has no Postgres client. The URL reaches the
# container as a variable, never as an argument.
database() { # name
  local role
  if role="$(docker run --rm --env DATABASE_URL --env PGCONNECT_TIMEOUT=15 postgres:17 \
    sh -c 'psql "$DATABASE_URL" --no-psqlrc --tuples-only --no-align --command "select current_user"' 2>"$scratch/error")"; then
    say "$1: connects, as ${role}"
  else
    fail "$1: cannot connect ($(tail -1 "$scratch/error"))"
  fi
}

neon() { # project id
  local status
  status="$(call "$NEON_API_KEY" "https://console.neon.tech/api/v2/projects/$1" --header 'Accept: application/json')"
  [ "$status" = 200 ] || fail "Neon key: cannot reach project $1 (HTTP $status)"
  say "Neon key: works on project $(jq -r '.project.name // "?"' "$scratch/body") ($1)"
}

server() { # repo, site
  local status
  status="$(call "$GITHUB_TOKEN" "https://api.github.com/repos/$1/contents/deploy/server/known_hosts" \
    --header 'Accept: application/vnd.github.raw')"
  case "$status" in
    200) ;;
    404) exit 4 ;;
    *) fail "Server key on $2: could not read $1's known_hosts (HTTP $status)" ;;
  esac
  [ -s "$scratch/body" ] || exit 4
  if ssh -i "$SERVER_KEY" -o BatchMode=yes -o IdentitiesOnly=yes -o ConnectTimeout=15 \
    -o StrictHostKeyChecking=yes -o UserKnownHostsFile="$scratch/body" \
    "${SERVER_USER:-ubuntu}@$2" true 2>"$scratch/error"; then
    say "Server key on $2: logs in"
  else
    fail "Server key on $2: cannot log in ($(tail -1 "$scratch/error" | tr -d '\r'))"
  fi
}

case "${1:-}" in
  github) github ;;
  vercel) vercel ;;
  database) database "${2:?name the database}" ;;
  neon) neon "${2:?the Neon project id}" ;;
  server) server "${2:?Owner/repo}" "${3:?site}" ;;
  *) sed -n '2,14s/^# \{0,1\}//p' "$0" && exit 1 ;;
esac
