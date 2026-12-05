# Feature156 自動処理の期限後に止まる一括編集の変更

Feature154-D1 のテスト（DB の時刻を進めるテスト）で見つかった、本番でも起きうる不具合の調査。
D1 は 156 の修正後に再開する（D1 の作業はブランチ `feature/154-d1-db-clock` の WIP コミット 145745e に退避）。

## 1. 現象

一括編集（Feature125、再与信あり）の変更は、受付から `automatic_until`（受付の 10 分後、DB の上限 1 時間）を過ぎると、DB が処理の取得（claim）と再開（REQUEUE）を拒む。

- `f125_execution_attempt_guard`（V72）：`clock_timestamp()>=automatic_until` なら claim を拒否。
- `f125_execution_resolve`（V72:299）：REQUEUE は `automatic_until` 後か回数切れで `Retry budget exhausted`。
- `f125_reauth_resume`（V75）は REQUEUE で再開するので、同じく拒否される。
- `OrderEditExecutionService.reconcile` はこの例外を受けて COMMIT_UNKNOWN を返すだけ。

14:05 の最終判定（Feature128）は、受付が 13:55 より前ならかならず `automatic_until` より後になる。そのため、最終判定のあとの後片付けや、切替の完了は、ほとんどの場合に進められない。

## 2. 止まる場面

D1 のテスト（`OrderEditDeadlinePostgresTest`、WIP）で再現した。

### 2.1 (a) 採用されない変更の新しい与信が成立した

- 例：お客様が 3D セキュアの画面を開いたまま 10 分を過ぎ、そのあと認証が通った。
- 新しい与信の成立は、Webhook・照合（GET）で `authorization()` が記録する。注文変更は AUTHORIZED になる。
- 期限後の変更は採用しない方針（Feature143 の設計）。`decideForOrderEdit` も、期限後（`bridge().expired`＝`automatic_until` 経過）なら新しい与信の取消（`prepareAbort`）に進む作りになっている。
- しかし `decideForOrderEdit` は claim した処理（owner）からしか呼べない。期限後は claim できないため、取消に進む枝には実際には届かない。
- Feature129-B（`OrderEditNotAdoptedReconciliationService`）は `reconcile` を呼ぶだけで、同じ理由で進まない。
- 出口は Feature144（新しい与信が PAY.JP で期限切れになってから管理者が終了）しかない。それまでの数日間、次の状態が続く。
  - お客様のカードに不要な与信が残る。
  - 注文は保留されたままで、出荷できない。
- Feature143 の 13.1 で「AUTHORIZED のまま期限を過ぎた変更は対象外。129-B が期限後に進まない見込み」と記録していたもの。今回再現した。

### 2.2 (b) 元の与信の取消を決めたが、注文の切替が終わらない

- 切替の決定（`switch_decided_at`、14:04 まで）のあと、元の与信の取消の結果の確認や、注文の切替（apply）が期限内に終わらなかった場合。
- 例：PAY.JP の応答が遅れた、GET に失敗した、お客様が画面を閉じた。
- 状態は OLD_CANCEL_PENDING、OLD_CANCEL_UNKNOWN、COMMIT_PENDING のどれか。テストでは、元の与信が取り消されたまま COMMIT_PENDING で止まった。
- 結果として、次の状態が続く。
  - 注文の決済（`active_payment_id`）は、取り消された元の与信のまま。
  - 新しい与信は使われない。
- 最終判定は LATE_ADOPTION（前に進めるしかない）。それでも、DB が claim を拒むので進まない。
- 期限内でも、この状態を進めるのは、お客様が結果画面を開き直したとき（`OrderEditBrowserService` の `reconcile`）だけ。システムが自動で進める処理はない。
  - Webhook や照合の `commitObserved` → `complete` は、一括編集の変更なら何もしない（`isOwned` で戻る）。
- 管理者が進める操作もない。管理画面の保留の一覧に「遅延成立：注文切替未完了」と出るだけ。

### 2.3 影響のない場面（確認済み）

- 新しい与信が未完了（AUTHORIZING／REQUIRES_ACTION）のまま期限を過ぎた場合：Feature143 が取消してから終了する（期限＋60 分）。
- 新しい与信が期限切れになった場合：Feature144。
- 開発 DB：受付が終了していない一括編集の変更は 0 件。

