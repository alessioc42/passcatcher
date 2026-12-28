#!/usr/bin/env bash
# Publish the signed APK before Cloudflare sees the new download link on main.
set -euo pipefail
cd "$(dirname "$0")/.."
fail() { echo "ERROR: $*" >&2; exit 1; }
[[ $# == 1 && $1 =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || fail "Usage: ./scripts/publish.sh X.Y.Z"
version=$1
tag="v$version"
repo=alessioc42/passcatcher
apk="PassCatcher-$version-release.apk"
site=website/src/release.json

[[ $(git branch --show-current) == main ]] || fail "Publish from main."
[[ -z $(git status --porcelain) ]] || fail "Commit pending changes before publishing."
[[ $(gh repo view --json nameWithOwner --jq .nameWithOwner) == "$repo" ]] || fail "Unexpected GitHub repository."
case "$(git remote get-url --push origin)" in
  "https://github.com/$repo.git"|"https://github.com/$repo"|"git@github.com:$repo.git") ;;
  *) fail "Unexpected origin push URL." ;;
esac
: "${PASSCATCHER_KEYSTORE:?Set the release signing environment first}"
: "${PASSCATCHER_EXPECTED_CERT_SHA256:?Set the expected signing fingerprint}"
git fetch origin main
git merge-base --is-ancestor origin/main HEAD || fail "Local main is behind origin/main."
remote_tag=$(git ls-remote origin "refs/tags/$tag")
if [[ -n $remote_tag && ${remote_tag%%[[:space:]]*} != "$(git rev-parse HEAD)" ]]; then
  fail "$tag already exists at another commit."
fi

python3 scripts/bump_version.py "$version"
./scripts/release.sh
(cd website && npm ci && npm run build)
sha=$(sha256sum "dist/release/$apk" | cut -d' ' -f1)
url="https://github.com/$repo/releases/download/$tag/$apk"
for value in "$url" "$sha" "$PASSCATCHER_EXPECTED_CERT_SHA256"; do
  grep -Fqi "$value" website/dist/index.html || fail "Website verification failed for $value"
done

git add src/main/AndroidManifest.xml src/main/java/dev/alessioc42/passcatcher/AppVersion.java \
  README.md CAPABILITIES.md AGENTS.md "$site"
git diff --cached --check
if ! git diff --cached --quiet; then
  code=$(node -p "require('./$site').versionCode")
  git commit -m "Release $tag (versionCode $code)"
fi
[[ -z $(git status --porcelain) ]] || fail "Unexpected changes during release."
if ! git show-ref --verify --quiet "refs/tags/$tag"; then
  git tag "$tag"
fi
[[ $(git rev-parse "$tag^{commit}") == "$(git rev-parse HEAD)" ]] || fail "Tag differs from HEAD."
git push origin "refs/tags/$tag"

# A retry can verify an already published asset but must never overwrite it.
if ! gh release view "$tag" --repo "$repo" >/dev/null 2>&1; then
  notes=${RELEASE_NOTES_FILE:-}
  options=(--generate-notes --notes "APK SHA-256: $sha")
  if [[ -n $notes ]]; then options=(--notes-file "$notes"); fi
  gh release create "$tag" "dist/release/$apk" --repo "$repo" --verify-tag --latest \
    --title "PassCatcher $tag" "${options[@]}"
fi
download=$(mktemp)
trap 'rm -f "$download"' EXIT
curl -fsSL --proto '=https' --retry 5 --retry-all-errors --max-time 60 "$url" -o "$download"
echo "$sha  $download" | sha256sum --check
git push origin HEAD:refs/heads/main
