# AWS のステージング環境を作る手順書（後半：ドメインを使う部分）

Feature158-B。前半（`docs/operations/aws-staging.md`）の続き。ドメインの Route 53 への移管が終わってから行う。

- 前半の 7 章の確かめが済んでいること（DB の確認がすべて `ok`、`fetch-env.sh` が `Missing or empty:` で、後半で作る値の名前だけを出して止まる）。
- この環境は**ステージング**。PAY.JP は**テストモード**のキーを使う。
- 読み替え：`<domain>` は移管したドメイン。ステージングのホスト名は **`staging.ecsite.<domain>`**、メールの送信元は **`no-reply@<domain>`**。
- アプリは **EC2 の 1 台で、1 つだけ**動かす。2 つ同時に起動しない。理由は 2 つある：定期処理が二重に動くこと、起動時に前のプロセスが残した「実行中」の監査を閉じる処理（158-B2）が、1 つだけで動いている前提で作ってあること。
- パスワード、キー、トークンは、前半と同じく Parameter Store にだけ置く。

## 0. 前半を作ったあとに変わったこと

### 0.1 DB のタイムゾーン（Feature161）

前半を作ったときは、パラメーターグループの `timezone` を UTC のままにした。手で入った psql も日本時間で動くように、変える。

1. 「RDS」→「パラメータグループ」→ `ecsite-stg-pg17` →「編集」→ `timezone` を検索して **`Asia/Tokyo`** にして保存。再起動は要らない。
2. 数分待ってから、新しいリポジトリの `deploy/sql/check-database.sql` を前半の 7.1 のとおり置き直して実行する。`default_time_zone` が `ok`（`time_zone` が `Asia/Tokyo`）で、ほかもすべて `ok` であること。

### 0.2 販売者の情報（Feature173）

Feature173 からの jar は、特定商取引法の表記などに出す販売者の情報（`LEGAL_` で始まる 8 つ）がないと起動しない。**その jar を入れる前に**、5 章の表の `LEGAL_*` を Parameter Store に作る。そのあとは `deploy/bin/release.sh staging install <コミット>`（Feature175 以降のコミット）が、新しい `fetch-env.sh` を EC2 に置き、環境変数ファイルを作り直してから jar を入れ替える（`Wrote /etc/ecsite/ecsite.env (30 values).` と出る。定期処理の有効化を入れていれば、その数だけ増える）。作り忘れがあれば、`release.sh` が足りない名前を出して、何も変えずに止まる。

- 住所・電話番号などは**チャットや手順書に書かず**、Parameter Store に直接入れる。
- 日本語と、途中の空白は使える（Feature178）。使えないのは `"` `'` `\` `$` `` ` `` と、前後の空白。使えば `fetch-env.sh` が `Value has a character that is not allowed: <名前>` で止まり、何も変えない（括弧は全角の「（）」なら使える）。
- アプリは環境変数を UTF-8 で読む必要がある。`deploy/systemd/ecsite.service` に `LANG=C.UTF-8` がある（Feature178）。2026-12-17 のステージングは、unit になくても systemd の既定（`/etc/locale.conf`）で `C.UTF-8` だったので、unit の置き換えは要らない。UTF-8 でないと、アプリは起動しない（`Environment variables must be read as UTF-8`）。
- 値を変えたら `fetch-env.sh` のあと `sudo systemctl restart ecsite`。ブラウザで `/legal/tokushoho` を開いて確かめる。

## 1. DNS（Route 53）

### 1.1 ホストゾーンを確かめる

1. 「Route 53」→「登録済みドメイン」→ `<domain>` を開く。状態が移管済みで、自動更新の設定が意図どおりかを見る。
2. 同じ画面の「ネームサーバー」を控える。
3. 「ホストゾーン」→ `<domain>` を開き、`NS` レコードの 4 つの値が 2 のネームサーバーと**同じ**かを見る。
   - 同じ：Route 53 のホストゾーンが使われている。1.2 へ。
   - ホストゾーンがない、または違う：DNS はまだ移管元のまま。ここで止めて知らせる（移管元の DNS のレコードを写してから切り替える必要がある。メールなど、今そのドメインで使っているものが止まらないようにするため）。
   - 2 のネームサーバーが `…pendingrenewaldeletion…` のような仮の名前のとき（移管元で期限切れになっていたドメイン。2026-12-15 のステージングがこれだった）：今は DNS で何も引けないので、切り替えても失うものはない。ホストゾーンがなければ作り（パブリック）、「登録済みドメイン」→「アクション」→「ネームサーバーを編集」でホストゾーンの `NS` の 4 つに変える。`Resolve-DnsName <domain> -Type NS -Server 8.8.8.8` で `awsdns` の 4 つが返れば 1.2 へ。
