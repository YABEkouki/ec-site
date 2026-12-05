# Feature154 本番開始前の整理（調査）

2026-12-01。Feature153 のあとに合意した順番（整理 → リファクタ → AWS の本番）の 1 つ目。基準は main e93e318（最新マイグレーション V119）。この文書は調査と提案まで。コードは変えていない。

## 1. 目的と前提

- 本番は空の DB から始まる。古い版の時代に作られたデータ（古い増額、古い受付の注文など）は本番にはできない。
- そのため、古いデータを扱うためだけのアプリのコードとテストは、本番では使われない。消して、テストを最新の DB と本番と同じ形のデータで書き直す。
- 開発 DB も作り直し、本番と同じ「空から最新の版」の状態にそろえる。
- マイグレーションとその中の DB の守り（トリガー）は消さない。マイグレーションを 1 本にまとめ直すこともしない。
- リファクタは、整理が終わってから別の機能で行う。

## 2. 調べたこと

### 2.1 データの世代（マイグレーションの名前から）

| 版 | 世代 |
|---|---|
| V57〜V68 | 古い数量の増額（Feature124）と、その後片付け（V68 は古い取消の回復） |
| V69〜V80 | 一括編集（Feature125）。V69〜V70 は注文の証跡、V71〜V80 は受付・実行・3D セキュアの失敗 |
| V81 | 正式受付。これより前の注文は受付の形が LEGACY |
| V108・V109 | 古い増額（`/increase`）と古い商品変更（`/items`）を閉じた |
| V112 | V81 より前に受け付けた一括編集の基準の扱い |

### 2.2 開発 DB の古いデータ（2026-12-01）

| 種類 | 件数 |
|---|---|
| 注文 | 43 件（10/27〜12/01）。取消 26、出荷済み 11、注文受付 6 |
| 受付の形が LEGACY の注文（V81 より前） | 21 件 |
| 有効な決済が空の注文（決済はある古い形） | 25 件（どれも取消か出荷済み） |
| 古い増額の変更（`execution_version` が空） | 2 件（どちらも完了） |
| 一括編集の変更 | 24 件（完了 20、取りやめ 4） |
| 決済 | 58 件（すべて PAY.JP のカード） |

### 2.3 テーマごとの分類

分類：**a** 古いデータのためだけのもの（消す）、**b** 古い経路を閉じたことの確認（消すかどうか決める）、**c** 今も必要なもの（残す）。

#### T1 古い数量の増額（Feature124、`execution_version` が空の変更）

- アプリ（a）
  - お客様：`OrderIncreaseController`（`/orders/{id}/increase`、状態の表示と取下げ）、`OrderChangePaymentController`（`/increase/{op}/payment`）、`OrderIncreaseService`、`OrderChangeWithdrawalService`。
  - 管理者：`AdminOldCancelRecoveryController`、`AdminOldCancelRecoveryViewService`、`OldCancelRecovery*`（古い取消の回復、V68）。
  - 自動：`PaymentReconciliationScheduler` の、古い予約の期限切れの解放（`expireReserved`）。
  - 共有のクラスの中の古い増額の分岐：`OrderReauthorizationTransactions`（1,383 行、一括編集と共有）、`OrderChangeStore`、`OrderPaymentGuard` など。共有のクラスは、分岐だけを消す。
- 共有なので残すもの（c）：`OrderChangeBrowserService`（一括編集の決済の画面でも使う）、`OrderReauthorizationService`。
- テスト：約 30 ファイル（古い増額のデータを作る `LegacyOrderIncreaseFixture`、版数を 107 に固定したクラスを含む）。
- 開発 DB のデータ：2 件。

#### T2 古い商品変更（`/orders/{id}/items`、Feature141 で閉じた）

- アプリ：`OrderController` の閉じた経路（何も読み書きせず、注文詳細に移すだけ）（b）。
- テスト：5 ファイル。閉じたことの確認（b）、古い商品の減少の通知（`LegacyItemDecrease*`、版数 108 に固定）（a）。
- 開発 DB のデータ：0 件（Feature141 で確認済み）。

#### T3 V81 より前の受付の形（LEGACY）

- アプリ（a）
  - `Order` の受付の形の既定値が LEGACY（エンティティと DB の列の既定値の両方）。本番の注文は `Order.awaitingAcceptance`（`OrderService`）でだけ作られ、AUTHORIZED_ACCEPTANCE になる。
  - LEGACY を受付済みとみなす判定（`Order`）、LEGACY の変更期限を注文日時から決める扱い（`OrderModificationPolicy`）、`OrderAcceptanceService` の LEGACY の除外。
  - V112 の基準の扱い（DB 関数。マイグレーションなので残す）。
- **テスト（大きい）**：`new Order(` で注文を作るテストが **91 ファイル**ある。この注文は LEGACY の形で、本番では作られない。本番と同じ `awaitingAcceptance` を使うテストは 1 ファイルだけ。SQL で注文を直接入れるテスト 14 ファイルのうち 11 ファイルも、受付の形を指定せず LEGACY になる。
  - つまり、多くのテストが、本番にない形の注文で通っている。LEGACY の分岐を消す前に、テストの注文を本番と同じ形に直す必要がある。
- 開発 DB のデータ：21 件。

#### T4 有効な決済が空の古い形の注文

- 決済はあるのに、注文が有効な決済（`active_payment_id`）を指していない形。今の注文は、チェックアウトのときから有効な決済を指す。
- アプリ：有効な決済が空のときの分岐が少なくとも 5 か所ある（Feature146-C の出荷中止など）（a、1 つずつ確かめる）。
- テスト：Feature146-C で、テストの注文がこの古い形だったため不具合を見逃した例がある。T3 と同じく、テストの注文を今の形に直す必要がある。
- 開発 DB のデータ：25 件。

#### T5 版を上げる確認と、版数の固定

- 版数を固定したり、途中の版へ移したりするテスト：29 ファイル。
  - 版を上げたときの確認（`Legacy…UpgradePostgresTest` 3 クラスなど）：本番開始前の版のためのもの（a）。
  - 古いデータを作るために版数を固定したもの：T1・T2 と一緒に消すか、最新の DB で書き直す。
  - Flyway の運用の確認（`FlywayMaintenanceProfilePostgresTest`）や、マイグレーションの途中の動きを確かめるものは、1 つずつ見て決める（c の可能性がある）。
- 本番開始後に、本番のデータを上げるマイグレーションを確かめる仕組み（古い版から上げて確かめるやり方）は、考え方として残す。

#### T6 古い変更のお客様向けの履歴

- `LegacyOrderChangeVerifier`、`LegacyReauthorizationVerifier`、`LegacyOrderChangeEvidence`：古い増額の変更を、お客様の変更履歴に出すための検証（a、T1 と一緒）。
- テスト：12 ファイル。

#### T7 そのほか

- `PaymentProvider.MOCK`：本番の決済には出ない値。テスト 9 ファイルで使う。消すかどうかはリファクタで決める（c、優先度は低い）。
- `LegacyOrderEvidenceEnrollment`：名前に Legacy とあるが、**新しい注文でも、お客様が一括編集を始めるときに必ず通る**（注文の証跡を最初に作る処理）。残す（c）。名前はリファクタで直す候補。

### 2.4 開発 DB を作り直すときに要るもの

- 種類と税率の区分：マイグレーション（V9、V39）が入れる。
- 商品 55 件、管理者 2 人、お客様 2 人：マイグレーションでは入らない（手で入れたもの）。初期データのスクリプトが要る。
  - 商品は、今の DB から書き出してスクリプトにできる（画像は `image_path` のファイル名だけを持つ）。
  - パスワードは、私は扱わない。スクリプトでは仮の値にし、利用者が画面かコマンドで設定し直す。
  - 管理者の緊急出荷の権限（`emergency_shipping_allowed`）も入れる。
- Feature125 の runtime の承認：作り直した DB で、もう一度承認する（`scripts/order-edit-runtime.sql`）。
- PAY.JP の顧客 ID の接頭辞：作り直すと、お客様の ID が 1 番から振り直される。今の `ecu-dev1-` のままだと、PAY.JP テストモードに残っている古い顧客（保存カード）と ID がぶつかる。`ecu-dev2-` などに変える。
- 今の DB は、作り直す前に `pg_dump` で保存する。
- 作り直すと、PAY.JP テストモードに残った与信（注文 29〜32・36・38）は、取り消さないまま残る。テストモードなので請求はなく、期限で自動的に取消になる。候補 C（これらの取消）は不要になる。
- 倉庫のフォルダー（`~/ec-site-dev/warehouse/out`）の古いファイルと、mailpit のメールは、消すかどうか決める。

