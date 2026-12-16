# Feature174：リリースを開発 PC の 1 つのコマンドで行う

状態：設計承認済み（2026-12-16、D1〜D5 はすべておすすめどおり）。ブランチ `feature/174-release-automation`（main `1037349` から）。12/16 に案 1（開発 PC から AWS CLI と SSM の Run Command で行う）を選んだ。

## 1. いまの流れと、変えたいところ

いま（`docs/operations/aws-staging-release.md`）：

| 段 | 誰が | どこで |
|---|---|---|
| 1. jar を作る（`deploy/bin/build-release.sh`） | Claude | 開発 PC |
| 2. 新しいマイグレーションがあるかを調べて知らせる | Claude | 開発 PC |
| 3. S3 の `releases/` に jar を置く | 利用者 | S3 の画面 |
| 4. 新しいマイグレーションがあれば、RDS のスナップショットを取り、待つ | 利用者 | RDS の画面 |
| 5. `install-release.sh install <jar> <SHA-256>` | 利用者 | EC2（Session Manager） |
| 6. `status`、ログの WARN/ERROR、`/health` を確かめる | 利用者 | EC2 |

3〜6 は、画面とコマンドを行き来する手作業で、SHA-256 の写し間違いやスナップショットの取り忘れが起きうる。これを開発 PC の 1 つのコマンドにまとめる。

## 2. 作るもの

### 2.1 `deploy/bin/release.sh`（開発 PC で実行）

```
deploy/bin/release.sh staging install <コミット>
deploy/bin/release.sh staging status
deploy/bin/release.sh staging rollback
```

`install` の流れ：

1. **確かめる**
   - コミットが `origin/main` に入っていること（ステージングに入れるのは、push した main だけ）。
   - AWS にログインしていること（`aws sts get-caller-identity`）。切れていたら `aws sso login` を案内して止まる。
2. **jar を用意する**：`~/ec-site-releases/` にそのコミットの jar がなければ `build-release.sh` で作る。あれば `.sha256` で中身を確かめて使う。
3. **いまの版を調べる**：EC2 で `install-release.sh status` を Run Command で流し、動いている jar の名前からコミットを読む。
4. **マイグレーションの差を出す**：`git diff --name-only <いま>..<新しい> -- src/main/resources/db/migration`。増えた番号を表示する。
5. **確認**：次を表示し、`yes` と打つまで進まない（D2）。
   - 入れる jar、SHA-256、コミットの 1 行目
   - いま動いている jar
   - 新しいマイグレーション（ある・ない、番号）と、スナップショットを取るかどうか
6. **スナップショット**（新しいマイグレーションがあるときだけ、D3）：`ecsite-stg-before-<コミット 12 桁>` を作り、「利用可能」になるまで待つ（数分）。
7. **S3 に置く**：`releases/<jar>`。すでに同じ名前があれば、置き直さない。
8. **入れ替え**：Run Command で `install-release.sh install <jar> <SHA-256>`。終わるまで待ち、EC2 の出力をそのまま表示する。
9. **入れ替えのあと**：Run Command で `status` と、起動のあとの `journalctl` の WARN/ERROR を表示する。手元から `https://<ホスト名>/health` が `OK` かを見る。

`status`：EC2 の `install-release.sh status` と `/health` を表示する。
`rollback`：確認（`yes`）のあと、Run Command で `install-release.sh rollback`。マイグレーションのある版を戻すときの判断（`aws-staging-release.md` 4 章の表）は、いまと同じく人が行う。スクリプトは、戻す先の jar と、そのあいだに増えたマイグレーションを表示して確認を求める。

### 2.2 設定はリポジトリの外に置く

`~/.config/ecsite/release-staging.conf`（開発 PC。リポジトリには例 `deploy/env/release.conf.example` だけ置く）：

| 名前 | 中身 |
|---|---|
| `AWS_PROFILE` | AWS CLI のプロファイル名（例 `ecsite-stg-release`） |
| `AWS_REGION` | `ap-northeast-1` |
| `ECSITE_ARTIFACT_BUCKET` | S3 のバケット名（アカウント ID と `-an` の付いた名前全体） |
| `ECSITE_INSTANCE_NAME` | EC2 の Name タグ（`ecsite-stg-app`）。インスタンス ID はこれから引く |
| `ECSITE_DB_INSTANCE` | RDS の識別子（`ecsite-stg-db`） |
| `ECSITE_PUBLIC_URL` | `https://staging.ecsite.<domain>` |

本番を作るときは `release-production.conf` を足すだけで、同じスクリプトを使う（本番では確認の文言を変える。158 の本番の段で決める）。

### 2.3 AWS の権限（利用者が画面で作る）

開発 PC に置く権限は、リリースに要るものだけにする。

