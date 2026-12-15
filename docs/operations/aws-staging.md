# AWS のステージング環境を作る手順書（前半：ドメインを使わない部分）

Feature158-B。AWS の画面（マネジメントコンソール）で、利用者が手で作るための手順。後半（DNS、HTTPS、SES、PAY.JP の Webhook、アプリの起動）は `docs/operations/aws-staging-domain.md`。ドメインの Route 53 への移管が終わってから行う。

- 構成と決まったことは `docs/feature158/aws-production-investigation.md`（4 章・7 章）。
- この環境は**ステージング**。PAY.JP はテストモードのキーを使う。
- 名前の決まり：すべて `ecsite-stg-` で始める。リージョンはすべて**アジアパシフィック（東京）ap-northeast-1**。
- `<domain>` は、移管が終わったドメインに読み替える。

## 0. はじめに

### 0.1 守ること

- ルートユーザー（アカウントを作ったメールアドレス）では作業しない。MFA を付けた管理用の IAM ユーザー（または IAM Identity Center のユーザー）で作業する。ルートユーザーにも MFA を付けておく。まだなければ 0.3 で作る。
- パスワード、PAY.JP のキー、HMAC のキーは、**SSM Parameter Store にだけ**置く。手順書・チャット・リポジトリには書かない。
- パスワードは**英字と数字だけ**で作る（`fetch-env.sh` が、環境変数のファイルを安全に作れる文字だけを許すため）。例：手元で `openssl rand -hex 24`。
- 費用がかかるもの（RDS、EC2、Elastic IP）は、作った時点から課金される。
- アプリを動かす EC2 は 1 台だけにする。アプリを 2 つ同時に動かさない（定期処理が二重に動くため。起動時に前のプロセスの残りを片付ける処理も、1 つだけの前提で作ってある）。

### 0.2 できあがるもの

| 種類 | 名前 | 内容 |
|---|---|---|
| 予算の通知 | `ecsite-stg-monthly` | 月の費用が目安を超えそうになったらメール |
| セキュリティグループ | `ecsite-stg-web` | EC2 用。80・443 をインターネットから受ける。22（SSH）は開けない |
| セキュリティグループ | `ecsite-stg-db` | RDS 用。5432 を `ecsite-stg-web` からだけ受ける |
| パラメーターグループ | `ecsite-stg-pg17` | RDS の設定。`track_commit_timestamp=1` |
| RDS | `ecsite-stg-db` | PostgreSQL 17、db.t4g.micro、シングル AZ、暗号化、公開しない |
| IAM ロール | `ecsite-stg-ec2` | EC2 用。Session Manager と、Parameter Store・S3 の読み取りだけ |
| S3 バケット | `ecsite-stg-artifacts-<アカウント ID>` | アプリの jar を置く（公開しない） |
| EC2 | `ecsite-stg-app` | Amazon Linux 2023（arm64）、t4g.small、ディスク 30GiB |
| Elastic IP | `ecsite-stg-app-ip` | EC2 の固定の IP（後半で DNS に登録する） |
| Parameter Store | `/ecsite/stg/env/<名前>` | アプリの環境変数（秘密の値は SecureString） |

### 0.3 最初の IAM ユーザーを作る（はじめてのときだけ）

ルートユーザーでログインして行う。終わったら、以降はこの IAM ユーザーで作業する。

1. **ルートユーザーに MFA を付ける**
   1. 右上のアカウント名 →「セキュリティ認証情報」→「多要素認証 (MFA)」→「MFA デバイスの割り当て」。
   2. デバイス名（例：`root-phone`）を入れ、「認証アプリケーション」を選ぶ。
   3. スマホの認証アプリ（Google Authenticator、Microsoft Authenticator など）で QR コードを読み、続けて出る 6 桁のコードを 2 つ入れる。
2. **IAM ユーザーが請求の画面を見られるようにする**（1 章の予算の通知に要る）
   1. 右上のアカウント名 →「アカウント」→「IAM ユーザーおよびロールによる請求情報へのアクセス」の「編集」。
   2. 「IAM アクセスをアクティブ化」にチェックを入れて「更新」。