### 2.4 未確認

- (c) RESERVED（在庫は確保、新しい与信の作成は未送信）のまま期限を過ぎた変更。
  - 最終判定は NOT_ADOPTED（RESERVATION_UNRELEASED、HOLD）になる。
  - 一括編集の変更は、14:05 に在庫を戻さない（`releasable` は非一括編集だけ）。
  - 送信の期限（Feature128）で止まる経路は `createDeadlinePassed` で review になる。それ以外の経路で RESERVED が残るかどうかは、設計で確かめる。

## 3. 直し方の案

### 案 C（おすすめ）：期限後も「後始末と前進」だけは処理を続けられるようにする

マイグレーションで V72 の 2 か所（claim の守りと REQUEUE の守り）を変え、`automatic_until` を過ぎても次の場合だけ claim と再開を許す。

- **(a) 後始末**：一括編集の変更が、切替を決めておらず、次のどれかの状態のとき。
  - 状態：AUTHORIZED、ABORTING、ABORT_UNKNOWN。
  - アプリは今のまま `decideForOrderEdit` の期限後の枝で新しい与信を取り消す（`prepareAbort`）。
  - そのあとは Feature129-B／130-B の既存の流れで受付を終了する（CLOSED_UNAPPLIED）。
- **(b) 前進**：切替を決めた変更（`switch_decided_at` あり）で、まだ COMPLETED でないとき。
  - 既存の流れで、元の与信の取消の確認 → 新しい与信の確認 → 注文の切替（apply）へ進む。

ほかの状態（RESERVED、AUTHORIZING、REQUIRES_ACTION）は今のまま拒否する。新しい与信の作成や切替の決定は、期限後には始められない。

決めることと方針：

- **回数**：今の上限（`max_get_attempts`、既定 5、列の CHECK で 20 まで）とは別に、期限後用の回数と間隔を持つ。
  - 案：最大 20 回、10 分以上あける。
  - 上限に達したら止めて、管理画面の保留の一覧に出す。
- **動かす処理**：Feature129-B のスケジューラの対象を、次の 2 つに広げる。
  - 期限を過ぎた (a) の変更（最終判定を待たない）
  - LATE_ADOPTION と切替決定済みの (b) の変更
- **お客様への通知**：今の通知（変更不成立、遅延成立、Feature130-C 以降のもの）で足りるか、設計で確かめる。
- **よい点**：
  - 取消・切替・終了の処理は今のコードと DB の守りをそのまま使える。
  - アプリ側の「期限後は取り消す」という作りは、すでにある（届かなかっただけ）。
- **注意**：claim の守りを緩める。許す条件は、DB の関数で、ロックの下で、注文変更の状態から決める（アプリから渡さない）。

### 案 D：期限後専用の終了・完了の処理を別に作る

- **(a)**：Feature143 の終了処理を、AUTHORIZED の新しい与信にも広げる。
  - 流れ：PAY.JP で取り消す → `canceled` を読む → 1 つのトランザクションで「新しい決済の取消、変更の中止、在庫の戻し、受付の終了」をまとめて記録する。
  - Feature144 の「取消を事実として記録する」作りも使う。
- **(b)**：期限後の切替の完了を、claim なしで行う専用の DB 関数と、証跡の表を作る（V85／V111 と同じ作り）。
- **よい点**：claim の守りを変えない。
- **悪い点**：
  - (b) の注文の切替（apply）を、claim なしでもう一度作ることになり、量が多い。
  - 似た処理が 2 つになる。

## 4. 分け方（案 C の場合）

- **156-A**：マイグレーション V120、DB のテスト、アプリの小さな修正。
  - V120：期限後の claim と REQUEUE の条件、期限後用の回数の列。
  - テスト：D1 の DB 時刻の仕組み（`ShiftableClockPostgres`、`IsolatedDatabaseGuard` の変更）を 156-A に先に入れる。そのうえで (a)(b) と、拒否が続く状態を確かめる。
  - アプリ：`reconcile` の扱いなど。
