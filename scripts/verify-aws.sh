#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

smithy=1.75.1
mkdir -p target
work=$(mktemp -d target/verify-aws.XXXXXXXX)
trap 'rm -rf "$work"' EXIT

repo=repos/aws/api-models-aws
models=2db75858fb106a3570a7f936172e785c7b2f12c1
mkdir "$work/aws-models" "$work/api-models"
gh api "$repo/tarball/$models" | tar -xz -C "$work/api-models" --strip-components 1
for file in "$work"/api-models/models/*/service/*/*.json; do
  service=${file#"$work"/api-models/models/}
  output="$work/aws-models/${service%%/*}.json"
  [[ ! -e $output ]] || { echo "Duplicate service: $output" >&2; exit 1; }
  mv "$file" "$output"
done

# These two services were removed upstream after this revision.
previous=b62fee37db08daa9e8155b8217b59c755bf40ea0
for entry in lookoutequipment/2020-12-15 proton/2020-07-20; do
  service=${entry%/*}
  version=${entry#*/}
  gh api -H 'Accept: application/vnd.github.raw+json' \
    "$repo/contents/models/$service/service/$version/$service-$version.json?ref=$previous" \
    > "$work/aws-models/$service.json"
done

gh api "repos/smithy-lang/smithy/tarball/$smithy" | tar -xz -C "$work" --strip-components 1

mkdir "$work/traits"
for module in smithy-aws-{traits,endpoints,cloudformation-traits,iam-traits,smoke-test-model} \
              smithy-protocol-traits smithy-rules-engine smithy-smoke-test-traits smithy-waiters
do
  cp "$work/$module/src/main/resources/META-INF/smithy/"*.smithy "$work/traits/"
done

AWS_MODELS="$PWD/$work/aws-models" SMITHY_TRAITS="$PWD/$work/traits" SDK_OUTPUT="$PWD/$work/generated" \
  sbt --server --batch sdk/generate