| 操作 | 対象 |
|---|---|
| `s3:PutObject`、`s3:GetObject` | `arn:aws:s3:::<バケット>/releases/*` |
| `s3:ListBucket`（`releases/` だけ） | バケット |
| `ssm:SendCommand` | `ecsite-stg-app` のインスタンスと、文書 `AWS-RunShellScript` |
| `ssm:GetCommandInvocation`、`ssm:ListCommandInvocations` | すべて（AWS の仕様で絞れない） |
| `ec2:DescribeInstances` | すべて（同上。読むだけ） |
| `rds:CreateDBSnapshot`、`rds:AddTagsToResource` | `ecsite-stg-db` と `ecsite-stg-before-*` のスナップショット |
| `rds:DescribeDBSnapshots` | すべて（同上。読むだけ） |

- 消す権限（スナップショットや jar の削除、EC2・RDS の停止）は持たせない。
- Run Command はインスタンスの root で動くので、「このインスタンスでどんなコマンドでも流せる」権限になる。対象を `ecsite-stg-app` の 1 台に絞り、開発 PC のログインは D1 のとおり短い期限にする。
- EC2 の側は、いまの役割（`AmazonSSMManagedInstanceCore` と、S3 を読む権限）のままでよい。Run Command の結果は 24,000 文字まで返るので、出力は短く絞る。

### 2.4 開発 PC の準備

- AWS CLI v2 を入れる（いまは入っていない）。`sudo` を使わず `~/.local` に入れる。公式の配布元から取り、署名を確かめる。
- `aws configure sso` でプロファイルを作り、`aws sso login --profile ecsite-stg-release` でログインする（ブラウザが開く。D1）。

### 2.5 手順書

- `docs/operations/aws-staging-release.md` を書き直す：ふだんは `release.sh`。いまの手作業（画面とコマンド）は「スクリプトが使えないとき」として残す（D4）。
- AWS の準備（2.3、2.4）の章を足す。

## 3. テスト

- `release.sh` は、偽の `aws` と `git` のコマンド（`PATH` の先頭に置く）で試す。`install-release.sh` を Feature158-D で試したのと同じやり方。
  - 初めての版／同じ版／マイグレーションあり（スナップショットを取る）／なし（取らない）
  - `yes` 以外を打ったら何もしない
  - main に入っていないコミットは断る
  - ログインが切れているときに止まる
  - Run Command が失敗したら、EC2 の出力と、`rollback` の案内を出す
- Maven のテストは変えない（アプリのコードは変えない）。
- 最後に、本物のステージングで `status` と、173 の jar の `install` を行う（158-D の練習を兼ねる）。

## 4. 決めていただくこと

| | 内容 | 私のおすすめ |
|---|---|---|
| D1 | 開発 PC の AWS へのログイン | **IAM Identity Center**（ブラウザでログインし、数時間で切れる一時的な鍵）。そのために AWS Organizations を有効にする（無料。このアカウントが管理アカウントになる）。もう 1 つの案は IAM ユーザーのアクセスキーを `~/.aws` に置くこと（作りは簡単だが、長く使える鍵が PC に残る） |
| D2 | 実行前の確認 | 内容を表示して `yes` と打つ |
| D3 | スナップショット | 新しいマイグレーションがあるときだけ、自動で取って待つ |
| D4 | いまの手作業の手順 | 「スクリプトが使えないとき」として残す |
| D5 | 入れてよいコミット | `origin/main` に入っているものだけ |

## 5. 進め方

| 段 | 中身 | 誰が |
|---|---|---|
| 1 | AWS の準備：Identity Center、権限（2.3）、ユーザー | 利用者（手順は私が出す） |
| 2 | 開発 PC に AWS CLI を入れ、プロファイルを作ってログイン | 私が入れ、ログインは利用者（ブラウザ） |
| 3 | `release.sh`、設定の例、偽のコマンドでのテスト、手順書 | 私 |
| 4 | 本物で `status` → Feature173 の jar で `install`（12/17 の予行演習のあと） | 一緒に |

大きさ：スクリプトと手順書で半日、AWS の準備は 30 分ほど。

## 6. 実装（2026-12-16）

| ファイル | 中身 |
|---|---|
| `deploy/bin/release.sh` | `install` / `status` / `rollback`（2.1 のとおり）。Run Command は `AWS-RunShellScript`、結果を 5 秒ごとに最大 600 秒待つ |
| `deploy/env/release.conf.example` | 2.2 の設定の例。実物は `~/.config/ecsite/release-<env>.conf` |
| `deploy/test/release-test.sh` | 偽の `aws`・`curl` と使い捨ての git リポジトリで 11 件（ログイン切れ、push していないコミット、`yes` 以外、初めての版、マイグレーションなし・あり、同じ版、戻し、古いコミット、入れ替えの失敗、status）。消す・止める呼び出しがないことも見る。`SHOW=1` で出力を表示 |
| `docs/operations/aws-staging-release.md` | 冒頭に「ふだんの入れ替え」、8 章に準備（Identity Center、許可セットのポリシー、`aws configure sso`）。1〜4 章は手作業の予備 |

設計から足したこと：動いている版が新しいコミットの祖先でないとき（古い版を入れようとしたとき）は断る。古い版へは `rollback` か手作業で。