## 3. 提案：進め方

| 順 | 機能 | 内容 | アプリ | 確認 |
|---|---|---|---|---|
| 1 | 154-A | 開発 DB の作り直しと初期データのスクリプト | 変えない | 再起動、ブラウザで注文・出荷の一通り |
| 2 | 154-B | テストの注文を本番と同じ形にする（T3・T4。`awaitingAcceptance` と正式受付、有効な決済） | 変えない | 全体の回帰テスト |
| 3 | 154-C | 古い増額を消す（T1・T6、関係する T5 のテスト） | 消す | 全体の回帰テスト、ブラウザ |
| 4 | 154-D | 古い商品変更の残り（T2）、LEGACY の分岐（T3）、有効な決済が空の分岐（T4）を消す | 消す | 全体の回帰テスト、ブラウザ |

- テストを先に本番の形に直す（154-B）。そうすると、アプリの古い分岐を消したときに、テストが本当に使われている形を確かめていることになる。
- 154-C・D は、量によってさらに分ける。どれも、決済の守りはアプリと DB の両方に残っていることを確かめる。
- 全体の回帰テストは 1 回 3 時間前後（PC がスリープしないようにして流す）。

## 4. 決めてほしいこと

1. 開発 DB を作り直すか。おすすめ：**作り直す**（今の DB は `pg_dump` で保存する）。
2. 閉じた経路の名残（`/increase`、`/items` を注文詳細に移すだけの処理）も消すか。消すと、その URL は 404 になる。おすすめ：**消す**（本番には古いリンクがない）。
3. 受付の形の既定値 LEGACY をどうするか。おすすめ：**新しいマイグレーション（V120）で DB の既定値を外し、エンティティの既定値もなくす**。注文を作るときは、必ず受付の形を決める。
4. 進め方（154-A〜D の順）でよいか。
5. 初期データ：商品 55 件は今の DB から書き出す、管理者 2 人・お客様 2 人は同じ名前で作り、パスワードは利用者が設定し直す、でよいか。
6. PAY.JP の顧客 ID の接頭辞を `ecu-dev2-` に変えてよいか（起動のコマンドに付ける値。`.env` は変えない）。
7. 倉庫のフォルダーの古いファイルと mailpit のメールを消すか。おすすめ：**消す**（作り直したあとの確認を見やすくする）。

## 5. 見積もり

- 154-A：半日（スクリプト、作り直し、承認、ブラウザでの確認）。
- 154-B：1〜2 日（91 ファイルの注文の作り方を直す。共通の作り方を 1 つ用意して置き換える）。
- 154-C：1〜2 日。
- 154-D：1 日。
- それぞれに全体の回帰テスト（3 時間前後）が加わる。

## 6. 154-A 開発 DB の作り直し（2026-12-01）

4 章の 1〜7 は、すべて提案どおりに決めていただいた。`feature/154-a-dev-db` で進める。アプリのコードとマイグレーションは変えない。

### 6.1 初期データ

- `scripts/dev-seed/master-data.sql`（リポジトリに入れる）：商品の種類 2〜7 と、サンプルの商品 55 件（ID と画像のファイル名もそのまま）。今の開発 DB から書き出した。種類の 1（未分類）と税率の区分は、マイグレーション（V9、V39）が入れるので含めない。
- お客様 2 人、管理者 2 人、お客様の住所 1 件：メールアドレスとパスワードのハッシュを含むので、リポジトリに入れない。作り直す直前に、今の DB から作業用のフォルダー（リポジトリの外）に書き出し、作り直したあとに入れる。
  - 4 章の 5 では「パスワードは利用者が設定し直す」としたが、ハッシュをそのまま移せば、今と同じパスワードでログインできる。私はパスワードもハッシュも表示しない。
  - 管理者の緊急出荷の権限は、そのまま移る（入れたときに、V97 のトリガーが権限の履歴を 1 件作る）。

### 6.2 手順（再起動と DB の作り直しは、利用者の確認のうえで行う）

1. アプリを止める。
2. 今の DB を保存する：`pg_dump -Fc` で `~/ec-site-dev/backup/ecsite-20261201.dump`（リポジトリの外）。保存したファイルから表の一覧を読めることを確かめる。
3. お客様・管理者・住所を、作業用のフォルダーに書き出す（`pg_dump --data-only`、3 つの表だけ）。
4. DB `ecsite` を消して、空で作り直す（同じ PostgreSQL のサーバー。サーバーの設定と再起動はしない。テスト用の `ecsite_test` には触れない）。
5. 倉庫のフォルダーの古いファイルを `~/ec-site-dev/backup/warehouse-20261201/` に移し、mailpit のメールを消す。
6. アプリを起動する。Flyway が V1〜V119 を当てる。PAY.JP の顧客 ID の接頭辞は `ecu-dev2-`、ほかの設定は Feature153 のときと同じ（すべて有効）。空の DB なので、照合と監査の PAY.JP への問い合わせは起きない見込み。
7. `master-data.sql` と、3 で書き出したお客様・管理者・住所を入れる。それぞれの ID の順番（シーケンス）を合わせる。
8. Feature125 の runtime を承認する（初めての承認）：`status` → `new-generation` → `probe` → `check` → `enable`。
9. 確かめる：表の件数、管理者・お客様のログイン、商品の一覧、注文の一通り（利用者のブラウザで）。

### 6.3 結果（2026-12-01 22:36〜22:40）

- 利用者の確認のうえで、6.2 の手順どおりに作り直した。お客様・管理者は、パスワードのハッシュごと移した（利用者が了承）。
- 保存：`~/ec-site-dev/backup/ecsite-20261201.dump`（1.7MB、表のデータ 112 件分を `pg_restore -l` で読めることを確かめた）。倉庫のファイル 4 件は `~/ec-site-dev/backup/warehouse-20261201/` に移した。mailpit のメールは消した。
- 作り直し：DB `ecsite` を消して空で作った。サーバーの設定（`track_commit_timestamp`、`fsync`、`synchronous_commit`）は on のまま。`ecsite_test` には触れていない。
- 起動：Flyway が V1〜V119 の 118 本を当てた（V77 はテスト用だけ）。PAY.JP の顧客 ID の接頭辞は `ecu-dev2-`。ほかの設定は Feature153 のときと同じ（すべて有効）。
- 初期データ：商品の種類 7 件（1 件はマイグレーション）、商品 55 件、税率の区分 2 件（マイグレーション）、お客様 2 人、管理者 2 人（admin001 は緊急出荷の権限あり。権限の履歴 1 件はトリガーが作った）、住所 1 件。ID の順番（シーケンス）も合わせた。
- Feature125 の runtime：`status`（STOPPED、版 0）→ `new-generation`（世代 `ea639833-26a5-4d04-812a-ebba38f86efe`）→ `probe` → `check` → `enable`。RUNNING で使える状態（版 3）。
- 起動のあと：エラー・警告なし（インデックス名を切り詰めたという、マイグレーションのもとからの通知だけ）。監査は対象 0 件で動いた。通知メールは 0 件。

### 6.4 途中で起きたこと

- お客様・管理者の 1 回目の取り込みが失敗した（1 つのトランザクションなので、何も入らなかった）。`pg_dump` の出力がスキーマの検索パスを空にするため、管理者を入れたときに動く権限の履歴のトリガー（V97）が表を見つけられなかった。検索パスを空にする行を外し、外部キーの順（お客様 → 管理者 → 住所）に入れ直して成功した。
- 1 回目の失敗を確かめる前に、書き出したファイルを消してしまった。保存したバックアップから同じ 3 つの表を取り出し直した。取り出したファイルは、入れたあとに消した。

## 7. 154-B テストの注文を本番の形に（2026-12-01〜12-02）

### 7.1 したこと（縮めた 154-B）

- V81 のため、DB を使うテストでは「受付済みで、変更の締め切りが過ぎた注文」を作れない（受付の時刻は、そのトランザクションの DB の時刻だけ）。そこで、利用者の確認のうえで範囲を縮め、DB を使わないテストだけを本番の形（`Order.awaitingAcceptance` → `acceptFormally`）に直した。
- テスト用の `support/TestOrders` を足した：`accepted`（本番の形）、`awaiting`（初めの与信が済む前）、`legacy`（V81 より前の形。締め切りが過ぎた注文を DB に作るときと、その形だけの動きを確かめるときに使う）。
- DB を使わないテスト 33 ファイルの注文を `TestOrders.accepted` にした。V81 より前の形そのものを確かめる 4 件（`OrderShippingPreparationViewFactoryTest` の 1 件、`OrderModificationPolicyTest` の 3 件）は、`TestOrders.legacy` と明示した。
- DB を使うテストのうち、本番の形で作れるものを直した。
  - `ManualOrderShipmentPostgresTest`、`CaptureRequestPostgresTest`：注文に有効な決済を結び付ける（注文の手続きと同じ）。
  - `OrderAcceptanceCalendarPostgresTest`：本当の受付をした注文を、出荷と売上の確定まで続けて確かめる。
