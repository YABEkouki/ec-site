# Feature157 リファクタ：調査と進め方（2026-12-05）

ブランチ `feature/157-refactor-investigation`（main `cf76a67` から）。この文書は調査と提案まで。コードは変えていない。

## 1. 目的と前提

- 12/01 に決めた順番（整理 → リファクタ → AWS の本番）の 2 つ目。整理（Feature154）は main に入った。
- リファクタは、**動きを変えない**書き直し。決済の守り（アプリの確認と DB のトリガー）は弱めない。マイグレーションはまとめない（V1〜V122 はそのまま）。
- 1 つの小さな機能ごとに、全体の回帰テストとブラウザ確認をして、報告してからマージする（これまでどおり）。
- 154 の 15 章で、リファクタに回すと決めたもの（D3b、テストに残る古いデータ、T7 の名前）も、ここで扱う。

## 2. 測ったこと

**大きさ**

| | ファイル | 行 |
|---|---|---|
| アプリ（`src/main/java`） | 672 | 52,633 |
| テスト（`src/test/java`） | 414 | 92,374 |
| 画面（テンプレート） | 111 | |
| マイグレーション | 121（V1〜V122） | |

**大きいクラス**（文字数の順）

| クラス | 行 | 文字 | 1 行の最大 |
|---|---|---|---|
| `AdminOrderController` | 1,232 | 60,095 | 200 |
| `OrderService` | 1,310 | 46,719 | 126 |
| `OrderReauthorizationTransactions` | 522 | 45,888 | 361 |
| `PaymentService` | 804 | 41,846 | 222 |
| `PaymentSafetyClassifier` | 468 | 31,205 | 168 |
| `CheckoutController` | 664 | 28,052 | 145 |
| `OrderEditApplicationTransactions` | 221 | 27,758 | 543 |
| `Order` | 698 | 26,788 | 128 |

- `AdminOrderController`：URL が 21 個、依存が 15 個。一覧・詳細、状態の操作、出荷中止、変更の終了、未払いの終了、期限切れの与信の取消、メモと対応状況、要対応の一覧が 1 つのクラスにある。
- `OrderService`：公開のメソッドが 37 個。注文の作成、状態の変更、お客様の取消・住所変更、管理画面の検索と集計（要対応の件数・経過日数）が混ざっている。

**詰めて書かれたコード**

- 160 文字を超える行が、102 ファイルに 779 行ある。多いのは `OrderEditApplicationTransactions`（61 行、最大 543 文字）、`Feature125OrderChangeVerifier`（51 行、最大 839 文字）、`OrderReauthorizationTransactions`（35 行）、`ObservationOrderAttempts`、`JdbcObservationRunRepository`、`OrderChangeSnapshotChainVerifier`、`OrderEditAdmissionService`、`JdbcOrderPaymentEvidenceReader`。Feature125 以降の一括編集と決済の安全の部分に集まっている。
- `import` を使わずにパッケージ名ごと書いた型が、アプリに 272 か所（55 ファイル）、テストに 769 か所ある。

**似た処理の重複**

- PAY.JP の Payment Flow を取り消す自動処理が 3 つある。
  - `UnpaidOrderClosureService`（Feature142、未払いの注文）
  - `ChangeFlowClosureService`（Feature143、終わらなかった変更）
  - `ThreeDsFlowCancellationService`（Feature153、3D セキュアの失敗のあとに取り下げた変更）
- どれも「送る → 答えを待つ → 拒まれた理由の分類（`invalid_status`・`payment_flow_not_cancelable`）→ GET で確かめる → 終わらせる」の同じ形で、`next`・`dispatch`・`classify`・`settle`・`logged` の作りも同じ。3 つの機能（サービス・記録・スケジューラー）で計 1,817 行。未払いと変更の 2 つのサービスは、名前を除くと 166 行しか違わない。
- 出荷中止（`ShippingStopService`）の与信の取消は、取消の対象（与信）と手順が違うので、まとめない。