4. 「移管のロック」がオフなら、「アクション」からオンにする（勝手に移管されないように）。

### 1.2 ステージングのホスト名を登録する

「ホストゾーン」→ `<domain>` →「レコードを作成」。

| 項目 | 値 |
|---|---|
| レコード名 | `staging.ecsite`（ゾーン `<domain>` の中。`staging.ecsite.<domain>` になる） |
| レコードタイプ | A |
| 値 | 前半 6.1 の Elastic IP（`ecsite-stg-app-ip`）。先に「EC2」→ インスタンスの一覧で、`ecsite-stg-app` の「Elastic IP」の欄にその IP が出ているかを見る（「–」なら関連付けがまだ。自動のパブリック IP は停止・起動で変わるので、DNS に使わない） |
| TTL | 300 |

手元（Windows の PowerShell）で、登録が見えるかを確かめる（数分かかることがある）。

```powershell
Resolve-DnsName staging.ecsite.<domain> -Type A
```

Elastic IP が返れば次へ。

## 2. HTTPS（Caddy）

Caddy が Let's Encrypt から証明書を取り、HTTPS をアプリ（`127.0.0.1:8080`）へ渡す。Amazon Linux 2023 の標準のパッケージにはないため、公式の配布物を入れる。

### 2.1 入れる

Session Manager で EC2 に入る。`<版>` は https://github.com/caddyserver/caddy/releases の最新の安定版（`v` を除いた数字。例：`2.10.2`）。

```bash
VER=<版>
cd /tmp
curl -fsSLO https://github.com/caddyserver/caddy/releases/download/v${VER}/caddy_${VER}_linux_arm64.tar.gz
curl -fsSLO https://github.com/caddyserver/caddy/releases/download/v${VER}/caddy_${VER}_checksums.txt
sha512sum -c --ignore-missing caddy_${VER}_checksums.txt      # 「OK」と出ること。出なければ止める
tar -xzf caddy_${VER}_linux_arm64.tar.gz caddy
sudo install -m 755 caddy /usr/local/bin/caddy
/usr/local/bin/caddy version

sudo groupadd --system caddy
sudo useradd --system --gid caddy --create-home --home-dir /var/lib/caddy --shell /sbin/nologin caddy
sudo mkdir -p /etc/caddy
```

### 2.2 設定と起動

リポジトリの次の 2 つを、前半と同じく `sudo tee <置き場所>` に貼り付けて置く。

| リポジトリ | EC2 の置き場所 |
|---|---|
| `deploy/caddy/Caddyfile` | `/etc/caddy/Caddyfile` |
| `deploy/systemd/caddy.service` | `/etc/systemd/system/caddy.service` |

```bash
echo 'ECSITE_DOMAIN=staging.ecsite.<domain>' | sudo tee /etc/caddy/caddy.env
sudo env ECSITE_DOMAIN=staging.ecsite.<domain> /usr/local/bin/caddy validate --config /etc/caddy/Caddyfile --adapter caddyfile   # 「Valid configuration」と出ること
sudo systemctl daemon-reload
sudo systemctl enable --now caddy
sudo journalctl -u caddy --since "5 min ago" | grep -i -E "certificate obtained|error"
```

- `certificate obtained successfully` が出れば、証明書が取れている。
- ブラウザで `https://staging.ecsite.<domain>/` を開くと、鍵マークが付いて **502** になる（アプリがまだ動いていないため）。これで正しい。
- 証明書が取れないとき：1.2 の DNS、前半 2.1 のセキュリティグループ（80・443）を見直す。何度も失敗すると Let's Encrypt に一時的に断られるので、直してから 1 回だけ再起動する（`sudo systemctl restart caddy`）。


