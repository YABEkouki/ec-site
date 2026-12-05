# 開発環境をデスクトップ PC に移す手順（2026-12-04）

ノート PC の WSL で動いている開発環境を、常時稼働のデスクトップ PC に移す。移したあとは、ノート PC からリモートで接続して開発を続ける。

- 方針：WSL の Ubuntu は丸ごと書き出して取り込む（`wsl --export` / `--import`）。開発 DB は Docker Desktop の側にあって WSL と一緒には移らないので、別に移す。
- DB はデータのフォルダーを丸ごと移す（論理バックアップからの復元ではない）。こうすると PostgreSQL のクラスターの ID が変わらず、Feature125 は「DB の再起動」と同じ扱いで、同じ世代のまま承認し直せる（6 章）。
- アプリの再起動・DB の操作・Feature125 の承認は、これまでどおり、その場で確認してから行う。

## 1. いつ行うか

- 平日の 14:00〜14:10（倉庫への出力と 14:05 の判定）は避ける。おすすめは土日（12/05・12/06）。
- 12/07（月）14:05 の出力に注文 4 と 6 が出ることを確かめるので、それまでにデスクトップでアプリが動いているようにする。
- 移すあいだはアプリが止まる。止まっていても困ることはない。
  - 与信の期限（注文 1〜7 は 12/08〜12/11）の延長や、照合などの定期処理は、起動したあとに続きから進む。
  - 一括編集の受付が開いていないことを、2.1 で確かめてから止める。
- テストを流しているあいだは行わない。

## 2. ノート PC での準備

### 2.1 止めてよい状態か確かめる（Claude が行う。読むだけ）

```sql
-- 開いている一括編集の受付。0 件であること
select count(*) from order_edit_admissions where closed_at is null and execution_state not in ('COMPLETED','CLOSED_UNAPPLIED');
-- 移す前のクラスターの ID（移したあとの確認で使う）
select system_identifier from pg_control_system();
-- 移す前の件数（移したあとの確認で使う）
select (select count(*) from orders) orders,(select count(*) from payments) payments,
       (select max(version::int) from flyway_schema_history where success and version ~ '^[0-9]+$') flyway;
```

Feature125 の状態も読んでおく：`psql -X -v ON_ERROR_STOP=1 -v action=status -f scripts/order-edit-runtime.sql`。動いている受付やリースがないこと。

### 2.2 アプリと Feature125 を止める（確認してから）

1. アプリを止める（Claude が止める。ポート 8080 が空いたことを確かめる）。
2. Feature125 を止める：`action=status` で版を読み、`action=stop -v expected_version=<版> -v reason='desktop migration 2026-12-xx'`。止めておくと、移したあとに承認し直すまで、一括編集は何もしない。

### 2.3 バックアップを取る

すべて `~/ec-site-dev/backup/`（WSL の中。WSL と一緒に移る）に置く。念のため、Windows 側（外付けディスクなど）にもコピーする。

```bash
cd ~/projects/ec-site
D=$(date +%Y%m%d)
# (1) 論理バックアップ（予備。普通はこれを使わない）
docker exec ec-site-postgres pg_dump -U ecuser -Fc ecsite > ~/ec-site-dev/backup/ecsite-$D.dump
pg_restore -l ~/ec-site-dev/backup/ecsite-$D.dump | head    # 読めることを確かめる（コンテナの中で実行してもよい）
# (2) DB を止めて、データのフォルダーを丸ごと固める（こちらで移す）
docker compose stop postgres
docker run --rm -v ec-site_ec-site-postgres-data:/data:ro -v ~/ec-site-dev/backup:/backup ubuntu \
  tar czf /backup/pgdata-$D.tgz -C /data .
ls -lh ~/ec-site-dev/backup/
# (3) Git の全ブランチ（Feature154・156 のブランチはローカルだけにある）
git bundle create ~/ec-site-dev/backup/ec-site-$D.bundle --all
git -C ~/projects/ec-site-feature122 bundle create ~/ec-site-dev/backup/ec-site-feature122-$D.bundle --all
```