- **156-B**：スケジューラの対象を広げる。管理画面の保留の一覧の説明文、運用手順書（Feature145）を更新する。ブラウザ確認をする。
  - ブラウザ確認では、受付から 10 分以上待ってから 3D セキュアを完了させる。PAY.JP テストモードの GET と取消が発生する。
- 見積もり：A 1〜1.5 日、B 1 日。
- 154 の LEGACY 削除で予定していた V120 は、V121 以降にずれる。
- D1 は 156 のあと、156 の DB 時刻の仕組みの上に作り直す。

## 5. 確認していただくこと

1. 直し方：案 C（おすすめ）か、案 D か。
2. 採用しない方針の維持：期限（受付＋10 分）を過ぎて新しい与信が成立した変更は、14:04 より前でも採用せず、与信を取り消す（今の方針どおり、おすすめ）。
3. (a) の取消の時期：期限を過ぎたらすぐ（おすすめ）か、14:05 の最終判定のあとか。
4. 期限後の回数：最大 20 回、10 分以上あける。上限に達したら保留の一覧に出す（管理者の新しい操作は 156 では作らない）。

## 6. ご承認（12/03）

5 章の 1〜4 はおすすめどおり：案 C、期限後に成立した与信は採用しない、(a) は期限を過ぎたらすぐ取り消す、期限後は最大 20 回・10 分以上あける。

## 7. 156-A の実装

### 7.1 V120（`V120__order_edit_after_window_continuation.sql`）

- `f156_after_window_work(admission)`：期限後に続けてよい仕事を DB が決める。
  - SETTLE：切替を決めておらず、AUTHORIZED、ABORTING、ABORT_UNKNOWN のどれか。
  - FORWARD：切替を決めていて、OLD_CANCEL_PENDING、OLD_CANCEL_UNKNOWN、COMMIT_PENDING のどれか。
  - それ以外は NULL。受付が終了済み・適用済み、Feature143 の終了処理が進行中、Feature144 の終了済みの場合も NULL。
- `f156_after_window_claims`、`f156_after_window_claimable`：期限後の取得は 20 回まで。前回の期限後の取得から 10 分以上あける。
- `f125_execution_attempt_guard`（取得）と `f125_execution_resolve`（REQUEUE）は、期限・回数の行だけを変えた。
  - 期限内は今までどおり。
  - 期限後は、上の条件を満たすときだけ許す。
- 取得回数の制約：`get_attempt_count<=max_get_attempts` を `<=max_get_attempts+20` に変えた。回数の列は今までどおり毎回増える。V74・V75・V80・V85・V111・V113 の「回数＝取得の行数」の確認は変えない。
- `f125_reauth_inventory_update`（V113 版）：新しい与信の取消を確認したあとの在庫の戻しを、ABORT_UNKNOWN でも許す。
  - 取消の応答が失われ、あとの GET で取消を確かめた場合に、在庫を戻せなかった（前からの不具合。期限内の Feature129-B でも起きる）。
  - 必要な証跡の条件は変えない。
- `f156_reauth_park_aborted`：取消の応答が失われた取得（RECOVERY_PENDING）で、あとから取消を確かめた場合（ABORTED）に使う。
  - 取消を終えた取得と同じ結果（REVIEW／REAUTHORIZATION_ABORTED）を記録し、Feature130-B の終了処理に渡す。
- `f128_final_decision_guard`（V83）：14:05 の最終判定で、ABORTED の変更も 1 つの形だけ受け付ける。
  - 条件：一括編集の変更、切替なし、受付が未終了で REVIEW_REQUIRED／REAUTHORIZATION_ABORTED。
  - 記録：NOT_ADOPTED／HOLD／`UNWOUND_BEFORE_DECISION`。
  - 理由：期限後すぐに取り消すと、14:05 には ABORTED になっている。Feature130-B の終了処理は NOT_ADOPTED の最終判定が前提なので、受付を終了できなかった。

### 7.2 アプリ