### 2.3 メンテナンス画面（Feature177）

`deploy/caddy/Caddyfile` は Feature177 から、メンテナンスの画面を出せる（設計は `docs/feature177/maintenance-mode.md`、使い方は `aws-staging-release.md` の「メンテナンス画面と合わせて入れ替える」）。2.2 で Caddy を入れたあと、または Feature177 より前の Caddyfile を使っているときに行う。アプリ（ecsite）の再起動は要らない。

1. 自分の回線の IP（IPv4）を、IP を調べるサイトなどで見る。
2. EC2 で、画面の置き場所を作り、リポジトリの `deploy/caddy/maintenance.html` を貼り付けて置く。続けて `deploy/caddy/Caddyfile` も `/etc/caddy/Caddyfile` に置き直す（2.2 と同じく `sudo tee`）。

   ```bash
   sudo mkdir -p /etc/caddy/maintenance
   sudo tee /etc/caddy/maintenance/maintenance.html > /dev/null   # 貼り付けて Ctrl+D
   sudo tee /etc/caddy/Caddyfile > /dev/null                      # 貼り付けて Ctrl+D
   sudo chmod 644 /etc/caddy/maintenance/maintenance.html /etc/caddy/Caddyfile
   ```

3. `caddy.env` に通す IP を足す。値は `"…"` で囲む。複数なら空白で区切る（例：`"203.0.113.10/32 198.51.100.0/24"`。1 つの IP は `/32`）。

   ```bash
   echo 'ECSITE_MAINTENANCE_ALLOW="<1 の IP>/32"' | sudo tee -a /etc/caddy/caddy.env
   sudo /usr/local/bin/caddy validate --envfile /etc/caddy/caddy.env --config /etc/caddy/Caddyfile --adapter caddyfile   # 「Valid configuration」
   sudo systemctl reload caddy
   ```

   - IP を変えるときは、`sudo nano /etc/caddy/caddy.env` などでその行を書き換え、上の `validate` と `reload` を行う（同じ名前の行を 2 つ書かない）。

   - 書かなければ（または空なら）、メンテナンス中は誰も通らない。
   - 判定は接続してきた相手の IP だけ。`X-Forwarded-For` などのヘッダーは見ない。
4. `maintenance.sh` は、次の `release.sh` の入れ替えで `/opt/ecsite/bin/` に置かれる。それより前に試すなら、`deploy/bin/maintenance.sh` を `/opt/ecsite/bin/maintenance.sh` に `sudo tee` で置き、`sudo chmod 755`。
5. 試す：`sudo /opt/ecsite/bin/maintenance.sh on` のあと、
   - 自分の PC のブラウザ：ふだんどおりの画面（管理画面にも入れる）。
   - スマートフォンのモバイル回線（Wi-Fi を切る）：「ただいまメンテナンス中です」。
   - 手元で `curl -s -o /dev/null -w '%{http_code}\n' https://staging.ecsite.<domain>/health` → `200`（監視は止まらない）。
   - 終わったら `sudo /opt/ecsite/bin/maintenance.sh off`。スマートフォンでふだんの画面に戻るのを見る。

## 3. メール（Amazon SES）

### 3.1 ドメインを確かめてもらう（DKIM）

「Amazon SES」（リージョン 東京）→「設定：ID」→「ID の作成」。

| 項目 | 値 |
|---|---|
| ID タイプ | ドメイン |
| ドメイン | `<domain>` |
| カスタム MAIL FROM ドメイン | 使わない |
| DKIM | Easy DKIM、RSA_2048_BIT |
| DNS レコードを Route 53 に発行 | **有効**（同じアカウントのホストゾーンに、DKIM の CNAME 3 つが自動で入る） |

作成後、ID の状態が「検証済み」になるまで待つ（数分〜数時間）。

### 3.2 DMARC

`_dmarc.<domain>` の TXT がすでにあるかを、ホストゾーンで見る。

- ない：「レコードを作成」→ レコード名 `_dmarc`、タイプ TXT、値 `"v=DMARC1; p=none"`、TTL 300。
- ある：そのまま（変えない）。

