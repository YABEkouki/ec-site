# Feature177：メンテナンス画面（Caddy で切り替える）

2026-12-16 に利用者が方針を決めた（メンテナンスはアプリではなく、前に立つ Caddy で行う）。この文書は、その作り方の案。決めることは 4 章。

## 1. 目的

- jar の入れ替え、DB の復元（158-D）、定期処理の確かめなどの間、お客様には「メンテナンス中」の画面を出す。お客様はログインも注文もできない。
- 決めた IP（運用する人の回線）からは、ふだんどおりお客様の画面も管理画面も使える。メンテナンス中に、入れ替えた版を確かめるため。
- **アプリが止まっていても**画面を出せること。そのため、アプリではなく Caddy で行う。

## 2. 今の構成

- EC2 1 台。Caddy（`/etc/caddy/Caddyfile`、`deploy/caddy/Caddyfile`）が 443 で受けて、`127.0.0.1:8080` のアプリへ渡す。
- Caddy の環境変数は `/etc/caddy/caddy.env`（今は `ECSITE_DOMAIN` だけ）。
- アプリが止まっている間（jar の入れ替えで 1 分ほど）は、Caddy が **502** を返す。お客様には空の白い画面に見える。
- ALB はない。将来、複数台にして ALB を置いたら、切り替えは ALB のリスナーのルールへ移す（6 章）。

## 3. 作り方の案

### 3.1 切り替え

- `/etc/caddy/maintenance/enabled` というファイルが**あれば**メンテナンス中。Caddy はリクエストのたびにファイルの有無を見る（`file` マッチャー）ので、**Caddy の再読み込みは要らない**。
- 切り替えは新しいスクリプト `deploy/bin/maintenance.sh on|off|status`（root で実行）。`on` はファイルを作り、`status` は状態と、外から見た応答（503 か）を出す。
- `release.sh` が EC2 に置くスクリプトに `maintenance.sh` を足す（Feature175 の仕組み。手で置かなくてよい）。

### 3.2 通す IP

- `/etc/caddy/caddy.env` の `ECSITE_MAINTENANCE_ALLOW` に、空白区切りで IP（CIDR）を書く。例：`ECSITE_MAINTENANCE_ALLOW=203.0.113.10/32`。
- 判定は、接続してきた相手の IP（Caddy の `remote_ip`）。`X-Forwarded-For` などのヘッダーは見ない（偽れるため）。
- 書いていなければ、誰も通さない（`127.0.0.1/32` だけ）。
- 変えたら `sudo systemctl reload caddy`（つながっている人は切れない）。
- 自宅の回線の IP は変わることがある。メンテナンスの前にIP を調べるサイトなどで今の IP を見て、違っていれば書き換える。

### 3.3 メンテナンス中でも通すもの

| パス | 理由 |
|---|---|
| `/health` | 監視（Route 53 のヘルスチェック）。アプリが動いていれば 200、止まっていれば今までどおりアラームになる（止まっていることは知らせたい） |
| `/webhooks/payjp` | PAY.JP からの通知。アプリが受けられれば受ける。止まっていれば PAY.JP が後で送り直す |

それ以外は、通す IP でなければ、すべて**メンテナンスの画面**になる。

### 3.4 メンテナンスの画面

- 状態コード **503**、`Retry-After: 3600`、`Cache-Control: no-store`、`X-Robots-Tag: noindex`。検索エンジンは 503 を「一時的に止まっている」と受け取り、載っているページを消さない。
- 1 枚の HTML（`deploy/caddy/maintenance.html` → `/etc/caddy/maintenance/maintenance.html`）。CSS は中に書き、画像やアプリの CSS は使わない（アプリが止まっていても出せるように）。
- 文言：「ただいまメンテナンス中です」「ご不便をおかけします。しばらくしてから、もう一度お試しください。」。終わる時刻は書かない（書き換えの手間と、ずれたときの問い合わせを避ける）。ショップ名は入れない（Caddy は `LEGAL_SHOP_NAME` を知らない。入れるなら 4 章 D4）。
- GET 以外（フォームの送信など）にも同じ 503 を返す。