- 締め切りが過ぎた注文を使う DB のテストは、`legacy` のまま残す（154-D で、DB と entity の LEGACY の既定値を外し、テストが明示する形にする）。

### 7.2 テストの結果

- 直したクラスと出荷のテスト（123 件）：すべて成功。
- 全体の回帰テスト（2026-12-01 23:23〜12-02 02:37、約 3 時間 13 分、29 回に分けて実行）：413 クラス、6,614 件。失敗 0、エラー 0、スキップ 3（もとからのもの）。

## 8. 154-C 古い増額を消す：詳しい調査と進め方（2026-12-02）

### 8.1 前提

- 古い増額は、`order_change_operations.execution_version` が空の変更。V108 のトリガーが、新しい変更・在庫の確保・新しい与信の開始を断る。作り直した開発 DB には 0 件。本番の DB も空から始まるので、0 件のまま。
- 一括編集（Feature125）の変更は `execution_version=1`。V69 の制約 `ck_f125_operation_shape` で、形は 2 つだけ。
  - `RETAIN_AUTH`：新しい決済を持てない（`new_payment_id` は空）。V74 の関数が 1 つのトランザクションで作って完了させる。
  - `REAUTHORIZE`：必ず一括編集の持ち物（`f125_reauth_is_owned`）。古い増額の命令（取下げ・取消の依頼）は `rejectOwnedLegacy` が断る。
- そのため、取下げ・取消の依頼（`abort_requested_at`）と、その後の自動処理に入れる変更は、古い増額だけ。一括編集は、自分の経路（`OrderEditExecutionService`、Feature129-B、Feature143、Feature144、Feature153）を使う。

### 8.2 消すもの

**C-1 お客様と管理者の入口、古い変更の履歴（T1・T6）**

| 種類 | 消すもの | 補足 |
|---|---|---|
| お客様 | `OrderIncreaseController`（`/orders/{id}/increase`、閉じた入口・状態・取下げ）、`OrderChangePaymentController`（`/increase/{op}/payment`）、`OrderChangeWithdrawalService`、`OrderIncreaseService`、`orders/increase.html` | URL は 404 になる（4 章の 2 で了承済み） |
| お客様 | 注文詳細の古い変更へのリンク（`OrderEditBrowserService.legacyChangeOperation`、`detail.html`） | |
| お客様 | `OrderChangeBrowserService` の古い増額の処理 | 中の `Card`（カードの画面に渡す値）は、一括編集と保存カードが使う。別のファイルに移して残す |
| お客様 | `OrderChangePaymentPrivacyFilter` の `/increase/.../payment` の扱い | 一括編集の決済の URL の扱いは残す |
| 管理者 | 古い取消の回復（`AdminOldCancelRecoveryController`、`AdminOldCancelRecoveryViewService`、`OldCancelRecovery*`、画面、注文詳細の欄） | 対象は `execution_version` が空の変更だけ |
| 自動 | `PaymentReconciliationScheduler` の、古い確保の期限切れの解放 | 照合そのものは残す |
| 保存 | `OrderChangeStore` の古い増額だけのメソッド（`legacyOperation`、`expiredReserved`、`reservations`、`released`、`aborted`） | 共有のメソッドは残す |
| 履歴 | `LegacyOrderChangeVerifier`、`LegacyReauthorizationVerifier`、`LegacyOrderChangeEvidence` と、履歴の検証の古い増額の分岐 | 古い形の変更が万一あれば、「確認できない」側に倒す（表示しない・止める） |

- 残すもの：`orders/increase-payment*.html`（一括編集の決済の画面が使う。名前はリファクタで直す）、`OrderReauthorizationService` の一括編集の処理（`advanceForOrderEdit`、`reconcile`）、14:05 の最終決定（`OrderChangeFinalDecisionService`。一括編集の変更にも効く）。

**C-2 古い増額だけが入る自動処理と取消の仕組み**

| 消すもの | 補足 |
|---|---|
| 不採用の変更の自動取消（Feature129-A、`OrderChangeNotAdoptedCancellation*`） | 対象は一括編集の持ち物でない変更。8.1 のとおり、古い増額だけ |
| 取下げ・取消の依頼の進行（`RequestedAbort*`、`requestAbort`・`withdrawalFacts` など） | |
| 新しい与信の閉じ（`NewFlowClosure*`、Webhook の該当する分岐） | 対象は取消の依頼がある変更だけ |
| `PaymentGateway`・`PayJpPaymentGateway` の、上の処理だけが使う PAY.JP の呼び出しと、観測のクラス（`AbortPreparationObservation`、`RequestedAbortObservation`、`NewFlowClosureObservation`） | |
| `OrderReauthorizationTransactions`（1,383 行）の、古い増額だけの処理 | 一括編集が使うメソッド（`issueOrderEdit*`、`prepareOrderEditBrowser`、最終決定など）は残す |

- 消すかどうかは、1 つずつ「一括編集から呼ばれていない」「DB の制約で一括編集の変更が入れない」ことを確かめてから決める。

**DB**

- マイグレーションは変えない。表・関数・V108 の守りは残す（本番の DB は空から始まり、V108 が古い増額の行を作らせない）。
- 154-C では新しいマイグレーションを作らない。古い表や列を消すと、マイグレーションと守りのトリガーの書き直しが大きくなり、得るものが少ない。

### 8.3 テスト

- 古い増額だけを確かめるテスト（約 35 ファイル）を消す。例：`OrderIncrease*`、`LegacyIncreaseClosed*`、`LegacyIncreaseClosureUpgrade*`、`OldCancelRecovery*`、`AdminOldCancelRecovery*`、`RequestedAbort*`、`NewFlowClosure*`、`Legacy*Verifier*`、`LegacyOrderIncreaseFixture` と関係する fixture。
- 一括編集と混ざっているテストは、古い増額の部分だけを消す。例：`OrderReauthorizationPostgresTest`（3,216 行、147 件）、`OrderEditPaymentControllerTest`、`CustomerOrderChangeEvidencePostgresTest`、`OrderEditAdmissionGuardPostgresTest`、管理者の画面のテスト（モックの差し替えだけ）。
- **`OrderChangeFinalDecisionPostgresTest`（14:05 の最終決定、7 件）**：最終決定は一括編集にも効くが、このテストは古い増額の変更で確かめている。一括編集の変更で同じことを確かめているテストがあるかを見る。足りなければ、一括編集の変更で書き直す（消すだけにはしない）。
- 消したテストが確かめていたことのうち、一括編集にも関わるものは、一括編集のテストで確かめられていることを確認する。

### 8.4 決めてほしいこと

1. 154-C を C-1（入口・履歴）と C-2（自動処理・取消の仕組み）に分けて進めてよいか。おすすめ：**分ける**（C-1 は画面とつながりが単純で、C-2 は 1,383 行の共有のクラスに手を入れる）。
2. 管理者の古い取消の回復の画面も消してよいか。おすすめ：**消す**（対象は古い増額だけで、本番には 0 件）。
3. 古い形の変更が万一あったときの履歴の表示：古い増額の検証を消し、「確認できない」側に倒す。おすすめ：**それでよい**。
4. DB：154-C では新しいマイグレーションを作らず、表・関数・V108 の守りは残す。おすすめ：**残す**。
5. 最終決定のテスト：一括編集の変更で確かめていないことがあれば、一括編集の変更で書き直す。おすすめ：**書き直す**。

### 8.5 確認と見積もり

- C-1：1 日。全体の回帰テスト。ブラウザで、注文詳細・一括編集（決済まで）・管理者の注文詳細を確かめる。`/orders/{id}/increase` は 404。
- C-2：1〜2 日。全体の回帰テスト。ブラウザで、一括編集の決済（3D セキュア失敗の取下げを含む）と、運用の状態の画面を確かめる。
- アプリの起動では、照合と監査の PAY.JP への問い合わせ（GET）が起きる。

## 9. 154-C1 古い増額の入口と履歴の検証を消す（2026-12-02）

### 9.1 したこと

