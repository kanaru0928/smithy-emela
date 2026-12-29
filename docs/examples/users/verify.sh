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

# Separate projects can each expose a Weather module with a different contract.
for mode in data recursive collision; do
  project="$work/$mode"
  mkdir -p "$project/src"
  cp "$example/Pome.toml" "$work/contract/Pome.lock" "$project/"
  cp target/generated/"$mode"/*.emel "$project/src/"
  printf 'import Weather\nimport WeatherTypes\nfn main() {}\n' > "$project/src/main.emel"
  emela check "$project"
done

project="$work/combined"
mkdir -p "$project/src"
cp "$example/Pome.toml" "$work/contract/Pome.lock" "$project/"
for mode in contract admin alternate combined; do
  cp target/generated/"$mode"/*.emel "$project/src/"
done
cat > "$project/src/main.emel" <<'EMELA'
import Account
import AccountTypes
import AdminAccount
import AdminAccountTypes
import UserService
import AdminUsers
import Alternate

fn main() {
  shop = AccountTypes.Status(shop: "shop")
  admin = AdminAccountTypes.Status(admin: "admin")
  assert(shop.shop != admin.admin)
}
EMELA
emela check "$project"
emela run "$project"

cp target/generated/weather/*.emel "$work/http/src/"
printf 'import Weather\n' > "$work/http/src/probe.emel"
emela check "$work/http"
