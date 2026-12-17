#!/usr/bin/env bash
# Feature178: deploy/bin/fetch-env.sh against a stub aws (no AWS account needed). Run: bash deploy/test/fetch-env-test.sh
# The stub prints the parameters in $stub/params as "name<TAB>value" lines, like
# "aws ssm get-parameters-by-path --output text". Each case writes to its own ECSITE_ENV_FILE.
set -uo pipefail
src=$(cd "$(dirname "$0")/../.." && pwd)
t=$(mktemp -d)
trap 'rm -rf "$t"' EXIT
mkdir -p "$t/bin"
cat > "$t/bin/aws" <<'EOF'
#!/usr/bin/env bash
cat "$STUB_PARAMS"
EOF
chmod +x "$t/bin/aws"
export PATH="$t/bin:$PATH"
fails=0
pass() { echo "PASS $1"; }
fail() { echo "FAIL $1"; fails=$((fails + 1)); }

# Every required name with a plain value; LEGAL_* in Japanese with inner spaces.
base() {
    local name
    while read -r name; do
        case $name in
            LEGAL_SHOP_NAME) printf '/ecsite/stg/env/%s\t%s\n' "$name" 'テスト商店 本店' ;;
            LEGAL_ADDRESS) printf '/ecsite/stg/env/%s\t%s\n' "$name" '東京都千代田区テスト町1-2-3 テストビル4F' ;;
            LEGAL_BUSINESS_HOURS) printf '/ecsite/stg/env/%s\t%s\n' "$name" '平日 10:00〜17:00（土日祝を除く）' ;;
            LEGAL_ENACTED_DATE) printf '/ecsite/stg/env/%s\t%s\n' "$name" '2026年12月20日' ;;
            LEGAL_CONTACT_EMAIL) printf '/ecsite/stg/env/%s\t%s\n' "$name" 'contact@example.com' ;;
            LEGAL_*) printf '/ecsite/stg/env/%s\t%s\n' "$name" 'テスト' ;;
            *) printf '/ecsite/stg/env/%s\t%s\n' "$name" 'value-1' ;;
        esac
    done < <(bash "$src/deploy/bin/fetch-env.sh" --print-required)
}

# run <case> <extra name> <extra value>: base parameters, one value replaced or added
run() {
    local case=$1 name=$2 value=$3
    base | grep -v -P "^/ecsite/stg/env/$name\t" > "$t/$case.params"
    printf '/ecsite/stg/env/%s\t%s\n' "$name" "$value" >> "$t/$case.params"
    STUB_PARAMS="$t/$case.params" ECSITE_ENV_FILE="$t/$case.env" \
        bash "$src/deploy/bin/fetch-env.sh" /ecsite/stg/env/ > "$t/$case.out" 2>&1
}

# 1. Japanese LEGAL_* values are written byte for byte
run japanese LEGAL_REPRESENTATIVE '山田 太郎'
if [[ $? -eq 0 ]] && grep -qx 'LEGAL_REPRESENTATIVE=山田 太郎' "$t/japanese.env" \
    && grep -qx 'LEGAL_BUSINESS_HOURS=平日 10:00〜17:00（土日祝を除く）' "$t/japanese.env" \
    && grep -qx 'LEGAL_SHOP_NAME=テスト商店 本店' "$t/japanese.env" \
    && grep -q '^Wrote .* (30 values)\.$' "$t/japanese.out"; then pass japanese; else fail japanese; cat "$t/japanese.out"; fi

# 2. characters with a meaning to systemd or Spring, control characters, spaces at the ends: refused, nothing written
i=0
for bad in '山田"太郎' "山田'太郎" '山田\太郎' '${SPRING_DATASOURCE_PASSWORD}' '山田`id`' ' 山田' '山田 ' $'山田\r' $'山田\x01'; do
    i=$((i + 1))
    run "bad$i" LEGAL_REPRESENTATIVE "$bad"
    if [[ $? -ne 0 ]] && grep -qx 'Value has a character that is not allowed: LEGAL_REPRESENTATIVE' "$t/bad$i.out" \
        && [[ ! -e $t/bad$i.env ]]; then pass "refused $i"; else fail "refused $i: $(printf %q "$bad")"; cat "$t/bad$i.out"; fi
done

# 3. bytes that are not UTF-8 are refused
run notutf8 LEGAL_REPRESENTATIVE "$(printf '\xe5\xb1')"
if [[ $? -ne 0 ]] && grep -q 'not allowed: LEGAL_REPRESENTATIVE' "$t/notutf8.out"; then pass notutf8; else fail notutf8; fi

# 4. other values keep the strict ASCII set: Japanese or spaces are refused there
run strict1 APP_MAIL_FROM 'ショップ <no-reply@example.com>'
if [[ $? -ne 0 ]] && grep -q 'not allowed: APP_MAIL_FROM' "$t/strict1.out"; then pass strict-japanese; else fail strict-japanese; fi
run strict2 SPRING_MAIL_PASSWORD 'abc def'
if [[ $? -ne 0 ]] && grep -q 'not allowed: SPRING_MAIL_PASSWORD' "$t/strict2.out"; then pass strict-space; else fail strict-space; fi

# 5. the check does not depend on the caller's locale
for loc in C C.UTF-8; do
    base > "$t/loc.params"
    if LC_ALL=$loc STUB_PARAMS="$t/loc.params" ECSITE_ENV_FILE="$t/loc-$loc.env" \
        bash "$src/deploy/bin/fetch-env.sh" /ecsite/stg/env/ > /dev/null 2>&1 \
        && grep -qx 'LEGAL_ENACTED_DATE=2026年12月20日' "$t/loc-$loc.env"; then pass "locale $loc"; else fail "locale $loc"; fi
done

# 6. an existing file is kept when a value is refused
printf 'OLD=1\n' > "$t/keep.env"
run keep LEGAL_PHONE '03-0000-0000"'
if [[ $(cat "$t/keep.env") == OLD=1 ]]; then pass keep-old-file; else fail keep-old-file; fi

if (( fails )); then echo "$fails FAILED"; exit 1; fi
echo "ALL PASS"