- 8.4 の 1〜5 はすべて提案どおりに決まった。
- 消した入口：顧客の古い増額（`/orders/{id}/increase/**`、決済、取下げ）、注文詳細の古い増額へのリンク、管理者の古い取消の回復の画面と処理、照合の定期処理の中の古い増額の期限切れの処理。
- `/orders/{id}/increase/**` は 404 になる。決済の画面（`orders/increase-payment*.html`）は一括編集の決済だけが使う。
- 一括編集のカード情報の受け渡しは `OrderChangeCard` に移した。
- 履歴：古い増額・古い再認証の検証（`Legacy*Verifier`、`LegacyOrderChangeEvidence`）を消した。Feature125 より前の形の履歴は「確認できない」として扱い、顧客の画面には出さない（ほかの履歴があれば「一部の注文変更履歴を表示できません」、なければ「注文変更履歴を表示できません」）。
- 履歴の並び順は、変更後の内容の版の新しい順だけにした。
- 消した古い fixture の代わりに、ページ分け・XSS・削除商品の表示のテストは Feature125 の形のデータで確かめる。
- DB とマイグレーションは変えていない。

### 9.2 テストの結果

- 全体の回帰テスト（400 クラス、10:36〜14:20）：398 クラス成功、6,278 件（スキップ 3）。
- `LegacyItemsClosureUpgradePostgresTest`：9.1 の履歴の扱いの変更どおりに、Feature141 より前の減少の履歴が表示されなくなった。期待をそのように直した（古い履歴だけなら「表示できません」、一括編集のあとは「一部の…」）。単独で成功。
- `SavedCardPostgresTest`：起動の段階で止まった（テストの失敗ではない）。単独で 11 件成功。
- 途中の対象を絞った実行で、`OrderReauthorizationPostgresTest` の `requestedAbortCompletionRejectsUnsafeLocalStateWithoutWrites` が 1 回だけ `NewFlowClosureObservation$Expired`（5 秒の期限）で失敗した。負荷による失敗で、全体の回帰と単独では成功（336 件）。この仕組みは C-2 で消す。

## 10. 154-C2 古い取下げ・取消の自動処理を消す（2026-12-02）

### 10.1 調べ直したこと

- 取下げの意図（`abort_request_id`）を書くのは `requestAbort` だけで、一括編集の変更には `NOT_ALLOWED` を返していた。V75・V111・V113 の関数も取下げの意図のある変更を外している。
- そのため、取下げ（`RequestedAbort*`）、新しい流れの締め（`NewFlowClosure*`）、Feature129-A の不採用の取消は、古い変更だけが対象だった。
- 一括編集が使う `decideForOrderEdit` → `prepareAbort` → 取消（NEW_ABORT）の道と、Feature129-B の `OrderEditNotAdoptedReconciliationService` は残す。

### 10.2 したこと

- 消したクラス：`NewFlowClosureScheduler`・`NewFlowClosureReconciliationService`・`NewFlowClosureControl`・`NewFlowClosureDigest`・`NewFlowClosureAuditRepository`、`OrderChangeNotAdoptedCancellationScheduler`・`OrderChangeNotAdoptedCancellationService`、`RequestedAbortCompletionControl`・`RequestedAbortDispatchControl`・`RequestedAbortProgression`、PAY.JP の観測（`AbortPreparationObservation`・`RequestedAbortObservation`・`NewFlowClosureObservation`・`OldAuthorizationObservation`）、`NewFlowTerminationEvidence`。
- `PaymentGateway` から古い取下げ・締めの 6 つのメソッドを消した。Webhook の後の締めの呼び出しも消した。
- `OrderReauthorizationTransactions`：取下げと締めの部分を消した（1,184 行 → 640 行）。`OrderChangeFinancialRequestStore` から取下げの準備の保存を消した。取下げの意図のある変更には、新しい決済の依頼を作らない守りは残す。
- テスト：古い仕組みだけを確かめる 15 ファイルを消した。`OrderReauthorizationPostgresTest` は取下げ・締めのテストを消した（116 → 31 メソッド）。`RequestedAbortConstraintsPostgresTest`（V63 の DB の守りだけ）は残す。
- DB とマイグレーションは変えていない。

### 10.3 決めたこと

- 決定 6：古い `advance()`・`prepare`・`decide` と、それを確かめる `OrderReauthorizationPostgresTest` の残り 31 メソッドは 154-D まで残す。154-D で一括編集のテストとの対応を確かめてから消す。
- 決定 5 の変更：14:05 の最終決定のテストの一括編集の変更での書き直しは 154-D に回す。一括編集の変更の期限は 14:00 に固定で変えられない（V71、`f125_reauth_assert_current`）ので、DB の時刻をテストで動かす仕組みが要る。
- 154-D に回すこと：上の 2 つ、使われていない `issueBrowserConfirmation` の削除、テストでトリガーを止めている 2 か所（`OrderEditReauthorizationIntegrationTest.forgeNotAdoptedFinalDecision`、`OrderEditAdmissionFoundationPostgresTest`）の直し。

### 10.4 テストの結果

- 対象を絞った実行（27 クラス、15:18〜16:40）：すべて成功。
- 全体の回帰テスト（390 クラス、16:41〜21:36）：すべて成功、5,612 件（スキップ 3）。C-1 から減った 10 クラスは消したテスト。

## 11. 154-D 残りの古い仕組みを消す：調査と進め方（2026-12-03）

ブランチ：`feature/154-d-investigation`（`fa4c1e7` から。Feature155 を含む）。

### 11.1 前提

- 開発 DB には、LEGACY の注文も、決済があるのに有効な決済が空の注文もない（注文 3 件すべて `AUTHORIZED_ACCEPTANCE`）。DB の列の既定値はまだ `'LEGACY'`。
- 古い `OrderReauthorizationService.advance()`・`OrderReauthorizationTransactions.prepare()`・`decide()`・`issueBrowserConfirmation()` は、アプリのどこからも呼ばれていない（呼ぶのはテストだけ）。一括編集は `advanceForOrderEdit`・`prepareForOrderEdit`・`decideForOrderEdit` を使う。
- `advance()` の中の `commitObserved` は古い変更の道（`owner==null`）。`synchronize`・`reconcile` も `COMMIT_PENDING` のときに呼ぶので、一括編集の変更が `COMMIT_PENDING` にならないことを実装のときに確かめてから消す。
- `finalizeAtDeadline` の「元に戻せる」判定は `!owned` を条件にしているので、一括編集の変更では成り立たない（古い変更だけの分岐）。`expired()` の `grace_until` の分岐と、`prepareLocked` の `LEGACY_REQUEST_REVIEW` も同じ。

### 11.2 `OrderReauthorizationPostgresTest` の対応（版 107 固定、古い増額のデータ）

テストは 23 個（`@Test` 21、パラメータ付き 2）。前回の全体の回帰テストでは 109 件として数えられた。`switchesOnce…` の上に、メソッドのない `@ParameterizedTest`・`@CsvSource`（25 行）が残っていて、同じテストが何度も動いている（C-2 の消し残し。このクラスごと消えるので、ここでは直さない）。

