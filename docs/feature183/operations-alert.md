# Feature183：運用の状態の警告をログで知らせる

管理画面「運用の状態」（`/admin/operations`）の警告は、これまで画面を開かないと分からなかった。
Feature183 では、アプリが 5 分ごとに同じ判定をして、**状態の警告**を ERROR のログに出す。
ステージングでは、ログの ERROR のアラーム（`docs/operations/aws-staging-monitoring.md` 6 章）がメールで知らせる。

## 知らせるもの・知らせないもの

| 警告 | キー | 知らせるか |
|---|---|---|
| 一括編集（Feature125）の runtime が使えない（DB の再起動で承認が外れた、など） | `F125_RUNTIME_UNAVAILABLE` | 知らせる |
| 一括編集の runtime の状態を読み取れない | `F125_RUNTIME_UNREADABLE` | 知らせる |
| 3D セキュアの失敗で取りやめた変更の決済で、PAY.JP が取消を受け付けなかったもの | `THREE_DS_FLOW_CANCEL_REJECTED` | 知らせる |
| 有効な処理の「失敗」「上限」の件数（送信できず（上限）、書き出しの失敗） | `FAILURES_<処理>_<番号>` | 知らせる |
| PAY.JP の売上確定の接続が LIVE ではない | — | 画面だけ（設定の話） |
| 無効な処理に待ちがある、有効にする順番が飛んでいる | — | 画面だけ（設定の話） |
| runtime が使えないので注文変更の自動終了が何もしない | — | 画面だけ（runtime の警告に含まれる） |

## ログ

```text
ERROR ... OperationsAlertWatch : OPERATIONS_ALERT key=F125_RUNTIME_UNAVAILABLE 一括編集（Feature125）の runtime が使えません（RUNNING）。DB の再起動のあとは承認し直します。
ERROR ... OperationsAlertWatch : OPERATIONS_ALERT key=F125_RUNTIME_UNAVAILABLE still active since 2026-12-22T16:00:13+09:00 ...
INFO  ... OperationsAlertWatch : OPERATIONS_ALERT_CLEARED key=F125_RUNTIME_UNAVAILABLE since=2026-12-22T16:00:13+09:00
```

- 新しく出た警告は、1 回だけ ERROR で出す。件数が変わっても、キーが同じなら出し直さない。
- 消えないまま **24 時間**たつと、`still active since …` を ERROR でもう一度出す（見落とし対策）。
- 消えたら INFO で `OPERATIONS_ALERT_CLEARED` を出す（メールは来ない）。
- 覚えているのはメモリだけ。アプリを起動し直すと、続いている警告は起動から 1 分後にもう一度 ERROR で出る。DB を再起動したあとにアプリを起動すると、承認が外れていることがこれで分かる。
- DB を読めないときは WARN を出して次の回に回す（DB が止まったことは `/health` の監視が知らせる）。
- ログに出すのは件数と状態だけ。お客様の情報やキーは出さない。

## 設定

| 環境変数 | 既定 | 意味 |
|---|---|---|
| `OPERATIONS_ALERT_ENABLED` | `true` | `false` で見張りを止める（DB を読むだけなので、ふだんは有効のまま） |
| `OPERATIONS_ALERT_INITIAL_DELAY` | `1m` | 起動から 1 回目までの待ち |
| `OPERATIONS_ALERT_FIXED_DELAY` | `5m` | 見張りの間隔 |
| `OPERATIONS_ALERT_REMIND_AFTER` | `24h` | 消えない警告をもう一度出すまでの時間 |

- どれも SSM に入れなくてよい（既定で動く）。
- テストでは止めている（`application-test.properties`）。

## メールが来たら

1. ロググループで `OPERATIONS_ALERT` を検索し、キーを見る。
2. 管理画面「運用の状態」で、同じ警告を見る。
3. `F125_RUNTIME_*` なら、DB が再起動していないかを見て、手順書どおりに承認し直す（ステージングは `docs/operations/aws-staging.md` 3.4、開発は同じ世代で `stop` → `probe` → `check` → `enable`）。承認し直すと、5 分以内に `OPERATIONS_ALERT_CLEARED` が出る。
4. `FAILURES_*` と `THREE_DS_FLOW_CANCEL_REJECTED` は、その処理の画面で 1 件ずつ確かめる（`docs/operations/production-enabling.md`）。

## WARN の通知（183-B）

`OPERATIONS_ALERT` とは別に、アプリのログの WARN を 1 時間ごとに数えて、1 件以上ならメールで知らせる（CloudWatch のメトリクスフィルターとアラーム。アプリの変更はない）。作り方と、メールが来たときにすることは `docs/operations/aws-staging-monitoring.md` の 6.4〜6.6。
