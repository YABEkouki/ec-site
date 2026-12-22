# AWS のステージング環境：監視と通知の手順書

Feature168。AWS のステージング環境で、次のことが起きたらメールで知らせる。

- アプリが応えない
- EC2 や RDS の調子が悪い
- ディスクやメモリが足りなくなりそう
- アプリのログに ERROR が出た
- アプリのログに WARN が出た（1 時間ごとにまとめて）

アプリのログは CloudWatch Logs に 30 日残す。

- 前半の手順書（`docs/operations/aws-staging.md`）が済んでいること。
- **第 1 部**（1〜5 章）はドメインがなくても行える。前半が済んでいれば、今すぐ作れる。
- **第 2 部**（6〜7 章）は、後半の手順書（`docs/operations/aws-staging-domain.md`）でアプリが動いてから行う。
- 業務の異常（決済の監査で見つかった食い違いなど）は、ここではなくアプリの「決済監査メール通知」で知らせる（`docs/operations/production-enabling.md`）。この手順書は、その手前の「動いているか」を見る。
- リージョンは、特に書いていない限り**アジアパシフィック（東京）ap-northeast-1**。Route 53 のヘルスチェックの通知だけは、AWS の決まりで**米国東部（バージニア北部）us-east-1** に作る（7 章）。

## 0. できあがるもの

| 見るもの | 名前 | 知らせる条件 | 作る章 |
|---|---|---|---|
| EC2 の土台（AWS 側の故障） | `ecsite-stg-ec2-system-check` | 2 分続けて失敗。**自動で別のホストに移して復旧**する | 2 |
| EC2 の OS | `ecsite-stg-ec2-instance-check` | 3 分続けて失敗。**自動で再起動**する | 2 |
| EC2 の CPU | `ecsite-stg-ec2-cpu` | 平均 80% 超が 15 分続く | 2 |
| EC2 のディスク（`/`） | `ecsite-stg-ec2-disk` | 使用 80% 超 | 4 |
| EC2 のメモリ | `ecsite-stg-ec2-memory` | 使用 90% 超が 15 分続く | 4 |
| RDS の空き容量 | `ecsite-stg-rds-storage` | 4 GiB 未満（20 GiB のうち） | 5 |
| RDS の CPU | `ecsite-stg-rds-cpu` | 平均 80% 超が 15 分続く | 5 |
| アプリのログの ERROR | `ecsite-stg-app-error` | 5 分のあいだに 1 件以上 | 6 |
| アプリのログの WARN | `ecsite-stg-app-warn` | 1 時間のあいだに 1 件以上（Feature183） | 6.4 |
| アプリの死活（外から） | `ecsite-stg-health` | `https://staging.ecsite.<domain>/health` が 3 回続けて失敗（30 秒ごと） | 7 |

- 通知はすべて、SNS のトピックからメールで届く。アラームが「OK」に戻ったときにも届く。
- `/health` は、アプリが DB に簡単な問い合わせ（`select 1`）をして、答えがあれば `OK`（200）、なければ `NG`（503）を返す。ログインは要らない。ほかの情報は出さない。

### 0.1 費用の見込み

| もの | 月の費用（目安） |
|---|---|
| Route 53 のヘルスチェック（AWS のエンドポイント、HTTPS） | 約 1.5 USD |
| CloudWatch のアラーム 10 個 | 無料枠（10 個）の中。枠の外なら約 1 USD |
| カスタムメトリクス 4 個（ディスク、メモリ、ERROR の数、WARN の数） | 無料枠（10 個）の中。枠の外なら約 1.2 USD |
| CloudWatch Logs（アプリのログ、30 日） | ステージングの量なら数セント |
| SNS のメール | 無料枠（月 1,000 通）の中 |

合計で月 2〜4 USD ほど。前半 1 章の予算（70 USD）に収まる。

## 1. 通知先（SNS）