| テスト | 一括編集のテストでの対応 | 扱い |
|---|---|---|
| `switchesOnceWithoutSecondStockDecrement…` | `OrderEditReauthorizationIntegrationTest.mixedDeletionAndNewItemComplete…ReplayWithoutPosts`、`OrderEditApplicationPostgresTest.twoExecutionsNeverApplyTwice`、`OrderEditShipmentIntegrationTest.repeatedRetainedChanges…` | 消す |
| `actionWaitAndCanceledNewFlowNeverCancelOriginalOrder` | `failedOrUnsettledNewAuthorizationNeverCancelsOldAuthorization` | 消す |
| `unknownCreateNeverAllocatesAnotherPaymentOrKey` | `unknownCreateResponseKeepsHoldAndDoesNotRetryPost` | 消す |
| `createTimeoutAnd409NeverRepostAfterRestart` | 上と `committedOldCancelRequestBeforeSendCanResumeWithNewOwner…` | 消す |
| `cancelTimeoutPreservesDecision…` | `failedOrUnknownOldCancelKeepsHoldAndNeverReposts` | 消す |
| `webhookDuplicateAndReverseEvents…` | `duplicateAndReverseFinancialObservationsAfterCompletion…` | 消す |
| `freeShippingCanReduceTotal…` | `OrderEditApplicationPostgresTest.mixedTaxAndFreeShipping…` | 消す |
| `ordinaryCancellationUsesNewPaymentAfterSwitch` | `OrderEditShipmentIntegrationTest.ordinaryCancellationAfterCompletedEdit…` | 消す |
| `newActivePaymentShipsWithV54FixedTarget…` | `reauthorizedOrderCapturesItsFullNewTotal`、`pendingCaptureRequeriesWithoutASecondPost` | 消す |
| `concurrentStaleCreateCannotOverwrite…` | `concurrentExecutionCannotClaimOrSendTwice` | 消す |
| `reauthorizationRecordsTheProviderExpiry…`（Feature135） | `OrderChangeFlowClosurePostgresTest` が新しい決済の期限を読む。記録まで確かめているかは実装で確認 | 確認して、足りなければ足す |
| `abortUnknownOnlyObservesAndNeverPostsAgain`、`graceExpiryAbortsOnlyConfirmedNewAuthorization` | 一括編集も、期限切れのあとに成立した新しい与信を取り消す（NEW_ABORT）。`OrderEditReauthorizationIntegrationTest` に NEW_ABORT がある。不明のときに送り直さないことまで確かめているかは実装で確認 | 確認して、足りなければ足す |
| `abortIntentSchemaStartsNullable…` | 取下げの意図（古い変更だけ） | 消す |
| `switchRollbackRemainsCommitPending…` | `COMMIT_PENDING` は古い道。一括編集は `applicationFailureAfterConfirmedFinanceRollsBack…` | 消す |
| `feature125CheckpointEnrollsCompletedFeature124Generation…` | 古い増額の履歴 | 消す |
| `canceledMissingReceivedAfterUnknownCancel…`、`oldCancellationObservedShapesConverge…` | 元の与信の取消の観測の形（受取が空・0・不明、取り消せる額）。一括編集にない | **一括編集で書く** |
| `manualReviewCannotBeAutomaticallyReopenedByGetEvidence` | 一括編集にない | **一括編集で書く** |
| `lostNewAuthorizationAfterOldCancelHoldsOrderForReview` | 一括編集にない | **一括編集で書く** |
| `mismatchedNewFlowMetadataNeverReachesOldCancel` | カードの画面の印（`staleOrWrongMetadata…`）だけ。元の与信の取消の前の確認はない | **一括編集で書く** |
| `holdListMarksManualReviewAndLateAdoption…` | 一括編集の保留一覧は `holdListShowsHeldOwnedAdmission…` だけ。手動確認と遅延成立の区分はない。14:05 を過ぎる必要がある | **一括編集で書く（11.3 の時刻の仕組みを使う）** |
| `holdListAdmissionRuleMatchesTheShippingGate…` | 古いデータを使わない（SQL とアプリの判定を比べるだけ） | 最新の版のクラスへ移す |

### 11.3 DB の時刻をテストで動かす仕組み

- 一括編集の変更の期限は 14:00 に固定で（V71）、根拠が付くと変えられない。14:05 の最終決定（V83 `f128_final_decision_guard`）・切替の締め切り（14:04）・送信の締め切りは、DB の `clock_timestamp()` で確かめる。テストの注文の期限は 2 日先なので、本物の道では 14:05 を過ぎられない。今は、トリガーを止めて最終決定を作っている（`forgeNotAdoptedFinalDecision`）。
- 案 A（おすすめ）：**テスト専用の Postgres のイメージに libfaketime を入れる**。`postgres:17` に Debian の `libfaketime` を入れ、サーバーの時刻をファイルで動かす。アプリと DB の関数は変えない。トリガーも止めない。
  - 試した結果（12/03）：使い捨てのコンテナで、動いている Postgres の `clock_timestamp()`・`now()` が、ファイルを `+2d` に書き換えると 2 日進み、`+0d` に戻すと戻った。
  - サーバー全体の時刻が動くので、このイメージは専用のコンテナを使うテストだけで使う（共有の DB では使わない）。
  - イメージは最初の 1 回だけ Debian のパッケージをダウンロードして作る（そのあとはキャッシュ）。公式の起動スクリプトのまま読み込ませると起動しなかったので、初期化のあとにサーバーだけに読み込ませる形にする。
  - アプリの時刻は、ほとんど DB の時刻（`findCurrentTimeInTokyo`）を使う。Java の `Clock` を使うところは、テストで合わせる。
- 案 B：アプリの DB の関数に、時刻を返す関数を 1 つ用意して差し替える。`clock_timestamp()` は 44 のマイグレーションで 226 か所あり、本番の守りに手を入れることになるので、おすすめしない。

### 11.4 古い増額のデータを使うほかのテスト

| クラス | 内容 | 扱い |
|---|---|---|
| `OrderChangeFinalDecisionPostgresTest`（版 107、3 テスト） | 14:05 の最終決定（不採用で遅れて成立した与信を取り消す、遅延成立は先にしか進まない、未解決は保留） | **一括編集で書き直す**（11.3 を使う。決定 5） |
| `OrderChangeStartDeadlinePostgresTest`（版 107、7 テスト） | 期限を過ぎた送信を止める DB と アプリの守り（`createDeadlinePassed` は一括編集でも使う） | 共通の守りの分を**一括編集で書き直す**。`issueBrowserConfirmation` の 2 テストは消す |
| `WarehouseExportLegacyChangePostgresTest`（版 107、1 テスト） | 未解決の変更がある注文を倉庫に出さない | 一括編集の対応を確かめ、なければ書き直す |
| `LegacyItemDecreaseNotificationPostgresTest`（版 108、1 テスト） | 古い商品変更の減少の通知（T2） | 消す |
| `LegacyIncreaseClosedPostgresTest` | 古い入口が 404 で、DB が古い行を拒むこと | 残す（版を固定していない） |
| `LegacyOrderIncreaseFixture` | 古い増額のデータを作る | 使う人がいなくなったら消す |

### 11.5 テストでトリガーを止めている 2 か所

1. `OrderEditReauthorizationIntegrationTest.forgeNotAdoptedFinalDecision`：11.3 の仕組みで時刻を 14:05 過ぎに進め、本物の `finalizeAtDeadline` で最終決定を作る。
2. `OrderEditAdmissionFoundationPostgresTest.missingAutomaticEventCannotCommit…`：受付の出来事を保存するトリガーを止め、出来事がないと確定できない（遅延の確認がある）ことを確かめている。
   - 案 A（おすすめ）：トリガーを止める部分をやめる。代わりに、遅延の確認のトリガーが「DEFERRABLE INITIALLY DEFERRED」で付いていることを、DB のカタログで確かめる。保留（`f125_admission_hold`）の部分は残す。
   - 案 B：トリガーを止めずに同じ失敗を起こす方法を探す（出来事の表は追記だけで消せないので、難しい見込み）。

### 11.6 そのほか（もとの 154-D）

- **T2 古い商品変更**：`OrderController` の閉じた `/orders/{id}/items`（GET と 3 つの POST。注文詳細に移すだけ）を消す（決定 2 で消すと決めた。404 になる）。`LegacyItemsClosedPostgresTest` は 404 を確かめる形に直す。
- **T3 LEGACY の受付の形**
  - アプリ：`Order` の既定値と `isAccepted()` の LEGACY、`OrderModificationPolicy`（注文日時から期限）、`OrderAcceptanceService`（LEGACY を除く）、`WarehouseExportBatchStore`（`acceptance_mode='LEGACY' or …`）、`OrderAcceptanceMode.LEGACY`。
  - DB：V120 で列の既定値をなくし、LEGACY を拒む（決定 3）。V81・V86 の関数の中の LEGACY の扱いは、マイグレーションなので残る（害はない）。
  - テスト：`new Order(` で注文を作るテストが **58 ファイル**残り、どれも LEGACY になる（154-B では、V81 が期限を過ぎた受付済みの注文を拒むので縮めた）。11.3 の仕組みがあれば、期限を過ぎた注文も本番の形で作れるので、`TestOrders` で受付済みの形に置き換える。LEGACY を直接使うテスト 3 ファイル（`OrderModificationPolicyTest` など）は、LEGACY の分岐と一緒に直す。
- **T4 有効な決済が空**：アプリに 3 か所（`ShippingStopService`、`PaymentPurposeResolver`、`ActivePaymentService`）。1 つずつ、空になりうるか（取消・決済前の注文など）を確かめ、古いデータのためだけのものを消す。DB の制約は足さない（チェックアウトで決済を作ってから有効な決済を付けるため）。

### 11.7 提案：進め方

| 順 | 機能 | 内容 | DB | 確認 |
|---|---|---|---|---|
| 1 | 154-D1 | 11.3 の時刻の仕組み。14:05 の最終決定と送信の締め切りのテストを一括編集で書き直す。トリガーを止める 2 か所を直す | 変えない | 対象のテスト、全体の回帰テスト |
| 2 | 154-D2 | 古い `advance`・`prepare`・`decide`・`issueBrowserConfirmation`・`commitObserved` と古い分岐を消す。11.2 の足りないテストを一括編集で書き、`OrderReauthorizationPostgresTest`・`LegacyOrderIncreaseFixture` などを消す | 変えない | 対象のテスト、全体の回帰テスト、ブラウザ（一括編集の決済） |
| 3 | 154-D3 | `/items` を消す、LEGACY を消す（V120）、有効な決済が空の分岐を消す。テストの注文を本番の形に | V120 | 全体の回帰テスト、ブラウザ（注文・変更・出荷） |

