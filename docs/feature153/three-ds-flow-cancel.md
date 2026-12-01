# Feature153 3D セキュアの失敗で取りやめた変更の Flow を閉じる（候補 D）

2026-12-01。候補 D「決済 33 の、ずっと残っている照合のずれを閉じる」の調査と計画。基準は main 0d56ba1（最新マイグレーション V118）。

## 1. 調べたこと

### 1.1 決済 33 の正体

| 項目 | 内容 |
|---|---|
| 注文 | 21（取消済み、2026-11-29 に与信の期限切れで取消） |
| 変更 | 一括編集（Feature125、`execution_version=1`、`REAUTHORIZE`）。1,710 円 → 2,190 円。11/11 11:43 に受付、状態 ABORTED |
| 新しい与信（決済 33） | ローカルは FAILED。取引 45 の失敗理由は `THREE_DS_FAILED`、「Verified three_d_secure_failed; local business closure; provider flow not canceled」 |
| PAY.JP | Flow は `requires_payment_method` のまま（取り消されていない） |
| 照合のずれ | 1 件（11/12 から OPEN、検出 1,700 回以上）。対応の状態は CONFIRMED（Feature149 で設定） |

Feature149 では「古い注文変更の名残」と書いたが、正しくは、**一括編集で 3D セキュアに失敗したあと、お客様が「変更を取りやめる」を押した変更**だった。

### 1.2 なぜずれが消えないか

- お客様の「変更を取りやめる」（`POST /orders/{id}/edit/{admission}/payment/discard-failed`、`OrderEditFailureClosureService`、V80）は、PAY.JP を GET して 3D セキュアの失敗を確かめ、ローカルだけで変更を終わらせる。**PAY.JP の Flow は取り消さない**（コードの注記：「local business closure never claims provider cancellation」）。
- 監査（`PaymentDiscrepancyEvaluator`）は、ローカルの FAILED・CANCELLED に対して PAY.JP が `canceled` のときだけ一致とする。Flow が `requires_payment_method` のままなので、5 分ごとに不一致として数え続ける。解消する手段がない。
- 対応の状態を「対応済み」（COMPLETED）にすれば、「長期未対応」の警告からは外れる。ただし、不一致そのものは OPEN のまま残る。

### 1.3 同じことは今後も起きる

- この経路は今も動いている。お客様が一括編集で 3D セキュアに失敗して取りやめるたびに、消えない不一致が 1 件ずつ増える。
- 失敗した決済は、ほかに 6 件ある。どれも PAY.JP で取り消されていて、ずれはない。
  - 決済 27・51：終わらなかった変更の終了（Feature143）が取消を送った。
  - 決済 38・47・49・56：未払い注文の終了（Feature142）が取消を送った。
- ローカルを FAILED にするほかの経路も調べた。PAY.JP が `canceled` のとき、Flow を作る前（PAY.JP の ID がない）、取消を送ったあとのどれかで、ずれは残らない。**ずれが残るのは、V80 の 3D セキュアの失敗の取りやめだけ**。
- 開発 DB で、この経路で終わった変更は 1 件（決済 33）だけ。

### 1.4 Flow を残しておく危うさ

- `requires_payment_method` の Flow は、PAY.JP の決まりの上では、もう一度支払方法を付けて確定できる状態にある（お客様のブラウザに残った情報で試せる可能性がある。実際に試してはいない）。成功すると、採用しない変更の金額で与信が成立する（`requires_capture`）。
- そうなっても、監査はずれ（FAILED と requires_capture）として見つける。ただし、自動で取り消す仕組みはない。与信の期限（7 日）まで、お客様のカードの枠を押さえ続ける。
- 取り消しておけば、この心配はなくなる。PAY.JP は `requires_payment_method` の Flow の取消を受け付ける（Feature142 の事前確認で確かめた。`canceled`、理由は abandoned になる）。

## 2. 案

### 案 A（おすすめ）：取りやめた変更の Flow を、あとから PAY.JP で取り消す