3. **IAM ユーザーを作る**
   1. 「IAM」→「ユーザー」→「ユーザーの作成」。ユーザー名を入れる（例：`<名前>-admin`）。
   2. 「AWS マネジメントコンソールへのユーザーアクセスを提供する」にチェック →「IAM ユーザーを作成します」（Identity Center を勧める表示が出ても、こちらでよい）。
   3. パスワードは「カスタムパスワード」で自分で決める。「次回のサインイン時に新しいパスワードを作成」は外してよい。
   4. 「ポリシーを直接アタッチする」→ **`AdministratorAccess`** にチェック →「ユーザーの作成」。
   5. 完了画面の「コンソールサインイン URL」（`https://<アカウント ID>.signin.aws.amazon.com/console`）を控える。
   - **アクセスキーは作らない**（この手順書の作業はすべてブラウザの画面で行う）。
4. **IAM ユーザーにも MFA を付けて切り替える**
   1. 作ったユーザーを開き、「セキュリティ認証情報」→「MFA デバイスの割り当て」で、1 と同じように登録する。
   2. ルートユーザーからサインアウトし、控えた URL から IAM ユーザーでログインする。
   3. 右上のリージョンを「アジアパシフィック (東京) ap-northeast-1」にする。

ルートユーザーは、請求やアカウントの設定など、ルートユーザーでしかできないときだけ使う。

## 1. 費用の通知（AWS Budgets）

1. 「Billing and Cost Management」→「予算」→「予算を作成」。
2. 「テンプレートを使用」→「月次コスト予算」。
3. 名前 `ecsite-stg-monthly`、金額は **70 USD**（4.1 の見込み 約 6,000 円に余裕を持たせた値）。通知先のメールアドレスを入れる。
4. 作成。テンプレートの既定の通知（実際の費用が 85%・100% を超えたとき、予測が 100% を超えたとき）でメールが届く。

## 2. セキュリティグループ

「EC2」→「セキュリティグループ」→「セキュリティグループを作成」。VPC は**デフォルト VPC** のまま。

### 2.1 `ecsite-stg-web`（EC2 用）

- 説明：`EC site staging web`
- インバウンドルール：
  - HTTP（80）、ソース `0.0.0.0/0`（Let's Encrypt の確認と、HTTPS への転送に使う）
  - HTTPS（443）、ソース `0.0.0.0/0`
  - SSH（22）は**追加しない**（ログインは Session Manager で行う）
- アウトバウンド：既定（すべて許可）のまま。

### 2.2 `ecsite-stg-db`（RDS 用）

- 説明：`EC site staging database`
- インバウンドルール：PostgreSQL（5432）、ソース「カスタム」で **`ecsite-stg-web` のセキュリティグループ**を選ぶ。
- アウトバウンド：既定のまま。

## 3. RDS for PostgreSQL 17

### 3.1 パラメーターグループ

1. 「RDS」→「パラメータグループ」→「パラメータグループの作成」。
2. エンジンタイプ「PostgreSQL」、ファミリー `postgres17`、タイプ「DB Parameter Group」、名前 `ecsite-stg-pg17`、説明 `EC site staging`。
3. 作ったグループを開き「編集」→ `track_commit_timestamp` を検索して **`1`** にして保存。
   - 続けて `timezone` を検索して **`Asia/Tokyo`** にして保存（Feature161）。アプリは接続ごとに日本時間にするが、psql など手で入った接続はこの値で動く。UTC のままだと、手で流した SQL の `localtimestamp` や、日時の列の既定値 `now()` が 9 時間ずれる。再起動は要らない（新しい接続から効く）。
   - ほかの値（`fsync`、`synchronous_commit`、`rds.force_ssl`）は既定のまま。

### 3.2 データベースの作成

「RDS」→「データベースの作成」→「標準作成」。

