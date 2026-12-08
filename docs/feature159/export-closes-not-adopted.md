# Feature159：14:05 の倉庫出力が、不成立の一括編集の受付を先に閉じる

## 1. きっかけ（12/04 の記録）

| 時刻（12/04） | 出来事 |
|---|---|
| 14:05:50.3 / 50.5 | 倉庫出力の処理が、出力の前に最終判定を記録した。注文 4・6 は NOT_ADOPTED（UNWOUND_BEFORE_DECISION） |
| 14:05:52.150 | 倉庫出力のバッチ 3416 を締めた。注文 4・6 は一括編集の受付が閉じていないため ORDER_CHANGE_UNRESOLVED で保留 |
| 14:05:52.55 / 52.81 | 不成立の受付を閉じる定期処理（Feature130-B、1 分ごと）が受付を閉じた |

注文 4・6 は次の営業日（12/05）の出力に入った。出荷が 1 営業日遅れた。Feature156 の資料 13 章で候補として記録していたもの。

## 2. 原因

- 倉庫出力（`WarehouseExportRunner`）は、出力の前に最終判定（`OrderChangeFinalDecisionService.finalizeDue`）を自分で記録している。
- ただ、14:05 より前に取り消された一括編集（UNWOUND_BEFORE_DECISION）の受付は、判定のあとに Feature130-B の閉じる処理（`f125_not_adopted_close_unapplied`）が走るまで開いたまま。この処理は定期処理（`OrderEditNotAdoptedReconciliationScheduler`）にしかなかった。
- そのため、判定から受付が閉じるまで最大 1 分ほど空き、その間に出力が締められると、注文はその日の出力から漏れた。

## 3. 直したこと

- `OrderEditNotAdoptedReconciliationService.closeUnwoundDue(limit)` を足した。Feature130-B の閉じる処理だけを行う。DB だけで完結し、PAY.JP には送らない（実行の部品も呼び出さない）。
- `WarehouseExportRunner` は、最終判定の直後・注文の判定の前に `closeUnwoundDue(1000)` を 1 回呼ぶ。
  - 失敗したとき（一括編集の承認が止まっているときなど）は WARN を出すだけで、出力は続ける。直す前と同じ結果になる。
  - 定期処理と同じ受付を同時に閉じようとしたときは、DB の版の確認で片方だけが成功し、もう片方は「先送り」の WARN になる。
  - PAY.JP に送ることがある前半の処理（`reconcileDue` の新しい与信の取り消しの再開など）は呼ばない。定期処理に任せる。
- マイグレーションはない。

範囲に入れないもの：一括編集ではないお客様の変更（Feature143 の後始末）。後始末に PAY.JP での取り消しが要るため、14:05 までに終わる保証がもともとない。

## 4. 確かめ

- `WarehouseExportRunnerOrderTest`（新規）：判定 → 閉じる → 注文の判定 → 締める、の順番。閉じる処理が失敗しても出力は続く。締め済みのバッチでは何もしない。PAY.JP に送ることがある処理は呼ばない。
- `OrderEditAfterWindowPostgresTest` に 1 件追加：14:05 より前に取り消された一括編集の受付を、実行の部品なし（PAY.JP に届きようがない形）で、判定の直後に閉じられる。閉じたあとは出荷の確認（`OrderEditAdmissionGuard`）で保留されない。判定の前は何も閉じない。
- 関係する 21 クラス、335 件がすべて PASS。