**名前**

- 古い名前：`Feature125OrderChangeVerifier`、`LegacyOrderEvidenceEnrollment`（新しい注文でも必ず通る）、`OldAuthorizationCancellationEvidence`、`orders/increase-payment*.html`（一括編集の決済の画面）、`PaymentProvider.MOCK`（本番では出ない）。
- コメントの機能番号（`Feature1xx`）はアプリに 340 か所ある。経緯をたどるのに役立つので残す。

**テスト**

- D3a の全体の回帰：387 クラス、5,527 件、約 1 時間 45 分（テストの実行時間の合計は 71 分。専用のコンテナ 354 クラスで 46 分、共有の DB 33 クラスで 25 分）。
- 遅いクラス：`OrderChangeFlowClosurePostgresTest` 371 秒、`OrderEditAfterWindowPostgresTest` 309 秒、`LegacyBaselineChangeClosureUpgradePostgresTest` 189 秒（154 で消すと決めたもの）、`OrderEditCardPostgresTest`・`OrderEditOperationalCardPostgresTest` 各 153 秒。
- テストが自分で Postgres のコンテナを定義しているクラスが 40、`@DirtiesContext` が 57、ユーザーを自分で作るクラスが 79、カテゴリーを自分で作るクラスが 29。共通の作り方がなく、クラスごとに同じ準備を書いている。D3b の「受付済みの注文の共通の作り方」と同じ問題。

## 3. 調べている途中で見つけたこと：手動の「支払済み」と「通常発送」

これはリファクタではなく、154 の取りこぼし（古い仕組みの残り）。先に扱うことをすすめる。

- 決済の方法は `CARD` だけ（`PaymentMethod`）。それなのに、管理画面の注文詳細に、カード決済の前の時代の手動の操作が残っている。
  - **「支払済みにする」**（`POST /admin/orders/{id}/pay`、`OrderService.markAsPaid`）。注文を `PAID` にする。
  - **「発送済みにする」**（`POST /admin/orders/{id}/ship`、`ManualOrderShipmentService`）。`PAID` の注文を、売上確定なしで `SHIPPED` にする。
- `PAID` にするのは、アプリ全体で `markAsPaid` だけ。カードの注文は `ORDERED` から売上確定で `SHIPPED` に進むので、本番の流れで `PAID` は出てこない。
- 画面に「支払済みにする」が出るのは、`ORDERED` の注文に、生きた決済（失敗・取消でないもの）も処理中の取引もないとき（`OrderPaymentViewFactory` の `UNRECORDED`）。決済の失敗はふつう注文の取消になる（`PaymentAuthorizationResultService`）ので、この形はめったにない。ただ、チェックアウトでは注文の作成と決済の準備が別のトランザクションなので、決済の行がない `ORDERED` の注文が残る場面がありうるかは、157-A で確かめる。
- `PAID` の注文の発送準備は、カードの確認ではなく手動の確認（`validateManualShipment`）を通る。緊急出荷の権限がある管理者が、間違って「支払済みにする」を押すと、お金を受け取らないまま発送の手順に進めてしまう可能性がある。開発 DB に `PAID` の注文はない。
- 関係するもの：`markAsPaid`・`markAsShipped`（コントローラーとサービス）、`ManualOrderShipmentService`（95 行）、`OrderPaymentViewFactory` の `MANUAL`・`UNRECORDED`・`LEGACY_PAID`・`LEGACY_REVIEW`、詳細画面の 2 つのフォーム。`PAID` を読むところは 11 ファイル（倉庫の出力、緊急出荷、売上の集計など）と、DB の関数（V86・V97 など）。テストは 16 クラスが手動の操作を、23 クラスが `PAID` を使う。

## 4. 候補

