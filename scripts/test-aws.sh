#!/usr/bin/env bash
set -euo pipefail

source "$(dirname "${BASH_SOURCE[0]}")/aws-project.sh"
mkdir "$work/test"
for service in sts s3; do
  echo "$service"
  cp "$generated/$service/src/"{sdk,sdk_types}.emel "$work/src/"
  cp "src/test/emela/aws/${service}_test.emel" "$work/test/sdk_test.emel"
  (cd "$work" && emela check && emela test)
done
