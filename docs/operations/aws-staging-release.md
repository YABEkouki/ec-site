# AWS のステージング環境：新しい版への入れ替え・戻し・DB の復元

Feature158-D。後半の手順書（`docs/operations/aws-staging-domain.md`）でアプリが動いたあとに使う。

- 入れ替えるもの：アプリの jar。jar は手元で作り、S3 を通して EC2 に置く。`release.sh` は、そのコミットのサーバー側のスクリプト（`/opt/ecsite/bin/` の 3 つ）と環境変数ファイル（Parameter Store から）も、あわせてそろえる（Feature175）。
- **ふだんは「ふだんの入れ替え」（`deploy/bin/release.sh`、Feature174）を使う。** 1〜4 章の手作業は、スクリプトが使えないとき（AWS CLI が動かない、ログインできないなど）の手順として残す。
- DB のマイグレーションは、アプリの起動時に Flyway が流す。**DB を前の形に戻す仕組みはない**。DB を戻すのは、スナップショットからの復元（5 章）だけ。
- アプリは EC2 の 1 台で 1 つだけ動かす。入れ替えのあいだ（1〜2 分）は画面が使えない。

## ふだんの入れ替え（`release.sh`、Feature174）

準備（初めてだけ）は 8 章。開発の PC（WSL）で行う。

```bash
aws sso login --profile ecsite-stg-release          # ブラウザでログイン（数時間で切れる）
deploy/bin/release.sh staging status                # いま動いている版、前の版、/health
deploy/bin/release.sh staging install <コミット>      # 入れ替え
deploy/bin/release.sh staging rollback              # 直前の版に戻す
```

`install` がすること（`yes` と打つまで、何も変えない）：

1. コミットが `origin/main` に入っているかを確かめる（入っていなければ断る）。入れる前に、そのコミットで全体の回帰テストを通しておくこと。
2. `~/ec-site-releases/` にそのコミットの jar がなければ `build-release.sh` で作る。`.sha256` で中身を確かめる。
3. EC2 で動いている版を読み、そこから**増えたマイグレーション**を出す。動いている版が新しいコミットの祖先でなければ断る（古い版へは `rollback` か、1〜4 章）。
   - 同じ Run Command で、Parameter Store の `ECSITE_ENV_PREFIX` の下にある**名前の一覧**（値は読まない）と、`/opt/ecsite/bin/` の `fetch-env.sh`、`install-release.sh`、`admin-account.sh`、`maintenance.sh`（Feature177）の SHA-256 を読む（Feature175）。
   - そのコミットの `fetch-env.sh --print-required` の名前が 1 つでも Parameter Store に無ければ、足りない名前を出して止まる（何も変えない）。`aws-staging-domain.md` の 5 章の表で作ってから、やり直す。
4. 入れる jar、SHA-256、増えたマイグレーション、取るスナップショットの名前、`Settings:`（必須の名前の数）、`Scripts:`（4 つのスクリプトが `new` / `update` / `same` のどれか）を表示して、確認を求める。
5. マイグレーションが増えるときだけ、RDS のスナップショット `ecsite-stg-before-<コミット 12 桁>` を取り、「利用可能」になるまで待つ（数分）。
6. jar を S3 の `releases/` に置く（同じ名前があれば置き直さない）。
6a. `new` / `update` のスクリプトを S3 の `releases/scripts/<コミット 12 桁>/` に置き、EC2 で取ってきて SHA-256 を確かめ、`/opt/ecsite/bin/` に置く（root、755）。続けて `fetch-env.sh <ECSITE_ENV_PREFIX>` を流す（**毎回**。Parameter Store を正とする）。ここで失敗したら jar は入れ替えずに止まる。
7. EC2 で `install-release.sh install <jar> <SHA-256>` を Run Command で流し、出力を表示する。起動しなければ `rollback` のコマンドを表示して止まる。
8. 入れ替えのあと：`status`、起動後の WARN/ERROR（最大 20 行）、手元からの `/health` を表示する。

そのあとは 3.3 の 3〜4（「運用の状態」と、その版で変えたところ）をブラウザで確かめる。「運用の状態」のいちばん上の「動いている版」に、入れたコミット（12 桁）と DB のマイグレーションが出る（Feature181）。

`rollback` は、戻す先の jar と、そのあいだに増えたマイグレーションを表示して確認を求める。マイグレーションが出たら、4 章の表で戻してよいかを決めてから `yes` と打つ。