- `OrderReauthorizationTransactions`：最終判定の対象と `finalizeAtDeadline` に、上の ABORTED の形を加えた（理由コード `UNWOUND_BEFORE_DECISION`）。
- `OrderEditExecutionService.reconcile`：RECOVERY_PENDING で変更が ABORTED になっていれば `parkAbortedReauthorization` を呼ぶ。
- `OrderEditNotAdoptedReconciliationService`（Feature129-B のスケジューラ、1 分ごと）の対象を広げた。
  - 期限後で `f156_after_window_claimable` が真のもの。
  - 上の ABORTED／RECOVERY_PENDING のもの。
  - 動いている世代の受付だけを対象にする。
- 期限後に成立した与信の記録は、今までどおり Webhook・決済の照合（GET）が行う。

### 7.3 お客様への通知

- (a)：14:05 に「変更不成立」（HOLD の文面）が 1 通届く。受付はその直後の照合で終了する。
  - 文面の「決済の状況を確認しております」は、このときには取消済み。文面を変えるかどうかは 156-B で確認する。
- (b)：今までどおり「遅延成立」が届き、切替のあとは変更の通知が続く。

### 7.4 テスト

- 新規 `OrderEditAfterWindowPostgresTest`：独立コンテナで、DB の時刻を進めて確かめる（6 件 PASS）。
  1. 期限後に成立した与信を、すぐ 1 回だけ取り消す。元の与信と注文はそのまま、在庫は戻る。14:05 に UNWOUND_BEFORE_DECISION を記録し、受付を終了する。偽の判定は拒否される。
  2. 取消の応答が失われた場合：10 分あくまで再取得しない。取消を確かめる前の終了の準備は拒否される。GET で確かめたら準備し、14:05 のあとに終了する。
  3. 切替を決めた変更が、期限後と LATE_ADOPTION のあとに完了する。送信は CREATE と OLD_CANCEL の 2 回だけ。
  4. 期限後の取得は 20 回、10 分おき。使い切ったら、取得も REQUEUE もスケジューラも止まり、注文は保留のまま変わらない。
  5. 未完了の与信は、期限後に取得も送信もしない（Feature143 に任せる）。
  6. 制約は `max_get_attempts+20` の 1 つだけ。
- 共有のテスト用送受信：取消の応答の消失、新しい与信の読み取りの失敗、ほかのテストの残りの注文を読めない扱い、の 3 つを加えた。いずれも既定では今までどおり。
- D1 の DB 時刻の仕組み（`ShiftableClockPostgres` と `IsolatedDatabaseGuard` の画像の確認）を先に入れた。
- 回帰テスト（12/03）：関係する 69 クラス。初回は 66 PASS、3 FAIL。3 件ともテストの前提が古かったもので、アプリの不具合ではない。
  - 最新の DB を 119 と決め打ちしていたテスト：120 に直した。同じ決め打ちのある 4 クラスも合わせて直し、計 6 ファイル。
  - `CustomerOrderChangeEvidencePostgresTest`：DB を V107 までしか作らないため、親クラスから受け継いだ変更不成立の照合テスト 3 件で、V120 の関数が見つからなかった。このクラスでは理由を付けて `@Disabled` にした。同じテストは親クラスが最新の DB で流して PASS している。
  - 直した 7 クラスを流し直して、すべて PASS（3 件は skip）。

## 8. 156-B の実装（12/03）

- スケジューラ：156-A で、Feature129-B の照合（1 分ごと）が期限後の処理を拾うようにした。新しい仕組みは足さず、説明だけ書き足した。
- 保留一覧（`AdminOrderHoldViewService`）
  - 期限後の処理が続いているあいだは、受付の行に「期限後の処理 N/20回」と出る。その行が一覧に出ている場合だけ。
  - 20 回を使い切ったら、新しい区分 `EDIT_AFTER_WINDOW_EXHAUSTED`（管理者確認が必要）で出す。変更期限＋5 分の前でも出す。
  - V107 で止めたテストもこの一覧を読むので、表示の SQL は V72 からある列だけで判断する（DB の関数は呼ばない）。続けてよいかを決めるのは DB の関数。
- 14:05 の「変更不成立」メール：理由が `UNWOUND_BEFORE_DECISION` のときだけ、「お支払い手続きは取り消しました」「変更前の内容で発送準備を進めます」の文面にした（12/03 にご承認）。DB の変更はない。理由はもとから通知の内容に入っている。
- 運用手順書 `docs/operations/production-enabling.md` に 4.11 を足した。
- テスト：関係する 14 クラスがすべて PASS（12/03）。

