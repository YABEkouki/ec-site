#!/usr/bin/env bash
# Feature158-B: writes the application's environment file from SSM Parameter Store.
# Run as root on the EC2 instance:  sudo /opt/ecsite/bin/fetch-env.sh [/ecsite/stg/env/]   (release.sh runs it on every install)
# Every parameter under the path becomes NAME=value in /etc/ecsite/ecsite.env (owner root, mode 600).
# Values are never printed. Allowed characters keep the file safe for systemd's EnvironmentFile;
# generate passwords with letters and digits only.
set -euo pipefail
# Feature169: every value the runbooks create (aws-staging.md 5.1, aws-staging-domain.md 5; LEGAL_* Feature173). The scheduled-processing
# switches (*_ENABLED) are optional: absent means off. All missing names are listed at once.
# Feature175: "fetch-env.sh --print-required" prints these names and does nothing else (release.sh checks SSM with it).
required=(
    SPRING_DATASOURCE_URL SPRING_DATASOURCE_USERNAME SPRING_DATASOURCE_PASSWORD PRODUCT_IMAGE_DIR
    WAREHOUSE_FILE_OUTPUT_DIR WAREHOUSE_FILE_WORK_DIR PAYJP_PUBLIC_KEY PAYJP_SECRET_KEY PAYJP_WEBHOOK_TOKEN
    PAYJP_CUSTOMER_ID_PREFIX PAYJP_CAPTURECONNECTION_CONNECTIONID PAYJP_CAPTURECONNECTION_PROVIDERACCOUNTREF
    PAYJP_CAPTURECONNECTION_MODE PAYJP_CAPTURECONNECTION_APIORIGIN PAYMENT_AUDIT_HANDLING_HMAC_KEY
    PAYMENT_AUDIT_MANUAL_RESEND_HMAC_KEY APP_BASE_URL APP_MAIL_FROM SPRING_MAIL_HOST SPRING_MAIL_PORT
    SPRING_MAIL_USERNAME SPRING_MAIL_PASSWORD LEGAL_SHOP_NAME LEGAL_SELLER_NAME LEGAL_REPRESENTATIVE
    LEGAL_ADDRESS LEGAL_PHONE LEGAL_BUSINESS_HOURS LEGAL_CONTACT_EMAIL LEGAL_ENACTED_DATE
)
if [[ ${1:-} == --print-required ]]; then printf '%s\n' "${required[@]}"; exit 0; fi
# Feature178: LEGAL_* are display text (Japanese, spaces). systemd's EnvironmentFile takes the rest of the line
# literally except quotes and backslashes, and Spring would resolve ${...}, so those characters, control
# characters and spaces at either end are refused; the value must be valid UTF-8. Every other value keeps the
# strict ASCII set below.
value_allowed() {
    local key=$1 value=$2 LC_ALL=C
    if [[ $key != LEGAL_* ]]; then
        [[ $value =~ ^[A-Za-z0-9._:/@+=,?\&%-]*$ ]]
        return
    fi
    [[ ! $value =~ [[:cntrl:]\"\'\\\$\`] && $value != [[:space:]]* && $value != *[[:space:]] ]] || return 1
    printf '%s' "$value" | iconv -f UTF-8 -t UTF-8 > /dev/null 2>&1
}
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
    if ! value_allowed "$key" "$value"; then echo "Value has a character that is not allowed: $key" >&2; exit 1; fi
    printf '%s=%s\n' "$key" "$value"
done > "$tmp"
count=$(wc -l < "$tmp")
missing=()
for name in "${required[@]}"; do
    grep -q "^$name=." "$tmp" || missing+=("$name")
done
if (( ${#missing[@]} )); then echo "Missing or empty: ${missing[*]}" >&2; exit 1; fi
[[ $EUID -eq 0 ]] && chown root:root "$tmp"; chmod 600 "$tmp"
mv "$tmp" "$out"; trap - EXIT
echo "Wrote $out ($count values)."