1. 「Simple Notification Service」→「トピック」→「トピックの作成」。
2. タイプ **スタンダード**、名前 **`ecsite-stg-alerts`** で作成。
3. 作ったトピックで「サブスクリプションの作成」→ プロトコル **E メール**、エンドポイントに通知を受けるアドレスを入れて作成。
4. そのアドレスに届く「AWS Notification - Subscription Confirmation」のリンクを開く。サブスクリプションの状態が「確認済み」になる。
5. 試しに送る：トピックの画面で「メッセージの発行」→ 件名 `test`、本文 `test` で発行。メールが届けばよい。

- 通知先のアドレスはチャットに書かなくてよい。

## 2. EC2 のアラーム（標準のメトリクス）

「CloudWatch」→「アラーム」→「アラームの作成」→「メトリクスの選択」→「EC2」→「インスタンス別メトリクス」→ インスタンス ID（`ecsite-stg-app`）の行で、下の表のメトリクスを選ぶ。

- メトリクスは 20 個以上あり、1 ページに収まらない。検索欄にメトリクス名（例：`StatusCheckFailed_System`）を入れて絞り込む。1 つのアラームに 1 つのメトリクスを選ぶ。

| 名前 | メトリクス | 統計・期間 | 条件 | データポイント | 通知とアクション |
|---|---|---|---|---|---|
| `ecsite-stg-ec2-system-check` | `StatusCheckFailed_System` | 最大・1 分 | 以上 1 | 2 / 2 | 「アラーム状態」で `ecsite-stg-alerts` に通知。「EC2 アクション」→「アラーム状態」→**このインスタンスを復旧** |
| `ecsite-stg-ec2-instance-check` | `StatusCheckFailed_Instance` | 最大・1 分 | 以上 1 | 3 / 3 | 同じ通知。「EC2 アクション」→**このインスタンスを再起動** |
| `ecsite-stg-ec2-cpu` | `CPUUtilization` | 平均・5 分 | より大きい 80 | 3 / 3 | 同じ通知だけ |

- 「データポイント」は、画面の「その他の設定」→「アラームを実行するデータポイント」。`2 / 2` は「2 回のうち 2 回」。
- 「欠落データの処理」は、どれも既定（「見つからないデータを見つからないものとして処理」）のままでよい。
- 「通知」で「OK 状態」の通知も足すと、直ったときにも届く（足すのがおすすめ）。
- EC2 アクションを付けるとき、ロールを聞かれたら既定（AWS が作るサービスリンクロール）でよい。
- 復旧や再起動のあと、アプリは systemd で自動で起動する（`ecsite.service` の `WantedBy=multi-user.target`）。

## 3. CloudWatch エージェント（EC2 のディスク・メモリとアプリのログ）

EC2 の標準のメトリクスには、ディスクとメモリがない。CloudWatch エージェントを入れて送る。アプリのログもこのエージェントが送る。

### 3.1 IAM ロールに許可を足す

「IAM」→「ロール」→ **`ecsite-stg-ec2`** →「許可を追加」→「ポリシーをアタッチ」→ **`CloudWatchAgentServerPolicy`** を付ける。

### 3.2 入れる（EC2）

Session Manager で EC2 に入る。

```bash
sudo dnf -y install amazon-cloudwatch-agent
```

リポジトリの `deploy/cloudwatch/amazon-cloudwatch-agent.json` を EC2 に置く（Session Manager の画面で次のコマンドを打ち、ファイルの中身を貼り付けて Ctrl-D）。

```bash
sudo tee /opt/aws/amazon-cloudwatch-agent/etc/amazon-cloudwatch-agent.json > /dev/null
```

設定を読ませて起動する。

```bash
sudo /opt/aws/amazon-cloudwatch-agent/bin/amazon-cloudwatch-agent-ctl -a fetch-config -m ec2 -s \
  -c file:/opt/aws/amazon-cloudwatch-agent/etc/amazon-cloudwatch-agent.json
sudo /opt/aws/amazon-cloudwatch-agent/bin/amazon-cloudwatch-agent-ctl -a status
```

- `status` で `"status": "running"` と出ればよい。
- 設定の中身：
  - ディスク（`/` の使用率）とメモリ（使用率）を 1 分ごとに送る。
  - アプリのログ `/var/log/ecsite/ecsite.log` をロググループ **`/ecsite/stg/app`** に送り、**30 日**残す。