### 3.3 サンドボックスのあいだの送り先

新しい SES はサンドボックス（**確かめたアドレスにしか送れない**、1 日 200 通、毎秒 1 通）。ステージングではこのまま使う。

- 「ID の作成」→ ID タイプ「E メールアドレス」で、テストに使う受け取り用のアドレスを登録し、届いたメールのリンクを押す。
  - 例：お客様として会員登録に使うアドレス、決済監査の通知の送り先（158-C で使う）。
- 確かめていないアドレスへのメールは、アプリでは送信の失敗として記録される。

### 3.4 SMTP の認証情報

「Amazon SES」→「SMTP 設定」。画面に 2 つの枠がある。**右の「IAM SMTP 認証情報」→「IAM 認証情報を作成する」**を使う。

- 左の「Mail Manager SMTP」（「推奨」と出る）は使わない。Mail Manager の処理料金が別にかかり、アプリの設定（`email-smtp.ap-northeast-1.amazonaws.com` に IAM の認証情報でつなぐ）とも合わない。
- 作成の画面で「パスワードを表示」がオンだと、値が画面に出る。スクリーンショットを撮らない。

- IAM ユーザー名：`ecsite-stg-ses-smtp`
- 作成すると、**SMTP ユーザー名**と **SMTP パスワード**が 1 回だけ表示される。すぐに 5 章の Parameter Store に入れる。CSV をダウンロードした場合は、入れたあとで消す。
- 同じ画面の「SMTP エンドポイント」が `email-smtp.ap-northeast-1.amazonaws.com` であることを見る。

## 4. PAY.JP の Webhook（テストモード）

1. PAY.JP の管理画面 →「設定」→「Webhook」で、URL `https://staging.ecsite.<domain>/webhooks/payjp`、モード「**テスト**」を追加する。
2. 同じ設定画面の **Webhook のトークン**（`whook_` で始まる）を、5 章の `PAYJP_WEBHOOK_TOKEN` に入れる。
   - トークンはアカウントに 1 つ。開発と同じ PAY.JP アカウントなら、開発の `.env` の `PAYJP_WEBHOOK_TOKEN` と同じ値になる。

知っておくこと：

- Webhook はアカウントのテストモードの**すべて**のイベントが送られる。開発環境（手元）で作った決済のイベントも、ステージングに届く。ステージングの DB にない決済は何もせずに 200 を返すので、害はない。
- アプリが 200 以外を返すと、PAY.JP は 3 分おきに 3 回まで送り直す。

## 5. Parameter Store（残りの環境変数）

前半 5 章と同じ場所（`/ecsite/stg/env/<名前>`）に作る。

| 名前 | タイプ | 値 |
|---|---|---|
| `APP_BASE_URL` | 文字列 | `https://staging.ecsite.<domain>`（最後に `/` を付けない） |
| `APP_MAIL_FROM` | 文字列 | `no-reply@<domain>`（アドレスだけ。表示名は付けない） |
| `SPRING_MAIL_HOST` | 文字列 | `email-smtp.ap-northeast-1.amazonaws.com` |
| `SPRING_MAIL_PORT` | 文字列 | `587` |
| `SPRING_MAIL_USERNAME` | **SecureString** | 3.4 の SMTP ユーザー名 |
| `SPRING_MAIL_PASSWORD` | **SecureString** | 3.4 の SMTP パスワード |
| `PAYJP_WEBHOOK_TOKEN` | **SecureString** | 4 章のトークン |
| `LEGAL_SHOP_NAME` | 文字列 | ショップ名（ヘッダー・フッターに出る） |
| `LEGAL_SELLER_NAME` | 文字列 | 販売事業者名 |
| `LEGAL_REPRESENTATIVE` | 文字列 | 運営責任者 |
| `LEGAL_ADDRESS` | 文字列 | 所在地 |
| `LEGAL_PHONE` | 文字列 | 電話番号 |
| `LEGAL_BUSINESS_HOURS` | 文字列 | 問い合わせの受付時間（例：平日 10:00〜17:00） |
| `LEGAL_CONTACT_EMAIL` | 文字列 | 問い合わせのメールアドレス |
| `LEGAL_ENACTED_DATE` | 文字列 | 規約・プライバシーポリシーの制定日（例：2026年12月20日） |