- データのフォルダーは今 287MB ほど。開発用 DB（`ecsite`）と、テスト用の共有 DB（`ecsite_test`）の両方が入っている。
- メールの確認用の mailpit は、メールを保存していない。移すと、今までのメールは見えなくなる（必要なら先に見ておく）。

### 2.4 WSL を書き出す（Windows の PowerShell）

```powershell
wsl -l -v                       # 名前が Ubuntu であることを確かめる
# Docker Desktop を終了する（タスクトレイから Quit）
wsl --shutdown
wsl --export Ubuntu D:\wsl-backup\ubuntu-ec-20261205.tar
```

- 書き出す先は空きのあるディスクにする。WSL の使用量は今 15GB ほど。
- 書き出したファイルを、デスクトップ PC にコピーする（外付けディスクかネットワーク）。

## 3. 移るもの・移らないもの

| もの | 移るか | 移ったあと |
|---|---|---|
| ソース・全ブランチ（`~/projects/ec-site`、`ec-site-feature122` の worktree） | WSL と一緒に移る | 同じパスのまま使える |
| `.env`（秘密の値を含む） | WSL と一緒に移る | 書き換えない。ノート PC には置かない |
| `~/ec-site-dev`（倉庫のファイル・バックアップ） | WSL と一緒に移る | 同じパス |
| `~/.cache/ec-site-f134`（テストの実行スクリプト）、`~/.m2` | WSL と一緒に移る | そのまま |
| `~/.claude`（Claude Code の設定とメモリ） | WSL と一緒に移る | パスが同じなら、メモリもそのまま読まれる |
| 開発 DB（Docker のボリューム `ec-site_ec-site-postgres-data`） | **移らない** | 5 章で戻す |
| Docker のイメージ（`postgres:17`、mailpit、テスト用の `ecsite-test/postgres-faketime:17`） | 移らない | 自動で取り直す。テスト用のものは、最初のテストで作り直す（Debian のパッケージを 1 回ダウンロードする） |
| Windows 側の設定（Docker Desktop・VS Code・電源） | 移らない | 4 章・7 章で設定する |

## 4. デスクトップ PC での準備

1. WSL2 を有効にする（`wsl --install --no-distribution`）。
2. Docker Desktop を入れる。WSL2 のバックエンドを使う。
3. VS Code を入れる。

## 5. WSL と DB を戻す

### 5.1 WSL を取り込む（PowerShell）

```powershell
wsl --import Ubuntu C:\WSL\Ubuntu D:\wsl-backup\ubuntu-ec-20261205.tar --version 2
wsl --set-default Ubuntu
wsl
```

- `/etc/wsl.conf` には、もう `[user] default=kohki` と `[boot] systemd=true` が入っている（WSL と一緒に移る）。`whoami` が `kohki` になることを確かめる。ならないときは、`wsl --shutdown` してから入り直す。
- Docker Desktop の Settings → Resources → WSL integration で、「Enable integration with my default WSL distro」と、その下の `Ubuntu` の**両方**をオンにして「Apply & restart」を押す。WSL の中で `docker version` が動くことを確かめる。
  - オンにしないと、WSL の中で「docker could not be found in this WSL 2 distro」と出る（12/05 の移行で実際に出た）。

### 5.2 DB を戻す（確認してから）

```bash
cd ~/projects/ec-site
D=20261205   # 2.3 の日付
docker volume create ec-site_ec-site-postgres-data
docker run --rm -v ec-site_ec-site-postgres-data:/data -v ~/ec-site-dev/backup:/backup ubuntu \
  tar xzf /backup/pgdata-$D.tgz -C /data
docker compose up -d
docker compose ps        # postgres が healthy になること
```

- ボリュームの名前は、Compose のプロジェクト名（フォルダー名 `ec-site`）から決まる。同じフォルダーで `docker compose` を使うこと。
- 確かめる（Claude が行う。読むだけ）：
  - `select system_identifier from pg_control_system();` が、2.1 で読んだ値と同じ。
  - Flyway の版が 121、注文と決済の件数が 2.1 と同じ。
  - `ecsite_test` のデータベースもある（`\l`）。