## 9. ブラウザ確認で見つかった不具合（12/03、注文 4）

- 流れ：17:31 受付（期限 17:41）→ 18:01:16 3D セキュア完了 → 18:01:30 照合処理が期限後の 1 回目として拾う → 18:01:31 新しい与信の取消を送信。
- PAY.JP ではテストモードの GET で取消を確認した（status=canceled、amount_capturable=0、**amount_received=null**）。
- アプリは取消済みの決済に `amount_received=0` を求めていた（`matchesFlow`）。null は「証拠が合わない」とされ、注文変更が MANUAL_REVIEW（CANCEL_FLOW_EVIDENCE_MISMATCH）になった。
- Feature129-B からある不具合で、期限内の不成立の取消でも起きる。テストのモックが 0 を返していたため見つからなかった。
- 修正（156-B、12/03 にご承認）
  - 取消済みの決済は、`amount_received` の項目があって null か 0 なら、受領なしとして扱う。与信中の決済（`hasUncapturedAuthorization`）と元の与信の取消の証拠ですでに使っている扱いと同じ。項目がないときは、今までどおり不一致。
  - テストのモックは、PAY.JP と同じく、取消済みでは null を返すようにした。null・0・項目なしの 3 通りのテストを足した。
- 注文 4 は MANUAL_REVIEW のまま。この形から戻す手段がないので、156-C で作る（12/03 にご承認、案 A）。

## 10. 156-C 設計案：取消の証拠が合わなかった注文変更の終了（V121）

Feature144（期限切れの新しい与信の終了、V113）と同じ形にする。管理者が PAY.JP に照会（GET）し、取消済みを確かめてから、1 つの TX で終わらせる。PAY.JP への POST はしない。

### 10.1 対象

次をすべて満たす注文変更。Feature125 の順（`f125_reauth_lock`）でロックして判定する。
- 一括編集（owned）の REAUTHORIZE。切替の決定なし、適用なし、取り下げの記録なし。
- 状態が MANUAL_REVIEW で、理由が CANCEL_FLOW_EVIDENCE_MISMATCH。
- 新しい与信の取消（NEW_ABORT）の要求が 1 件あり、送信済み（STARTED）。その取消の取引（ORDER_CHANGE_NEW_AUTH_ABORT）が PENDING の 1 件だけ。
- 新しい決済は PAYJP・CARD・AUTHORIZED。再与信の取引は SUCCEEDED の 1 件。
- 元の決済は AUTHORIZED のまま（元の与信には触れない）。
- 受付は ACCEPTED で未終了、実行中の処理なし。在庫の確保は HELD。
- Feature125 の runtime が有効。
- 受付からの経過時間は問わない。この状態はどの経路からも自動では進まないため。

### 10.2 流れ

1. 管理者が注文詳細で「取消済みを確かめて注文変更を終了する」を押す（確認ダイアログ、備考は任意）。
2. 10.1 を確かめる（ロックなしの読み取り）。
3. 新しい与信の Payment Flow を GET する（TX の外）。次をすべて満たすときだけ進む。
   - `status=canceled`、`amount_capturable=0`、`amount_received` の項目があって null か 0。
   - ID・金額・通貨・`capture_method=manual`・`livemode` が一致。metadata の注文番号と変更 ID が一致。
4. 1 つの TX で、ロック後に 10.1 を確かめ直し、次を行う。
   - 取消の取引を SUCCEEDED にする。新しい決済を CANCELLED にする。取消の要求を OBSERVED にする。
   - 注文変更を ABORTED にし、在庫を戻す（入出庫 1 件）。
   - 受付を CLOSED_UNAPPLIED にする（新しい理由 ABORT_CANCEL_CONFIRMED）。
   - 証拠の行を記録する（GET の結果の要約。カード情報と client secret は含めない）。
5. 結果を表示する。

PAY.JP の決済が取消済みでないとき（`requires_capture` など）は何も書かず、その旨を表示する。その場合の扱いは対象外（10.6）。

### 10.3 DB（V121）

