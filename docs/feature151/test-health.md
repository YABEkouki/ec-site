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

## 6. 151-A の結果（2026-11-30）

`feature/151-a-admin-ids` で実装した（テストと計画スクリプト、手順書だけ。アプリとマイグレーションは変えていない）。

### 6.1 作ったもの

- `EmergencyShippingFixtures.ensurePermittedAdmin(jdbc, username)`：名前で探し、なければ作る（`on conflict (username) do nothing`）。ID は DB が決めたものを返す。ID を決め打ちにする旧版は消した。
  - `begin(jdbc, order, username, at)` も名前で受け取り、使った管理者を返す。`PREPARER` は名前（"preparer"）にした。
- 固定 ID（1、7、9、17、18、41）で管理者を作っていた 10 クラスを、返ってきた ID を使うように直した：AdminOrderShippingPreparationSecurity、OrderShippingPreparation、ManualOrderShipment、OrderShippingMetadata、OrderEditShipmentIntegration、OrderReauthorization、OrderIncrease、OrderModificationGuard、WarehouseExport、WarehouseShipmentSystemActor。
  - DB に行を作らない ID（ログイン中の利用者だけ、外部キーのない列、エンティティだけの確認）はそのままにした。
  - OrderShippingPreparation の「同じ管理者／別の管理者で再実行」のテストは、ID 7・9 の引数を「同じかどうか」の引数に変えた。
- `scripts/plan-isolated-tests.sh --batch N`：同じモードのクラスを最大 N 個ずつ 1 行にまとめる。DB の版数を固定するクラス（`spring.flyway.target`、13 クラス）は 1 行に 1 つだけ置く。手順書（`docs/testing/isolated-test-modes.md`）に書き足した。

### 6.2 見つけて直したテストの不具合

- **Feature148 の原因不明の失敗（E-3）の原因**：`WarehouseExportPostgresTest` は業務日を「今日から 1000〜21000 日前」の乱数で決めていた。管理画面の注文検索は、期間を指定しないと 1970-01-01 以降で絞るため、1970 年より前になると検索に出なかった（今回、Feature148 で足した出力に `ordered_at=1969-06-14` が出た）。範囲を 1000〜16000 日前にした（ほかの倉庫のテストの 30000 日〜、60000 日〜とは重ならない）。
- **まとめて流すと起きたもの**（1 クラスずつなら通る）
  - `OrderIncreasePostgresTest`：版数 107 に固定したクラスが、ほかのクラスが V118 まで上げた DB で動き、V108 の守りに止められた。→ 計画スクリプトで 1 行に 1 つにした。
  - `WarehouseExportPostgresTest` の与信期限の確かめ直し：1 回の処理は期限の近い順に最大 200 件で、ほかのクラスが残した与信で埋まり、このクラスの与信が処理されなかった。→ テストの中では、このクラスが作った与信だけを候補にした（候補の読み方はサービスと同じ）。

### 6.3 確認

- 直したクラスと `EmergencyShippingFixtures` を使うクラス、28 クラス（1085 テスト）
  - 1 クラスずつ：全クラス PASS。
  - まとめて（`--batch 50`：shared 1 行、tc 4 行＋版数固定 2 クラス）：全クラス PASS。固定 ID がぶつかる失敗はなくなった。

## 7. 151-B の結果（2026-11-30）

`feature/151-b-full-regression` で、全テストを流した（main 8b33d82＋151-A、マイグレーション V118）。

### 7.1 流し方と結果

- 計画：`find src/test/java -name '*Test.java' | scripts/plan-isolated-tests.sh --batch 50`（29 行：shared 33 クラスで 1 行、tc 50 クラスずつの行、1 行 1 クラスの行）。
- かかった時間：約 3 時間 10 分（19:55〜23:04、runner の合計 11,294 秒）。1 クラスずつなら 12〜15 時間の見込みだった。
- 結果：413 件のうち 410 クラス PASS、2 クラス失敗、1 件は結果なし。直したあと、失敗した 2 クラスを含む 4 クラスを 1 クラスずつ流して全部 PASS。**テストクラス 412 がすべて PASS**（6,596 テスト）。
- スキップ 3 件は、どちらも手動のときだけ動かすテストで、もともとスキップされるもの：`MailServiceIntegrationTest`（`@Disabled`、Mailpit の手動確認）、`PaymentAuditNotificationManualResendProcessRecoveryTest` の 2 件（`ecsite.restart.enabled=true` のときだけ）。
- アプリ側を直す必要のある失敗はなかった。

### 7.2 直したもの（テストと計画スクリプトだけ）

- **151-A の直し漏れ**：`CustomerLegacyOrderChangeHistoryVerifierPostgresTest`、`CustomerOrderChangeSavedHistoryWebPostgresTest` が、管理者の認証が無効（ID 0）で失敗した。2 つの部品（`LegacyRecoveredOrderChangeHistoryFixture`、`LegacyOrderChangeEvidenceFixture`）が `OrderReauthorizationPostgresTest` を自分で組み立てて使うため、151-A で足した `@BeforeEach`（"shipper" 管理者を作る）が呼ばれていなかった。組み立てるときに呼ぶようにした。その部品を使う 4 クラスを流し直して PASS。
- **計画スクリプト**：`CaptureConnectionTest` はテストクラスではなくアノテーション（名前が Test で終わる）で、計画に入り「テストが 1 件もない」で結果なしになっていた。その名前のクラスがないファイルは計画から外すようにした（いまの計画は 412 クラス）。

### 7.3 分かったこと

- 151-A のあと、まとめて流すことで起きる失敗はなかった（失敗した 2 クラスは、どちらも 1 行 1 クラスで流れていた）。
- 今後の回帰テストは `--batch 50` で、全体なら 3 時間ほどで流せる。
