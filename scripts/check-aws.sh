#!/usr/bin/env bash
set -euo pipefail

source "$(dirname "${BASH_SOURCE[0]}")/aws-project.sh"

failures=0
for manifest in "${services[@]}"; do
  service=${manifest%/*}
  name=${service##*/}
  if (
    cp "$service/src/"{lib,types}.emel "$work/src/" &&
      cd "$work" && emela check
  ) > "$work/check.log" 2>&1; then
    result=OK
  else
    result=FAIL
    failures=$((failures + 1))
  fi
  counts=$(awk '
    /^error(\[|:)/ { errors++ }
    /^warning(\[|:)/ { warnings++ }
    END { printf "%d errors, %d warnings", errors, warnings }
  ' "$work/check.log")
  echo "$name $result ($counts)"
  awk -v service="$name" '{ print "[" service "] " $0 }' "$work/check.log" >&2
done
echo "${#services[@]} services, $failures failures"
(( failures == 0 ))
