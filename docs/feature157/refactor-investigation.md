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

## 9. 157-C の調べ：Payment Flow を取り消す 3 つの自動処理

ブランチ `feature/157-c-investigation`（`71f4319` から）。

### 9.1 対象

| 自動処理 | パッケージ | 行数（main） | DB | 主なテスト |
|---|---|---|---|---|
| 決済未完了の注文の終了（Feature142） | `service.unpaidclosure` | 611 | V110 | `UnpaidOrderClosurePostgresTest`（976 行） |
| 終わらなかった注文変更の終了（Feature143） | `service.changeclosure` の `ChangeFlowClosure*` | 539 | V111 | `OrderChangeFlowClosurePostgresTest`（766 行） |
| 取り下げた変更の 3D セキュアの Flow の取消（Feature153） | `service.threedsflow` | 408 | V119 | `ThreeDsFlowCancellationPostgresTest`（345 行） |

`changeclosure` のうち、`AbortCancelConfirmationService` と `ExpiredChangeClosureService` は PAY.JP に取消を送らないので、対象に含めない。

### 9.2 同じもの・ほぼ同じもの

- **3 つとも同じ**：
  - 取消の送信（`dispatch`）。違うのは、ゲートウェイのどのメソッドを呼ぶかだけ。
  - PAY.JP の答えの分け方（`classify`）と、「取り消せない」とみなすエラーコード（`REJECTIONS`）。
  - 送信の状態（`SendStatus` の 6 つ）、送信の記録（`Send`）。
  - 待ち時間の 3 つ（答えを待つ 2 分、冪等キーの寿命 23 時間、エラーのあと 10 分）。
  - 自動の送信は 5 回まで。
  - 「DB の時計で何分たったか」を調べる SQL。
- **未完了の注文の終了と、注文変更の終了の 2 つで同じ**：
  - 送り直しの続き（`resume`）、次の送信の決め方（`next`）、中断したものの回収（`recover`）。
  - 管理者の操作の入口（`close` の前半）、スケジューラー 2 つ、送信の記録（`finishSend`）。
- **それぞれ違うもの**（これは分けたままにする）：
  - PAY.JP の状態の読み方。
    - 未完了の注文は、決済の結果（`AuthorizationResult`）として読む。
    - 注文変更は、Flow の観測（V111 が確かめる証拠の JSON を作る）として読む。
    - 3D セキュアは、Flow の状態として読む。
  - 取り消せたあとの処理。
    - 未完了の注文は、決済の結果を当てて、注文の取消と在庫の戻しをする。
    - 注文変更は、`f143_close_unfinished` を呼ぶ。
    - 3D セキュアは、取消済みと記録するだけ。
  - 対象の選び方、ロックの順番、DB の表とトリガー。
  - 3D セキュアの送り直しの決め方。
    - 3D セキュアには管理者の操作がないので、管理者が回数の上限を越えて送る経路もない。
    - 送信が ACCEPTED だったのに Flow が取消になっていないときは、上限の範囲で送り直す。
    - ほかの 2 つは、ACCEPTED のあとは送らない。Feature153 の設計のとおりで、意図した違い。

### 9.3 見つけたこと：3D セキュアの側だけ、エラーコードを確かめていない

- 未完了の注文と注文変更の `finishSend` は、PAY.JP のエラーコードが DB の制約（`^[A-Za-z0-9_]{1,100}$`）に合わないときは、コードを記録しない（null にする）。
- 3D セキュアの `finishSend` にはこの確かめがない。もし制約に合わないコードが返ると、次のようになる。
  - 記録の UPDATE が制約で失敗し、送信が PENDING のまま残る。
  - 次の回からは、同じキーで送り直しを続ける（23 時間まで）。そのあと新しいキーで送ると、また同じことが起きる。
- PAY.JP のエラーコードは英小文字と `_` なので、実際に起きる見込みは低い。共通にすると、ほかの 2 つと同じ確かめが自然に入る。

### 9.4 進め方の案

- **C-1（すすめる）**：3 つに共通の「送信の部品」を `service.flowcancel` に切り出す。
  - `FlowCancelSends`：送信と答えの分け方、エラーコードの確かめ。ゲートウェイのメソッドは引数で渡す。
  - 共通の `SendStatus`。3 つの保存クラスの中にある同じ enum を、これに置き換える。DB の値は同じなので、DB は変えない。
  - 「DB の時計で何分たったか」の SQL。
  - 減る行：約 120 行。
  - 動きの変化：3D セキュアの側でも、制約に合わないエラーコードは記録しなくなる（9.3）。ほかは変えない。