- うまくいかないとき：データのフォルダーは消さずに止め、原因を調べる。論理バックアップ（2.3 の (1)）から戻すのは最後の手段。そうするとクラスターの ID が変わり、Feature125 は DB を作り直したときと同じ扱いになる（新しい世代が必要。12/01 の Feature154-A と同じ）。

## 6. Feature125 を承認し直す（確認してから）

クラスターは同じで、起動の時刻だけが変わる。DB の再起動と同じなので、**同じ世代**（`ea639833-26a5-4d04-812a-ebba38f86efe`）で承認し直す。新しい世代は作らない。

1. `action=status`：状態・版・ID を読む。開いている受付やリースがないこと。
   - 2.2 で止めた（STOPPED）あとは、status の世代が空（null）で表示される。世代がなくなったわけではないので、5 では上の世代をそのまま渡す。
2. `action=probe -v expected_version=<版>`
3. `action=check`
4. `action=status` を読み直し、ID を確かめる。
5. `action=enable -v expected_version=<版> -v generation=ea639833-26a5-4d04-812a-ebba38f86efe -v identity_digest=<4 で確かめた値> -v single_writer_confirmation='desktop migration 2026-12-xx; laptop DB stopped'`

手順の詳細は `docs/feature125/operational-runtime.md`。

## 7. アプリを起動して、リモートで使えるようにする

使い方の方針：

- **自宅ではデスクトップをそのまま使い、外からは Windows のリモートデスクトップでデスクトップの画面を見る**（デスクトップは Windows 11 Pro）。どちらも同じ画面・同じ VS Code・同じ Claude の会話なので、作業の途中で場所を移っても、何も引き継がなくてよい。
- 回線が弱くて画面が重いときの予備として、VS Code のトンネルも用意する（7.5）。
- アプリとテストは tmux の中で動かす（7.1）。Claude の会話や VS Code を閉じても止まらず、どの会話からでも同じ手順で止めたり起動したりできる。

### 7.1 アプリとテストを tmux で動かす（確認してから）

起動のコマンド（すべての処理を有効にしたもの）は、リポジトリの外の `~/ec-site-dev/run-app.sh` に置く（環境変数は今までと同じ。秘密の値は `.env` のまま）。

```bash
# 起動（tmux のセッション ecsite の窓 app。ログはファイルにも残す）
mkdir -p ~/ec-site-dev/logs
tmux new-session -d -s ecsite -n app "~/ec-site-dev/run-app.sh 2>&1 | tee -a ~/ec-site-dev/logs/app-$(date +%Y%m%d).log"
# 様子を見る（抜けるときは Ctrl-b のあと d。アプリは止まらない）
tmux attach -t ecsite
# 止める
tmux send-keys -t ecsite:app C-c
ss -ltnp | grep ':8080 ' || echo "8080 free"
# 長いテスト（例）
tmux new-window -t ecsite -n test "~/.cache/ec-site-f134/drive.sh <plan> <results> <logs>"
```

- 起動すると、定期処理で PAY.JP への照会（GET）が流れる。
- Claude もこの手順でアプリを止めたり起動したりする（`pkill -f` は使わない）。
- 結果のファイル（results.tsv とログ）はデスクトップに残るので、どの会話からでも読める。

### 7.2 リモートデスクトップの準備（Tailscale 経由）

リモートデスクトップのポート（3389）を、ルーターでインターネットに公開しない。Tailscale（自分の端末どうしだけをつなぐ VPN）を通す。

デスクトップ：

1. 設定 → システム → リモート デスクトップ → **オン**。「ネットワーク レベル認証を要求する」もオンのまま。
2. Tailscale を入れてサインインする。
   - **個人のアカウント**（Google・Microsoft・GitHub など）でサインインする。会社やプロバイダーのドメインのメールアドレスで入ると、そのドメインの他の人の tailnet に入ってしまうことがある。管理画面（`login.tailscale.com/admin/machines`）を開いて「You don't have access to the admin console」と出たら、それが起きている。両方の PC でログアウトし、個人のアカウントで入り直す（12/05 に実際に起きた）。
   - 管理画面の Machines に、デスクトップとノート PC の 2 台が出ることを確かめる。
   - **Run unattended** をオンにする。Windows にサインインしていないとき（再起動の直後）にもつながるようにするため。
     - 新しい版（12/05 は 1.106.4）では、タスクトレイのメニューに Preferences がない。管理者の PowerShell で `tailscale set --unattended=true` を実行し、`tailscale debug prefs | Select-String ForceDaemon` が `"ForceDaemon": true` になることを確かめる。
   - Tailscale の管理画面で、デスクトップの行の「…」→ **Disable key expiry** を選ぶ。名前の下に「Expiry disabled」と出れば済み。180 日ごとに切れて、外から入れなくなるのを防ぐ。
