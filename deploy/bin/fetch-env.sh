#!/usr/bin/env bash
# Feature158-B: writes the application's environment file from SSM Parameter Store.
# Run as root on the EC2 instance:  sudo /opt/ecsite/bin/fetch-env.sh [/ecsite/stg/env/]
# Every parameter under the path becomes NAME=value in /etc/ecsite/ecsite.env (owner root, mode 600).
# Values are never printed. Allowed characters keep the file safe for systemd's EnvironmentFile;
# generate passwords with letters and digits only.
set -euo pipefail
prefix=${1:-/ecsite/stg/env/}
[[ $prefix == */ ]] || prefix=$prefix/
out=${ECSITE_ENV_FILE:-/etc/ecsite/ecsite.env}
umask 077
tmp=$(mktemp "$(dirname "$out")/.ecsite.env.XXXXXX")
trap 'rm -f "$tmp"' EXIT
aws ssm get-parameters-by-path --region ap-northeast-1 --path "$prefix" --recursive --with-decryption \
    --query 'Parameters[].[Name,Value]' --output text |
while IFS=$'\t' read -r name value; do
    key=${name#"$prefix"}
    if [[ ! $key =~ ^[A-Z][A-Z0-9_]*$ ]]; then echo "Parameter name not usable: $name" >&2; exit 1; fi
    if [[ ! $value =~ ^[A-Za-z0-9._:/@+=,?\&%-]*$ ]]; then echo "Value has a character that is not allowed: $key" >&2; exit 1; fi
    printf '%s=%s\n' "$key" "$value"
done > "$tmp"
count=$(wc -l < "$tmp")
for required in SPRING_DATASOURCE_URL SPRING_DATASOURCE_USERNAME SPRING_DATASOURCE_PASSWORD APP_BASE_URL \
        APP_MAIL_FROM PRODUCT_IMAGE_DIR PAYJP_PUBLIC_KEY PAYJP_SECRET_KEY PAYJP_WEBHOOK_TOKEN; do
    grep -q "^$required=." "$tmp" || { echo "Missing or empty: $required" >&2; exit 1; }
done
[[ $EUID -eq 0 ]] && chown root:root "$tmp"; chmod 600 "$tmp"
mv "$tmp" "$out"; trap - EXIT
echo "Wrote $out ($count values)."
