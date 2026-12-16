# Feature175：release.sh で、サーバーのスクリプトと環境変数も入れ替える

状態：設計承認済み（2026-12-16、D1〜D5 はすべておすすめどおり）。実装済み（6 章）。ブランチ `feature/175-release-preflight`（main `451b251` から）。

## 1. いまの問題

Feature174 の `deploy/bin/release.sh staging install <コミット>` は、jar の入れ替えだけを行う。次の 3 つは手作業のまま残っている。

1. **EC2 のスクリプトが古いまま**：`/opt/ecsite/bin/fetch-env.sh`、`install-release.sh`、`admin-account.sh` は、最初の構築のときに手で置いたもの。リポジトリで直しても EC2 には届かない（Feature173 では fetch-env.sh の必須の名前が 22 → 30 に増えた）。
2. **環境変数ファイルが作り直されない**：`install-release.sh` は再起動するだけで、`fetch-env.sh` を流さない。SSM に値を足しても、`/etc/ecsite/ecsite.env` に入らない。
3. **SSM の登録漏れに、起動してから気づく**：Feature173 の jar は `LEGAL_*` が無いと起動しない。今は、入れ替えて起動に失敗して初めてわかる。

明日（12/17 以降）の 173 のステージングへの反映は、まさにこの 3 つ全部に当たる。

## 2. 変えたあとの `install` の流れ

太字が増えるところ。`yes` の前は読むだけで、何も変えない。

1. コミットが origin/main にあること、AWS にログインしていることを確かめる（今と同じ）。
2. jar を用意する（今と同じ）。
3. EC2 で、次を 1 回の Run Command で読む。
   - `install-release.sh status`（今と同じ）
   - **SSM のパス（`ECSITE_ENV_PREFIX`）にあるパラメーターの名前の一覧**（値は読まない。復号もしない）
   - **`/opt/ecsite/bin/` の 3 つのスクリプトの SHA-256**
4. **SSM の事前チェック**：入れるコミットの `fetch-env.sh` が必須とする名前（`fetch-env.sh --print-required` で出す）が、全部そろっているかを見る。足りなければ、足りない名前だけを出して止まる（「Nothing was changed.」）。
5. 確認の表示に、次の 2 行を足す。
   ```
   Settings:   30 required names in /ecsite/stg/env/ (all present)
   Scripts:    fetch-env.sh (update), install-release.sh (same), admin-account.sh (same)
   ```
6. `yes` のあと：スナップショット（今と同じ）→ jar を S3 へ（今と同じ）
7. **変わるスクリプトを S3 の `releases/scripts/<コミット12桁>/` に置く**
8. **EC2 で：スクリプトを取ってきて SHA-256 を確かめ、`/opt/ecsite/bin/` に置く（root、755）→ `fetch-env.sh <ECSITE_ENV_PREFIX>` を流す**。ここで失敗したら、jar は入れ替えずに止まる。
9. `install-release.sh install`（今と同じ。今は新しい install-release.sh で動く）→ 確かめ（今と同じ）

`rollback` は今のまま（スクリプトも環境変数ファイルも戻さない。古い jar は、増えた環境変数を読まないだけで困らない）。`status` に、3 つのスクリプトが入れるコミットとそろっているかは出さない（入れ替えのときだけ見る）。

## 3. 変えるファイル

| ファイル | 変更 |
|---|---|
| `deploy/bin/fetch-env.sh` | 必須の名前を配列 `required=(…)` にまとめ、`--print-required` で名前を出して終わるようにする。ふだんの動きは変えない |
| `deploy/bin/release.sh` | 上の 3・4・5・7・8 |
| `deploy/env/release.conf.example` | `ECSITE_ENV_PREFIX=/ecsite/stg/env/` を足す |
| `deploy/test/release-test.sh` | 偽の aws に「SSM の名前の一覧」「スクリプトの SHA-256」「スクリプトの配置」「fetch-env」を足す。ケースを足す（4 章） |
| `docs/operations/aws-staging-release.md` | 「ふだんの入れ替え」の流れを書き直す |
| `docs/operations/aws-staging-domain.md` | 0.2（Feature173 の前に fetch-env.sh を置き直す）を「SSM に LEGAL_* を作れば、あとは release.sh が行う」に直す |
| `~/.config/ecsite/release-staging.conf`（リポジトリの外） | `ECSITE_ENV_PREFIX=/ecsite/stg/env/` を 1 行足す（D5） |