- `LEGAL_*`（Feature173）は、特定商取引法の表記・プライバシーポリシー・利用規約に出る。住所などはチャットに書かず、ここに直接入れる。
- 定期処理の有効化（`*_ENABLED`）は**まだ作らない**。作らなければすべて無効のまま（158-C で 1 つずつ有効にする）。
- SMTP パスワードには `+`、`/`、`=` が入ることがある。どれも `fetch-env.sh` で使える文字。

EC2 で環境変数のファイルを作り直す。

```bash
sudo /opt/ecsite/bin/fetch-env.sh
```

`Wrote /etc/ecsite/ecsite.env (30 values).` と出れば次へ（Feature173 より前のリポジトリでは 22）（定期処理の有効化を入れたあとは、その数だけ増える）。

- `Missing or empty:` で止まったら、並んだ名前を前半 5.1 か上の表のとおり作ってから、もう一度実行する。

## 6. アプリを置いて起動する

### 6.1 jar を用意する（手元）

jar は手元で作る（`deploy/bin/build-release.sh`、詳しくは `docs/operations/aws-staging-release.md` の 1 章）。私（Claude）が、jar のファイル名、SHA-256、含まれる最新のマイグレーションを知らせる。

1. 「S3」→ `ecsite-stg-artifacts-<アカウント ID>` →「フォルダの作成」で `releases`。
2. `releases/` に jar（`ec-site-<日付>-<コミット 12 桁>.jar`）をアップロードする。

### 6.2 EC2 に置くもの

リポジトリの次のファイルを、`sudo tee <置き場所>` に貼り付けて置く。

| リポジトリ | EC2 の置き場所 | そのあと |
|---|---|---|
| `deploy/bin/install-release.sh` | `/opt/ecsite/bin/install-release.sh` | `sudo chmod 755` |
| `deploy/systemd/ecsite.service` | `/etc/systemd/system/ecsite.service` | |

```bash
echo 'ECSITE_ARTIFACT_BUCKET=ecsite-stg-artifacts-<アカウント ID>' | sudo tee /etc/ecsite/release.conf
sudo systemctl daemon-reload
sudo systemctl enable ecsite
```

### 6.3 起動

```bash
sudo /opt/ecsite/bin/install-release.sh install <jar のファイル名> <SHA-256>
```

- S3 から jar を取り、SHA-256 を確かめ、`/opt/ecsite/ec-site.jar` をその jar に向けて、アプリを起動する。ログイン画面が応えるまで最大 4 分待つ。
- `Started: … answers on http://127.0.0.1:8080/login.` と出れば完了。
- 初めての起動では、空の DB にマイグレーション（V1 から最新まで）が流れる。1〜2 分かかる。
- 出ないときは `sudo journalctl -u ecsite --since "10 min ago"` を見る。`The JVM time zone must be Asia/Tokyo` で止まったときは、`ecsite.service` が 158-A のものかを見る。
- 起動のあと、決済照合の監査（5 分ごと）が動き、PAY.JP（テストモード）への読み取りが起きる。DB に決済がないあいだは、問い合わせる対象はない。

### 6.4 最初の管理者を作る

DB にはまだ管理者がいない。リポジトリの `deploy/bin/admin-account.sh` を `/opt/ecsite/bin/admin-account.sh` に置き（`sudo tee`、`sudo chmod 755`）、実行する。

```bash
/opt/ecsite/bin/admin-account.sh create "host=<RDS のエンドポイント> port=5432 dbname=ecsite user=ecsite_app sslmode=verify-full sslrootcert=/etc/ecsite/rds-global-bundle.pem" <管理者のユーザー名>
```