| 項目 | 値 |
|---|---|
| エンジン | PostgreSQL、エンジンバージョンは **PostgreSQL 17 の最新** |
| テンプレート | 「開発/テスト」（または「無料利用枠」） |
| 可用性と耐久性 | **シングル AZ DB インスタンス** |
| DB インスタンス識別子 | `ecsite-stg-db` |
| マスターユーザー名 | `ecadmin` |
| 認証情報の管理 | 「セルフマネージド」。パスワードは英数字で作り、**あとで Parameter Store に入れる**（5 章）。この時点では自分だけが分かる場所に一時的に控える |
| インスタンスクラス | バースト可能クラス **db.t4g.micro** |
| ストレージ | 汎用 SSD（gp3）、**20 GiB**、ストレージの自動スケーリングは**オフ** |
| コンピューティングリソース | 「EC2 コンピューティングリソースに接続しない」 |
| VPC | デフォルト VPC |
| パブリックアクセス | **なし** |
| VPC セキュリティグループ | 既存の **`ecsite-stg-db`** だけ（`default` は外す） |
| データベース認証 | パスワード認証 |
| モニタリング | Performance Insights・拡張モニタリングは**オフ**（費用を抑える） |

「追加設定」を開く：

| 項目 | 値 |
|---|---|
| 最初のデータベース名 | `ecsite` |
| DB パラメータグループ | **`ecsite-stg-pg17`** |
| 自動バックアップ | 有効、保持期間 **7 日**、バックアップウィンドウ「選択」で開始 **18:00 UTC**（日本時間 3:00）、0.5 時間 |
| 暗号化 | 有効（既定の `aws/rds` キー） |
| ログのエクスポート | PostgreSQL ログにチェック（CloudWatch Logs に出す） |
| マイナーバージョン自動アップグレード | **オフ**（DB の再起動の時期を自分で決めるため。3.4） |
| メンテナンスウィンドウ | 「選択」で **火曜 18:30 UTC**（日本時間 水曜 3:30）、0.5 時間 |
| 削除保護 | **有効** |

作成には 10〜20 分かかる。状態が「利用可能」になったら、「接続とセキュリティ」の**エンドポイント**を控える（秘密ではない。5 章で使う）。

- パラメーターグループの「`track_commit_timestamp`」は、作成時から効いているはず。7 章の確認で `NG` が出たら、DB を一度「再起動」する（再起動の直後なので一括編集の承認はまだない。影響はない）。

### 3.3 アプリ用の DB ユーザー

アプリはマスターユーザーではなく、**管理者権限のない `ecsite_app`** で動かす。マスターユーザーは、このユーザーを作るときと、緊急のときだけ使う。手順は 6.4（EC2 から psql で行う）。

- 手元の PostgreSQL 17 で、管理者権限のないユーザーで V1〜V122 が流れ、一括編集に要る関数が呼べることを確かめてある（12/08）。

### 3.4 DB の再起動と一括編集の承認

- DB を再起動すると、一括編集（Feature125）の runtime の承認が無効になる。RDS では、メンテナンス、エンジンのアップグレード、パラメーターの変更、障害からの復旧で再起動が起きる。
- 再起動のあとは、アプリを止めてから承認し直し（`docs/feature125/operational-runtime.md` の `stop` → `probe` → `check` → `enable`、世代は同じもの）、アプリを起動する。`/admin/operations` で承認の状態を確かめられる。
- そのため、マイナーバージョンの自動アップグレードはオフにし、アップグレードは日を決めて行う。

## 4. IAM ロールと S3 バケット

### 4.1 S3 バケット（アプリの jar の置き場所）

1. 「S3」→「バケットを作成」。リージョン 東京、名前 `ecsite-stg-artifacts-<アカウント ID 12 桁>`（世界で一意にするため）。
   - 作成画面で「アカウントのリージョン別の名前空間」を選ぶと、名前の最後に `-ap-northeast-1-an` が付く（2026-12 のステージングはこれだった）。そのときは、4.2 のポリシーと `release.conf`（後半 6.2）に、**付いたあとの名前全体**を書く。違うと、jar を取るときに `403` / `AccessDenied` になる。
2. 「パブリックアクセスをすべてブロック」は**オン**のまま。暗号化は既定（SSE-S3）。
3. 作成。

### 4.2 IAM ロール `ecsite-stg-ec2`