- スクリプトは消す・止める操作をしない（権限もない。8.2）。DB の復元（5 章）は、これまでどおり画面で行う。
- ログインが切れていると `Not logged in to AWS. Run: aws sso login …` で止まる。
- 偽の `aws` で試すテスト：`deploy/test/release-test.sh`（AWS には何も送らない）。
- Parameter Store の値を変えたいだけのとき（jar は同じ）：EC2 で `sudo /opt/ecsite/bin/fetch-env.sh` のあと `sudo systemctl restart ecsite`（これまでどおり）。
- Feature175 より前のコミットは、`fetch-env.sh` が名前を出せないので `release.sh` が断る。そのときは 1〜4 章で入れる。

### メンテナンス画面と合わせて入れ替える（Feature177）

お客様に見せずに入れ替えて確かめたいとき（DB の変更が大きい版、DB の復元、158-D の練習など）。設計は `docs/feature177/maintenance-mode.md`、Caddy への入れ方は `aws-staging-domain.md` の 2.3。

1. 自分の回線の IP が `/etc/caddy/caddy.env` の `ECSITE_MAINTENANCE_ALLOW` に入っているかを見る（`sudo /opt/ecsite/bin/maintenance.sh status`）。家の回線の IP は変わることがある。変えたら `sudo systemctl reload caddy`。
2. EC2 で `sudo /opt/ecsite/bin/maintenance.sh on`。お客様（通さない IP）には「ただいまメンテナンス中です」（503）が出る。`/health` と `/webhooks/payjp` はアプリに届く。
3. 手元で `deploy/bin/release.sh staging install <コミット>`。
4. 自分の PC（通す IP）のブラウザで、3.3 の 3〜4 を確かめる。スマートフォンのモバイル回線（通さない IP）では、メンテナンスの画面が出ることも見る。
5. EC2 で `sudo /opt/ecsite/bin/maintenance.sh off`。Caddy の再読み込みは要らない（すぐに戻る）。

- `release.sh` は on/off をしない（確かめる前に開いてしまわないように）。
- メンテナンスにしていなくても、アプリが止まっている間（入れ替えの 1 分ほど）は、同じ画面が 503 で出る。
- `/health` はメンテナンス中でもアプリに届くので、アプリが止まれば死活のアラームは今までどおり鳴る。
- 偽のアプリで Caddyfile を試すテスト：`CADDY=<caddy 2.11.9> deploy/test/maintenance-test.sh`。

## 0. 使うもの

| もの | 場所 | 役目 |
|---|---|---|
| `deploy/bin/build-release.sh` | 手元（開発の PC） | 1 つのコミットから jar を作り、SHA-256 を出す |
| S3 `ecsite-stg-artifacts-<アカウント ID>/releases/` | AWS | jar の置き場所 |
| `/opt/ecsite/bin/install-release.sh` | EC2 | jar を取り、確かめ、切り替えて起動する。前の jar に戻す |
| `/opt/ecsite/releases/` | EC2 | 置いた jar。`previous` に直前の jar の場所が残る |
| `/opt/ecsite/ec-site.jar` | EC2 | 動かす jar へのリンク（`ecsite.service` が読む） |

## 1. 版を作る（手元：Claude）

1〜4 章は、`release.sh` を使えないときの手作業の手順。

1. 入れ替えるコミットで、全体の回帰テストをすべて通す。
2. `deploy/bin/build-release.sh <コミット>` で jar を作る。
   - そのコミットの一時的な作業フォルダで作るので、まだコミットしていない変更は入らない。
   - 出力：`~/ec-site-releases/ec-site-<日付>-<コミット 12 桁>.jar` と `.sha256`、含まれる最新のマイグレーション。
3. 利用者に次を知らせる。
   - jar のファイル名、SHA-256
   - 今ステージングで動いている版から、**新しいマイグレーションがあるか**（ある場合は番号）
   - 新しいマイグレーションがある場合、**前の jar が新しい DB で動くか**（4 章の判断に使う）

## 2. S3 に置く（利用者）

「S3」→ `ecsite-stg-artifacts-<アカウント ID>` → `releases/` →「アップロード」で jar を置く。`.sha256` のファイルは置かなくてよい（SHA-256 はコマンドに直接渡す）。

## 3. 入れ替える（利用者：EC2）

### 3.1 入れ替えの前

