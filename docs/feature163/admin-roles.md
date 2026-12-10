# Feature163 管理者の権限を 3 つに分ける（設計）

## 1. 目的

今は管理者が全員 `ROLE_ADMIN` で、どの管理者もすべての画面と操作を使える。
本番で何人かが使う前に、権限を 3 つに分ける。

| 権限 | 値 | できること |
|---|---|---|
| 運用担当者 | `OPERATOR` | 注文・出荷の確認と日々の対応、商品、お知らせ、顧客対応、履歴 |
| 業務管理者 | `ADMIN` | 運用担当者のすべて ＋ 決済のメニュー、決済が動く操作、運用・設定、売上 |
| システム管理者 | `SYSTEM_ADMIN` | すべて ＋ 管理者アカウントの追加・権限の変更・停止、緊急出荷の権限の付け外し |

## 2. 決まったこと（2026-12-10）

0. 名前は「運用担当者 / 業務管理者 / システム管理者」、値は `OPERATOR` / `ADMIN` / `SYSTEM_ADMIN`。
   業務管理者とシステム管理者の差は、管理者アカウントの管理（追加・権限の変更・停止）と緊急出荷の権限の付け外しだけ。

1. 緊急出荷の権限（`admin_accounts.emergency_shipping_allowed`）は、権限とは別の列のまま残す。
   システム管理者 が管理者アカウントの画面で付け外しできるようにする。持てるのは管理者と システム管理者 だけ。
2. 運用担当者は、決済が動く操作（売上確定と出荷、取消、未払いのクローズ、期限切れのオーソリ取消、売上確定の再照会など）をできない。
3. 移行のとき、今いる管理者は全員 システム管理者 にする。`deploy/bin/admin-account.sh create` で作る最初の管理者も システム管理者 にする。

## 3. 今の作り（調べたこと）

- `admin_accounts`（V25）に権限の列はない。`AdminUserDetailsService` が全員に `ROLE_ADMIN` を付ける。
- 管理画面の SecurityFilterChain は `/admin/**` に `hasRole("ADMIN")` だけをかけている。
- サービスの中でも `ROLE_ADMIN` を直接確かめている（売上確定 `CaptureShipmentOperations`、緊急出荷 `OrderShippingPreparationService`、倉庫出荷取込 `WarehouseShipmentImportService`、倉庫向け CSV `WarehouseExportCsvService`）。
- 緊急出荷の権限（V97）は SQL だけで付け外しする。変更はトリガー `f136_permission_audit` が `admin_emergency_shipping_permission_histories` に残す（DB の時刻と DB ユーザー）。
  この権限は、緊急出荷・出荷中止の変更・営業日カレンダーの変更で、DB から読んで確かめている。
- 管理者アカウントの追加・編集（`/admin/accounts`）は、今はどの管理者でもできる。
- 権限や有効・無効は、ログインのときに読むだけ。変えても、ログイン中のセッションには効かない。

## 4. DB（V124）

### 4.1 権限の列

```sql
ALTER TABLE admin_accounts ADD COLUMN role VARCHAR(20);
UPDATE admin_accounts SET role = 'SYSTEM_ADMIN';
ALTER TABLE admin_accounts ALTER COLUMN role SET NOT NULL,
    ALTER COLUMN role SET DEFAULT 'OPERATOR',
    ADD CONSTRAINT admin_accounts_role_check CHECK (role IN ('OPERATOR', 'ADMIN', 'SYSTEM_ADMIN')),
    ADD CONSTRAINT admin_accounts_emergency_role_check
        CHECK (NOT emergency_shipping_allowed OR role IN ('ADMIN', 'SYSTEM_ADMIN'));
```

- 何も指定せずに作ったアカウントは、いちばん弱い運用担当者になる。
- 運用担当者は緊急出荷の権限を持てない。DB の CHECK で止める。

### 4.2 誰が変えたかを残す

