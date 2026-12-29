#!/bin/sh
set -eu

example=docs/examples/users
work=$(mktemp -d target/verify.XXXXXXXX)
trap 'rm -rf "$work"' EXIT

for mode in contract http; do
  project="$work/$mode"
  mkdir -p "$project/src"
  cp "$example/src/main.emel" target/generated/"$mode"/user_service*.emel "$project/src/"
  (
    cat "$example/Pome.toml"
    if [ "$mode" = http ]; then
      echo '"github.com/kanaru0928/http-client-emela" = "v0.1.0"'
      echo '[external]'
      echo 'allow = ["github.com/kanaru0928/http-client-emela"]'
      mkdir "$project/test"
      cp "$example/client_test.emel" "$project/test/"
    fi
  ) > "$project/Pome.toml"
  (cd "$project" && emela pome install && emela check && emela test)
done
