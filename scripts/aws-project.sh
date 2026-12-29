# Shared temporary Emela project for check-aws.sh and test-aws.sh.
if [[ $# != 1 || ! -d $1 ]]; then
  echo "Usage: AWS_EMELA_RUNTIME=<runtime> $0 <generated-sdk-directory>" >&2
  exit 2
fi
generated=$(cd "$1" && pwd)
runtime=$(cd "${AWS_EMELA_RUNTIME:?Set AWS_EMELA_RUNTIME to the local aws-emela-runtime directory}" && pwd)
cd "$(dirname "${BASH_SOURCE[0]}")/.." || exit 1
shopt -s nullglob
services=("$generated"/*/)
if (( ${#services[@]} == 0 )); then
  echo "No SDK directories in $generated" >&2
  exit 2
fi

mkdir -p target
work=$(mktemp -d target/aws-project.XXXXXXXX)
trap 'rm -rf "$work"' EXIT
mkdir "$work/src"
printf 'import Sdk\nfn main() {}\n' > "$work/src/main.emel"
cp docs/examples/users/Pome.toml "$work/Pome.toml"
cat >> "$work/Pome.toml" <<TOML
"github.com/kanaru0928/http-client-emela" = "v0.1.0"
"github.com/kanaru0928/xml-emela" = "v0.2.1"
"github.com/kanaru0928/cbor-emela" = "v0.1.0"
"github.com/kanaru0928/aws-emela-runtime" = "v0.1.0"

[replace]
"github.com/kanaru0928/aws-emela-runtime" = { path = "$runtime" }
"github.com/kanaru0928/aws-emela-runtime/sigv4" = { path = "$runtime/sigv4" }

[external]
allow = ["github.com/kanaru0928/aws-emela-runtime/sigv4", "github.com/kanaru0928/http-client-emela"]
TOML
(cd "$work" && emela pome install)