- 新しいテーブル `admin_role_histories`（admin_account_id, role, changed_at, changed_by_db_user, changed_by_admin_account_id）。
  V97 の権限履歴と同じく、トリガーだけが書け、追記のみとする。アカウントを作ったときと、権限を変えたときに 1 行残す。
- `admin_emergency_shipping_permission_histories` に `changed_by_admin_account_id`（NULL 可）を足す。
- 画面から変えるときは、同じトランザクションの中で `set_config('ecsite.actor_admin_account_id', <id>, true)` を呼ぶ。トリガーはこれを読む。
  SQL で直接変えたときは NULL のまま（今と同じく DB ユーザーが残る）。

### 4.3 システム管理者 が 0 人にならないようにする

- 有効な システム管理者 が 1 人もいなくなる変更（最後の システム管理者 の権限を下げる、停止する）を、DB のトリガーで止める。
- 画面でも、先に分かりやすいメッセージで止める。

## 5. アプリ

### 5.1 ログインのときの権限

権限ごとに、下の権限もまとめて付ける。サービスの中の `ROLE_ADMIN` の確かめは、そのまま「業務管理者以上」の意味になる。

| 権限 | 付ける authority |
|---|---|
| 運用担当者 | `ROLE_OPERATOR` |
| 業務管理者 | `ROLE_OPERATOR`, `ROLE_ADMIN` |
| システム管理者 | `ROLE_OPERATOR`, `ROLE_ADMIN`, `ROLE_SYSTEM_ADMIN` |

### 5.2 権限の変更をすぐ効かせる

- 管理画面へのリクエストのたびに、ログイン中の管理者の `enabled` と `role` を DB から読み直す（主キーで 1 行）。
- 停止されていたら、ログアウトさせてログイン画面に戻す。権限が変わっていたら、その場で新しい権限に入れ替える。
- 権限を下げられた人や停止された人が、ログインし直すまで古い権限で操作できる状態をなくすため。

### 5.3 画面ごとの振り分け

URL で止める（SecurityConfig）。ボタンやメニューは、使えない人には出さない。

| 画面・操作 | 運用担当者 | 業務管理者 | システム管理者 |
|---|---|---|---|
| 管理TOP、自分のアカウント（`/admin/account`） | ○ | ○ | ○ |
| 注文の一覧・詳細・要対応・保留・未払い・緊急出荷の一覧 | ○ | ○ | ○ |
| 注文のメモ、対応状況の変更 | ○ | ○ | ○ |
| 注文の CSV（`/admin/orders/csv`） | ○ | ○ | ○ |
| 倉庫向け出力の一覧・CSV、ファイル出力の再試行 | ○ | ○ | ○ |
| 倉庫出荷取込（取込むと売上確定が動く） | × | ○ | ○ |
| 売上確定と出荷、取消、未払いのクローズ、期限切れのオーソリ取消、変更のクローズ 2 種、中止確認、売上確定の再照会 | × | ○ | ○ |
| 緊急出荷、出荷中止、営業日カレンダーの変更 | × | 緊急出荷の権限があれば ○ | 同左 |
| 決済のメニュー（決済の不一致、監査の実行履歴、監査メール通知） | × | ○ | ○ |
| 商品・カテゴリ、お知らせ | ○ | ○ | ○ |
| 顧客の一覧・詳細、パスワード再設定メール、お客様へのメール通知と再送 | ○ | ○ | ○ |
| 顧客の有効・無効の切り替え | × | ○ | ○ |
| 履歴 4 種 | ○ | ○ | ○ |
| 運用（`/admin/operations`）、営業日カレンダーの表示、売上 | × | ○ | ○ |
| 管理者アカウントの一覧・追加・編集（権限、緊急出荷の権限、停止） | × | × | ○ |

- 運用担当者が × の URL を開いたときは、403 の画面（「この操作の権限がありません」）を出す。
- お客様側のヘッダーの「管理画面へ」リンクは `hasRole('OPERATOR')` にする。

