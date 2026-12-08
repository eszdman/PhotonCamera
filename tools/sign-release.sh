#!/usr/bin/env bash
# Sign APKs in place with the PhotonCamera release certificate.
set -euo pipefail
if (( $# < 2 )); then
    echo "Usage: $0 RELEASE_KEYSTORE APK [APK ...]" >&2
    exit 2
fi
release_keystore=$1
shift
repo=$(cd "$(dirname "$0")/.." && pwd)
if [[ -z ${APKSIGNER:-} ]]; then
    sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
    if [[ -z $sdk && -r "$repo/local.properties" ]]; then
        sdk=$(sed -n 's/^sdk.dir=//p' "$repo/local.properties")
    fi
    if [[ -d "$sdk/build-tools" ]]; then
        APKSIGNER=$(find "$sdk/build-tools" -mindepth 2 -maxdepth 2 -name apksigner | sort -V | tail -1)
    fi
fi
if [[ ! -x ${APKSIGNER:-} ]]; then
    echo "Set APKSIGNER to the Android SDK apksigner executable." >&2
    exit 1
fi
if [[ -z ${KEY_STORE_PASSWORD:-} ]]; then
    read -rs -p 'Release keystore password: ' KEY_STORE_PASSWORD </dev/tty
    echo >&2
fi
if [[ -z ${KEY_PASSWORD:-} ]]; then
    read -rs -p 'Private key password (Enter for keystore password): ' KEY_PASSWORD </dev/tty
    echo >&2
    KEY_PASSWORD=${KEY_PASSWORD:-$KEY_STORE_PASSWORD}
fi
export KEY_STORE_PASSWORD KEY_PASSWORD

release_fingerprint=e723cd9bfe40ce3022e675019061607cc8ba5536804814f9f721a498c8bce8ce
for apk in "$@"; do
    [[ -f "$apk" ]] || { echo "Missing APK: $apk" >&2; exit 1; }
    signed=$(mktemp -- "$apk.XXXXXXXX")
    trap 'rm -f -- "$signed"' EXIT
    "$APKSIGNER" sign --v4-signing-enabled false \
        --ks "$release_keystore" --ks-key-alias "${ALIAS:-key0}" \
        --ks-pass env:KEY_STORE_PASSWORD --key-pass env:KEY_PASSWORD --out "$signed" "$apk"
    verification=$("$APKSIGNER" verify --verbose --print-certs "$signed")
    # Build Tools 36 labels the signer by number; 37 labels it by signature scheme.
    fingerprint=$(awk -F ' certificate SHA-256 digest: ' 'NF == 2 && $1 ~ /Signer/ {print $2}' <<< "$verification" | sort -u)
    if ! grep -Fxq 'Number of signers: 1' <<< "$verification" || [[ $fingerprint != "$release_fingerprint" ]]; then
        echo "Unexpected signing certificate for $apk. Use the PcamKey3 release key." >&2
        exit 1
    fi
    chmod --reference="$apk" "$signed"
    mv -- "$signed" "$apk"
    trap - EXIT
done
