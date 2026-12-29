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
  if [ "$template" = - ]; then
    cp "$fixtures/${mode}_test.emel" "$project/test/"
  else
    cat "$fixtures/get_user.emel.in" "$fixtures/$template.emel.in" |
      sed "s/ServiceModule/$module/g; s/Style/$version/g" > "$project/test/protocol.emel"
  fi
  {
    cat docs/examples/users/Pome.toml
    echo '"github.com/kanaru0928/http-client-emela" = "v0.1.0"'
    case "$template" in
      xml) echo '"github.com/kanaru0928/xml-emela" = "v0.2.1"' ;;
      cbor) echo '"github.com/kanaru0928/cbor-emela" = "v0.1.0"' ;;
    esac
    echo '[external]'
    echo 'allow = ["github.com/kanaru0928/http-client-emela"]'
  } > "$project/Pome.toml"
  echo "$mode"
  (cd "$project" && emela pome install && emela check && emela test)
}

verify_protocol catalog Catalog - -
verify_protocol bearer Catalog - -
verify_protocol json_ten JsonTen aws_json 1.0
verify_protocol json_eleven JsonEleven aws_json 1.1
verify_protocol rest_xml_users RestXmlUsers xml rest
verify_protocol aws_query_users AwsQueryUsers xml aws
verify_protocol ec2_query_users Ec2QueryUsers xml ec2
verify_protocol cbor_users CborUsers cbor -

project="$work/store"
mkdir -p "$project/src" "$project/test"
cp target/generated/binary_store/*.emel target/generated/xml_store/*.emel target/generated/catalog/*.emel "$project/src/"
cp "$fixtures/echo.emel" "$project/src/main.emel"
cp "$fixtures/store_test.emel" "$project/test/"
sed '/^\[external\]/i\
"github.com/kanaru0928/xml-emela" = "v0.2.1"
' "$work/cbor_users/Pome.toml" > "$project/Pome.toml"
(cd "$project" && emela pome install && emela check && emela test)
node "$fixtures/echo.mjs" "$project"

if [ -n "${AWS_EMELA_RUNTIME:-}" ]; then
  runtime=$(cd "$AWS_EMELA_RUNTIME" && pwd)
  project="$work/sts"
  mkdir -p "$project/src" "$project/test"
  cp target/generated/sts/*.emel "$project/src/"
  cp "$fixtures/sts_test.emel" "$project/test/"
  printf 'import Sts\nfn main() {}\n' > "$project/src/main.emel"
  cat docs/examples/users/Pome.toml > "$project/Pome.toml"
  cat >> "$project/Pome.toml" <<TOML
"github.com/kanaru0928/http-client-emela" = "v0.1.0"
"github.com/kanaru0928/xml-emela" = "v0.2.1"
"github.com/kanaru0928/aws-emela-runtime" = "v0.1.0"

[replace]
"github.com/kanaru0928/aws-emela-runtime" = { path = "$runtime" }
"github.com/kanaru0928/aws-emela-runtime/sigv4" = { path = "$runtime/sigv4" }

[external]
allow = ["github.com/kanaru0928/aws-emela-runtime/sigv4", "github.com/kanaru0928/http-client-emela"]
TOML
  (cd "$project" && emela pome install && emela check && emela test)
fi