- D1 を先にする。D2 と D3 で書くテストが、時刻の仕組みを使うため。
- ブランチは、それぞれ 154 の線（`feature/154-c-legacy-increase`）から作り、そこへ入れる。

### 11.8 決めてほしいこと

1. 進め方（D1 → D2 → D3）でよいか。
2. DB の時刻の仕組み：案 A（テスト専用の Postgres のイメージに libfaketime。最初の 1 回だけ Debian のパッケージをダウンロード）でよいか。
3. 受付の出来事のトリガーを止めているテスト：案 A（止める部分をやめ、カタログで確かめる）でよいか。
4. LEGACY：V120 で列の既定値をなくすだけでなく、**LEGACY を拒む制約も足し、`OrderAcceptanceMode.LEGACY` をなくす**でよいか（開発 DB に LEGACY はない。テストの 58 ファイルを本番の形に置き換える）。もう 1 つの案は、既定値をなくすだけにして、LEGACY は残す案。

### 11.9 見積もり

- D1：1 日（イメージ、テストの書き直し）。
- D2：1〜1.5 日（足りないテスト 5〜6 個、消すこと）。
- D3：1.5〜2 日（58 ファイルの置き換え、V120、分岐の削除）。
- それぞれに全体の回帰テスト（3〜5 時間）。

## 12. 154-D1 14:05 の最終判定のテストを本物の DB の時刻で（2026-12-04）

- 12/03 に D1 を進める途中で、自動処理の期限（受付から 10 分）を過ぎた変更が止まる不具合が見つかった。先に Feature156 で直した（V120〜V121）。D1 は 156 のマージ（d14de45）の上で作り直した。
- DB の時刻を進めるテスト用の仕組み（`ShiftableClockPostgres`）は、156-A に先に入れた。
- `OrderEditDeadlinePostgresTest`（新規、6 件）：所有された変更（F125）について、DB の時刻を変更期限のあとへ進めて次を確かめる。
  - 14:05 の最終判定（変更不成立・遅れての採用・確認待ちの変更）
  - 14:04 以降は切替を決めないこと
  - 最終判定は 14:05 より前には記録できず、追記だけであること
  - 変更不成立のあとに成立した与信の取消と、受付の終了
- トリガーを止めていた 2 つのテストを直した。テストのコードからトリガーを止める処理はなくなった。
  - `OrderEditReauthorizationIntegrationTest`：最終判定の記録を作るためにトリガーを止めていた仕組みを消した。それを使っていた 2 件は `OrderEditDeadlinePostgresTest` へ移した。
  - `OrderEditAdmissionFoundationPostgresTest`：イベントのトリガーを止める代わりに、コミット時の確認が有効で遅延の設定であることを、DB の定義から確かめる。
- `CustomerOrderChangeEvidencePostgresTest`（V107）：移した 2 件を無効にしていた記述を消した。
- 同じ DB でほかのテストが残した変更も、時刻を進めると照合の対象になる。それらの決済は読めない扱いにした（156 のテストと同じ）。
- テスト：変更した 4 クラスがすべて PASS（12/04）。アプリのコードと DB の変更はない。
- 次は D2（古い再与信の処理を消し、足りないテストを F125 で書く）。

## 13. 154-D2 古い再与信の処理を消す：調査と進め方（2026-12-04）

ブランチ：`feature/154-d2-legacy-reauth`（`27a0c21` から。D1 と Feature156 を含む）。

### 13.1 古い道が使われないことの確認

- 注文変更の行を作るのは、V74（一括編集の金額据え置き。同じトランザクションで適用まで終わる）と V75（一括編集の再与信。必ず一括編集の受付に結び付く）だけ。アプリから行を作る道はない（C-1 で消した）。
- そのため、一括編集の受付に結び付かない再与信（`f125_reauth_is_owned` が偽）は新しく作られない。開発 DB にもない（12/01 に作り直した）。本番はまだ始まっていない。
- 一括編集の変更も `COMMIT_PENDING` にはなる。ただし完了は `OrderEditApplicationTransactions` が行い、`complete()` は一括編集の変更では何もしないで戻る。`synchronize`・`reconcile` の `commitObserved` は、一括編集では PAY.JP を 1 回余分に読むだけになっている。

### 13.2 アプリから消すもの（DB は変えない）

| 場所 | 消すもの |
|---|---|
| `OrderReauthorizationService` | `advance()`（一括編集でない入口）、`owner==null` の分岐、`commitObserved`（`synchronize`・`reconcile` は今の状態をそのまま返す） |
| `OrderReauthorizationTransactions` | `prepare()`・`decide()`（一括編集でない入口）、`issueBrowserConfirmation`、`complete()`／`completeInternal`（古い変更の適用。履歴・在庫の確定・決済の切替）、`prepareLocked` の `LEGACY_REQUEST_REVIEW`、`expired()` の `grace_until` の分岐、`finalizeAtDeadline` の「元に戻せる」（`!owned`）の分岐、`lock()` の一括編集でない場合の受付の確認 |
| 呼び出し側のテスト | `issueBrowserConfirmation` が一括編集で偽を返すことを確かめる 2 か所（`OrderEditReauthorizationIntegrationTest`・`OrderEditCardPostgresTest`）は、メソッドと一緒に消す |

- `browser_confirmation_issued_at` の列は残す。一括編集のカードの画面を一度だけ開く印として、`issueOrderEditBrowser` が書き、2 か所が読む（12/04 のブラウザ確認で、注文 7 に値が入ることを確かめた。13.2 を書いたときの「常に空」は誤り）。
- 一括編集でない変更が万一あった場合は、`requireOwner` などで例外になり、何も書かずに止まる。

### 13.3 消すテスト

| クラス | テスト数 | 一括編集での対応 |
|---|---|---|
| `OrderReauthorizationPostgresTest`（版 107） | 21 | 11.2 の表。足りない分は 13.4 で書く |
| `OrderChangeFinalDecisionPostgresTest`（版 107） | 7 | D1 の `OrderEditDeadlinePostgresTest`（6 件）。「据え置きのまま 14:05 に元に戻す」の 1 件は、一括編集では起きない（13.1） |
| `OrderChangeStartDeadlinePostgresTest`（版 107） | 7 | 13.4 の G9 で書き直す。`issueBrowserConfirmation` の 2 件は消すだけ |
| `WarehouseExportLegacyChangePostgresTest`（版 107） | 1 | 13.4 の G10 で書き直す |

- `LegacyOrderIncreaseFixture` は `LegacyIncreaseClosedPostgresTest`（古い行を DB が拒むことの確認、残す）が使うので残す。
- **D1 でやり残したこと**：11.7 では、送信の締め切りのテスト（`OrderChangeStartDeadlinePostgresTest`）の書き直しと `OrderChangeFinalDecisionPostgresTest` を消すことを D1 に入れていたが、D1 では行わなかった。D2 で行う。

### 13.4 一括編集で書くテスト

| # | 内容 | 置き場所 |
|---|---|---|
| G1 | 元の与信の取消の観測の形：受取額が空・0 なら取消済み、項目がない・取り消せる額が残るなら手動確認 | `OrderEditReauthorizationIntegrationTest` |
| G2 | 手動確認になった変更は、PAY.JP の GET の結果では自動で再開しない | 同上 |
| G3 | 元の与信の取消のあとで、新しい与信が見つからない・成立していない → 手動確認（`DECIDED_NEW_AUTH_UNAVAILABLE`） | 同上 |
| G4 | 新しい与信の印（注文・変更の ID）が違う → 元の与信の取消を決めない | 同上 |
| G5 | 保留一覧の区分：手動確認と遅延成立（14:05 を過ぎる） | `OrderEditDeadlinePostgresTest` |
| G6 | 保留一覧の受付の規則と、出荷の門の規則が一致する（古いデータを使わないので移すだけ） | 最新の版のクラスへ |
| G7 | 新しい与信の PAY.JP の期限を記録する（Feature135） | 既存のテストを確かめ、なければ足す |
| G8 | 取消の結果が不明（`ABORT_UNKNOWN`）なら GET だけで、送り直さない | 既存（156 の `aLostCancelResult…`）を確かめ、なければ足す |
| G9 | 送信の締め切り：変更期限を過ぎたら新しい与信を送らない（`CREATE_DEADLINE_PASSED`、締め切りの記録、DB の遅延の確認） | `OrderEditDeadlinePostgresTest`（受付を期限の 10 分前に作るため、時刻を先に進める） |
| G10 | 一括編集が終わっていない注文を、倉庫への出力で保留する（`ORDER_CHANGE_UNRESOLVED`）。終わったら次の出力で出る | `OrderEditDeadlinePostgresTest` または倉庫のテスト |