- 自動の処理を 1 つ足す（5 分ごと）。対象は、3D セキュアの失敗で取りやめた変更（V80 の記録がある）の新しい与信で、PAY.JP の Flow の取消をまだ確かめていないもの。
  1. PAY.JP を GET する。
     - `requires_payment_method`・`requires_confirmation`・`requires_action`：取消を送る（POST）。冪等キーは、送る前に記録する。
     - `requires_capture`（取りやめたあとに認証された）：これも取り消す。変更は採用しないので、押さえた枠を返す。
     - `canceled`：取消済みとして記録するだけ。
     - `processing`：次の回に回す。
  2. 取消を送ったあとは GET で `canceled` を確かめ、記録を完了にする。結果が分からないときは、同じキーで次の回に確かめ直す。
- 記録は新しい表に置く（V119）。決済と取引の行は変えない（決済は FAILED のまま）。Feature142 と同じ考え方で、Feature125 の決済の守りに触れない。
- DB の守り：取消の記録を作れるのは、V80 の業務終了の記録がある決済で、Flow の ID がその決済と同じときだけ。完了は、送信の記録があるときだけ。
- PAY.JP で `canceled` になれば、次の監査で FAILED と canceled が一致し、ずれは自動で解消する。決済 33 も同じ処理で閉じる。
- 有効にする設定を足す（`THREE_DS_FLOW_CANCEL_ENABLED`、既定は無効）。ほかの、PAY.JP に POST する処理と同じ決まり。手順書の 4 章に足す。
- 画面：管理者の注文詳細の、変更の記録の近くに「PAY.JP の Flow の取消：未／送信中／取消済み」を出す。お客様の画面とメールは変えない。

### 案 B：監査で、この組み合わせを一致として扱う

- V80 の記録がある決済に限り、FAILED と `requires_payment_method` を一致とみなす。PAY.JP への POST はない。
- 小さく済むが、Flow は残るので 1.4 の心配は消えない。おすすめしない。

### 案 C：開発のデータだけ片付ける

- 決済 33 の Flow を 1 回だけ取り消すか、対応の状態を「対応済み」にする。
- 1.3 のとおり、本番で同じことが起きるので、根本の解決にならない。

## 3. 分け方（案 A）

- **153-A**：V119（記録の表と守り）、自動の処理、設定、テスト。
- **153-B**：管理者の注文詳細の表示、手順書（4 章に 4.10 を足す）、dev で有効にして決済 33 を閉じる（PAY.JP テストモードへの GET・POST）、ブラウザでの確認。

## 4. テスト（案 A）

- 自動の処理：PAY.JP の状態ごとに、取消を送るか、送らないかを確かめる（`requires_payment_method`・`requires_confirmation`・`requires_action`・`requires_capture`・`canceled`・`processing`）。送信の結果が分からないとき、同じキーで確かめ直すこと。無効のときは何もしないこと。
- DB：V80 の記録がない決済、Flow の ID が違う決済には記録を作れないこと。完了の条件。記録の削除と書き換えを断ること。
- 監査：取り消したあと、ずれが解消すること。
- 3D セキュアの失敗の取りやめ自体（V80・Feature125 のテスト）が、今までどおり通ること。
- 守りを外す確認：DB の守りと、アプリの状態の判定。
- 回帰テスト：`OrderEditFailureClosure`、`PaymentDiscrepancy`、`PaymentGateway` を使うクラスを grep し、`scripts/plan-isolated-tests.sh --batch 50` で流す。

## 5. 決めてほしいこと

1. 案 A・B・C のどれにするか。おすすめは **案 A**。
2. （案 A のとき）取りやめたあとに認証された Flow（`requires_capture`）も取り消すか。おすすめは **取り消す**。変更は採用されないので、押さえた枠を返すため。
3. （案 A のとき）有効にする設定を足し、既定を無効にするか。おすすめは **足す**。PAY.JP に POST する、ほかの処理と同じ決まり。
4. （案 A のとき）153-B で dev を有効にし、決済 33 の Flow を取り消してよいか。PAY.JP テストモードへの GET が 2 回と、POST が 1 回。決済 33 のずれは、次の監査で解消する見込み。
5. 分け方は 3 章のとおりでよいか。

## 6. 見積もり

- 153-A：実装とテストで 4〜6 時間。
- 153-B：画面と手順書で 2 時間。dev での確認は 30 分。