- **C-2（すすめない）**：未完了の注文と注文変更の 2 つで、送り直しの流れ（`resume`・`next`・`recover`）まで共通にする。
  - 共通にするには、2 つの保存クラスを型パラメーター付きのインターフェースでまとめる必要がある。
  - 減る行は約 80 行。そのかわり、決済の安全の要である状態の移り方が、2 か所に分かれて読みにくくなる。
  - 2 つの流れは今は一字一句同じなので、片方だけ直すと差が出る、という心配はある。その対策として、2 つが同じであることを確かめるテストを足すほうが、安く済む。
- 変えないもの：DB（V110・V111・V119）、ゲートウェイ、スケジューラー、3 つの状態の移り方、ログの文言、管理画面。
- 確かめ方：
  - 3 つの機能のテスト（上の表）。
  - 切り出した部品の単体テスト（答えの分け方の表、エラーコードの確かめ）。
  - 全体の回帰。
  - ブラウザで `/admin/operations` と注文詳細の取消の記録の表示。
- 見積もり：C-1 で 0.5〜1 日（調査のときの見積もり 1〜1.5 日から、C-2 の分を除いたもの）。

### 9.5 決めてほしいこと

1. C-1 だけを行い、C-2 は行わない（そのかわり、2 つの流れが同じであることを確かめるテストを足す）、でよいか。
2. 3D セキュアの側で、制約に合わないエラーコードを記録しないようにする（9.3）。これは動きの変化を伴うが、157-C に含めてよいか。

## 10. 157-C の結果

ブランチ `feature/157-c-flow-cancel`（`9fab584` から）。9.5 の 1・2 は、おすすめどおりで承認された（C-1 だけ、2 つの流れが同じことを確かめるテストを足す、3D セキュアのエラーコードを確かめる）。

### 10.1 変えたこと（`7f0ea68`）

- 新しいパッケージ `service.flowcancel`：
  - `SendStatus`：送信の状態の 6 つ。3 つの保存クラスの中にあった同じ enum を、これに置き換えた。DB の値は同じ。
  - `FlowCancelSends`：
    - `send`：取消を送り、答えを `Answer`（状態とエラーコード）にする。ゲートウェイのどのメソッドを呼ぶかは引数で渡す。
    - `classify`・取り消せないとみなすエラーコード：もとのものをそのまま移した。
    - `storableErrorCode`：DB の制約に合わないエラーコードは null にする。
    - `olderThan`・`interval`：「DB の時計で何分たったか」の SQL。
    - 自動の送信の上限（5 回）。
- 3 つのサービスの `dispatch` は `FlowCancelSends.send` を呼び、結果を `finishSend` に渡すだけになった。
- 3 つの保存クラスは、共通の `SendStatus`・`olderThan`・`storableErrorCode` を使う。
- 動きの変化は 1 つだけ：3D セキュアの側でも、制約に合わないエラーコードは記録しない（9.3）。
- 行数：もとの 6 ファイルは 89 行減った。新しい 2 ファイルは 101 行（説明のコメントを含む）。差し引きでは 12 行増えた。9.4 の「約 120 行減る」は、共通の部品の行数を数えに入れていなかった。行数より、同じ処理が 1 か所になったことが得たもの。
- DB（V110・V111・V119）、ゲートウェイ、スケジューラー、状態の移り方、ログの文言、管理画面は変えていない。

### 10.2 足したテスト

- `FlowCancelSendsTest`（17 件）：答えの分け方の表、エラーコードの確かめ。
- `ClosureResendParityTest`（99 件）：未完了の注文の終了と注文変更の終了で、送り直しの流れが同じことを確かめる。
  - 保存クラスとゲートウェイをモックにし、「管理者の操作か自動の回収か」×「最後の送信の状態」×「経過時間」×「送信の回数」の組み合わせで、何をしたかの記録を比べる。
  - 両方が何もしなくても一致してしまうので、`theSharedBehavior` で、期待する動きそのものも確かめる。
  - 片方だけ（注文変更の EXPIRED の扱い）を変えると、16 件が失敗することを確かめた。
- `ThreeDsFlowCancellationPostgresTest` に 1 件：制約に合わないエラーコード（HTTP 500）が返ったとき、送信は ERROR で記録され、エラーコードは null になる。

### 10.3 テスト

