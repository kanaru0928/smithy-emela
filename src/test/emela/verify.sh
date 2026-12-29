#!/bin/sh
set -eu
fixtures=src/test/emela
work=$(mktemp -d target/protocols.XXXXXXXX)
trap 'rm -rf "$work"' EXIT

verify_protocol() {
  mode=$1
  module=$2
  template=$3
  version=$4
  project="$work/$mode"
  mkdir -p "$project/src" "$project/test"
  cp target/generated/"$mode"/*.emel "$project/src/"
  printf 'import %s\nfn main() {}\n' "$module" > "$project/src/main.emel"
  if [ "$mode" = catalog ]; then
    cp "$fixtures/catalog_test.emel" "$project/test/"
  else
    cat "$fixtures/get_user.emel.in" "$fixtures/$template.emel.in" |
      sed "s/ServiceModule/$module/g; s/Version/$version/g" > "$project/test/protocol.emel"
  fi
  {
    cat docs/examples/users/Pome.toml
    echo '"github.com/kanaru0928/http-client-emela" = "v0.1.0"'
    echo '[external]'
    echo 'allow = ["github.com/kanaru0928/http-client-emela"]'
  } > "$project/Pome.toml"
  echo "$mode"
  (cd "$project" && emela pome install && emela check && emela test)
}

verify_protocol catalog Catalog - -
verify_protocol json_ten JsonTen aws_json 1.0
verify_protocol json_eleven JsonEleven aws_json 1.1
