#!/usr/bin/env bash
set -euo pipefail

# Contoh pakai:
#   bash publish-update.sh update.domainkamu.com 211039 2.11.39 /root/apk-release "Perbaikan fitur & update MyXL"

DOMAIN="${1:-}"
VERSION_CODE="${2:-}"
VERSION_NAME="${3:-}"
APK_SOURCE="${4:-}"
CHANGELOG="${5:-Pembaruan aplikasi Rzk Store.}"
FORCE_UPDATE="${6:-false}"
WEB_ROOT="/var/www/rzk-updates"

if [[ -z "$DOMAIN" || -z "$VERSION_CODE" || -z "$VERSION_NAME" || -z "$APK_SOURCE" ]]; then
    echo "Usage: $0 <domain> <versionCode> <versionName> <apk-file-or-dir> [changelog] [forceUpdate:true|false]"
    exit 1
fi

mkdir -p "$WEB_ROOT"

if [[ -f "$APK_SOURCE" ]]; then
    DEST_NAME="rzkstore-${VERSION_NAME}.apk"
    cp -f "$APK_SOURCE" "${WEB_ROOT}/${DEST_NAME}"
    SHA=$(sha256sum "${WEB_ROOT}/${DEST_NAME}" | awk '{print $1}')

    python3 - <<PY > "${WEB_ROOT}/version.json.tmp"
import json
data = {
    "versionCode": int("${VERSION_CODE}"),
    "versionName": "${VERSION_NAME}",
    "apkUrl": "https://${DOMAIN}/${DEST_NAME}",
    "sha256": "${SHA}",
    "changelog": """${CHANGELOG}""",
    "forceUpdate": "${FORCE_UPDATE}".lower() == "true",
}
print(json.dumps(data, indent=2))
PY
elif [[ -d "$APK_SOURCE" ]]; then
    APKS_JSON="{}"
    UNIVERSAL_URL=""
    UNIVERSAL_SHA=""
    declare -A ABIS=(
        ["arm64-v8a"]="arm64-v8a"
        ["armeabi-v7a"]="armeabi-v7a"
        ["x86_64"]="x86_64"
        ["x86"]="x86"
        ["universal"]="universal"
    )
    ITEMS=""
    for abi in "${!ABIS[@]}"; do
        MATCH=$(find "$APK_SOURCE" -maxdepth 1 -type f -name "*-${abi}-*.apk" | head -n 1 || true)
        if [[ -n "$MATCH" ]]; then
            DEST_NAME="rzkstore-${VERSION_NAME}-${abi}.apk"
            cp -f "$MATCH" "${WEB_ROOT}/${DEST_NAME}"
            SHA=$(sha256sum "${WEB_ROOT}/${DEST_NAME}" | awk '{print $1}')
            ITEMS+="${abi}|https://${DOMAIN}/${DEST_NAME}|${SHA}"$'\n'
            if [[ "$abi" == "universal" ]]; then
                UNIVERSAL_URL="https://${DOMAIN}/${DEST_NAME}"
                UNIVERSAL_SHA="$SHA"
            fi
        fi
    done

    if [[ -z "$ITEMS" ]]; then
        echo "Tidak ditemukan file *-<abi>-*.apk di $APK_SOURCE"
        exit 1
    fi

    ITEMS_ENV="$ITEMS" python3 - <<PY > "${WEB_ROOT}/version.json.tmp"
import json, os
apks = {}
fallback_url = "${UNIVERSAL_URL}"
fallback_sha = "${UNIVERSAL_SHA}"
for line in os.environ["ITEMS_ENV"].strip().splitlines():
    abi, url, sha = line.split("|", 2)
    apks[abi] = {"url": url, "sha256": sha}
    if not fallback_url:
        fallback_url = url
        fallback_sha = sha

data = {
    "versionCode": int("${VERSION_CODE}"),
    "versionName": "${VERSION_NAME}",
    "apkUrl": fallback_url,
    "sha256": fallback_sha,
    "apks": apks,
    "changelog": """${CHANGELOG}""",
    "forceUpdate": "${FORCE_UPDATE}".lower() == "true",
}
print(json.dumps(data, indent=2))
PY
else
    echo "Path tidak ditemukan: $APK_SOURCE"
    exit 1
fi

chown -R www-data:www-data "$WEB_ROOT"
mv -f "${WEB_ROOT}/version.json.tmp" "${WEB_ROOT}/version.json"
chmod 644 "${WEB_ROOT}/version.json" "${WEB_ROOT}"/*.apk 2>/dev/null || true

echo "Published v${VERSION_NAME} (${VERSION_CODE}) -> https://${DOMAIN}/version.json"