| # | 内容 | 種類 | 大きさ | 危険 |
|---|---|---|---|---|
| A | 手動の「支払済み」「通常発送」を閉じる（3 章） | 古い仕組みを消す | 1 日 | 中（決済の守りに関わる） |
| B | 詰めたコードを読める形に（長い行を分ける、パッケージ名を `import` に）。動きは変えない | 機械的 | 1 日 | 低 |
| C | Payment Flow を取り消す 3 つの自動処理の、共通の部分をまとめる | 重複をなくす | 1〜1.5 日 | 中 |
| D | 大きいクラスを分ける：`AdminOrderController`（操作の種類ごと）、`OrderService`（管理画面の検索・集計を別のクラスへ） | 分割 | 1.5〜2 日 | 低〜中 |
| E | テストの共通の土台（DB の準備、ユーザー・商品・受付済みの注文の作り方）と D3b、154 の 15 章のテストの名残 | テスト | 4〜6 日 | 中 |
| F | 名前を直す（2 章の 5 つ） | 名前 | 0.5 日 | 低 |

- `OrderReauthorizationTransactions` と一括編集のクラス（`OrderEdit*Transactions`）は、B で読める形にするまでにとどめる。中の分け方を変えるのは、決済の安全の要の部分なので、今回はしない。
- テストの時間は、D3a で約 1 時間 45 分まで縮んでいる。E で共通の土台を作るときに、`@DirtiesContext` と専用のコンテナを減らせるところは減らす。速さだけを目的にした作業はしない。

## 5. 進め方の案

| 順 | 機能 | 内容 | 確認 |
|---|---|---|---|
| 1 | 157-A | 手動の「支払済み」「通常発送」を閉じる。まず、決済の行がない `ORDERED` の注文ができうるかを確かめる。URL とボタンを消し（404）、`PAID` を読む側は D3a と同じく残す（DB の制約は変えない） | 全体の回帰、ブラウザ |
| 2 | 157-B | 読める形に（機械的）。パッケージごとに分けてコミットする | コンパイル、全体の回帰 |
| 3 | 157-C | 取消の自動処理の共通化 | 3 つの機能のテスト、全体の回帰、ブラウザ（`/admin/operations`） |
| 4 | 157-D | 大きいクラスの分割 | 全体の回帰、ブラウザ（管理画面の注文の操作の一通り） |
| 5 | 157-E | テストの共通の土台と D3b（さらに 2〜3 に分ける） | 全体の回帰（数回） |
| 6 | 157-F | 名前を直す | 全体の回帰、ブラウザ（一括編集の決済） |

- B を先にするのは、あとの C・D の差分を読みやすくするため。B の差分は大きいが、形だけの変更なので、コンパイルと全体の回帰で確かめられる。
- 見積もり：合計 9〜12 日と、全体の回帰（1 回 2 時間弱）を 7〜9 回。

## 6. 決めてほしいこと

1. 手動の「支払済み」「通常発送」（3 章）を、リファクタの前に 157-A として閉じてよいか。消すと、その 2 つの URL は 404 になり、注文詳細のボタンも消える。
2. 候補 A〜F と、その順番でよいか。外したいもの・足したいものはあるか。
3. `OrderReauthorizationTransactions` と一括編集のクラスは、読める形にするまで（B）にとどめ、中の分け方は変えない、でよいか。

決定（12/05）：1〜3 とも、すすめたとおりに進める。

## 7. 157-A の結果

ブランチ `feature/157-a-manual-paid`（`a608e87` から）、コミット `526e1ad`。

### 7.1 確かめたこと：決済の行がない `ORDERED` の注文

- チェックアウトでは、注文の作成（`createOrder`）と決済の開始（`prepareAuthorization`）が別のトランザクション。その間でアプリが止まると、決済の行がない `ORDERED` の注文が残る。
- そのため、この形の注文に残す操作は「キャンセル」だけにした（`OrderPaymentViewFactory` の `UNRECORDED` と `canCancel`）。

### 7.2 変えたこと

