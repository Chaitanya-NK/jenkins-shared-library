#!/usr/bin/env bash
# Reads and writes secrets in AWS Secrets Manager. Each secret is one JSON object of
# environment variables:
#   secrets.sh list SECRET             the names, never the values
#   secrets.sh push SECRET NAME...     store these variables from your shell
#   secrets.sh run SECRET -- COMMAND   run a command with the values in its environment
# SECRET is the secret of Jenkins (settings.env), or another */ci secret to copy from.
# It uses its own variables, not AWS_PROFILE, because those may belong to your employer:
#   JENKINS_AWS_PROFILE      default atrium-infra
#   JENKINS_AWS_CONFIG_FILE  optional, another AWS config file
# Both can go in .env at the root of the repository.
set -euo pipefail
# shellcheck source=../settings.env
. "$(dirname "$0")/../settings.env"
if [ -f "$(dirname "$0")/../.env" ]; then
  set -a
  # shellcheck disable=SC1091
  . "$(dirname "$0")/../.env"
  set +a
fi
if [ -n "${JENKINS_AWS_CONFIG_FILE:-}" ]; then
  export AWS_CONFIG_FILE="${JENKINS_AWS_CONFIG_FILE/#\~/$HOME}"
fi
profile="${JENKINS_AWS_PROFILE:-atrium-infra}"
aws=(aws --profile "$profile" --region "$AWS_REGION")

check_account() {
  local actual
  actual="$("${aws[@]}" sts get-caller-identity --query Account --output text 2>/dev/null)" || {
    echo "AWS does not know you. Sign in: make aws-login" >&2
    return 1
  }
  if [ "$actual" != "$AWS_ACCOUNT" ]; then
    echo "This is AWS account $actual, not $AWS_ACCOUNT. Nothing was read or changed." >&2
    return 1
  fi
}

current() { # the JSON object, or {} when nothing is stored yet
  "${aws[@]}" secretsmanager get-secret-value --secret-id "$1" --query SecretString --output text 2>/dev/null || echo '{}'
}

store() { # secret, JSON (written through a private file, never on the command line)
  local file
  file="$(umask 077 && mktemp)"
  printf '%s' "$2" >"$file"
  if "${aws[@]}" secretsmanager describe-secret --secret-id "$1" >/dev/null 2>&1; then
    "${aws[@]}" secretsmanager put-secret-value --secret-id "$1" --secret-string "file://$file" >/dev/null
  else
    "${aws[@]}" secretsmanager create-secret --name "$1" \
      --description "Secrets of the shared Jenkins (Chaitanya-NK/jenkins-shared-library)" \
      --secret-string "file://$file" >/dev/null
    echo "Created the secret $1."
  fi
  rm -f "$file"
}

command="${1:-}"
secret="${2:-}"
case "$command" in
  list | run)
    [[ "$secret" =~ ^[a-z0-9-]+/ci$ ]] || { echo "Name a */ci secret, such as $SECRET_ID." >&2 && exit 1; }
    check_account
    ;;
  push)
    [ "$secret" = "$SECRET_ID" ] || { echo "Only $SECRET_ID is written here." >&2 && exit 1; }
    check_account
    ;;
  *) sed -n '2,11s/^# \{0,1\}//p' "$0" && exit 1 ;;
esac
shift 2

case "$command" in
  list) current "$secret" | jq -r 'keys[]' ;;
  push)
    json="$(current "$secret")"
    for name in "$@"; do
      [ -n "${!name:-}" ] || { echo "$name has no value in this shell." >&2 && exit 1; }
      json="$(jq --arg k "$name" --arg v "${!name}" '.[$k] = $v' <<<"$json")"
    done
    store "$secret" "$json"
    echo "Saved: $*"
    ;;
  run)
    [ "${1:-}" = -- ] && shift
    while IFS= read -r -d '' pair; do
      name="${pair%%=*}"
      if [ -n "${!name:-}" ]; then
        echo "$name is set in your shell, so that value wins." >&2
      else
        export "${pair?}"
      fi
    done < <(current "$secret" | jq -j 'to_entries[] | "\(.key)=\(.value)\u0000"')
    exec "$@"
    ;;
esac
