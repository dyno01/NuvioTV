#!/usr/bin/env bash
# Run only on a trusted computer with gh authenticated as the repository owner.
# The signing key never enters the Git working tree.
set -euo pipefail
umask 077
repo="dyno01/NuvioTV"
dir="$HOME/.lumora-signing/tv"
key="$dir/lumora-tv.p12"
passfile="$dir/password"
for cmd in gh keytool openssl; do command -v "$cmd" >/dev/null || { echo "Missing $cmd" >&2; exit 1; }; done
gh auth status >/dev/null 2>&1 || { echo "Authenticate with gh auth login first." >&2; exit 1; }
mkdir -p "$dir"
chmod 700 "$dir"
existing="$(gh secret list --repo "$repo")"
if [[ ! -f "$key" || ! -f "$passfile" ]]; then
  if [[ -e "$key" || -e "$passfile" ]] || grep -q '^LUMORA_TV_' <<< "$existing"; then
    echo "Signing material already exists or is incomplete. Restore your original backup; refusing to rotate the key." >&2
    exit 1
  fi
  openssl rand -hex 32 > "$passfile"
  export LUMORA_TV_PASSWORD="$(cat "$passfile")"
  keytool -genkeypair -keystore "$key" -storetype PKCS12 -storepass:env LUMORA_TV_PASSWORD \
    -alias lumora-tv -keyalg RSA -keysize 3072 -validity 10000 -dname "CN=Lumora TV"
fi
export LUMORA_TV_PASSWORD="$(cat "$passfile")"
fingerprint="$(keytool -exportcert -keystore "$key" -storetype PKCS12 -alias lumora-tv -storepass:env LUMORA_TV_PASSWORD | openssl dgst -sha256 -r | awk '{print $1}')"
# Never overwrite existing remote signing secrets automatically: their values cannot be read back.
if grep -q '^LUMORA_TV_' <<< "$existing"; then
  echo "Remote signing secrets already exist. Refusing to overwrite them. Verify the original key with the owner." >&2
  exit 1
fi
openssl base64 -A -in "$key" | gh secret set LUMORA_TV_KEYSTORE_B64 --repo "$repo"
printf '%s' "$LUMORA_TV_PASSWORD" | gh secret set LUMORA_TV_KEYSTORE_PASSWORD --repo "$repo"
printf '%s' "$fingerprint" | gh secret set LUMORA_TV_CERT_SHA256 --repo "$repo"
unset LUMORA_TV_PASSWORD
echo "Permanent signing secrets configured. Back up $dir securely outside Git."
echo "Certificate SHA-256: $fingerprint"
echo "Start the Lumora verification workflow on lumora/launcher-library."