- 最初に psql が `ecsite_app` のパスワードを聞く。そのあと、新しい管理者のパスワード（12〜100 文字、`'` と `\` は使えない）を 2 回聞く。どちらも画面には出ない。
- `Created the admin account.` と出れば完了。この管理者はシステム管理者になり、緊急出荷の権限も付く（休業日カレンダーの変更などに要るため）。ほかの管理者は、ログインしてから管理画面（運用・設定 → 管理者アカウント）で作り、権限（運用担当者 / 業務管理者 / システム管理者）と緊急出荷の権限を選ぶ（Feature163）。
- パスワードはアプリと同じ方式（bcrypt）で DB の中で変換される。変換に使う拡張機能（pgcrypto）は、作業の中でだけ作って消す。

### 6.5 一括編集の承認（初めて）

注文の一括編集（Feature125）を使えるようにする。新しい環境なので、**世代を新しく作る**（開発の世代は使わない）。手順の詳細は `docs/feature125/operational-runtime.md`。

リポジトリの `scripts/order-edit-runtime.sql` を `/opt/ecsite/bin/order-edit-runtime.sql` に置く。接続の文字列を変数にしておく。

```bash
DB="host=<RDS のエンドポイント> port=5432 dbname=ecsite user=ecsite_app sslmode=verify-full sslrootcert=/etc/ecsite/rds-global-bundle.pem"
run() { psql -X -v ON_ERROR_STOP=1 -v runtime_schema=public "$@" "$DB" -f /opt/ecsite/bin/order-edit-runtime.sql; }

run -v action=status                                   # version を控える
run -v action=new-generation -v expected_version=<version>      # 返った世代の UUID を控える
run -v action=status                                   # 新しい version
run -v action=probe -v expected_version=<version>
run -v action=check
run -v action=status                                   # 新しい version と currentIdentityDigest を控える
run -v action=enable -v expected_version=<version> -v generation=<UUID> -v identity_digest=<digest> \
    -v single_writer_confirmation='staging first enable; single EC2 instance ecsite-stg-app'
run -v action=status                                   # storedState が RUNNING、available が true
```

- 1 回ごとに `ecsite_app` のパスワードを聞かれる。
- 世代の UUID は秘密ではない。DB を再起動したあとの承認し直し（前半 3.4）で同じものを使うので、運用の記録に残す。
- 途中でエラーになったら、`status` を見てから知らせる（やみくもにやり直さない）。

## 7. 確かめ

ブラウザ（シークレットウィンドウ）で行う。

1. `https://staging.ecsite.<domain>/` に鍵マーク付きでトップページが出る。`http://` で開くと `https://` に移る。
2. `https://staging.ecsite.<domain>/admin/login` から 6.4 の管理者でログインできる。
3. 管理画面「運用の状態」（`/admin/operations`）：
   - 一括編集の承認が「RUNNING」で使える状態
   - 定期処理はすべて無効（決済照合の監査だけは常に動く）
4. メール：お客様として会員登録する（3.3 で確かめたアドレスを使う）。「メールアドレスの確認」のメールが `no-reply@<domain>` から届き、リンクで確認が終わる。
   - 届いたメールの「メッセージのソース」（Gmail なら「原文を表示」）で `DKIM: PASS` を見る。
5. Webhook：PAY.JP の管理画面の Webhook の設定に、テスト送信があれば送ってみる。応答が **200** なら届いている（中身はステージングにない決済なので、何も起きない）。テスト送信がなければ、158-C で決済を作ったときに確かめる。
6. EC2 で、起動後のログに WARN と ERROR がないこと：`sudo journalctl -u ecsite --since today | grep -E ' (WARN|ERROR) '`（何も出なければよい）
   - アプリのログは journald ではすべて「info」として記録されるので、`journalctl -p warning` では拾えない（Feature168）。
7. `https://staging.ecsite.<domain>/health` に `OK` と出る（監視のヘルスチェックが見るところ。ログインは要らない）。
8. EC2 で、PAY.JP の秘密キーが使えること（Feature171。キーは画面にも履歴にも出ない。読み取りの GET だけで、PAY.JP には何も作られない）。`HTTP 200` ならよい。`401` ならキーが違う（Parameter Store の値を直し、`fetch-env.sh` と再起動）。

   ```bash
   k=$(sudo sed -n 's/^PAYJP_SECRET_KEY=//p' /etc/ecsite/ecsite.env)
   curl -s -w '\nHTTP %{http_code}\n' -H @<(printf 'Authorization: Bearer %s\n' "$k") 'https://api.pay.jp/v2/payment_flows?limit=1' | grep -oE '"code" *: *"[a-z_]+"|^HTTP [0-9]+'
   unset k
   ```

