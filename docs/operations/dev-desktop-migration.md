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
- Docker Desktop の Settings → Resources → WSL integration で、`Ubuntu` を有効にする。WSL の中で `docker version` が動くことを確かめる。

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
2. `action=probe -v expected_version=<版>`
3. `action=check`
4. `action=status` を読み直し、ID を確かめる。
5. `action=enable -v expected_version=<版> -v generation=ea639833-26a5-4d04-812a-ebba38f86efe -v identity_digest=<4 で確かめた値> -v single_writer_confirmation='desktop migration 2026-12-xx; laptop DB stopped'`

手順の詳細は `docs/feature125/operational-runtime.md`。

## 7. アプリを起動して、リモートで使えるようにする

### 7.1 アプリの起動（確認してから）

いつもの起動のコマンド（すべての処理を有効にしたもの）で起動する。起動すると、定期処理で PAY.JP への照会（GET）が流れる。

### 7.2 ノート PC からの接続

おすすめ：**VS Code のトンネル（Remote Tunnels）**。ルーターの設定や SSH の公開がいらない。

1. デスクトップの WSL の中で `code tunnel service install` を実行し、GitHub か Microsoft のアカウントでサインインする。WSL が動いているあいだ、トンネルが常に開く。
2. ノート PC の VS Code で、Remote Explorer → Tunnels から、デスクトップに接続する。フォルダー `~/projects/ec-site` を開く。
3. 「ポート」のパネルで、8080（アプリ）と 8025（mailpit）を転送する。ノート PC のブラウザーで `http://localhost:8080` と `http://localhost:8025` を開ける。
   - PAY.JP の 3D セキュアの戻り先は `localhost:8080` なので、ノート PC のブラウザーで確認すれば、そのまま戻ってくる。
4. Claude Code は、リモートの側（デスクトップの WSL）で動く。サインインし直すように言われたら、サインインする。

別案：Tailscale と SSH（Remote-SSH）。家の外から使うことが多いなら、こちらも選べる。

### 7.3 常に動かしておく設定（Windows）

- 電源：スリープしない、ハイバネートしない。
- Windows Update：アクティブ時間を設定し、勝手に再起動しないようにする。
- Docker Desktop：Windows にサインインしたときに起動する。
- **Windows を再起動すると、DB も再起動する**。そのたびに次を行う。
  1. Docker Desktop と WSL が立ち上がったことを確かめる（`docker compose up -d` が要ることもある）。
  2. Feature125 を承認し直す（6 章。同じ世代）。
  3. アプリを起動する（7.1）。
  4. トンネルがつながることを確かめる。
- **家の外にいるときに再起動しても、戻ってくるようにする**（外からは、Windows のサインインや WSL の起動ができないため）。
  1. Windows の自動サインインを有効にする（Sysinternals の Autologon など）。ディスクの暗号化（BitLocker）の PIN を使っている場合は、再起動のときに止まるので、外にいるあいだの再起動は避ける。
  2. タスク スケジューラーに「ログオン時」のタスクを作り、`wsl.exe -d Ubuntu --exec sleep infinity` を隠して実行する。Ubuntu を動かし続け、systemd のトンネルのサービスを立ち上げる。
  3. 停電のあとに電源が戻ったら PC が起動するよう、BIOS／UEFI の「AC 電源の回復時の動作」を「オン」にする（できる機種なら）。
  4. トンネルが切れたときの予備として、Windows の画面に入れる手段を 1 つ用意する（Chrome リモート デスクトップなど）。これは Windows のサインインのあとに動く。
- 再起動のあと、DB の再起動に伴う作業（Feature125 の承認し直しとアプリの起動）は、トンネルで入ってから Claude に頼めば、外からでもできる。

### 7.4 家の外から使えることを確かめる

家の中で確かめると、同じネットワークを通ってしまう。**ノート PC をスマートフォンのテザリングにつなぎ**（家の Wi-Fi から外す）、外にいるのと同じ状態で確かめる。

| # | 確かめること | 期待する結果 |
|---|---|---|
| 1 | VS Code の Remote Explorer → Tunnels から接続し、`~/projects/ec-site` を開く | 左下に、トンネルでつながっている表示が出る。ターミナルで `hostname` と `whoami` がデスクトップと `kohki` |
| 2 | ターミナルで `docker compose ps`、`git status` | DB と mailpit が動いている。ブランチは移す前と同じ |
| 3 | Claude Code をリモートの側で開き、簡単な質問をする | 答えが返る。メモリが読まれている（前の Feature の話が通じる） |
| 4 | 「ポート」のパネルで 8080 と 8025 を転送する。公開範囲は **Private** のまま | ノート PC のブラウザーで `http://localhost:8080`（お店）と `http://localhost:8025`（mailpit）が開く |
| 5 | お客様でログインし、注文 7 の詳細を開く | 表示される。管理者でログインして保留一覧も開ける |
| 6 | （任意）新しい注文を 1 件作り、3D セキュアを通す | PAY.JP の画面から `localhost:8080` に戻り、注文が完了する。PAY.JP テスト環境に送られる |
| 7 | ノート PC の VS Code を閉じて、もう一度つなぐ | 同じように入れる（トンネルはデスクトップの側で開いたまま） |
| 8 | （できれば）デスクトップを再起動し、テザリングのまま待つ | 数分で、トンネルに入れるようになる（7.3 の自動サインインとタスク）。入ったら、Feature125 の承認し直しとアプリの起動を Claude に頼む |

- ポートの公開範囲を **Public** にしない。Public にすると、URL を知っている人が誰でも、お店や mailpit を開けてしまう。
- 8 を試すと DB も再起動するので、Feature125 の承認し直しが要る（6 章）。移行の日に一度試しておくと、外にいるときに慌てずに済む。

## 8. 移したあとの確認

| # | 確かめること | 誰が |
|---|---|---|
| 1 | 5.2 の DB の確認（クラスターの ID・版・件数） | Claude |
| 2 | Feature125 が承認された状態（`action=status`） | Claude |
| 3 | アプリが起動し、エラーのログがない | Claude |
| 4 | ノート PC のブラウザーで、お客様と管理者でログインでき、注文一覧と注文 7 の詳細が見える | ユーザー |
| 5 | 管理画面の保留一覧と `/admin/operations` が開ける | ユーザー |
| 6 | テストの実行スクリプトで、小さいクラス（例：`OrderEditDeadlinePostgresTest`）が通る（テスト用のイメージを作り直すのを兼ねる） | Claude |
| 7 | 7.4 の家の外からの確認（テザリング） | ユーザー（Claude と一緒に） |
| 8 | 12/07 14:05 の倉庫への出力に、注文 4 と 6 が出る | Claude（12/07） |

## 9. ノート PC の扱いと、戻すとき

- 移したあと、ノート PC の DB は**起動しない**。2 か所で同じ DB に書くと、Feature125 の「書き手は 1 つ」という前提が崩れる。
- ノート PC の WSL とボリュームは、1 週間ほど残しておく。デスクトップで問題がないことを確かめてから消す（消す前にまた確認する）。
- 戻すとき：デスクトップのアプリと DB を止めてから、ノート PC で、デスクトップの DB のフォルダーを同じ手順（2.3 の (2) → 5.2）で戻す。ノート PC に残っている古い DB をそのまま起動しない（デスクトップで進んだ分が失われる）。
