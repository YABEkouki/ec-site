# Feature176：ステージングを検索エンジンに載せない

状態：設計承認済み（2026-12-16、D1〜D4 はすべておすすめどおり）。実装済み（6 章）。ブランチ `feature/176-staging-noindex`（main `afd7b47` から）。

## 1. なぜ

Feature173-B で、トップ・商品一覧・商品の詳細・お知らせ・法令のページが、ログインなしで見えるようになった。ステージング（`https://staging.ecsite.<domain>`）はインターネットに公開しているので、検索エンジンが見つけると、本番と同じ見た目のページ（テストの商品、販売者の情報）が検索結果に出るおそれがある。一度載ると、消すのに時間がかかる。

いまは、検索エンジン向けの指定が何もない（`robots.txt` も無く、`/robots.txt` はログイン画面に飛ばされる）。

## 2. 作るもの

### 2.1 すべての応答に `X-Robots-Tag: noindex, nofollow`（設定で切り替え）

- 設定 `app.search-engines.allow-indexing`（環境変数 `SEARCH_ENGINES_ALLOW_INDEXING`）。
- **既定は `false`（載せない）**。`false` のとき、サーブレットのフィルターで、すべての応答（画面、画像、CSS、エラー、リダイレクト）に `X-Robots-Tag: noindex, nofollow` を付ける。
- 本番を公開するときだけ `true` にする。ステージングと開発は何も設定しない（既定で載らない）。

ページの `<meta name="robots">` ではなくヘッダーにするのは、画像や PDF、エラーの応答にも効き、テンプレートを 53 枚直さずに済むから。

### 2.2 `/robots.txt`

ログインなしで返す（`SecurityConfig` の permitAll に足す）。中身はどちらの設定でも同じ：

```
User-agent: *
Disallow: /admin
Disallow: /cart
Disallow: /checkout
Disallow: /orders
Disallow: /mypage
Disallow: /favorites
```

- ステージングでも `Disallow: /`（全部禁止）にはしない。全部禁止にすると、検索エンジンはページを読まなくなり、`noindex` を見られない。ほかのサイトからのリンクだけで URL が載ることがある（Google の説明どおり）。読ませて `noindex` を見せるのが確実。
- 会員だけのページと管理画面は、どちらの環境でも読ませない（読んでもログイン画面に飛ぶだけ）。

### 2.3 運用の状態（`/admin/operations`）に 1 行

「検索エンジン：載せない（noindex）」/「載せる」を出す。本番の公開のときに、切り替え忘れ（または、ステージングで誤って `true`）に気づけるようにする。

## 3. 変えるファイル

| ファイル | 変更 |
|---|---|
| `config/SearchEngineIndexingFilter.java`（新規） | `false` のとき `X-Robots-Tag` を付ける `OncePerRequestFilter` |
| `controller/RobotsController.java`（新規） | `GET /robots.txt`（`text/plain`） |
| `SecurityConfig` | 客側の permitAll に `/robots.txt` |
| `application.properties` | `app.search-engines.allow-indexing=${SEARCH_ENGINES_ALLOW_INDEXING:false}` |
| `OperationsStatusService` ＋ テンプレート | 2.3 の 1 行 |
| `deploy/env/ecsite.env.example` | `SEARCH_ENGINES_ALLOW_INDEXING`（本番だけ `true`）の説明 |
| `docs/operations/production-enabling.md` | 本番の公開の手順に「`SEARCH_ENGINES_ALLOW_INDEXING=true` にして、`/admin/operations` で『載せる』を確かめる」 |

ステージングでは何もしなくてよい（SSM にも足さない。`fetch-env.sh` の必須にも入れない）。この版を `release.sh` で入れれば効く。

## 4. テスト

- 既定（`false`）：`/`、`/login`、`/products/{id}`、`/css/…`、存在しない URL、`/admin/login` の応答に `X-Robots-Tag: noindex, nofollow` が付く。
- `true`：付かない。
- `/robots.txt`：ログインなしで 200、`text/plain`、上の中身。
- 運用の状態：設定に応じた表示。
- 全体の回帰テスト（スクリプトで、約 1.5 時間）。

## 5. 決めてほしいこと

| | 内容 | おすすめ |
|---|---|---|
| D1 | どこで付けるか | **アプリ（フィルター）**。Caddy でも付けられるが、Caddyfile は本番と共通で、環境ごとの切り替えとテストがしにくい |
| D2 | 既定値 | **載せない（`false`）**。本番で切り替えを忘れても「載らない」だけで、すぐ気づいて直せる。逆（既定で載せる）だと、ステージングで忘れたときに載ってしまい、消すのに時間がかかる |
| D3 | ステージングの `robots.txt` | **全部禁止にせず、本番と同じ中身**（2.2 の理由） |
| D4 | 運用の状態への表示 | **出す**（2.3） |

## 6. 実装（2026-12-16）

- `config/SearchEngineIndexingFilter`：`@Component` の `OncePerRequestFilter`、順番は最優先（`HIGHEST_PRECEDENCE`）。Spring Security より前に付けるので、ログイン画面へのリダイレクトや 403、エラーの応答にも付く。エラーの再ディスパッチでも付ける。
- `controller/RobotsController`：`GET /robots.txt`（`text/plain`）。`SecurityConfig` の客側の permitAll に `/robots.txt`。
- `application.properties`：`app.search-engines.allow-indexing=${SEARCH_ENGINES_ALLOW_INDEXING:false}`（`application-server.properties` には書かない。既定の `false` がそのまま効く）。
- 運用の状態：`OperationsStatusService.Connection` に `searchIndexing` を足し、「PAY.JP・一括編集・検索エンジン」の表に「検索エンジン（SEARCH_ENGINES_ALLOW_INDEXING）」の行。
- 手順書：`production-enabling.md` 2.6 に本番で `true` にすることと確かめ方。`deploy/env/ecsite.env.example` に説明（コメント）。
- テスト：`SearchEngineIndexingWebTest`（2：トップ・ログイン・一覧・法令・CSS・管理ログイン・カート（302）・無い URL・robots.txt のすべてに付く／robots.txt の中身）、`SearchEngineIndexingAllowedWebTest`（1：`true` なら付かない）、`OperationsStatusServiceTest`（+1）、`AdminOperationsStatusControllerTest`（表示）。対象 7 クラス PASS。
- 全体の回帰テスト（2026-12-16）：403 クラス中 402 PASS（5,705 件、4 件 skip）。`OrderEditAfterWindowPostgresTest` は Testcontainers の Ryuk に接続できず（`Could not connect to Ryuk at localhost:59998`）コンテキストが立たなかった。単独で流し直して 8 件 PASS。
