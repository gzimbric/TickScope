#!/usr/bin/env bash
# Check that every URL published by this repo still resolves.
#
# Some URLs are supposed to be unreachable and are skipped rather than reported:
#   - 127.0.0.1 / localhost   the endpoint on the reader's own server
#   - maven.apache.org/POM    an XML namespace identifier, not a link
#   - www.w3.org/             ditto
#   - www.gnu.org/licenses    intermittently rejects GitHub-hosted runners
#   - *.example               RFC 2606 reserves this for documentation
#
# Runs in CI weekly, and by hand: bash .github/scripts/check-links.sh
#
# Stays within POSIX-ish Bash 3.2 so that it also runs on a stock macOS shell; `mapfile`
# is Bash 4 only and is deliberately avoided.
set -uo pipefail

SKIP='127\.0\.0\.1|localhost|maven\.apache\.org/POM|www\.w3\.org/|www\.gnu\.org/licenses|api\.modrinth\.com/v2$|hangar\.papermc\.io/api/v1$|\.example([:/]|$)'
# Release-tag links cannot resolve while their PR runs. Once the tag exists, check them.
release_version=$(awk -F'[<>]' '/^[[:space:]]*<version>/{print $3; exit}' pom.xml)
if [[ -n "$release_version" ]] &&
   ! git ls-remote --exit-code origin "refs/tags/v$release_version" >/dev/null 2>&1; then
  release_pattern=${release_version//./\\.}
  SKIP="$SKIP|github\.com/gzimbric/TickScope/(blob|releases/tag)/v$release_pattern|raw\.githubusercontent\.com/gzimbric/TickScope/v$release_pattern"
fi
WIKI_DIR=${WIKI_DIR:-_wiki}
# Keep in step with the path filters in .github/workflows/link-check.yml. CHANGELOG.md is
# included because the release workflow publishes it verbatim as the release notes; docs and
# the alert rules because a runbook URL in a guide or an annotation rots like any other.
SEARCH_PATHS=(README.md SECURITY.md CHANGELOG.md pom.xml .github docs src/main/resources src/main/java assets/grafana assets/prometheus)

if [[ -d "$WIKI_DIR" ]]; then
  SEARCH_PATHS+=("$WIKI_DIR")
fi

URLS=()
while IFS= read -r url; do
  [[ -n "$url" ]] && URLS+=("$url")
done < <(
  grep -rhoIE --exclude-dir=.git 'https?://[^)"'"'"' <>]+' \
       "${SEARCH_PATHS[@]}" 2>/dev/null \
  | sed -e 's/[].,;:)`]*$//' -e 's/\\$//' \
  | grep -v '\$' \
  | grep -vE "$SKIP" \
  | sort -u
)

echo "Checking ${#URLS[@]} URLs"
echo

# The final status of one URL; 000 when no response arrived at all.
status() {
  local code
  # Retry: shields.io and GitHub occasionally rate-limit a burst of requests,
  # and a 429 is not a rotted link.
  code=$(curl -sSL -o /dev/null -w '%{http_code}' \
              --max-time 25 --retry 3 --retry-delay 5 --retry-all-errors \
              -A 'TickScope-link-check' "$1" 2>/dev/null) || true
  printf '%s' "${code:-000}"
}

fail=0
UNSETTLED=()
# Bash 3.2 treats an empty array as unset under `set -u`, hence the guarded expansion.
for u in ${URLS[@]+"${URLS[@]}"}; do
  code=$(status "$u")
  case "$code" in
    200|301|302|204) printf '  ok    %-4s %s\n' "$code" "$u" ;;
    # The server did not answer, or answered that it could not right now. That says nothing
    # about whether the link has rotted, so it gets a second look once the rest are done.
    000|429|5??)     printf '  later  %-4s %s\n' "$code" "$u"; UNSETTLED+=("$u") ;;
    *)               printf '  BROKEN %-4s %s\n' "$code" "$u"; fail=1 ;;
  esac
done

if (( ${#UNSETTLED[@]} )); then
  echo
  echo "Rechecking ${#UNSETTLED[@]} URLs that did not give a definite answer"
  sleep "${RECHECK_DELAY:-60}"
  for u in "${UNSETTLED[@]}"; do
    code=$(status "$u")
    case "$code" in
      200|301|302|204) printf '  ok    %-4s %s\n' "$code" "$u" ;;
      *)               printf '  BROKEN %-4s %s\n' "$code" "$u"; fail=1 ;;
    esac
  done
fi

echo
if [ "$fail" -ne 0 ]; then
  echo "One or more links are broken."
else
  echo "All links resolve."
fi

MARKDOWN_PATHS=(README.md SECURITY.md CHANGELOG.md docs)
# The wiki clone is optional when this is run by hand; the checker refuses a path that is not there.
if [[ -d "$WIKI_DIR" ]]; then
  MARKDOWN_PATHS+=("$WIKI_DIR")
fi
python3 .github/scripts/check-markdown-links.py "${MARKDOWN_PATHS[@]}" || fail=1
exit "$fail"