## 7. 153-A の結果（2026-12-01）

5 章の 1〜5 は、すべて提案どおりに決めていただいた（案 A、取りやめたあとに認証された Flow も取り消す、設定を足して既定は無効、153-B で dev の決済 33 を閉じる、3 章の分け方）。`feature/153-a-flow-cancel` で実装した。

### 7.1 作ったもの

- V119（`three_ds_flow_cancellations`、`three_ds_flow_cancellation_sends`）
  - 対象かどうかの決まりは、関数 `f153_flow_cancellable` 1 つで、アプリと DB が同じものを使う。
    - V80 の業務終了の記録がある。
    - 新しい与信が PAY.JP のカードの決済で、FAILED であり、注文の有効な決済ではない。
    - その与信の取引が `THREE_DS_FAILED` で失敗し、PAY.JP の ID が Flow と同じ。
    - 変更が ABORTED。
  - 記録の作成：上の決まりに合い、注文も業務終了の記録と同じときだけ作れる。状態は OPEN から始まる。
  - 状態の移り変わり：OPEN → CANCELED・REJECTED、REJECTED → CANCELED だけ。
    - 送信中（PENDING）の取消があると、記録を終わらせられない。
    - CANCELED にするときは、結果が分からない取消（UNCONFIRMED）を先に決着させる。
    - REJECTED にできるのは、最後の取消を PAY.JP が断ったときだけ。
  - 取消の送信：OPEN の記録にだけ、同時に 1 件まで作れる。PENDING・UNCONFIRMED から決着の状態へ、だけ動ける。
  - 削除、TRUNCATE、記録の中身の書き換えは断る。決済と取引の行は、この機能では変えない。
- アプリ（`service/threedsflow`）
  - `ThreeDsFlowCancellationStore`：対象の取り出し（古い順、REJECTED は対象外）、記録の作成、送信と結果の記録。書き込みは 1 つずつコミットしてから PAY.JP に送る。
  - `ThreeDsFlowCancellationService`：Flow を GET してから動く。
    - `requires_payment_method`・`requires_confirmation`・`requires_action`・`requires_capture`：取消を送る（POST）。そのあと GET し、`canceled` なら記録を CANCELED にする。
    - `canceled`：送らずに CANCELED にする。
    - `processing`・`succeeded`：何もしない（`succeeded` は手動の売上確定なので起きない。起きたら WARN を出す）。
    - 読めない、または別の Flow の ID が返ったとき：何もしない。
    - 結果が分からない取消は、同じ冪等キーで送り直す（23 時間まで）。エラーの答えのあとは、10 分たってから新しいキーで送る。自動の送信は 1 件につき 5 回まで。
    - PAY.JP が断った（`invalid_status`・`payment_flow_not_cancelable`）ときは REJECTED にして、自動の送信をやめる。
  - `ThreeDsFlowCancellationScheduler`：`app.three-ds-flow-cancel.enabled=true` のときだけ動く（5 分ごと、1 回 20 件）。
  - 設定：`THREE_DS_FLOW_CANCEL_ENABLED`（既定は false）、`THREE_DS_FLOW_CANCEL_FIXED_DELAY`（5m）。
  - `PaymentGateway.cancelWithdrawnChangeFlow`：PAY.JP の Flow の取消。理由は `requested_by_customer`。DB のトランザクションの中からは呼べない。
- マイグレーションの版数を確かめるテスト 6 クラスを、119 に直した。

### 7.2 テスト

- `ThreeDsFlowCancellationPostgresTest`（共有 DB、15 件）。V80 の取りやめは、既存の基盤（`OrderEditFailureClosureFoundationPostgresTest`）で作る。PAY.JP は模擬にした。
  - 取りやめた変更だけが対象になる（業務終了の前は対象外）。
  - 開いた Flow を 1 回だけ取り消し、監査のずれが解消する（不一致 → 一致、同じずれの記録が RESOLVED になる）。決済と取引の行は変わらない。
  - `requires_confirmation`・`requires_action`・`requires_capture` も取り消す。すでに `canceled` なら送らない。`processing`・`succeeded` は何もしない。
  - 読めない、または別の Flow の ID が返ったときは送らない。
  - 結果が分からない取消は、同じキーで送り直す。ほかで取り消されていれば、送り直さずに決着する。
  - PAY.JP が断ったら、自動の送信をやめ、対象から外れる。
  - エラーの答えのあとは新しいキーで送り、5 回で止まる。
  - DB の守り：別の決済、別の Flow の ID、別の注文を断る。二重の記録、書き換え、決まりにない状態の移り変わり、削除、TRUNCATE、送信中の終了を断る。
  - 設定が無効のときは、スケジューラーがない。
