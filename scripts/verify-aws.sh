#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

aws=f2a16bcdd62fa0e69a1c2a386c68e54150b63c9d
smithy=1.75.1
mkdir -p target
work=$(mktemp -d target/verify-aws.XXXXXXXX)
trap 'rm -rf "$work"' EXIT

# bsdtar accepts wildcard paths by default, GNU tar requires --wildcards.
pattern='*/codegen/sdk-codegen/aws-models/*'
extract=("$pattern")
if [[ $(tar --version) == *'GNU tar'* ]]; then
  extract=(--wildcards "$pattern")
fi
gh api "repos/aws/aws-sdk-go-v2/tarball/$aws" |
  tar -xz -C "$work" --strip-components 3 "${extract[@]}"
gh api "repos/smithy-lang/smithy/tarball/$smithy" | tar -xz -C "$work" --strip-components 1

mkdir "$work/traits"
for module in smithy-aws-{traits,endpoints,cloudformation-traits,iam-traits,smoke-test-model} \
              smithy-protocol-traits smithy-rules-engine smithy-smoke-test-traits smithy-waiters
do
  cp "$work/$module/src/main/resources/META-INF/smithy/"*.smithy "$work/traits/"
done

AWS_MODELS="$PWD/$work/aws-models" SMITHY_TRAITS="$PWD/$work/traits" SDK_OUTPUT="$PWD/$work/generated" \
  sbt --server --batch sdk/generate