1. 「IAM」→「ロール」→「ロールを作成」。信頼されたエンティティ「AWS のサービス」、ユースケース「**EC2**」。
2. 許可ポリシー：**`AmazonSSMManagedInstanceCore`** を付ける（Session Manager で入るため）。
3. ロール名 `ecsite-stg-ec2` で作成。
4. 作ったロールを開き「許可を追加」→「インラインポリシーを作成」→「JSON」に次を貼り、`<アカウント ID>` を置き換える。ポリシー名 `ecsite-stg-read-config`。

```json
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Sid": "ReadEnvironment",
      "Effect": "Allow",
      "Action": ["ssm:GetParametersByPath", "ssm:GetParameters", "ssm:GetParameter"],
      "Resource": "arn:aws:ssm:ap-northeast-1:<アカウント ID>:parameter/ecsite/stg/*"
    },
    {
      "Sid": "ReadArtifacts",
      "Effect": "Allow",
      "Action": ["s3:GetObject"],
      "Resource": "arn:aws:s3:::ecsite-stg-artifacts-<アカウント ID>/*"
    }
  ]
}
```

- ポリシーを直すときは、`ReadArtifacts` の `Resource` だけを変える。`ReadEnvironment` の `Resource`（`arn:aws:ssm:…`）を S3 の名前に書き換えると、`fetch-env.sh` が動かなくなる。
- `GetParametersByPath` は、パスそのもの（`/ecsite/stg/env`）にも許可が要る。上の `parameter/ecsite/stg/*` で足りる。
- SecureString は AWS 管理キー（`aws/ssm`）で暗号化する。このキーなら、KMS の許可を足さなくても復号できる。

## 5. Parameter Store（アプリの環境変数）

「Systems Manager」→「パラメータストア」→「パラメータの作成」。名前は `/ecsite/stg/env/<環境変数の名前>`、利用枠は「標準」。

- 秘密の値は**タイプ「SecureString」**（KMS キーは既定の `alias/aws/ssm`）。それ以外は「文字列」。
- **値が空のものは作らない**（Parameter Store は空の値を持てない。作らなければアプリの既定値が使われる）。
- 値に使える文字：英数字と `. _ : / @ + = , ? & % -`。これ以外が入っていると `fetch-env.sh` が止まる。

### 5.1 前半で作るもの

| 名前（`/ecsite/stg/env/` のあと） | タイプ | 値 |
|---|---|---|
| `SPRING_DATASOURCE_URL` | 文字列 | `jdbc:postgresql://<RDS のエンドポイント>:5432/ecsite?sslmode=verify-full&sslrootcert=/etc/ecsite/rds-global-bundle.pem` |
| `SPRING_DATASOURCE_USERNAME` | 文字列 | `ecsite_app` |
| `SPRING_DATASOURCE_PASSWORD` | **SecureString** | `ecsite_app` のパスワード。**ここで新しく決めて先に入れておき**、6.4 で同じ値を `ecsite_app` に付ける（英数字。例：`openssl rand -hex 24`） |
| `PRODUCT_IMAGE_DIR` | 文字列 | `/var/lib/ecsite/product-images` |
| `WAREHOUSE_FILE_OUTPUT_DIR` | 文字列 | `/var/lib/ecsite/warehouse/out` |
| `WAREHOUSE_FILE_WORK_DIR` | 文字列 | `/var/lib/ecsite/warehouse/work` |
| `PAYJP_PUBLIC_KEY` | 文字列 | PAY.JP の**テスト**の公開キー（`pk_test_`） |
| `PAYJP_SECRET_KEY` | **SecureString** | PAY.JP の**テスト**の秘密キー（`sk_test_`） |
| `PAYJP_CAPTURECONNECTION_CONNECTIONID` | 文字列 | この環境の売上確定の接続の名前。秘密ではない（英数字・`_`・`-`、100 文字まで。例：`stg-1`） |
| `PAYJP_CAPTURECONNECTION_PROVIDERACCOUNTREF` | 文字列 | PAY.JP のアカウントを表す名前。秘密ではない（形式は上と同じ）。開発と同じ PAY.JP アカウントを使うなら、開発の `.env` と同じ値 |
| `PAYJP_CAPTURECONNECTION_MODE` | 文字列 | `TEST` |
| `PAYJP_CAPTURECONNECTION_APIORIGIN` | 文字列 | `https://api.pay.jp` |
| `PAYJP_CUSTOMER_ID_PREFIX` | 文字列 | `ecu-stg1-`（開発の `ecu-dev2-` と別にする） |
| `PAYMENT_AUDIT_HANDLING_HMAC_KEY` | **SecureString** | 新しく作る（手元で `openssl rand -base64 32`）。開発のキーは使わない |
| `PAYMENT_AUDIT_MANUAL_RESEND_HMAC_KEY` | **SecureString** | 同じく新しく作る。上と別の値 |

