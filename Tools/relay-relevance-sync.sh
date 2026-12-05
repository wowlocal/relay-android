#!/usr/bin/env bash
# Relay widget relevance: copy the shared conformance files into relay-agent's test resources, with a hash check
# (relevance design §7.2: library.json and vectors/*.json live in the iOS repo beside the plugin and Hermes).
#
#   Tools/relay-relevance-sync.sh                 # copy from the default iOS checkout, verify, write SOURCE
#   Tools/relay-relevance-sync.sh --from <dir>    # <dir> = .../infra/relay-browser/relevance
#   Tools/relay-relevance-sync.sh --check         # only compare the copies with the source; exit 1 on drift
#
# The copies go to relay-agent/src/test/resources/relevance/{library.json,catalog.json,vectors/*.json}; SOURCE lists each file's
# SHA-256 (RelevanceVectorsTest re-checks them, so a hand edit fails the JVM tests). Vector files no longer in the
# source are removed. Nothing else is touched.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SRC="${RELAY_RELEVANCE_SRC:-$HOME/Developer/relay-calls-integration/ios-nav/infra/relay-browser/relevance}"
DEST="$ROOT/relay-agent/src/test/resources/relevance"
CHECK=0
while [[ $# -gt 0 ]]; do
  case "$1" in
    --from) SRC="$2"; shift 2 ;;
    --check) CHECK=1; shift ;;
    *) echo "usage: $0 [--from <dir>] [--check]" >&2; exit 2 ;;
  esac
done

[[ -d "$SRC/vectors" ]] || { echo "FAIL: no $SRC/vectors (the canonical files are not committed there yet?)" >&2; exit 1; }

sha() { shasum -a 256 "$1" | awk '{print $1}'; }

files=()
[[ -f "$SRC/library.json" ]] && files+=("library.json")
[[ -f "$SRC/catalog.json" ]] && files+=("catalog.json")
while IFS= read -r f; do files+=("vectors/$(basename "$f")"); done < <(find "$SRC/vectors" -maxdepth 1 -name '*.json' | sort)
[[ ${#files[@]} -gt 0 ]] || { echo "FAIL: nothing to copy in $SRC" >&2; exit 1; }

if [[ $CHECK -eq 1 ]]; then
  drift=0
  for f in "${files[@]}"; do
    want="$(sha "$SRC/$f")"
    have="$(grep -E "  $f\$" "$DEST/SOURCE" 2>/dev/null | awk '{print $1}' || true)"
    if [[ "$want" != "$have" ]]; then echo "drift: $f (source $want, copy ${have:-missing})"; drift=1; fi
  done
  for f in $(grep -v '^#' "$DEST/SOURCE" 2>/dev/null | awk '{print $2}'); do
    [[ -f "$SRC/$f" ]] || { echo "drift: $f is no longer in the source"; drift=1; }
  done
  [[ $drift -eq 0 ]] && echo "ok: the copies match $SRC"
  exit $drift
fi

mkdir -p "$DEST/vectors"
# Vector files that left the source (or the prototype's scratch copy) go.
for f in "$DEST"/vectors/*.json; do
  [[ -e "$f" ]] || continue
  [[ -f "$SRC/vectors/$(basename "$f")" ]] || rm -f "$f"
done
[[ -f "$SRC/library.json" ]] || rm -f "$DEST/library.json"
[[ -f "$SRC/catalog.json" ]] || rm -f "$DEST/catalog.json"

commit="$(git -C "$SRC" rev-parse --short HEAD 2>/dev/null || echo unknown)"
[[ -n "$(git -C "$SRC" status --porcelain -- . 2>/dev/null)" ]] && commit="$commit+uncommitted"
{
  echo "# Copied by Tools/relay-relevance-sync.sh from $SRC (commit $commit). Do not edit: re-run the script."
  for f in "${files[@]}"; do
    cp "$SRC/$f" "$DEST/$f"
    a="$(sha "$SRC/$f")"; b="$(sha "$DEST/$f")"
    [[ "$a" == "$b" ]] || { echo "FAIL: $f copied with a different hash" >&2; exit 1; }
    echo "$a  $f"
  done
} > "$DEST/SOURCE.tmp"
mv "$DEST/SOURCE.tmp" "$DEST/SOURCE"
echo "copied ${#files[@]} file(s) from $SRC (commit $commit):"
grep -v '^#' "$DEST/SOURCE"
