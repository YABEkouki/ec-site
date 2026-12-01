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