- 対象を絞った 14 クラス：すべて PASS。
- 全体の回帰：389 クラス（2 クラス増）、23:04〜0:42。388 クラスが PASS。
- `LegacyBaselineChangeClosureUpgradePostgresTest` だけ、まとめて流したときに失敗した。テスト用 DB の確かめ（`IsolatedDatabaseGuard` の READ_ONLY_CONNECTION）で止まり、テストの中身までたどり着いていない。157-C で変えたところは通らない。単独で流し直して PASS（2/2）。
- 157-A・157-B の「Test launch failed」とは出方が違うが、どちらもテストを起動する仕組みの側の、ときどき起きる失敗。157-E でまとめて調べる。
- 単体テスト（`FlowCancelSendsTest`・`ClosureResendParityTest`）は、作っている途中で 1 回、作業用の worktree で mvn を直接使って流した。決まりではスクリプトだけを使うので、そのあとスクリプトで流し直した。

## 11. 157-D の調べ：管理画面の注文コントローラーと OrderService を分ける

ブランチ `feature/157-d-investigation`（`f6974ca` から）。

### 11.1 いまの形

- `AdminOrderController`：1,229 行、19 のルート（157-A で 2 つ減った）。
  - コンストラクターで 14、setter で 11 の部品を受け取る。setter の部品は「手で組み立てる古い単体テストでは渡されない」ため、使う前に null を確かめている。
  - 中身の分かれ方：

| まとまり | ルート | 行（目安） |
|---|---|---|
| 一覧・詳細・変更履歴・CSV・メモ・対応状況 | `GET /`、`GET /{id}`、`GET /{id}/content-changes`、`GET /csv`、`POST /{id}/notes`、`POST /{id}/handling-status` | 約 330 |
| 詳細画面の各欄を組み立てる部分（`addChangeClosure` など 6 つ） | （`GET /{id}` から呼ぶ） | 約 200 |
| 決済の操作 | `capture-and-ship`、`cancel`、`cancel-expired-authorization` | 約 140 |
| 終わらなかった処理の終了 | `close-unfinished-change`、`close-expired-change`、`confirm-abort-cancel`、`close-unpaid` | 約 260 |
| 出荷中止 | `stop-shipment`、`.../recheck`、`.../withdraw` | 約 120 |
| 対応が必要な注文の一覧 | `action-required`、`my-assigned`、`unassigned` | 約 100 |

- すでに `AdminOrderShippingPreparationController` が、同じ `/admin/orders/{id}/...` の下のルートを別のクラスで持っている。分けても URL は変わらない。
- 権限は `SecurityConfig` が `/admin/**` のパスで決めているので、クラスを分けても変わらない。
- テスト：
  - コントローラーを手で組み立てるテストが 5 クラス（`AdminOrderControllerTest` など）。
  - URL でたたくテストが 24 クラス。分けたあとも、そのまま安全網になる。

- `OrderService`：1,273 行、35 の公開メソッド。呼ぶ側で分けると次のようになる。

| まとまり | 主なメソッド | 呼ぶ側 | 行（目安） |
|---|---|---|---|
| 購入 | `createOrder`、`validateCart`、`calculateOrderAmount` | `CheckoutController` | 約 230 |
| お客さまの注文 | `findOrdersByUserId`、`findOrderByIdAndUserId`、`changeShippingAddressForUser`、`canCancelByUser` など | `OrderController` ほか | 約 200 |
| 状態を変える処理 | `cancelOrder*`、`changeHandlingStatus`、`cancelUnpaidOrder` など | 管理画面・決済の各サービス | 約 250 |
| 管理画面の検索・集計 | `searchOrders`、`searchActionRequired*`（3 つ）、`count*`（4 つ）、`get*AgingSummary`（3 つ）、`searchAllOrders`、`getActionRequiredOrderCountsByAssignee` | `AdminOrderController`、`AdminController` | 約 460 |

### 11.2 見つけたこと：アプリから呼ばれていないメソッドが 3 つ

- `OrderService.markAsShippedAfterPaymentCapture`（と、それだけが呼ぶ `Order.markAsShippedAfterPaymentCapture`）：どこからも呼ばれていない。テストもない。発送と売上確定は `PaymentCaptureService` の側で行っている。
- `OrderService.findAllOrders`：テスト（`OrderServiceTest`）からだけ呼ばれている。
- `OrderService.cancelOrderForUser`：お客さまのキャンセルは、いまは決済の取消を通る `cancelOrderForUserAfterPaymentCancellation` を使っていて、こちらはテスト（3 クラス）からだけ呼ばれている。決済の取消を通らずに注文を取り消せる入口なので、157-A の「支払済みにする」と同じく、残しておくと危ない。
- 3 つとも、消してもアプリの動きは変わらない。

### 11.3 進め方の案