### 13.5 確認

- 対象のテストと、全体の回帰テスト（約 3 時間）。
- ブラウザ：一括編集の再与信（3D セキュアあり、期限内に成功）が完了し、PAY.JP の照会が余分に増えないこと。アプリの再起動と PAY.JP テスト環境への送信がある。

### 13.6 決めてほしいこと

1. 13.2 の範囲で消してよいか。
2. 13.4 の G1〜G10 を書いてから、13.3 のテストを消す順でよいか。
3. 見積もり：1.5〜2 日（テストを書くのが 1〜1.5 日、消すのと回帰が 0.5 日）。

### 13.7 結果（2026-12-04）

決めたこと：13.6 の 1・2 はおすすめどおり（13.2 の範囲で消す。G1〜G10 を先に書く）。

**書いたテスト**（`e9fd8f9`）

| # | テスト |
|---|---|
| G1 | `oldCancellationObservedShapesConvergeWithoutReposting`（受取額 0/空 × 取り消せる額 0/全額）、`canceledOldAuthorizationWithoutAReceivedAmountIsReviewedAndNeverReposted` |
| G2 | `manualReviewIsNotReopenedByLaterProviderEvidence` |
| G3 | `lostNewAuthorizationAfterTheOldCancelHoldsTheOrderForReview`（完了しない・元の決済は取消済み・合計は変えない・保留して出荷を止める） |
| G4 | `mismatchedNewFlowMetadataNeverReachesTheOldCancel` |
| G5 | `holdListMarksManualReviewAndLateAdoptionAndStalledItems` |
| G6 | `holdListAdmissionRuleMatchesTheShippingGateForEveryStateShape` |
| G7 | `reauthorizationRecordsTheProviderExpiryOfTheNewPayment` |
| G8 | 既存の 156 の `aLostCancelResultIsObservedLaterAndParkedForTheClosure` で足りている（GET だけで送り直さない） |
| G9 | `aPreparedCreateIsNeverSentAfterTheDeadline`、`aStartCommittedAtOrAfterTheDeadlineIsRejected`、`anAdmissionAcceptedJustBeforeTheDeadlineIsNotStartedAfterIt`、`deadlineClosuresRequireAPassedDeadline` |
| G10 | `theWarehouseExportHoldsAnOrderWhoseEditIsUnfinished` |

G1〜G4・G6・G7 は `OrderEditReauthorizationIntegrationTest`、G5・G9・G10 は `OrderEditDeadlinePostgresTest`。

**消したもの**

- 13.2 の表のとおり。`OrderReauthorizationTransactions` は 652 行から 522 行になった。
- 13.3 の 4 クラス（36 件）を消した。

**13.2 から変えたところ**

- 13.2 に書いた分岐のほかにも、一括編集でない場合だけ通る分岐が `validateBase`・`requireHeld`・`release`・`matchesOldCancellation` にあった。これも消した。金額の候補の計算（`candidateAmount`）も、使う場所がなくなったので消した。
- `createDeadlinePassed` は、締め切りを記録したあと必ず手動確認にする。`finalizeAtDeadline` は必ず保留にする（「元に戻せる」の分岐がなくなったため）。
- `lock()` は、一括編集でない変更なら `IllegalStateException` で止まる（何も書かない）。
- 古い再与信の入口（`prepare()`）を呼んでいたテストの場合分け「reauthorize」は、`OrderEditAdmissionGuardPostgresTest` と `OrderEditAdmissionServicePostgresTest` から外した。一括編集の再与信は受付の中で動くので、受付の門の確認はほかの 4 つの操作で足りる。
- 使わなくなったコンストラクタの引数（履歴・商品・方針・計算・在庫）を外した。

**テスト**

- 対象の 2 クラス：12/12、33/33 成功。
- 全体の回帰（388 クラス、5,536 件、約 2.1 時間）：387 クラス成功、1 クラス失敗。
  - 失敗：`OrderEditAdmissionServicePostgresTest` の場合分け「reauthorize」。テスト用の呼び出しから消した入口を、まだ指していた。アプリの問題ではない。外して 2 クラスだけ流し直し、28/28、14/14 で成功した。
- ブラウザ確認（12/04 22:05、注文 7）：一括編集で数量を 1 から 3 に増やし（1,330 円から 2,890 円）、3D セキュアは成功。
  - 変更は受付から約 14 秒で `COMPLETED`。手動確認の理由は空。受付の状態は `COMPLETED`/`APPLICATION_COMPLETED`。
  - 有効な決済は 15 から 16 に切り替わった。新しい与信は `SUCCEEDED` 2,890 円。元の与信の取消（取引 21）は `SUCCEEDED`、決済 15 は `CANCELLED`。
  - 新しい与信の PAY.JP の期限（12/11 22:05）を記録した。注文受付と商品の変更のメールは送信済み。
  - アプリのログにエラーはない。古い完了の処理（`commitObserved`）がなくなったので、完了したあとの余分な PAY.JP の照会もない。

## 14. 154-D3 残りの古い形を消す：調査（2026-12-05）

ブランチ `feature/154-d3-legacy-shapes`（`feature/154-d-investigation` の 8153057 から）。11.6 の見込みを、今のコードで確かめ直した。

### 14.1 開発 DB

- 注文 7 件は、すべて `AUTHORIZED_ACCEPTANCE`。LEGACY は 0 件。
- 有効な決済が空の注文は 0 件。
- `orders.acceptance_mode` の列の既定値は、まだ `'LEGACY'`（V81）。

### 14.2 アプリ（小さい）

**T2 `/orders/{id}/items`**：`OrderController` の GET 1 つと POST 1 つ（3 つの URL）。注文詳細に移すだけ。消すと 404 になる。テストは `LegacyItemsClosedPostgresTest` の 2 か所を 404 の確認に直す。

**T3 LEGACY の分岐**（受付の形だけ。決済の目的の `LEGACY_UNKNOWN` や証跡の起点の `LEGACY_CURRENT_CHECKPOINT` は別のもので、対象外）

- `Order`：フィールドの既定値（`= LEGACY`）と、`isFormallyAccepted()` の「LEGACY は受付済み」。公開のコンストラクタ `Order(userId, total, orderedAt, deadline)` は LEGACY の注文しか作らず、本番では使われていない。
- `OrderModificationPolicy.hasValidDeadline`：受付の時刻がないとき注文日時を基準にする部分。
- `WarehouseExportBatchStore`：`acceptance_mode='LEGACY' or accepted_at is not null`。
- `OrderAcceptanceMode.LEGACY`、`OrderAcceptanceService` のコメント。
- DB の関数（V81・V86・V112 など）の LEGACY の扱いは、マイグレーションなので残る。

**T4 有効な決済が空**：1 つずつ確かめた。

- 本番でも空になる場面がある：最初の与信の失敗（`PaymentService:350`）と、出荷準備の前の取消（`:577`）。決済が生きている注文は、チェックアウトで決済を作った時点で必ず有効な決済を持つ（`:193`）。
- `ActivePaymentService.initializeForOrderChange`（空のときに決済を選んで付ける）は、本番のコードから呼ばれていない。テストだけ（`PaymentBusinessConnectionPostgresTest`、`LegacyIncreaseClosedPostgresTest`、`LegacyOrderIncreaseFixture`）。**消せる**。
- `PaymentPurposeResolver:43`・`:220`：与信の失敗や取消の結果を照合し直すとき、注文の有効な決済はもう空。**残す**。
- `OrderPaymentEvidenceValidator:69`：空を拒む側。残す。
- 「空なら、どの決済でもよい」としている 3 か所は、本番では生きた決済に空が来ないので、古いデータのためだけにある：`ShippingStopService:252`、`CaptureShipmentPolicy:49`、`PaymentService:720`。DB の側にも同じ形がある（V86・V103・V114・V115）。

### 14.3 テスト（大きい。11.6 の見込みの 2 倍以上）

LEGACY の注文に頼るテストは、`new Order(` の 54 ファイルだけではなかった。