- アプリがまだ動いていなければ、ログのファイルはまだない。エージェントはファイルができるのを待つので、このままでよい（6 章で確かめる）。
- エラーのときは `sudo tail -n 50 /opt/aws/amazon-cloudwatch-agent/logs/amazon-cloudwatch-agent.log` を見る。よくあるのは、3.1 の許可が足りないこと。

### 3.3 メトリクスが届いたか

5 分ほど待ってから、「CloudWatch」→「メトリクス」→「すべてのメトリクス」→ **`CWAgent`** を見る。

- `InstanceId, fstype, path` の中に、`disk_used_percent`（path が `/`）がある。
- `InstanceId` の中に、`mem_used_percent` がある。

## 4. ディスクとメモリのアラーム

2 章と同じ流れで、メトリクスだけ `CWAgent` から選ぶ。

| 名前 | メトリクス | 統計・期間 | 条件 | データポイント |
|---|---|---|---|---|
| `ecsite-stg-ec2-disk` | `CWAgent` →「InstanceId, fstype, path」→ `disk_used_percent`（path `/`） | 最大・5 分 | より大きい 80 | 1 / 1 |
| `ecsite-stg-ec2-memory` | `CWAgent` →「InstanceId」→ `mem_used_percent` | 平均・5 分 | より大きい 90 | 3 / 3 |

- 通知は `ecsite-stg-alerts`（「OK 状態」も足すのがおすすめ）。EC2 アクションは付けない。
- アプリは最大 1 GiB のヒープで動く（`ecsite.service` の `-Xmx1g`）。t4g.small（2 GiB）では、使用率は 60〜75% あたりになる見込み。90% を超え続けるなら、何かがおかしい。

## 5. RDS のアラーム

「メトリクスの選択」→「RDS」→「**RDS > DBInstanceIdentifier**」（以前の画面の「データベース別メトリクス」）→ `ecsite-stg-db` の行。ほかの枠（DatabaseClass、EngineName、データベース全体）は集計なので使わない。

| 名前 | メトリクス | 統計・期間 | 条件 | データポイント |
|---|---|---|---|---|
| `ecsite-stg-rds-storage` | `FreeStorageSpace` | 最小・5 分 | より小さい **4294967296**（4 GiB、バイトで入れる） | 1 / 1 |
| `ecsite-stg-rds-cpu` | `CPUUtilization` | 平均・5 分 | より大きい 80 | 3 / 3 |

- 通知は `ecsite-stg-alerts`（「OK 状態」も足すのがおすすめ）。
- ストレージは自動では増えない設定（前半 3.2）。空き容量の通知が来たら、何が増えたかを調べてから、ストレージを増やすかを決める。

ここまでで**第 1 部は終わり**。

## 6. アプリのログ（第 2 部：アプリが動いてから）

アプリは、画面に出すログと同じものを `/var/log/ecsite/ecsite.log` にも書く（`server` プロファイル）。

- フォルダーは systemd が作る（`ecsite.service` の `LogsDirectory=ecsite`）。後半 6.2 で置く `ecsite.service` が、Feature168 のものであること。
- 1 つのファイルが 20 MB を超えると次のファイルに移る。古いファイルは 14 日か、合わせて 1 GB を超えたら消える。

### 6.1 ログが届いたか

1. EC2 で `sudo ls -l /var/log/ecsite/`：`ecsite.log` がある。
2. 「CloudWatch」→「ロググループ」→ **`/ecsite/stg/app`**：
   - 「保持」が **1 か月（30 日）**。
   - ログストリーム（インスタンス ID の名前）を開くと、`Started EcSiteApplication` の行がある。
   - 例外の行（`at com.example…` など）は、前の行と 1 つのイベントにまとまっている。

### 6.2 ERROR を数える（メトリクスフィルター）