3. サインインのアカウントが Microsoft アカウントで、PIN だけでサインインしている場合：
   - 設定 → アカウント → サインイン オプションの「セキュリティ向上のため、Windows Hello サインインのみを許可する」を**オフ**にする。
   - **Win+L でロック**し（サインアウトではない）、ロック画面の「サインイン オプション」からパスワードで一度サインインする。パスワードでのサインインが一度もないと、リモートデスクトップで認証できない。
   - リモートデスクトップのユーザー名は `MicrosoftAccount\<Microsoft アカウントのメールアドレス>`、パスワードは Microsoft アカウントのパスワード。
   - これをしないと、ノート PC 側で「証明機関に接続できなかったため認証されませんでした」（エラー コード 0x0）と出る。前に失敗した資格情報が残っているときは、ノート PC の資格情報マネージャーで `TERMSRV/<デスクトップの名前>` を消してからつなぎ直す。

ノート PC：

1. Tailscale を入れ、デスクトップと同じアカウントでサインインする。
2. 「リモート デスクトップ接続」（`mstsc`）で、コンピューター名にデスクトップの Tailscale の名前（または 100. で始まる IP）を入れる。
3. 「画面」で、ノート PC の画面の全体を使う。「すべてのモニターを使用する」はオフ。「エクスペリエンス」は「接続品質を自動検出する」。
4. 「ローカル リソース」で、クリップボードを有効にする。

使うときの注意：

- 外からつなぐと、デスクトップの前の画面はロックされる。帰宅したら、デスクトップでサインインし直す。アプリ・テスト・VS Code・Claude の会話は、そのまま動いている。
- ブラウザーはデスクトップのものを使う。3D セキュアの戻り先の `localhost:8080` も、そのまま使える。

### 7.3 常に動かしておく設定（Windows）

- 電源：スリープしない、ハイバネートしない。
- Windows Update：アクティブ時間を設定し、勝手に再起動しないようにする。
- Docker Desktop：Windows にサインインしたときに起動する。
- タスク スケジューラーに「ログオン時」のタスクを作り、`wsl.exe -d Ubuntu --exec sleep infinity` を隠して実行する。Ubuntu を動かし続ける（7.5 のトンネルのサービスもこれで立ち上がる）。
- 停電のあとに電源が戻ったら PC が起動するよう、BIOS／UEFI の「AC 電源の回復時の動作」を「オン」にする（できる機種なら）。
- BitLocker の PIN を使っている場合、再起動のときに PIN の入力で止まり、外からは戻せない。外にいるあいだの再起動は避ける。
- **Windows を再起動すると、DB も再起動する**。外にいても、次の順で戻せる。
  1. リモートデスクトップでつなぐ（Tailscale は Windows にサインインしなくても動くので、サインインの画面に入れる）。サインインする。
  2. Docker Desktop と WSL が立ち上がったことを確かめる（`docker compose up -d` が要ることもある）。
  3. Feature125 を承認し直す（6 章。同じ世代）。Claude に頼む。
  4. アプリを起動する（7.1）。

### 7.4 家の外から使えることを確かめる

家の中で確かめると、同じネットワークを通ってしまう。**ノート PC をスマートフォンのテザリングにつなぎ**（家の Wi-Fi から外す）、外にいるのと同じ状態で確かめる。