- **D-1：コントローラーを分ける**（すすめる）
  - `AdminOrderController` に残す：一覧・詳細・変更履歴・CSV・メモ・対応状況。
  - 新しく作る：
    - `AdminOrderPaymentController`：決済の操作 3 つ。
    - `AdminOrderClosureController`：終わらなかった処理の終了 4 つ。
    - `AdminOrderShippingStopController`：出荷中止 3 つ。
    - `AdminOrderWorkQueueController`：対応が必要な注文の一覧 3 つ。
  - 詳細画面の各欄を組み立てる部分は、`AdminOrderDetailSections`（部品のクラス）に移し、詳細のルートから呼ぶ。null の確かめは、今の動きを変えないよう、そのまま移す。
  - 共通の「詳細へ戻る」（26 か所）は、パッケージ内の小さなクラスにまとめる。
  - 変えないもの：URL、画面、メッセージの文言、権限、DB。
  - コントローラーを手で組み立てる 5 クラスのテストは、組み立て方だけ直す。
  - 結果の目安：`AdminOrderController` は約 450 行になる。
- **D-2：OrderService から管理画面の検索・集計を分ける**（すすめる）
  - 新しく `AdminOrderQueryService` を作り、検索・集計の 13 のメソッドとその下請け（約 460 行）を移す。同じ名前の下請け（`resolveFrom`・`resolveToExclusive` が 2 組ある）は 1 組にする。
  - 11.2 の 3 つのメソッドを消す。`cancelOrderForUser` を使っているテスト 3 クラスは、確かめたいこと（変更できる期間・発送準備の制限）を、お客さまが実際に通る入口で確かめるように直す。
  - 結果の目安：`OrderService` は約 750 行になる。
  - 呼ぶ側の直し：`AdminOrderController`（分けたあとのもの）・`AdminController`。テストは 6 クラス、87 か所。
- **すすめないもの**：購入の部分を `CheckoutService` などに分けること。呼ぶ側が `CheckoutController` 1 つだけで、まとまりとしてわかりやすく、分けても読みやすさはあまり変わらない。
- 順番：D-1 → D-2。D-2 は D-1 で分けたコントローラーを直すので、あとにする。
- 確かめ方：
  - それぞれ、対象を絞ったテスト → 全体の回帰。
  - ブラウザ：注文の一覧・詳細、詳細の各ボタンの表示、対応が必要な注文の 3 つの一覧、管理画面トップの件数。
- 見積もり：D-1 で 1 日、D-2 で 1 日。

### 11.4 決めてほしいこと

1. D-1（コントローラーを 5 つに分ける）と D-2（管理画面の検索・集計を `AdminOrderQueryService` へ移す）を、この順で行う、でよいか。
2. 11.2 の、呼ばれていないメソッド 3 つ（特に、決済の取消を通らない `cancelOrderForUser`）を D-2 で消す、でよいか。

## 12. 157-D1 の結果：管理画面の注文コントローラーを分けた

ブランチ `feature/157-d1-controller-split`（`1dbbcb4` から）。11.4 の 1・2 は、おすすめどおりで承認された。

### 12.1 変えたこと（`fdd4f21`）

| クラス | 持つもの | 行 |
|---|---|---|
| `AdminOrderController` | 一覧・詳細・変更履歴・CSV・メモ・対応状況 | 362（もとは 1,229） |
| `AdminOrderPaymentController`（新） | `capture-and-ship`・`cancel`・`cancel-expired-authorization` | 175 |
| `AdminOrderClosureController`（新） | `close-unfinished-change`・`close-expired-change`・`confirm-abort-cancel`・`close-unpaid` | 209 |
| `AdminOrderShippingStopController`（新） | `stop-shipment`・`.../recheck`・`.../withdraw` | 120 |
| `AdminOrderWorkQueueController`（新） | `action-required`・`my-assigned`・`unassigned` | 124 |
| `AdminOrderViewParts`（新） | 詳細画面の、あとの Feature で足した欄（緊急出荷、与信期限、お客さまへのメール、取消の記録、出荷中止）と、一覧の与信期限の印 | 約 240 |
| `AdminOrderRedirects`（新） | 「詳細へ戻る」、備考の整え方、ログイン中の管理者 | 43 |

- 新しいコントローラーは、部品をコンストラクターで受け取る。部品は必ずあるので、「この操作は利用できません」の確かめ（6 か所、手で組み立てる古いテストのためのもの）は消した。
- `AdminOrderViewParts` は、今までどおり setter で部品を受け取る。手で組み立てるテストは、見たい部品だけを渡す。渡していない部品の欄は出ない（今までと同じ）。
- 次の 3 つが前と同じであることを、プログラムで比べて確かめた。
  - ルート（19）
  - 画面とフラッシュメッセージに渡す値の名前
  - 日本語のメッセージ（違いは、上の「この操作は利用できません」と、同じ文言の「変更理由・備考は500文字以内で…」を 1 つの定数にまとめたことだけ）