- 新しいマイグレーションがある版では、**先に DB のスナップショットを取る**。
  - 「RDS」→ `ecsite-stg-db` →「アクション」→「スナップショットの取得」。名前 `ecsite-stg-before-<コミット 12 桁>`。
  - 状態が「利用可能」になるまで待つ（数分）。
- 新しいマイグレーションがない版では、スナップショットは要らない（毎日の自動バックアップがある）。
- 一括編集の承認は止めなくてよい（アプリの再起動では承認は消えない。DB の再起動のときだけ）。

### 3.2 入れ替え

```bash
sudo /opt/ecsite/bin/install-release.sh install <jar のファイル名> <SHA-256>
```

- `Started: … answers on http://127.0.0.1:8080/login.` と出れば、新しい版が動いている。
- SHA-256 が違うときは、取ったファイルを消して止まる（切り替えない）。
- 同じ版がすでに動いているときは、何もしない。
- 4 分たっても起動しないときは、`journalctl` の見方と、戻すコマンドが表示される（4 章）。

### 3.3 入れ替えのあと

1. `sudo /opt/ecsite/bin/install-release.sh status`：`Running` が新しい jar、`Previous` が前の jar。
2. `sudo journalctl -u ecsite --since "10 min ago" | grep -E ' (WARN|ERROR) '`：何も出ないこと（`-p warning` ではアプリのログを拾えない。Feature168）。CloudWatch のアラーム `ecsite-stg-app-error` が「OK」のままであること（`docs/operations/aws-staging-monitoring.md`）。
3. 管理画面「運用の状態」（`/admin/operations`）：一括編集の承認が RUNNING で使える状態のまま。定期処理の状態が入れ替えの前と同じ。
4. その版で直したところ・足したところを、ブラウザで確かめる（版ごとに Claude が手順を出す）。

## 4. jar を戻す（利用者：EC2）

```bash
sudo /opt/ecsite/bin/install-release.sh rollback
```

直前の jar（`Previous`）に切り替えて起動する。もう一度 `rollback` すると、また入れ替えたほうの jar に戻る。

戻してよいかは、新しいマイグレーションの有無で決まる。

| 入れ替えた版 | jar を戻してよいか |
|---|---|
| 新しいマイグレーションがない | **戻してよい** |
| 新しいマイグレーションがあり、1 章で「前の jar が新しい DB で動く」と知らせた | **戻してよい**（DB は新しい形のまま） |
| 新しいマイグレーションがあり、「動かない」または未確認 | jar だけ戻さない。Claude に知らせる。必要なら 5 章で DB をスナップショットに戻してから、jar を戻す |

- 前の jar は、新しい DB でも起動はする（Flyway は、自分の知らない新しいマイグレーションを無視する。12/08 に確かめた）。ただし、DB の形が前のコードと合わないと、画面や定期処理がエラーになることがある。そのため、上の表で判断する。
- マイグレーションを取り消す SQL を手で流したり、Flyway の repair を使ったりはしない。

## 5. DB を戻す（スナップショットからの復元）

DB の中身がおかしくなったとき、または 4 章の表で「DB を戻す」となったときだけ行う。**スナップショットのあとに起きたこと（注文、決済、メールの記録など）は消える**。

### 5.1 注意

- ステージングでも、復元のあとに PAY.JP（テストモード）とのずれが出る。スナップショットのあとに作った決済は PAY.JP には残るが、DB からは消える。DB に残った決済は、定期の決済照合の監査（5 分ごと）がずれを記録する。
- 復元すると DB は**新しいインスタンス**になる（エンドポイントが変わる）。元のインスタンスは、確かめが済むまで消さない。
- 一括編集の承認は、復元した DB ではやり直しになる。
  - 12/22 の練習（158-D）では、スナップショットから復元した DB で変わったのは `boot` だけだった（`cluster`・`timeline`・`databaseOid` は同じ）。そのため 5.2 の 7 で、同じ世代のまま承認し直せる。
- 復元した DB は、元の DB と識別子で区別できない（上のとおり `boot` しか違わない）。**元の DB に書くアプリが残っていないこと**（5.2 の 1 で止めること）は、承認の仕組みでは確かめられないので、人が確かめる。
- かかる時間の目安（12/22 の練習）：手動スナップショット 8 分、復元 10 分。つなぎ替えと確かめを入れて、全体で 30 分ほど。その間はメンテナンス画面を出しておく（「メンテナンス画面と合わせて入れ替える」）。

### 5.2 手順