- 守りを外す確認：15 通り（DB 9、アプリ 6）すべてを検出した。
  - 1 回目は、記録の状態の移り変わりの守りを外したものを検出できなかった。取消済みを OPEN に戻す更新は、表の CHECK 制約が先に止めていたため。CHECK 制約では止まらない「取消済み → 拒否」を確かめるテストを足し、検出できるようにした。
- 回帰テスト：3D セキュアの失敗の取りやめ、照合のずれの監査、PAY.JP の窓口、マイグレーションの版数、運用の状態、決済監査の通知に関係するクラスを grep し、`--batch 50` で計画を作った（146 クラス：共有 18、コンテナ 128）。
  - 結果：146 クラスすべて PASS（3,275 テスト）。スキップ 2 件は、もともと手動のときだけ動かすテスト（`PaymentAuditNotificationManualResendProcessRecoveryTest`）。
  - かかった時間：約 4 時間 50 分（15:51〜20:39、runner の合計 6,492 秒）。

### 7.3 まだしていないこと（153-B）

- 管理者の注文詳細への表示、「運用の状態」への追加、手順書（4.10）。
- dev で有効にして、決済 33 の Flow を取り消す（PAY.JP テストモードへの GET と POST）。

## 8. 153-B の結果（2026-12-01）

`feature/153-b-display` で実装した。

### 8.1 作ったもの

- 管理者の注文詳細：欄「3Dセキュアの失敗で取りやめた変更のPAY.JPの決済の取消」を足した。
  - 取りやめた変更（V80 の記録）ごとに、取りやめた日時、決済 ID、PAY.JP の決済、取消の状態（未処理／取消を確認中／取消済み／受け付けず）、完了日時、PAY.JP への送信の記録を出す。
  - 取りやめた変更がない注文には出さない。
- 「運用の状態」：9 番に「3D セキュアの失敗で取りやめた変更の決済の取消」を足した。
  - 件数は、取消を待つ決済と、PAY.JP が受け付けなかった決済の 2 つ。
  - 警告：無効なのに取消を待つ決済があるとき。PAY.JP が受け付けなかった決済があるとき（有効・無効に関係なく出す）。
- 手順書（`docs/operations/production-enabling.md`）：基準を Feature153（V119）にした。3 章の順番の 9 番、4.10、7 章の起動の例に足した。

### 8.2 テスト

- `ThreeDsFlowCancellationPostgresTest` に 2 件を足した（17 件）。注文詳細に「未処理」→「取消済み」が出ること、取りやめた変更がない注文には欄が出ないこと。
- `OperationsStatusServiceTest` に 1 件を足した（警告の出方）。処理の数を確かめる 2 か所を 9 に直した。
- 注文詳細・運用の状態・未払い注文の終了・出力に関係する 12 クラス：すべて PASS。

### 8.3 dev での確認（2026-12-01 21:09〜21:15）

- 段 4 のすべての設定に `THREE_DS_FLOW_CANCEL_ENABLED=true` を足して再起動した（利用者の確認のうえ）。起動のときに V119 が当たった（21:09:42）。
- 21:10:10、自動の処理が決済 33（注文 21）を取り消した。
  - PAY.JP テストモードへの送信：GET（`requires_payment_method`）、取消の POST（受け付けられた）、GET（`canceled`）の 3 回。
  - 記録：取消 1 件が取消済み（CANCELED）、送信 1 件が ACCEPTED。決済 33 は FAILED のまま。
- 21:15 の監査で、11/12 から残っていた決済 33 の照合のずれ（ID 1）が解消した（RESOLVED）。
- 残っている照合のずれは 4 件。どれも、今朝与信の期限が切れた注文 29〜32 のもので、候補 C の対象。