1. ロググループ `/ecsite/stg/app` を選ぶ →「アクション」→「メトリクスフィルターを作成」。
2. フィルターパターン：**`" ERROR "`**（ダブルクォートと前後の空白も含めて入れる。ログのレベルの欄だけを拾い、本文中の `error` などは拾わない）。
3. 「パターンをテスト」で、ログのデータに次の 2 行を貼り、「パターンをテスト」を押す。**1 行目だけ**が当たればよい。

   ```text
   2026-12-11T10:00:00.000+09:00 ERROR 1234 --- [ec-site] [main] c.e.ecsite.Example : test
   2026-12-11T10:00:00.000+09:00  INFO 1234 --- [ec-site] [main] c.e.ecsite.Example : error_code=X
   ```

4. 次へ：フィルター名 `ecsite-stg-app-error`、メトリクス名前空間 **`ECSite/Staging`**（新規）、メトリクス名 **`AppErrorCount`**、メトリクス値 **1**、デフォルト値 **0**。単位はなしでよい。
5. 作成。

### 6.3 ERROR のアラーム

ロググループ `/ecsite/stg/app` →「メトリクスフィルター」のタブ → `ecsite-stg-app-error` を選ぶ →「アラームを作成」。メトリクス（`ECSite/Staging` の `AppErrorCount`）が入った状態で開く。

- 「アラームの作成」→「メトリクスの選択」からは、フィルターを作ったあとにログが 1 行も届いていないと `ECSite/Staging` が出てこない（アプリが静かなあいだはよくある）。上の入口なら、記録がなくても作れる。

| 名前 | 統計・期間 | 条件 | データポイント | 欠落データの処理 |
|---|---|---|---|---|
| `ecsite-stg-app-error` | 合計・5 分 | 以上 1 | 1 / 1 | **見つからないデータを適正として処理** |

- 通知は `ecsite-stg-alerts`。
- 通知が来たら、ロググループで「ログイベントを検索」に `" ERROR "` と入れて、その時刻の行を見る。アプリの中の調査は、その行を Claude に渡す（お客様の個人情報やキーが含まれていないかを見てから）。
- `OPERATIONS_ALERT` の行は、管理画面「運用の状態」の警告をアプリが知らせたもの（Feature183）。DB の再起動で Feature125 の承認が外れたときも、これで届く。対応は `docs/feature183/operations-alert.md` の「メールが来たら」。

### 6.4 WARN を数える（Feature183）

ERROR のほかに、WARN も数えて知らせる。WARN の多くは「あとで再試行する」という一時的なものだが、続くなら調べたいものもある（お客様や IP のログインの停止、倉庫ファイルの書き出しの失敗、カードの登録が確かめられない、など）。開発環境では 1 日に 0〜2 件なので、1 時間ごとにまとめて知らせる。

- すでに 6.2・6.3 を作ってあれば、ここだけ足せばよい。

1. ロググループ `/ecsite/stg/app` →「アクション」→「メトリクスフィルターを作成」。
2. フィルターパターン：**`" WARN "`**（ダブルクォートと前後の空白も含めて入れる）。
3. 「パターンをテスト」で、ログのデータに次の 3 行を貼り、「パターンをテスト」を押す。**1 行目だけ**が当たればよい。

   ```text
   2026-12-22T10:00:00.000+09:00  WARN 1234 --- [ec-site] [main] c.e.ecsite.Example : test
   2026-12-22T10:00:00.000+09:00 ERROR 1234 --- [ec-site] [main] c.e.ecsite.Example : test
   2026-12-22T10:00:00.000+09:00  INFO 1234 --- [ec-site] [main] c.e.ecsite.Example : warn_code=X
   ```

4. 次へ：フィルター名 `ecsite-stg-app-warn`、メトリクス名前空間 **`ECSite/Staging`**（6.2 で作ったもの）、メトリクス名 **`AppWarnCount`**、メトリクス値 **1**、デフォルト値 **0**。単位はなしでよい。
5. 作成。

### 6.5 WARN のアラーム（Feature183）

ロググループ `/ecsite/stg/app` →「メトリクスフィルター」のタブ → `ecsite-stg-app-warn` を選ぶ →「アラームを作成」（6.3 と同じ入口）。