- RDS のマスターユーザー `ecadmin` のパスワードも、`/ecsite/stg/admin/DB_MASTER_PASSWORD`（**SecureString**、`env` の下ではない）に入れておく。アプリには渡さない。
- 後半で作るもの：`APP_BASE_URL`、`APP_MAIL_FROM`、`SPRING_MAIL_*`、`PAYJP_WEBHOOK_TOKEN`、定期処理の有効化（158-C）。これらがそろうまで、アプリは起動しない（`fetch-env.sh` が止める）。

## 6. EC2

### 6.1 インスタンスの作成

「EC2」→「インスタンスを起動」。

| 項目 | 値 |
|---|---|
| 名前 | `ecsite-stg-app` |
| AMI | **Amazon Linux 2023**、AMI 名の下の「アーキテクチャ」を **64 ビット（Arm）** に変える（既定の x86 のままだと t4g が選べない） |
| インスタンスタイプ | **t4g.small** |
| キーペア | 「キーペアなしで続行」（Session Manager を使う） |
| ネットワーク | デフォルト VPC、パブリック IP の自動割り当て「有効」 |
| ファイアウォール | 「既存のセキュリティグループを選択」→ **`ecsite-stg-web`** |
| ストレージ | **30 GiB、gp3**、「暗号化」を有効 |
| 高度な詳細 → IAM インスタンスプロフィール | **`ecsite-stg-ec2`** |
| 高度な詳細 → メタデータのバージョン | 「V2 のみ（トークンが必要）」（既定） |
| 高度な詳細 → 停止保護・終了保護 | 終了保護を**有効** |

起動したら、「Elastic IP」→「Elastic IP アドレスを割り当てる」→ 名前タグ `ecsite-stg-app-ip` → 「アクション」→「関連付け」で `ecsite-stg-app` に付ける。この IP は後半で DNS に登録する。

### 6.2 ログイン（Session Manager）

「EC2」→ インスタンスを選ぶ →「接続」→「セッションマネージャー」→「接続」。数分たっても接続できないときは、IAM ロール（4.2）が付いているかを確かめる。

ログインすると `ssm-user` になる。以下は `sudo` で行う。

### 6.3 ソフトの準備

```bash
sudo dnf -y update
sudo dnf -y install java-21-amazon-corretto-headless postgresql17
java -version            # 21 であること
psql --version           # 17 であること
timedatectl              # 確かめるだけ。OS のタイムゾーンは UTC のままでよい（アプリは systemd で Asia/Tokyo を指定する）

# アプリ用の OS ユーザーとフォルダー
sudo useradd --system --home-dir /opt/ecsite --shell /sbin/nologin ecsite
sudo mkdir -p /opt/ecsite/bin /etc/ecsite /var/lib/ecsite/product-images /var/lib/ecsite/warehouse/out /var/lib/ecsite/warehouse/work
sudo chown -R ecsite:ecsite /var/lib/ecsite
sudo chmod 711 /etc/ecsite   # 一覧は root だけ。アプリ（ecsite）は名前を知っている証明書だけ読める。ecsite.env は root の 600

# RDS の証明書（DB への接続を検証付きの TLS にするため）
sudo curl -fsSL -o /etc/ecsite/rds-global-bundle.pem https://truststore.pki.rds.amazonaws.com/global/global-bundle.pem
sudo chmod 644 /etc/ecsite/rds-global-bundle.pem
```

- `postgresql17` が見つからないときは `dnf search postgresql` で、17 のクライアントのパッケージ名を確かめる。

