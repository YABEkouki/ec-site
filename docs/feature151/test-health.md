# Feature151 テストの固定管理者 ID の整理と全体回帰テスト

2026-11-30。Feature136 のころから残していた候補「テストの固定管理者 ID の整理＋全体回帰テスト」。アプリのコードとマイグレーションは変えない（テストだけ）。

## 1. 背景

- 最後に全部のテストクラスを流したのは Feature134（main 5e82d90、V92）。その後 Feature135〜150 で V93〜V118 を足したが、毎回は「関係するクラスを grep した計画」で回帰テストをしてきた。関係しないと判断したクラスは、それ以降流していない。
- いまのテストクラスは 413。計画は 1 行 1 クラスで、1 行ごとにテスト用のコピーとコンテナを作るので、1 クラスあたり平均 100〜130 秒かかる（150-B：80 クラス 8,798 秒、150-C：42 クラス 5,740 秒）。全部を 1 クラスずつ流すと 12〜15 時間かかる。
- 1 行に複数のクラスを並べる（同じコンテナで続けて流す）と速い。Feature134 では 82 クラスを 871 秒で流せた。ただし、いまは並べられないクラスがある。

## 2. 調べたこと

### 2.1 並べられない理由：管理者の ID を決め打ちしている

`EmergencyShippingFixtures.ensurePermittedAdmin(jdbc, id, username)` は「ID が N の管理者を、この名前で作る。すでに別の名前で ID N があれば失敗する」。管理者の ID は、緊急出荷の記録など 10 以上の表から外部キーで参照されるので、ID だけの偽物は使えない。

同じ ID を別の名前で使っているクラスがあるため、同じ DB で続けて流すと「admin id 7 is already used by …」で失敗する。

| ID | 名前 | クラス |
|---|---|---|
| 7 | preparer | ManualOrderShipmentPostgresTest、`PREPARER` 定数を使う 6 クラス（CaptureShipmentFlow、CaptureShipmentPolicy、OrderPaymentGuard、PaymentOperationStart、PaymentResultApplication、PaymentSynchronization の各 PostgresTest） |
| 7 | `<script>first</script>` | AdminOrderShippingPreparationSecurityPostgresTest |
| 7 | admin | OrderShippingMetadataPostgresTest |
| 7 | first | WarehouseExportPostgresTest、WarehouseShipmentSystemActorPostgresTest |
| 9 | shipper | OrderReauthorizationPostgresTest、OrderEditShipmentIntegrationTest |
| 9 | second | AdminOrderShippingPreparationSecurityPostgresTest |
| 9 | admin | OrderIncreasePostgresTest |
| 1 | admin | OrderModificationGuardPostgresTest |
| 41 | expiry-admin | WarehouseExportPostgresTest |
| 17、18 | `<preparer>`、preparer | AdminOrderShippingPreparationSecurityPostgresTest（記録だけ） |
| （直接 insert） | | OrderShippingPreparationPostgresTest（`admin_accounts(id, …)` を直接入れる） |

また、ID を決め打ちで作ったあと順番（シーケンス）を進めるので、別のクラスが順番どおりに作った管理者と ID がぶつかることもある。

ログイン中の管理者として `AdminUserDetails(1L or 9L, …)` を使うだけで、DB に書かないクラス（コントローラーの単体テストなど）は影響しない。DB に書くもの（LegacyChangeScope、OrderEditAdmissionGuard、UnpaidOrderClosure などの PostgresTest）は、実装のときに 1 つずつ確かめる。

### 2.2 ほかに並べられない理由があるか

まだ分からない。休業日カレンダー、業務設定、固定の注文番号など、DB に残る状態を前提にするクラスがほかにもありうる。全部を並べて流せば分かる（drive.sh は、失敗したクラスの後ろを別の組で流し直すので、1 つの失敗で全体が止まりはしない）。

## 3. 提案

1. **固定 ID をやめる（151-A、テストだけ）**
   - `ensurePermittedAdmin` を「名前で探し、なければ作る。ID は DB が決めたものを返す」に変える。同じ名前なら同じ管理者を使い回すので、クラスどうしでぶつからない。
   - `PREPARER` 定数は、DB から実際の ID を取り出すメソッドに変える。
   - 上の表のクラスは、返ってきた ID を使うように直す。ID の値そのものを確かめているテストは、返ってきた ID で比べるように直す。
   - 直したクラスは、まず 1 クラスずつ流して、今までどおり PASS することを確かめる。
2. **全体回帰テスト（151-B）**
   - 413 クラスを、shared と tc に分けて、1 行 40〜80 クラスの組にして流す。
   - 組の中で失敗したクラスは、1 クラスだけで流し直す。
     - 1 クラスだけなら通る：並べたことによる問題。原因を調べ、テスト側を直す（151-A と同じ考え方）。
     - 1 クラスでも失敗する：本当の失敗。原因を調べて報告し、直し方を相談する（アプリ側の修正が要るなら、別の機能に分ける）。
   - 結果（クラス数、テスト数、失敗、かかった時間）をこの文書に残す。
3. **計画スクリプト（任意）**：`scripts/plan-isolated-tests.sh` に、複数のクラスを 1 行にまとめるオプション（例：`--batch 50`）を足す。今後の回帰テストを速くするため。

## 4. 決めてほしいこと

1. 上の 3 の 1〜2 を、この順で進めてよいか。
2. 3（計画スクリプトのまとめるオプション）も入れるか。おすすめ：入れる（小さく、今後の回帰テストが数倍速くなる）。
3. 151-B で、アプリ側に直すべき失敗が見つかったときは、報告して止める（その場では直さない）でよいか。おすすめ：はい。

## 5. 見積もり

- 151-A：実装と 1 クラスずつの確認で 2〜3 時間（1 クラス 2 分前後 × 約 20 クラス＋直し）。
- 151-B：並べて流すと 3〜5 時間（Feature134 の速さからの見積もり。並べられない問題が多く見つかると延びる）。
- 再起動とブラウザでの確認は不要（アプリは変えない）。