- 消したもの：
  - 管理画面の `POST /admin/orders/{id}/pay` と `POST /admin/orders/{id}/ship`（404 になる）。あわせて、使われなくなった `AdminOrderController` の `PaymentService` も消した。
  - `OrderService.markAsPaid`・`markAsShipped`。
  - `Order.markAsPaid`・`markAsShipped`・`canMarkAsPaid`・`canMarkAsShipped`。
  - `OrderPaymentGuard.validateManualPayment`。
  - 画面の表示用の `canMarkPaid`・`canManualShip`。注文詳細の「支払済みにする」と「発送済みにする」。キャンセルのフォームは残した。
- `ManualOrderShipmentService` に残したのは、倉庫の出荷の取り込み（`shipAsWarehouseImport`）だけ。発送の処理は、この経路でテストする。
- `PAID` を読む側（倉庫の出力、緊急出荷、DB の関数と制約）は、D3a と同じく変えていない。
- テスト：
  - `PAID`・`SHIPPED` の注文は、テスト用の `TestOrders.markPaid`・`markShipped` で作る。
  - 手動の発送のテストは、取り込みの経路に向け直した。
  - 消した URL は、ログインなしならログイン画面、CSRF なしなら 403、管理者なら 404 になり、どの場合も何も書き換えないことを確かめる。

### 7.3 テスト

- 全体の回帰：387 クラスすべて PASS（18:36〜20:17）。
  - `CheckoutSavedCardPostgresTest` は、まとめて流したときに起動できなかった（Test launch failed）。単独で流し直して PASS（11/11）。
  - 対象を絞った回帰で、`OrderRepositoryTest` がまとめて流したときだけ失敗した。原因は、ほかのクラスの行まで数えていたこと。単独なら PASS。変更とは関係ない。

## 8. 157-B の結果

ブランチ `feature/157-b-readability`（`12b7e22` から）。対象はアプリのコード（`src/main/java`）だけ。テストのコードは 157-E で扱う。

### 8.1 変えたこと

- `6102272`：詰めて書かれた 135 ファイルを google-java-format 1.28.0（`--aosp`、4 字下げ）で整えた。対象は、160 文字を超える行があるファイルか、1 行に文がいくつも並んでいるファイル。
- `b819ec2`：コードの中にパッケージ名ごと書かれていた型を import にした（116 ファイル、572 か所）。javac の構文木で置き換えたので、文字列・SQL・JPQL・コメントには手を入れていない。import の並びは google-java-format（`--fix-imports-only`）で整えた。
- 計画では「パッケージごとにコミット」としていたが、機械的な変更をまとめて確かめたので、「整形」と「import」の 2 つのコミットに分けた。

### 8.2 動きが変わっていないことの確かめ方

- 変更の前（`12b7e22`）と後でコンパイルした 1,157 クラスを `javap -v -p` で書き出して比べた。行番号の表・ファイルの日付・チェックサムだけを除いて比べ、違いは 0 行だった（約 55 万行）。アノテーション、定数表、型の情報まで同じ。
- この比べ方が変化を見逃さないことは、定数を 1 つ変えると差が出ることで確かめた。

### 8.3 残したもの

- 160 文字を超える行が 30 行残る。すべて SQL や JSON の文字列の中身。文字列を変えるとコンパイル結果が一致しなくなり、8.2 の確かめ方が使えないので、手を付けていない。
- 整形の対象にしなかった 537 ファイルは、もとの書き方のまま。ビルドで書き方を検査する仕組み（spotless など）は入れていない。

### 8.4 テスト

- 全体の回帰：387 クラスすべて PASS（20:40〜22:22）。
- `CustomerOrderChangeHistoryVerifierPostgresTest` は、まとめて流したときに起動できなかった（Test launch failed）。単独で流し直して PASS（34/34）。
- 157-A でも別のクラスで同じことが起きた。テストを起動する仕組みの側の問題で、まだ原因はわかっていない。157-E で調べる。