| 名前 | 統計・期間 | 条件 | データポイント | 欠落データの処理 |
|---|---|---|---|---|
| `ecsite-stg-app-warn` | 合計・**1 時間** | 以上 1 | 1 / 1 | **見つからないデータを適正として処理** |

- 期間は、一覧にない場合「カスタム」で 1 時間（3600 秒）を選ぶ。
- 通知は `ecsite-stg-alerts`。「アラーム状態」だけにして、「OK 状態」の通知は**足さない**（WARN は一時的なものが多く、1 時間ごとに「直った」のメールが来ても役に立たないため）。
- 1 時間の区切りでまとめて数えるので、メールは WARN が出てから**最大で 1 時間あまり**あとに届く。急ぐものは ERROR（6.3）で知らせている。
- 同じ 1 時間の中で何件出ても、メールは 1 通。続けて出ているあいだは「アラーム状態」のままなので、次のメールは来ない。いったん「OK」に戻ってから、また出たときに届く。

### 6.6 WARN のメールが来たら

ロググループで「ログイベントを検索」に `" WARN "` と入れて、その時間の行を見る。よく出るものと、することは次のとおり。

| ログの行（の始まり） | 何が起きたか | すること |
|---|---|---|
| `LOGIN_ACCOUNT_LOCKED kind=CUSTOMER` | お客様のアカウントが、続けて失敗したので 15 分止まった | 1 回なら様子を見る。同じ `userId` が何度も止まる、多くのお客様が止まるなら、パスワードが狙われている（`docs/feature182/login-throttle.md`） |
| `LOGIN_IP_LOCKED` | 1 つの IP から続けて失敗したので 10 分止めた | 続くなら、その IP からの攻撃。止め続けたいときは、EC2 のセキュリティグループ（または Caddy）で断る |
| `OPERATIONS_ALERT check deferred` | 運用の状態を読めなかった（DB が答えない） | `/health` の通知も来ていれば DB の障害。1 回だけなら様子を見る |
| `... deferred` で終わる行（自動終了、書き出し、取消など） | 処理を次の回に回した | 1 回なら様子を見る。同じ注文で続くなら、管理画面「運用の状態」と注文詳細を見る |
| `Health check: the database did not answer` | `/health` が DB に問い合わせて、答えがなかった | `ecsite-stg-health` や RDS のアラームも見る |
| 上にないもの | — | その行を Claude に渡す（お客様の個人情報やキーが含まれていないかを見てから） |

- 入れ替え（`docs/operations/aws-staging-release.md`）の直後に WARN が出ることがある。入れ替えのときに出たものは、release.sh の「WARN/ERROR since the switch」にも出るので、そこで確かめたものなら、あとからメールが来ても気にしなくてよい。

## 7. アプリの死活（第 2 部：Route 53 のヘルスチェック）

1. EC2 で、まず手元から確かめる：`curl -s -i https://staging.ecsite.<domain>/health`
   - `HTTP/2 200` と本文 `OK` が返ればよい。
2. 「Route 53」→「ヘルスチェック」→「ヘルスチェックの作成」。

| 項目 | 値 |
|---|---|
| 名前 | **`ecsite-stg-health`** |
| モニタリングの対象 | エンドポイント（パブリックエンドポイント） |
| エンドポイントの指定方法 | **ドメイン名** |
| プロトコル | **HTTPS** |
| ドメイン名 | **`staging.ecsite.<domain>:443/health`**（2026-12 の画面は、ホスト名・ポート・パスを 1 つの欄に入れる。古い画面でポートとパスの欄が別なら、443 と `health`） |
| 高度な設定 → リクエストの間隔 | 標準（30 秒） |
| 高度な設定 → 失敗のしきい値 | **3** |
| 高度な設定 → 文字列マッチング | なし（費用が増えるため。200 が返るかだけを見る） |
| 高度な設定 → SNI を有効にする | **オン**（Caddy の証明書をホスト名で選ばせるため） |
| 高度な設定 → ヘルスチェッカーのリージョン | 推奨（既定）のまま |