- 手で組み立てるテスト 5 クラスは、組み立て方だけを直した。
  - `AdminOrderShippingPreparationViewTest` の「詳細を開いても決済の部品にさわらない」という確かめは、詳細のコントローラーが決済の部品を持たなくなったので消した。

### 12.2 テスト

- 対象を絞った 29 クラス（663 件）：すべて PASS。
  - 1 回目は `AdminOrderControllerTest` の 1 件が失敗した。原因は、詳細画面の部品で注文の ID の扱いを変えてしまったこと。もとと同じ扱い（取消の記録の欄は URL の ID、ほかは注文の ID で、部品があるときだけ読む）に戻した。
- 全体の回帰：389 クラス（5,619 件）すべて PASS（9:30〜11:09）。今回は、起動の失敗も起きなかった。

## 13. 157-D2 の結果：管理画面の検索と集計を OrderService から出した

ブランチ `feature/157-d2-order-queries`（`e9cc7d1` から）。

### 13.1 変えたこと（`c564ddf`）

- `AdminOrderQueryService`（新、453 行、`OrderRepository` だけを使う）に、管理画面の検索と集計の 13 メソッドを中身を変えずに移した。
  - `searchOrders`、`searchAllOrders`、`searchActionRequiredOrderDetails`、`searchMyAssignedOrderDetails`、`searchUnassignedOrderDetails`
  - `countMyAssignedActionRequiredOrders`、`countUnassignedActionRequiredOrders`、`countOrdersByStatus`、`countOrdersByHandlingStatus`
  - `getActionRequiredAgingSummary`、`getMyAssignedActionRequiredAgingSummary`、`getUnassignedActionRequiredAgingSummary`、`getActionRequiredOrderCountsByAssignee`
  - 下請けの private メソッドと、与信期限の部品の setter も一緒に移した。日付の下請け `resolveFrom`・`resolveToExclusive` は、フォームを受ける版と `LocalDate` を受ける版の 2 組あったので、`LocalDate` 版の 1 組にまとめた。
- `OrderService` は 1,273 行から 763 行になった。
- `AdminController`（管理画面のトップ）、`AdminOrderWorkQueueController`、`AdminOrderController` の一覧と CSV は、検索に新しいサービスを使う。
- アプリから呼ばれていなかったものを消した。
  - `OrderService.markAsShippedAfterPaymentCapture` と `Order.markAsShippedAfterPaymentCapture`
  - `OrderService.findAllOrders` と、これだけが使っていた `OrderRepository` のクエリー 2 つ（`findAllByOrderByOrderedAtDesc`、`findByStatusOrderByOrderedAtDesc`）
  - `OrderService.cancelOrderForUser`（決済の取消を通らずに注文を取り消す古い入口）

### 13.2 テストの変更

- `OrderServiceTest`：消したメソッドのテスト 8 件を消した。検索のテストは、`queries()`（`new AdminOrderQueryService(orderRepository)`）を通して呼ぶように変えただけ。専用のテストクラスに分けるのは 157-E で行う。
- `OrderShippingPreparationPostgresTest`：`LOCAL_CUSTOMER_CANCEL` のケースを消した（1 件）。
- `OrderModificationGuardPostgresTest`：`LOCAL_USER_CANCEL` のケースを消した（2 つのパラメーター化テストから 1 件ずつ、計 2 件）。
- お客さまが実際に通るキャンセル（`CARD_USER_CANCEL`）のケースは、どちらにも残っている。
- 検索をモックしていたテスト（`AdminOrderControllerTest`、`AdminControllerTest`、`AdminOrderAuthorizationExpiryViewTest`、`OrderShipmentTrackingViewTest`、`AdminOrderShippingPreparationViewTest`）と、Postgres テスト 2 クラス（`ShippedCaptureReadModelsPostgresTest`、`WarehouseExportPostgresTest`）は、呼び先を新しいサービスに変えた。

### 13.3 テスト

- 対象を絞った 54 クラス（1,138 件）：すべて PASS。
- 全体の回帰：389 クラス（5,608 件）すべて PASS（12:05〜13:50）。
  - D1 の全体（5,619 件）との差 11 件は、上の消したテスト（8＋1＋2）と一致する。ほかのクラスの件数は変わっていない。
  - 起動の失敗も、READ_ONLY_CONNECTION の失敗も起きなかった。