### 6.4 アプリ用の DB ユーザーを作る

EC2 から、マスターユーザーで RDS に入る。パスワードは画面で入力する（コマンドに書かない）。

```bash
psql "host=<RDS のエンドポイント> port=5432 dbname=postgres user=ecadmin sslmode=verify-full sslrootcert=/etc/ecsite/rds-global-bundle.pem"
```

psql の中で、次を 1 行ずつ実行する。`\password` で `ecsite_app` のパスワードを 2 回入力する。**5.1 で Parameter Store に入れた `SPRING_DATASOURCE_PASSWORD` と同じ値**にする（入れ忘れていたら、ここで 5.1 のとおり作る。7.2 で `Missing or empty: SPRING_DATASOURCE_PASSWORD` と出るのは、これが原因）。画面には出ない（`\prompt` は入力が画面に出るので使わない）。

```sql
CREATE ROLE ecsite_app LOGIN;
\password ecsite_app
GRANT ecsite_app TO ecadmin;
ALTER DATABASE ecsite OWNER TO ecsite_app;
\c ecsite
ALTER SCHEMA public OWNER TO ecsite_app;
\q
```

- `GRANT ecsite_app TO ecadmin` は、RDS のマスターユーザーが所有者を移すために要る。

## 7. 確かめ（ここまでで終わり）

### 7.1 DB が使えるか

リポジトリの `deploy/sql/check-database.sql` を EC2 に置く（Session Manager の画面で `sudo tee /opt/ecsite/bin/check-database.sql` に貼り付けて Ctrl-D）。そのあと、**`ecsite_app`** で実行する。

```bash
psql -X -v ON_ERROR_STOP=1 "host=<RDS のエンドポイント> port=5432 dbname=ecsite user=ecsite_app sslmode=verify-full sslrootcert=/etc/ecsite/rds-global-bundle.pem" -f /opt/ecsite/bin/check-database.sql
```

- **すべての行が `ok`** であること。
- `pg_control` でエラー（権限がない など）になったときは、一括編集が RDS で使えないことになる。そこで止めて、結果を知らせる（調査の資料 5 章の危険）。
- `track_commit_timestamp` が `NG` なら、3.2 の最後のとおり DB を再起動して、もう一度。

### 7.2 環境変数のファイルを作れるか

リポジトリの `deploy/bin/fetch-env.sh` を `/opt/ecsite/bin/fetch-env.sh` に置き（同じく `sudo tee` で貼り付け）、実行できるようにする。

```bash
sudo chmod 755 /opt/ecsite/bin/fetch-env.sh
sudo /opt/ecsite/bin/fetch-env.sh
```

- 前半では、`Missing or empty:` のあとに**後半で作る 7 つ**（`PAYJP_WEBHOOK_TOKEN APP_BASE_URL APP_MAIL_FROM SPRING_MAIL_HOST SPRING_MAIL_PORT SPRING_MAIL_USERNAME SPRING_MAIL_PASSWORD`）だけが並んで止まるのが**正しい**。ほかの名前も並んだら、5.1 で作り忘れている（Feature169 から、足りない名前をまとめて出す）。`AccessDenied` が出たら 4.2 のインラインポリシーを、`Value has a character that is not allowed` が出たらその名前の値を見直す。
- ファイルの中身（値）は表示しない。

### 7.3 知らせてほしいこと

次の結果を教えてほしい（パスワードやキーは含めない）。

1. 7.1 の結果（すべて `ok` か、`NG`・エラーの行）
2. 7.2 の結果（止まったときの 1 行）
3. RDS のエンジンのバージョン（例：17.x）
4. 作れなかったもの、画面の項目が手順書と違ったところ

## 8. 費用を止めたいとき

- 一時的に止める：EC2 を「停止」、RDS を「一時的に停止」（RDS は 7 日で自動的に起動する）。止めても、ディスク、バックアップ、Elastic IP の費用はかかる。
- RDS を止めて動かすと、DB の再起動と同じ扱いになる（3.4 の承認し直し）。
- 消すときは、RDS の削除保護と EC2 の終了保護を外してから。消す前に、最後のスナップショットを残すかを決める。