| # | 確かめること | 期待する結果 |
|---|---|---|
| 1 | ノート PC の Tailscale がつながっていて、デスクトップが一覧に出る | デスクトップが「接続済み」 |
| 2 | リモートデスクトップでデスクトップにつなぐ | デスクトップの画面が出る。文字の入力の遅れが我慢できる範囲 |
| 3 | 画面の中の VS Code で、`~/projects/ec-site` のターミナルを開き、`docker compose ps`・`git status`・`tmux ls` | DB と mailpit が動いている。ブランチは移す前と同じ。tmux の `ecsite` がある |
| 4 | 画面の中の Claude の会話で、簡単な質問をする | 答えが返る。前の Feature の話が通じる |
| 5 | 画面の中のブラウザーで、お客様と管理者でログインし、注文 7 の詳細と保留一覧を開く | 表示される |
| 6 | （任意）新しい注文を 1 件作り、3D セキュアを通す | `localhost:8080` に戻り、注文が完了する。PAY.JP テスト環境に送られる |
| 7 | リモートデスクトップを切り、もう一度つなぐ | 切る前と同じ画面に戻る。アプリは動いたまま |
| 8 | （任意）7.5 のトンネルでもつながる | 予備の道が使える |
| 9 | （できれば）デスクトップを再起動し、テザリングのまま待つ | 数分でリモートデスクトップのサインインの画面に入れる。サインインしたあと、7.3 の手順で戻せる（DB も再起動するので Feature125 の承認し直しが要る） |

12/05 の結果：1〜5 と 7 は期待どおり。テザリングからは、デスクトップの Tailscale の名前でつながった。切ってつなぎ直したあとも、アプリ（tmux `ecsite`）と DB は止まらず、DB の起動の時刻も変わらなかった。6・8・9 は行っていない。

- 9 を移行の日に一度試しておくと、外にいるときに慌てずに済む。

### 7.5 予備：VS Code のトンネル

回線が弱くて、リモートデスクトップの画面が重いときに使う。画面はノート PC で描くので、入力が軽く、通信量も少ない。

1. デスクトップの WSL の中で `code tunnel service install` を実行し、GitHub か Microsoft のアカウントでサインインする。
2. ノート PC の VS Code で、Remote Explorer → Tunnels から接続し、`~/projects/ec-site` を開く。
3. 「ポート」のパネルで 8080 と 8025 を転送する。公開範囲は **Private** のまま（Public にすると、URL を知っている人が誰でも開けてしまう）。

注意：トンネルの VS Code で始めた Claude の会話は、ノート PC の窓に結び付く。デスクトップの画面の会話とは別の会話になり、途中の作業は引き継げない（作業が終わったあとなら、会話の一覧から開き直せる）。そのため、トンネルを使うのは、短い作業か、急ぎのときだけにする。

## 8. 移したあとの確認

| # | 確かめること | 誰が |
|---|---|---|
| 1 | 5.2 の DB の確認（クラスターの ID・版・件数） | Claude |
| 2 | Feature125 が承認された状態（`action=status`） | Claude |
| 3 | アプリが tmux で起動し、エラーのログがない | Claude |
| 4 | ノート PC のブラウザーで、お客様と管理者でログインでき、注文一覧と注文 7 の詳細が見える | ユーザー |
| 5 | 管理画面の保留一覧と `/admin/operations` が開ける | ユーザー |
| 6 | テストの実行スクリプトで、小さいクラス（例：`OrderEditDeadlinePostgresTest`）が通る（テスト用のイメージを作り直すのを兼ねる） | Claude |
| 7 | 7.4 の家の外からの確認（テザリング・リモートデスクトップ） | ユーザー（Claude と一緒に） |
| 8 | 12/07 14:05 の倉庫への出力に、注文 4 と 6 が出る | Claude（12/07） |

## 9. ノート PC の扱いと、戻すとき

- 移したあと、ノート PC の DB は**起動しない**。2 か所で同じ DB に書くと、Feature125 の「書き手は 1 つ」という前提が崩れる。
- ノート PC の WSL とボリュームは、1 週間ほど残しておく。デスクトップで問題がないことを確かめてから消す（消す前にまた確認する）。
- 戻すとき：デスクトップのアプリと DB を止めてから、ノート PC で、デスクトップの DB のフォルダーを同じ手順（2.3 の (2) → 5.2）で戻す。ノート PC に残っている古い DB をそのまま起動しない（デスクトップで進んだ分が失われる）。