- `order_change_abort_confirmations`：証拠の行。追記のみ（更新・削除・TRUNCATE 禁止）。注文変更・受付・新しい決済ごとに 1 行。
- Feature130-B（V85）・143（V111）・144（V113）と同じく、証拠の行を記録した TX の中だけで、既存の守りが次を認める。
  - 受付を ABORT_CANCEL_CONFIRMED で閉じる。
  - 変更を ABORTED にする。
  - 決済を CANCELLED にする。
  - 在庫を戻す。
- 遅延制約：証拠の行と、上の結果のすべてが同じコミットにそろう。
- 変更する既存の関数は、最新の全文を基に、この場合の分岐だけを加える。

### 10.4 画面

- 管理者の注文詳細：対象の注文に操作を表示する。終了の記録（日時、操作者、備考、PAY.JP の取消日時）を表示する。
- 保留一覧：CHANGE_MANUAL_REVIEW の説明に、この操作があることを加える。
- 運用手順書：4.11 に、この操作を加える。

### 10.5 テスト

- 対象の条件を外れたものを拒否する（アプリと DB の両方）。
  - 理由が違う。切替を決めた。取消を送っていない（READY）。取引が複数。
  - 元の与信を取り消した。受付が終了済み。実行中の処理がある。runtime が止まっている。
- GET の応答ごとの扱い：`requires_capture`、金額・metadata の不一致、`amount_received` の項目なし、読めない応答 → 何も書かない。
- 終了後の状態
  - 決済が CANCELLED、取消の取引が SUCCEEDED。変更が ABORTED。在庫は 1 回だけ戻る。
  - 受付は CLOSED_UNAPPLIED（ABORT_CANCEL_CONFIRMED）。元の与信は変わらない。
  - 出荷と売上確定の止めが外れる。
- 二重実行・同時実行でも 1 回だけ。証拠のない変更は DB が拒否する。
- 14:05 の最終判定との順序：判定の前に終えたら判定は作られない。判定のあとでも終えられる。
- 129-B、143、144、156 が変わらないこと。版数を確かめる 6 つのテストを 121 に更新する。

### 10.6 対象外

- 自動で終わらせること。証拠が合わないのは本来まれで、人が確かめるべきなので。
- PAY.JP で取消済みでなかった場合。取消を送り直す操作は作らない。
- お客様へのメール（決めていただくこと 3）。

### 10.7 決めていただくこと

| # | 項目 | 案 |
|---|---|---|
| 1 | 操作 | 管理者の操作だけ（自動にしない） |
| 2 | 受付の終了 | その場で終了する。理由は新しい ABORT_CANCEL_CONFIRMED。Feature144 と同じで、14:05 を待たない |
| 3 | お客様へのメール | 送らない（Feature144 と同じ）。お客様の画面は「未適用終了」になる。14:05 より後に終えた場合は、14:05 の「変更不成立」メールがすでに送られている |
| 4 | 番号 | V121。154 の LEGACY 削除は V122 以降にずれる |
| 5 | 注文 4 | 終了後は変更前の内容のまま、通常どおり出荷へ進む |

見積もり：1 日。V121、終了の処理、画面、テスト。ブラウザでの確認は注文 4 で行う。アプリの再起動と PAY.JP テストモードの GET が要る。

## 11. 156-C の実装（12/03、別案 A'）

10 章の案（Feature144 と同じ形で、その場で受付を終了する）の代わりに、別案 A' を実装した（12/03 にご承認）。
- 10 章の案では、受付の終了を守る DB の関数 6 つに新しい理由を足す必要がある。
- 別案 A' は、既存の流れを使い回すので、DB の変更が小さく済む。

### 11.1 流れ

1. 管理者が注文詳細で「取消済みを確かめて注文変更を終了する」を押す。
2. PAY.JP に照会（GET）する。取消済みで、取り出せる額が 0、受領額の項目があって null か 0、取消日時がある場合だけ進む。
3. `f156_confirm_abort`：1 つの TX で、ロック後に対象の条件を確かめ直す。証拠の行を記録し、注文変更を MANUAL_REVIEW から ABORT_UNKNOWN に戻す。
4. 続けて、既存の照会だけの照合（`OrderReauthorizationService.reconcile`）を呼ぶ。取消の結果を記録し、決済を CANCELLED にして、在庫を戻し、変更を ABORTED にする。
   - ここで失敗しても、変更は ABORT_UNKNOWN のまま残る。決済の照合と、156 の期限後の処理が照会して最後まで進める。送り直しはしない。