3. 作成したら、ヘルスチェックの詳細の **URL が `https://staging.ecsite.<domain>:443/health`** であることを見る。`…:443/` で終わっていたら、パスが入っていない（トップページはログイン画面への 302 を返し、それも「正常」になるので、DB が止まっても気づけない）。「編集」で直す。
4. 通知（2026-12 の画面では作成の途中に出ない）：ヘルスチェックの詳細 →「アラーム」のタブ →「CloudWatch アラームを作成する」→「**ヘルスチェックステータスをモニタリング**」。CloudWatch のアラーム作成が us-east-1 で、`AWS/Route53` の `HealthCheckStatus` を選んだ状態で開く。既定の値は合わないので直す。

   | 項目 | 値 |
   |---|---|
   | 統計 | 最小 |
   | 期間 | **1 分**（既定は 5 分） |
   | 条件 | **より低い 1**（既定は「より大きい」。正常は 1、異常は 0 なので、既定のままでは一度も鳴らない） |
   | データポイント | 1 / 1（3 回続けて失敗したかは、ヘルスチェックの側が判断する） |
   | 通知 | 「新しいトピックの作成」→ 名前 **`ecsite-stg-alerts-us-east-1`**、通知を受けるアドレス |
   | アラーム名 | `ecsite-stg-health` |

   - このトピックとアラームは us-east-1 に置く（Route 53 のヘルスチェックの数値は us-east-1 にしか出ない）。
   - 届いた「Subscription Confirmation」のリンクを開く。
   - 「エンドポイントが正常であるとレポートするヘルスチェッカーをモニタリング」は使わない。
5. 数分たつと、ヘルスチェックの状態が「正常」になる。「ヘルスチェッカー」のタブで、各地の結果が `Success: HTTP Status Code 200` になっている。

### 7.1 止まったら届くかを試す（任意）

ステージングのアプリを 3 分ほど止めてよいときだけ行う。

1. EC2 で `sudo systemctl stop ecsite`。
2. 2〜3 分で、ヘルスチェックが「異常」になり、us-east-1 のトピックからメールが届く。
3. `sudo systemctl start ecsite`。起動して数分で「正常」に戻り、「OK」のメールが届く（「OK 状態」の通知を足したとき）。

- 入れ替え（`docs/operations/aws-staging-release.md`）でアプリを再起動したときも、起動に 1 分半を超えると、同じ通知が届くことがある。入れ替えの途中なら気にしなくてよい。

## 8. 止めるとき・片付け

- 一時的に通知を止めたいとき：アラームを選んで「アクション」→「アクションの無効化」。ヘルスチェックは「無効化」にできる（無効化のあいだは常に「正常」扱い）。
- 環境ごと止めるとき（前半 8 章）は、先にこの手順書で作ったものを消す：Route 53 のヘルスチェック、CloudWatch のアラーム（東京と us-east-1）、ロググループ `/ecsite/stg/app`、SNS のトピック 2 つ。
- エージェントだけ止める：`sudo /opt/aws/amazon-cloudwatch-agent/bin/amazon-cloudwatch-agent-ctl -a stop`。

## 9. 知らせてほしいこと

メールアドレス、パスワード、キーは含めない。

**第 1 部のあと**
1. 1 章のテストのメールが届いたか
2. 3.2 の `status` の結果、3.3 でメトリクスが見えたか
3. 2・4・5 章のアラーム 7 個の状態（作った直後は「データ不足」、数分で「OK」になるはず）
4. 手順書と画面が違ったところ

**第 2 部のあと**
1. 6.1 の結果（ファイル、ロググループの保持、`Started EcSiteApplication` の行）
2. 6.2 の「パターンをテスト」で 1 行目だけが当たったか（6.4 も同じ）
3. 7 章の `curl` の結果と、ヘルスチェックの状態
4. 7.1 を試したなら、メールが届いたか
5. 手順書と画面が違ったところ

**6.4・6.5 を足したあと（Feature183）**
1. 6.4 の「パターンをテスト」で 1 行目だけが当たったか
2. アラーム `ecsite-stg-app-warn` の状態（作った直後は「データ不足」、WARN がなければ 1 時間ほどで「OK」）
3. 手順書と画面が違ったところ