### 5.4 管理者アカウントの画面

- 一覧に権限と緊急出荷の権限を出す。
- 追加と編集で、権限（3 つから選ぶ）と緊急出荷の権限（チェック）を変えられる。
  運用担当者を選んだときは、緊急出荷の権限は付けられない。
- 自分自身の権限の変更と停止はできない（今も自分の停止はできない作りなので、それに合わせる）。
- 権限と緊急出荷の権限は、エンティティ（JPA）で書く。エンティティは `@DynamicUpdate` にして、変えた列だけを UPDATE する（SQL で同時に変えた列を上書きしないため）。
- 自分自身については、緊急出荷の権限も変えられない（自分で自分に権限を付けないため）。

### 5.5 運用の道具とドキュメント

- `deploy/bin/admin-account.sh create` は `role = 'SYSTEM_ADMIN'` で作る。
- `docs/operations/production-enabling.md` と AWS の手順書の、緊急出荷の権限を SQL で付ける説明を、画面での操作に直す（SQL での付け外しも引き続き使える）。

## 6. テスト

- V124：移行後の全員が システム管理者、CHECK 2 つ、履歴トリガー（作成・変更・操作した管理者・SQL のとき NULL）、追記のみ、最後の システム管理者 の保護。
- ログイン：権限ごとの authority。
- 振り分け：上の表の代表的な URL を、3 つの権限で開いて 200 / 403 を確かめる（GET と POST）。
- 権限の変更をすぐ効かせる：権限を下げたあとの次のリクエストで 403、停止したあとはログイン画面へ。
- 画面：権限ごとにメニューとボタンが出ない。アカウント画面で権限と緊急出荷の権限を変えられ、履歴に操作した管理者が残る。
- 既存の管理画面のテストは、テスト用の管理者を システム管理者 として作る（今のテストが期待している「何でもできる管理者」と同じ）。
- 全体の回帰を流す。

## 7. 進め方

1 つのブランチ（`feature/163-admin-roles`）で進める。
実装 → 全体の回帰 → 開発 DB に V124 を当てて再起動（確認をとる） → ブラウザ確認 → マージの確認。

ブラウザでは次を確かめる。
- 今の 2 人は システム管理者 になっている。
- 1 人を運用担当者にして、別のウィンドウでログインすると、メニューと注文詳細のボタンが減り、× の URL は 403 になる。
- 権限を戻すと、ログインし直さなくても次の画面から使える。

## 8. 実装メモ（2026-12-10）

- V124：`role` 列と CHECK 2 つ、`admin_role_histories`（移行時の全員分の行を含む）、権限履歴の `changed_by_admin_account_id`、
  最後のシステム管理者の保護（`f163_keep_system_admin`。同時に下げる操作は advisory lock で順に処理する）。
- `AdminRole`：ラベルと、下の権限を含めた authority の一覧。
- `AdminSessionRefreshFilter`：管理画面の SecurityFilterChain で、認可の前に `AdminUserDetailsService.reload` を呼ぶ。
  無効・削除なら `/admin/login?disabled` へ、権限が変わっていればセッションの認証を入れ替える。
- SecurityConfig：`/admin/accounts/**` はシステム管理者、5.3 の表の画面と POST は業務管理者以上、残りは運用担当者以上。
- 画面：ヘッダー（決済・運用・設定のグループ、倉庫出荷取込、管理者アカウントのリンク、ログイン中の権限の表示）、
  注文詳細の決済が動くボタン 12 個、管理TOP と注文詳細の決済・取込のリンク、顧客詳細の有効・無効、管理者アカウントの一覧・登録・編集、
  お客様側ヘッダーの「管理画面へ」。
- `deploy/bin/admin-account.sh create` は `role='SYSTEM_ADMIN'` で作る。
- テストの `EmergencyShippingFixtures` は、緊急出荷の権限を持つ管理者を業務管理者として作る（V124 の CHECK のため）。