| 作り方 | クラス数 | 中身 |
|---|---|---|
| `new Order(`（JPA） | DB 41、単体 13 | 期限を好きに決めた LEGACY の注文 |
| SQL の `insert into orders`（受付の形を書かない） | 11 | 列の既定値で LEGACY |
| その 1 つ `PaymentSafetyExpandPostgresTest.order()` を土台にするもの | 約 59 | 一括編集（Feature125）の土台のテストの多く。作ったあとで期限を SQL で書き換える |
| うち期限を過ぎた注文（`fixture(true)`） | 9 クラス、70 か所 | |

- 受付済みの注文（`AUTHORIZED_ACCEPTANCE`）を DB のテストで作るには、V81 のとおり、決済・成功した最初の与信・`order_acceptances` を **1 つのトランザクションで**入れ、受付の時刻はそのトランザクションの DB の時刻、期限は `f150_change_deadline` の値にしなければならない。期限は後から変えられない。
- そのため、期限を過ぎた注文や、期限を好きな時刻にした注文は、154-D1 の時刻を動かす仕組み（libfaketime のイメージ）を使わないと作れない。この仕組みはクラスごとに専用のコンテナが要り、遅い。
- 有効な決済を付けないで作るテストも多い（有効な決済を付けるのは 42 ファイルだけ）。14.2 の「空なら、どの決済でもよい」をなくすと、これらも直す必要がある。

### 14.4 進め方の案

**案 A：一度にすべて（11.8 の決定 4 のとおり）**

- V122 で列の既定値をなくし、LEGACY を拒む。`OrderAcceptanceMode.LEGACY` と LEGACY の分岐、空の決済を許す 3 か所を消す。
- テストの共通の作り方（受付済みの注文を SQL で、本番と同じ手順で作るもの）を用意し、約 110 の DB のテストクラスを置き換える。期限を過ぎた注文の 70 か所は、時刻を動かす仕組みに移す。
- 見積もり：4〜6 日と、全体の回帰を数回。テストの時間も延びる。

**案 B：2 段に分ける（おすすめ）**

- **D3a（今）**
  - `/items` を消す（404）。
  - `ActivePaymentService.initializeForOrderChange` を消す（本番で使われていない）。`LegacyIncreaseClosedPostgresTest`・`LegacyOrderIncreaseFixture` も見直す。
  - V122：`orders.acceptance_mode` の列の既定値をなくす（拒みはしない）。`Order` のフィールドの既定値もなくす。注文を作るときは、必ず受付の形を書く。
  - 公開のコンストラクタ `Order(...)` をやめ、LEGACY の注文はテストの `TestOrders.legacy` だけで作る。SQL のテストは `acceptance_mode='LEGACY'` をはっきり書く。
  - これで、本番のコードが間違って LEGACY の注文を作ることがなくなる。アプリの LEGACY の分岐（4 か所）と空の決済を許す 3 か所は、テストのために残す。
  - 見積もり：1.5〜2 日（ほとんど機械的な書き換え）と、全体の回帰 1 回。
- **D3b（リファクタの段階）**
  - 受付済みの注文の共通の作り方を用意し、テストの群ごとに本番の形へ移す。
  - すべて移ったら、LEGACY を拒むマイグレーションを足し、LEGACY の分岐と空の決済を許す 3 か所を消す。

案 B をすすめる理由：

- 本番に LEGACY の注文はなく、D3a で作る道もなくなる。残る LEGACY の分岐は、本番のデータでは通らない。
- 案 A は、テストの土台を一度に作り直すので、本番前の今にしては危険と手間が大きい。リファクタで、テストの作り方を整理するときに一緒に行うほうが無駄がない。

### 14.5 決めてほしいこと

1. 進め方：案 B（D3a を今、D3b はリファクタで）でよいか。11.8 の決定 4（LEGACY を拒む）は、D3b に移すことになる。
2. `/orders/{id}/items` を消して 404 にする（決定 2 のとおり）でよいか。
3. `ActivePaymentService.initializeForOrderChange` を消してよいか。

### 14.6 D3a の結果（2026-12-05）

決めたこと：14.5 の 1〜3 はおすすめどおり（案 B。D3a を今、D3b はリファクタで）。

ブランチ `feature/154-d3a-legacy-defaults`（`feature/154-d3-legacy-shapes` の 18c76f7 から）、コミット `8847ad5`（65 ファイル、212 行追加・367 行削除）。

**アプリ**

- `OrderController`：`/orders/{id}/items` の GET と POST（`/items`・`/items/confirm`・`/items/back`）を消した。どれも 404 になる。
- `ActivePaymentService`（`initializeForOrderChange`）とその単体テストを消した。
- `Order`：`acceptanceMode` のフィールドの既定値と、公開のコンストラクタ `Order(userId, total, orderedAt, deadline)` を消した。`isFormallyAccepted()` の「LEGACY は受付済み」は D3b まで残す。
- V122：`orders.acceptance_mode` の列の既定値をなくした（`DROP DEFAULT`）。LEGACY を拒む制約はまだ足していない。

**テスト**

- `new Order(` の 42 ファイルは `TestOrders.legacy(...)` に置き換えた（LEGACY をはっきり書く）。
- 最新のスキーマに入れる SQL の `insert into orders` は、`acceptance_mode` に `'LEGACY'` をはっきり書いた（7 クラス）。V81 より前のスキーマ（V52・V55・V56）に入れるもの（5 か所）は、列がないので書かない。`PaymentSafetyExpandPostgresTest.order()` は、列があるかどうかを見て書き分ける（古い版へマイグレーションするクラスがあるため）。
- `LegacyItemsClosedPostgresTest`：すべての URL が 404（POST は 4xx）で、何も書かず、PAY.JP を呼ばないこと。ログインと CSRF はまだ必要なこと。
- `PaymentBusinessConnectionPostgresTest`：`initializeForOrderChange` の 4 件を消した。`LegacyOrderIncreaseFixture` は与信済みの決済を SQL で選ぶ。
- `OrderFormalAcceptancePostgresTest`：受付の形を書かない insert が拒まれること、列の既定値が空であることを足した。
- マイグレーションの版を固定して確かめる 6 クラスは、121 を 122 にした。

**確認**

- 対象のクラス：22 クラス中 21 成功。失敗は `PaymentSafetyExpandPostgresTest`（古い版のスキーマに `acceptance_mode` を書いていた）。上のとおり書き分けて、13 クラス 239 件で成功。
- 全体の回帰（387 クラス、5,527 件、テストの実行時間の合計 約 71 分、12:45〜14:28）：**すべて成功**（失敗 0・エラー 0・スキップ 4）。
- `src/main/resources/db/sample/development_seed.sql` は使われていない古い見本（V1〜V42 が前提）なので、触っていない。

## 15. 154 のまとめと、リファクタに回すもの（2026-12-05）

**終えたもの**：154-A（開発 DB の作り直し）、B（テストの注文を本番の形に）、C-1・C-2（古い増額）、D1（DB の時刻を動かすテスト）、D2（古い再与信）、D3a（`/items`、`ActivePaymentService`、LEGACY の既定値。V122）。途中で見つかった Feature155（止まった変更の表示）と Feature156（自動の期限を過ぎた変更の続き。V120〜V121）、開発環境のデスクトップ移行の手順書も、この線に入っている。

**リファクタに回すもの**（12/05 に決めた。どれもテストの中だけの名残で、アプリの動きには関係しない）

1. D3b（14.4 案 B）：受付済みの注文をテストで作る共通の作り方を用意して約 110 の DB のテストクラスを移し、そのあと LEGACY を拒むマイグレーションを足して、LEGACY の分岐と「有効な決済が空なら、どの決済でもよい」3 か所（`ShippingStopService`・`CaptureShipmentPolicy`・`PaymentService`）を消す。
2. 古い商品変更（T2）の名残
   - `LegacyItemDecreaseNotificationPostgresTest`（版 108 に固定）。11.4 で消すと決めたが、消し忘れていた。
   - `LegacyItemDecreaseFixture`（古い商品の減少の履歴を作る。8 クラスが準備に使う）。一括編集の形に置き換える。
   - `LegacyOrderIncreaseFixture` と、版 107 に固定した `CustomerOrderChangeEvidencePostgresTest`・`CustomerOrderChangeSavedHistoryWebPostgresTest`。
3. 版を上げる確認（T5）：`LegacyItemsClosureUpgradePostgresTest`、`LegacyBaselineChangeClosureUpgradePostgresTest`。
4. T7：`PaymentProvider.MOCK`、`LegacyOrderEvidenceEnrollment` と `orders/increase-payment*.html` の名前。

**main へ**：`feature/154-d-investigation` を main（`e93e318`）へ `--no-ff` で入れる。main はこの線の起点から動いていないので、ぶつからない。中身は D3a の全体の回帰（387 クラス成功）とブラウザ確認（注文 8）を済ませたものと同じ。