1. アプリを止める：`sudo systemctl stop ecsite`
2. 「RDS」→「スナップショット」→ 戻したいスナップショット →「アクション」→「スナップショットを復元」。
   - DB インスタンス識別子：`ecsite-stg-db-r<日付>`（例：`ecsite-stg-db-r20261215`）
   - そのほかは前半 3.2 と同じ（db.t4g.micro、シングル AZ、パブリックアクセスなし、セキュリティグループ `ecsite-stg-db` だけ、パラメータグループ `ecsite-stg-pg17`、マイナーバージョン自動アップグレードはオフ、削除保護は有効）。
   - 決まった時刻まで戻したいときは、スナップショットではなく、元のインスタンスの「アクション」→「特定時点への復元」を使う（自動バックアップの 7 日以内）。
3. 状態が「利用可能」になったら、新しいエンドポイントを控える。
4. Parameter Store の `/ecsite/stg/env/SPRING_DATASOURCE_URL` を「編集」し、エンドポイントだけを新しいものに変える。
5. EC2 で：`sudo /opt/ecsite/bin/fetch-env.sh`
6. 新しい DB で、前半の 7.1（`check-database.sql`）を `ecsite_app` で流し、すべて `ok` を確かめる（新しいエンドポイントで）。
7. 一括編集の承認を確かめる（後半 6.5 の `run` を、新しいエンドポイントで定義し直して使う）。
   - `run -v action=status` を見る。`currentIdentity` と `approvedIdentity` を比べる。
   - 違うのが `boot` だけなら、前半 3.4 と同じく `stop` → `probe` → `check` → `enable`（**同じ世代**）で承認し直す。
   - `cluster`、`timeline`、`databaseOid` などほかも違うときは、**そこで止めて Claude に知らせる**（特定時点への復元では `timeline` が変わることがある）。承認しないままでもアプリは動き、一括編集だけが使えない。
8. アプリを起動する：`sudo systemctl start ecsite`。`journalctl` で `Started EcSiteApplication` を見る。
9. 管理画面で、戻した時点の注文があること、「運用の状態」を確かめる。
10. 確かめが済んだら、元のインスタンス（`ecsite-stg-db`）を消すかを決める。消すときは「変更」で削除保護を外してから「削除」。最後のスナップショットを残すかを聞かれたら、残す。

## 6. 片付け

- EC2 の `/opt/ecsite/releases/` には、今の jar と前の jar と、もう 1 つ前までを残し、それより古い jar は消す（1 つ 65MB ほど）。
  - 消してよいのは、`status` の `Running` と `Previous` 以外。
- S3 の `releases/` も同じく、古いものから消してよい。
- 手動のスナップショット（`ecsite-stg-before-…`）は、次の版を入れてしばらく問題がなければ消す（自動バックアップとは別に費用がかかる）。

## 7. 練習（158-D）

後半の手順書が済んでアプリが動いたら、次を 1 回ずつ通す。

1. 版 1（今のもの）が動いている状態で、版 2 を作って入れ替える（3 章）。
2. 版 1 に戻し（4 章）、もう一度版 2 にする。
3. 手動スナップショットを取り、そこから**別の名前のインスタンスに復元するところまで**行う（5.2 の 2〜3 と 6）。アプリは元の DB のまま。確かめたら、復元したインスタンスを消す。
4. かかった時間と、手順書と違ったところを記録する。

12/22 に 1 回通した。結果は `docs/feature158/aws-production-investigation.md` の 12 章。

## 8. `release.sh` の準備（初めてだけ）

### 8.1 IAM Identity Center を有効にする（利用者：AWS の画面）

1. リージョンを「アジアパシフィック（東京）」にして、「IAM Identity Center」→「有効にする」。「AWS Organizations で有効にする」を選ぶ（組織ができ、このアカウントが管理アカウントになる。料金はかからない）。
   - 2026-12 の画面では、続けて「インスタンス設定」を選ぶ。**「単一リージョンインスタンス」**（東京）にする。既定の「マルチリージョン」は米国西部にも写し、暗号化にアカウントのカスタマーマネージドキー（KMS、月額の料金）を使う。ログインに使うだけなので要らない。
   - 「このアカウントにはリソースを保存しないことを勧めます」と出るが、ステージングは 1 つのアカウントのまま進めてよい（権限は 8.2 の許可セットで絞る）。本番でアカウントを分けるかは、本番を作るときに決める。