### 7.1 知らせてほしいこと

パスワード、キー、トークンは含めない。

1. 1.1 の結果（ホストゾーンのネームサーバーが一致したか）
2. 2.2 の証明書が取れたか
3. SES のドメインが「検証済み」になったか、DKIM が PASS か
4. 6.3 の起動の結果（`Started EcSiteApplication` の行。出なければ、エラーの行）
5. 6.5 の最後の `status` の `storedState` と `available`
6. 7 の 1〜8 の結果
7. 手順書と画面が違ったところ

ここまで済んだら、監視の手順書（`docs/operations/aws-staging-monitoring.md`）の第 2 部（6〜7 章）を行い、158-C（テストのキーで、本番と同じ流れを通す練習）に進む。

## 8. 止めるとき・やり直すとき

- アプリだけ止める：`sudo systemctl stop ecsite`。一括編集の承認はそのまま残る（DB を再起動しない限り）。
- 環境変数を変えたとき：`sudo /opt/ecsite/bin/fetch-env.sh` のあと `sudo systemctl restart ecsite`。
- Caddy の設定を変えたとき：`sudo systemctl reload caddy`。
- 管理者のパスワードを全員が忘れたとき：6.4 と同じスクリプトを `reset-password` で使う。ほかの項目（有効・無効、権限）は変わらない。アプリの再起動は要らない。

  ```bash
  /opt/ecsite/bin/admin-account.sh reset-password "host=<RDS のエンドポイント> port=5432 dbname=ecsite user=ecsite_app sslmode=verify-full sslrootcert=/etc/ecsite/rds-global-bundle.pem" <管理者のユーザー名>
  ```

  - psql が聞く `ecsite_app` のパスワードは、先に `read -r PGPASSWORD < <(sudo sed -n 's/^SPRING_DATASOURCE_PASSWORD=//p' /etc/ecsite/ecsite.env); export PGPASSWORD` で読み込めば入力しなくてよい（画面に出ない）。終わったら `unset PGPASSWORD`。
  - `Changed the admin password.` と出れば完了。その名前の管理者がいなければ `Nothing was changed.` で終わり、何も変わらない。
  - 無効になっている管理者なら、その旨が表示される（ログインするには、別の管理者が管理画面で有効にする）。
  - ログインできる管理者がいるなら、このスクリプトではなく管理画面でパスワードを変える。
- 前半 8 章（費用を止める）も同じ。RDS を止めて動かしたら、前半 3.4 の承認し直しが要る。
- ホスト名を変えるとき（Feature172。2026-12-16 に `staging.<domain>` から `staging.ecsite.<domain>` へ変えた手順）。アプリの jar、SES、Elastic IP、ほかの環境変数はそのまま。
  1. 1.2 と同じ画面で、新しい名前の A レコードを同じ Elastic IP で作る。古いレコードは最後まで残す。`Resolve-DnsName <新しい名前> -Type A -Server 8.8.8.8` で IP が返るまで待つ（返る前に進むと証明書が取れない）。
  2. 2.2 の `caddy.env` と `validate` を新しい名前で行い、`sudo systemctl restart caddy`。`certificate obtained successfully` は数秒〜数十秒あとに出るので、すぐ出なくても再起動を繰り返さない。ここで古い名前は TLS でつながらなくなる。
  3. すぐに、監視の手順書 7 章のヘルスチェックを「編集」し、ドメイン名を `<新しい名前>:443/health` にする（2〜3 の間に死活のアラームのメールが来ることがある。「正常」に戻れば OK に戻る）。
  4. 5 章の `APP_BASE_URL` を新しい URL に変え、`fetch-env.sh` のあと `sudo systemctl restart ecsite`（ログイン中の人はログアウトされる）。
  5. 4 章の PAY.JP の Webhook の URL を新しい名前に変える（トークンは変わらない）。
  6. 7 の 1・2・7 を新しい名前で確かめてから、古い A レコードを消す。古い名前で送ったメールのリンクは使えなくなる。