### 3.5 アプリが止まっているとき（メンテナンスにしていなくても）

- 今は 502 の白い画面。これを、**同じメンテナンスの画面（503）**にする（Caddy の `handle_errors` で 502・503・504 のとき）。
- 入れ替えの 1 分ほどの間に来たお客様にも、白い画面ではなく「メンテナンス中」が出る。

### 3.6 入れ替えでの使い方（手順書）

```
sudo /opt/ecsite/bin/maintenance.sh on      # EC2（または release.sh の前に Run Command）
deploy/bin/release.sh staging install <コミット>   # 手元
# 通す IP のブラウザで、入れ替えた版を確かめる
sudo /opt/ecsite/bin/maintenance.sh off
```

- `release.sh` と組み合わせて自動で on/off にするかは 4 章 D3。

### 3.7 確かめ方（テスト）

- 新しい `deploy/test/maintenance-test.sh`：公式の Caddy（ステージングと同じ 2.11.9、チェックサムを確かめて手元の一時フォルダーに置く）で、**本物の Caddyfile** を `http://127.0.0.1:<空きポート>` で動かす。後ろのアプリは小さな仮のサーバー。
  - ファイルがない：ふだんどおりアプリへ渡る。
  - ファイルがある：通さない IP は 503・Retry-After・画面の文言。`/health`・`/webhooks/payjp` は渡る。通す IP（テストでは 127.0.0.1 を通すか、通さないかを環境変数で変える）は渡る。
  - アプリが止まっている：503 の画面。
  - POST も 503。
- `maintenance.sh` は、仮のフォルダーで on/off/status を確かめる。
- EC2 では、手順書のとおりに入れて、スマートフォン（モバイル回線＝通さない IP）と自宅の PC（通す IP）で見比べる。

## 4. 決めること

| | 内容 | おすすめ |
|---|---|---|
| D1 | 切り替え：ファイルの有無（再読み込みなし）＋ `maintenance.sh on/off/status`。`release.sh` が EC2 に置く | ○ |
| D2 | 通す IP：`caddy.env` の `ECSITE_MAINTENANCE_ALLOW`（接続元の IP だけで判定）。メンテナンス中でも `/health` と `/webhooks/payjp` は通す | ○ |
| D3 | `release.sh` との組み合わせ：**今はしない**。手順書に on → 入れ替え → 確かめ → off を書く。自動で on/off にすると、確かめる前に off になってしまうため。必要になったら `--maintenance` を足す | ○ |
| D4 | 画面の文言：3.4 のとおり（終わる時刻・ショップ名は入れない） | ○ |
| D5 | アプリが止まっているとき（502）も、同じ画面を 503 で出す（3.5） | ○ |

## 5. EC2 への入れ方（手順書に書く。利用者が行う）

1. `Caddyfile` と `maintenance.html` を S3 経由で EC2 に置く（`/etc/caddy/Caddyfile`、`/etc/caddy/maintenance/maintenance.html`）。
2. `caddy.env` に `ECSITE_MAINTENANCE_ALLOW=<自宅の IP>/32` を足す。
3. `caddy validate` で「Valid configuration」を見てから `sudo systemctl reload caddy`。
4. `maintenance.sh` は、次の `release.sh` で置かれる（それより前に試すなら手で置く）。
5. on にして、スマートフォンのモバイル回線と自宅の PC で見比べ、off に戻す。

アプリ（jar）は変わらない。Caddy の再読み込みだけで、ecsite の再起動は要らない。

## 6. 将来（ALB を置いたら）

- 複数台にして ALB を置いたら、切り替えを ALB のリスナーのルールへ移す（送信元 IP の条件＋固定レスポンス 503）。固定レスポンスの本文は 1KB までなので、この HTML を短くしたものを使う。CloudFront を置くなら、CloudFront＋WAF でも同じことができる。
- そのときは、各台の Caddy のメンテナンスは使わない（台ごとにばらばらにならないように）。
