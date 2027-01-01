#!/usr/bin/env bash
# Frees disk on the build agent. The Housekeeping job runs it (vars/housekeepingPipeline.groovy);
# everything it removes comes back by itself when a build needs it again, only slower once.
#   Workspaces   folders of jobs not used for KEEP_DAYS days (deleted branches, old jobs)
#   Temporary    files in /ci/tmp (SHARED/tmp) older than a day, left by builds that were stopped
#   Docker       in the builds' own Docker engine: stopped containers, images no container
#                uses that are older than 7 days, build cache unused for 7 days, unused
#                networks and anonymous volumes
#   pnpm         packages in the shared store that no project uses any more
# With DRY_RUN=true it only shows what it would remove. It writes one line about the result
# to SUMMARY, for the run's description.
set -euo pipefail
dry="${DRY_RUN:-false}"
days="${KEEP_DAYS:-14}"
workspaces="${WORKSPACES:?the folder of all job workspaces}"
current="${CURRENT_WORKSPACE:?the workspace of this job}"
summary="${SUMMARY:-/dev/null}"
shared="${SHARED:-/ci}" # the volume the agent shares with the builds' Docker: temp files, caches

section() { printf '\n== %s\n' "$1"; }
available() { df --output=avail --block-size=1 "$shared" | tail -1 | tr -d ' '; }
human() { numfmt --to=iec-i --suffix=B "$1"; }

# When a folder was last used: the newest of itself and what's directly in it. Every checkout
# writes to .git, so that counts too (a folder without one, such as job@tmp, is fine). Faster
# than looking at every file.
last_used() {
  { find "$1" "$1/.git" -maxdepth 1 -printf '%T@\n' 2>/dev/null || true; } | sort -n | tail -1 | cut -d. -f1
}

remove() {
  if [ "$dry" != true ]; then
    rm -rf -- "$1" 2>/dev/null || echo "   could not remove all of $1 (files made inside a container)"
  fi
}

before="$(available)"
section "Disk before"
df -h "$shared"
docker system df

section "Workspaces unused for $days days"
cutoff=$(($(date +%s) - days * 86400))
old_workspaces=0
for folder in "$workspaces"/*; do
  [ -d "$folder" ] || continue
  # Never this job's own workspace, nor its @tmp, @script or @libs folders.
  case "$folder" in "$current" | "$current"@*) continue ;; esac
  used="$(last_used "$folder")"
  if [ "${used:-0}" -lt "$cutoff" ]; then
    printf '%8s  %s (last used %s)\n' "$(du -sh "$folder" 2>/dev/null | cut -f1)" "${folder##*/}" "$(date -d "@${used:-0}" +%F)"
    remove "$folder"
    old_workspaces=$((old_workspaces + 1))
  fi
done
[ "$old_workspaces" -gt 0 ] || echo "None."

section "Temporary files older than a day"
old_temp=0
while IFS= read -r -d '' entry; do
  printf '%8s  %s\n' "$(du -sh "$entry" 2>/dev/null | cut -f1)" "${entry##*/}"
  remove "$entry"
  old_temp=$((old_temp + 1))
done < <(find "$shared/tmp" -mindepth 1 -maxdepth 1 -mtime +0 -print0)
[ "$old_temp" -gt 0 ] || echo "None."

section "Docker"
if [ "$dry" = true ]; then
  echo "Would remove stopped containers, images no container uses that are older than 7 days,"
  echo "build cache unused for 7 days, unused networks and anonymous volumes. What Docker could"
  echo "give back is its RECLAIMABLE column above; these rules keep the newest of it."
else
  docker container prune --force --filter until=24h
  docker image prune --all --force --filter until=168h
  docker builder prune --force --filter until=168h
  docker network prune --force --filter until=24h
  docker volume prune --force
fi

section "pnpm store"
if [ "$dry" = true ]; then
  echo "Would remove packages that no project uses any more."
else
  pnpm store prune
fi

after="$(available)"
section "Disk after"
df -h "$shared"
if [ "$dry" = true ]; then
  line="Dry run: would remove ${old_workspaces} old workspaces and ${old_temp} temporary files, and clean up Docker and pnpm. Nothing was removed; $(human "$after") free."
else
  freed=$((after > before ? after - before : 0))
  line="Freed $(human "$freed"): ${old_workspaces} old workspaces, ${old_temp} temporary files, Docker and pnpm. $(human "$after") free now."
fi
echo
echo "$line"
echo "$line" >"$summary"