5. その先は 156-A と同じ。照合処理が受付を 14:05 の終了待ちにし、14:05 に最終判定（UNWOUND_BEFORE_DECISION）を記録してメールを送り、Feature130-B が受付を終了する。
   - 14:05 より後に確かめた場合は、最終判定（NOT_ADOPTED / HOLD）がすでにある。その場合も Feature130-B が受付を終了する。

### 11.2 V121

- `order_change_abort_confirmations`：証拠の行。追記だけ。注文変更・受付・新しい決済・取消の要求ごとに 1 行。
- `f156_abort_confirmable`：対象の判定。アプリと守りで共通に使う。
  - 一括編集（owned）の REAUTHORIZE で、MANUAL_REVIEW / CANCEL_FLOW_EVIDENCE_MISMATCH。切替の決定・適用・取り下げなし。
  - 再与信は SUCCEEDED（CREATE は OBSERVED）。取消（NEW_ABORT）は STARTED で、その取引は PENDING。取引は 2 件、要求も 2 件だけ。
  - 新しい決済と元の決済は、どちらも AUTHORIZED。受付は ACCEPTED・RECOVERY_PENDING で、実行中の処理なし。在庫の確保は HELD。runtime が有効。
- 証拠の行の挿入の守り：上の判定に加えて、照会結果の要約を確かめる。
  - 取消済み、受領額が null か 0、取り出せる額が 0、取消日時あり。
  - 金額・通貨・`capture_method`・`livemode`（要求のモード）・注文番号・変更 ID が一致。
- `f156_abort_review_guard`：この MANUAL_REVIEW から出られるのは、同じ TX で証拠の行を記録した場合だけ。行き先は ABORT_UNKNOWN だけ。

### 11.3 画面と手順書

- 管理者の注文詳細：操作と、確認の記録（日時、操作者、PAY.JP の取消日時、注文変更の今の状態、備考）。
- 保留一覧：「注文変更：手動確認待ち」の説明に、この操作を加えた。
- 運用手順書 4.11 に加えた。

## 12. 確認の結果（12/03〜12/04）

- 156-C（注文 4）：12/03 23:23 に管理者が取消済みを確認した。PAY.JP の取消日時は 18:01:31、受領額は null、残りの与信額は 0。注文変更は ABORTED になり、在庫 2 個が戻った。
- 156-B のやり直し（注文 6）：3D セキュアを期限後に完了した（受付 09:20:47、期限 09:30:47、成立 09:35:22）。09:36:10 に新しい与信の取消を自動で送り、09:36:11 に ABORTED になった。管理者の確認は要らなかった。
- 注文 5：3D セキュアに失敗したとみられる。09:13 に MANUAL_REVIEW（UNSETTLED_AUTH_AFTER_GRACE）になり、10:14 に Feature143 の自動終了で取消と在庫の戻しまで済んだ。156 とは別の、もとからある経路。
- 12/04 14:05：注文 4 と注文 6 は、最終判定 UNWOUND_BEFORE_DECISION で受付が閉じた。お客様向けメール（ご承認の文面）は 14:06 に送られた。

## 13. 別の Feature の候補：14:05 の倉庫出力と最終判定の順番

- 12/04 の倉庫出力は 14:05:51〜52 に締められた。注文 4 と注文 6 は「注文変更が未解決」（ORDER_CHANGE_UNRESOLVED）として保留された。
- 受付が閉じたのは、その 1 秒以内あとの 14:05:52。
- 不成立になった変更の注文は、出力と最終判定のどちらが先かによって、1 営業日遅れることがある。
- Feature129 と Feature131 の処理の順番の問題で、156 で入れたものではない。別の Feature で調べる（12/04 にご承認）。
- 注文 4 と注文 6 が次の営業日の出力に入ることも、そのときに確かめる。