2. 「ユーザー」→「ユーザーを追加」。ユーザー名（例 `release-<名前>`）、メールアドレス、氏名を入れる。届いた招待メールからパスワードを決め、MFA（認証アプリ）を登録する。

### 8.2 許可セット（リリースに要る権限だけ）

「許可セット」→「許可セットを作成」→「カスタム許可セット」→「インラインポリシー」に、次を貼る。`<アカウント ID>` と `<バケット名>`（`-an` まで含む名前全体）を置き換える。

```json
{
  "Version": "2012-10-17",
  "Statement": [
    { "Sid": "ReleaseJars", "Effect": "Allow",
      "Action": ["s3:PutObject", "s3:GetObject"],
      "Resource": "arn:aws:s3:::<バケット名>/releases/*" },
    { "Sid": "ListReleases", "Effect": "Allow", "Action": "s3:ListBucket",
      "Resource": "arn:aws:s3:::<バケット名>",
      "Condition": { "StringLike": { "s3:prefix": "releases/*" } } },
    { "Sid": "RunOnTheAppInstance", "Effect": "Allow", "Action": "ssm:SendCommand",
      "Resource": "arn:aws:ec2:ap-northeast-1:<アカウント ID>:instance/*",
      "Condition": { "StringEquals": { "ssm:resourceTag/Name": "ecsite-stg-app" } } },
    { "Sid": "RunShellScriptDocument", "Effect": "Allow", "Action": "ssm:SendCommand",
      "Resource": "arn:aws:ssm:ap-northeast-1::document/AWS-RunShellScript" },
    { "Sid": "ReadCommandResults", "Effect": "Allow",
      "Action": ["ssm:GetCommandInvocation", "ssm:ListCommandInvocations", "ec2:DescribeInstances", "rds:DescribeDBSnapshots"],
      "Resource": "*" },
    { "Sid": "SnapshotBeforeRelease", "Effect": "Allow",
      "Action": ["rds:CreateDBSnapshot", "rds:AddTagsToResource"],
      "Resource": [
        "arn:aws:rds:ap-northeast-1:<アカウント ID>:db:ecsite-stg-db",
        "arn:aws:rds:ap-northeast-1:<アカウント ID>:snapshot:ecsite-stg-before-*" ] }
  ]
}
```

- 名前 `ecsite-stg-release`、セッションの期間 **4 時間**。
- 削除・停止の権限は入れない。Run Command は EC2 の root で動くので、対象は Name タグが `ecsite-stg-app` のインスタンスだけにしてある。
- 「AWS アカウント」→ このアカウント →「ユーザーまたはグループを割り当て」→ 8.1 のユーザー → 許可セット `ecsite-stg-release`。
- 「設定」の **AWS access portal URL** の「IPv4 専用」（`https://d-…awsapps.com/start`）を控える（8.3 で使う。秘密ではない）。

### 8.3 開発の PC（WSL）

1. AWS CLI v2（Claude が `~/.local` に入れる。`sudo` は使わない）。
2. プロファイルを作る（利用者。ブラウザが開く）：

   ```bash
   aws configure sso --profile ecsite-stg-release
   ```

   - SSO session name：`ecsite`、SSO start URL：8.2 で控えた URL、SSO region：`ap-northeast-1`、registration scopes：そのまま。
   - WSL ではブラウザが自動で開かない（`gio: … Operation not supported`）。表示された URL を Windows のブラウザで開いてログインし、許可する（`127.0.0.1` への戻りは WSL に届く）。届かなければ Ctrl+C で止め、`--use-device-code` を付けてやり直す。
   - アカウントとロールが 1 つずつなら自動で選ばれる。CLI default client Region：`ap-northeast-1`、output format：`json`。最後の「AWS skills … for your AI coding agent(s)?」は `n`。
   - Region を空のまま進めたら：`aws configure set region ap-northeast-1 --profile ecsite-stg-release`。
   - AWS CLI は `~/.local/bin/aws`。`PATH` に `~/.local/bin` がなければ足す（Ubuntu の `~/.profile` は、そのフォルダがあれば次のログインから足す）。
3. 設定ファイル（Claude）：`deploy/env/release.conf.example` を `~/.config/ecsite/release-staging.conf` に写し、バケット名と `ECSITE_PUBLIC_URL` を入れる（リポジトリには入れない）。
4. 確かめる：`deploy/bin/release.sh staging status` で、いまの版と `Health: OK` が出る（2026-12-16 に確かめた）。