IAM の変更は要らない。名前の一覧は EC2 のロール（`/ecsite/stg/*` を読める）で読む。スクリプトは `releases/` の下なので、開発 PC の権限セット（`releases/*` に PutObject）と EC2 のロール（バケットの GetObject）で足りる。

## 4. テスト（スタブ、AWS には届かない）

今の 11 ケースに足す：

- SSM に必須の名前が 1 つ足りない → 名前を出して止まり、S3 にも EC2 にも何もしない。
- スクリプトが変わったとき → S3 に置き、EC2 に置き、fetch-env を流してから install する（呼び出しの順番を見る）。
- スクリプトが同じとき → S3 には置かず、fetch-env だけ流す。
- fetch-env が失敗したとき → jar は入れ替えず、止まる。
- 値は出力に出ない（名前の一覧だけを扱う）。

シェルだけの変更なので、Java の回帰テストは流さない。実際の動きは、173 のステージングへの反映（1 回目の利用）で確かめる。

## 5. 決めてほしいこと

| | 内容 | おすすめ |
|---|---|---|
| D1 | SSM の事前チェックをどこで読むか | **EC2 で読む**（IAM の変更が要らない。開発 PC の権限セットに SSM の読み取りを足す案もあるが、値の読める権限を手元に持たせたくない） |
| D2 | 入れ替えるスクリプト | **fetch-env.sh、install-release.sh、admin-account.sh の 3 つ**（`/opt/ecsite/bin/` に置いているもの全部。order-edit-runtime.sql は構築のときだけ使うので外す） |
| D3 | fetch-env.sh を流すとき | **毎回の install で流す**（SSM を正とする。SSM を直して再起動を忘れていても、入れ替えでそろう） |
| D4 | rollback | **今のまま**（スクリプトと環境変数ファイルは戻さない） |
| D5 | SSM のパスの設定 | **設定ファイルの必須項目 `ECSITE_ENV_PREFIX` にする**（本番を足すときに、既定値でステージングのパスを読む間違いを防ぐ） |

## 6. 実装（2026-12-16）

- `fetch-env.sh`：必須の 30 の名前を配列 `required` にまとめ、`--print-required` で出す。ふだんの動きは同じ。
- `release.sh`：
  - 設定の必須項目に `ECSITE_ENV_PREFIX`（`/…/` の形でなければ止まる）。
  - `look_command`：`install-release.sh status`、`SCRIPT <名前> <SHA-256>` を 3 行、`PARAM <パラメーター名>` を名前の数だけ、を 1 回の Run Command で出す。名前は `get-parameters-by-path --query Parameters[].Name`（`--with-decryption` なし）。
  - `missing_names`：入れるコミットの `fetch-env.sh` を `git show` で取り出し、`--print-required` を手元で流して比べる。`--print-required` を持たない（Feature175 より前の）コミットは断る。
  - スクリプトは `~/ec-site-releases/scripts-<12 桁>/` に取り出し、変わるものだけ `releases/scripts/<12 桁>/` に置く。EC2 では一時ディレクトリに取ってきて `sha256sum -c` で確かめ、`install -m 755 -o root -g root` で置き、`fetch-env.sh <ECSITE_ENV_PREFIX>` を流す（1 回の Run Command。どれかが失敗すれば jar は入れ替えない）。
- テスト `deploy/test/release-test.sh`：13 ケース（足したもの：名前が足りないと止まる、fetch-env が失敗すると入れ替えない、初回は 3 つとも `new` で置かれる、順番が「スクリプトを S3 へ → 置く＋fetch-env → 入れ替え」、同じなら置かずに fetch-env だけ、変わった install-release.sh だけ `update`、値を読む呼び出し（`--with-decryption`）が無い）。すべて PASS。
- EC2 で流すコマンドの文字列は、偽の `/opt/ecsite/bin` と偽の aws を使って手元の bash で流し、名前の一覧・SHA-256・配置・SHA-256 が違うときに止まること（rc=1）を確かめた。
- 手元の `~/.config/ecsite/release-staging.conf` に `ECSITE_ENV_PREFIX=/ecsite/stg/env/` を足した。
- 実際の AWS での動きは、マージ後のコミットで 173 をステージングに入れるとき（12/17 のリハーサルのあと）に確かめる。Feature175 より前のコミット（main `451b251` まで）は `release.sh` で入れられないので、173 も Feature175 のマージ後のコミットで入れる。
