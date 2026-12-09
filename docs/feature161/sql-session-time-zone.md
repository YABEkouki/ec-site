# Feature161: DB セッションのタイムゾーンを日本時間に固定する

## 背景

- 日時の列は、`timestamp without time zone` が 129 列ある（`with time zone` は 133 列）。そのうち 23 列は既定値が `now()` などで、セッションのタイムゾーンで換算されて入る。Java の SQL の `localtimestamp`・`current_date`（16 か所）や、DB の関数の中の時刻の比較も、セッションのタイムゾーンに従う。
- PostgreSQL の JDBC ドライバ（42.7.13）は、接続のときに JVM のタイムゾーンを `TimeZone` として送る。使い捨ての PG17 で確かめた結果：

| 方法 | JVM が UTC のときのセッション |
|---|---|
| 何もしない | UTC |
| URL に `options=-c TimeZone=Asia/Tokyo` | UTC（ドライバが送る値が優先される） |
| 接続のあとに `SET TIME ZONE 'Asia/Tokyo'` | Asia/Tokyo（`RESET ALL`・`DISCARD ALL` で UTC に戻る。アプリは使っていない） |
| DB・パラメーターグループの既定 | アプリの接続には効かない。psql など手で入った接続に効く |

- これまでは、JVM を Asia/Tokyo に固定すること（158-A の ServerTimeZoneCheck）で、アプリの接続を日本時間にしていた。psql は DB の既定（開発のコンテナも RDS も UTC）で動き、手で流した SQL は UTC で時刻を書いていた（例：開発の admin001 の `updated_at` は、12/08 に作業用のスクリプトの `localtimestamp` で UTC の 00:42 が入っている）。

## 変更

- `application.properties`：`spring.datasource.hikari.connection-init-sql=SET TIME ZONE 'Asia/Tokyo'`。プールの接続はすべて、JVM のタイムゾーンによらず日本時間になる。Flyway もこのプールを使う（テストは別の接続）。
- `DatabaseTimeZoneCheck`：起動の途中（定期処理が動く前）に、アプリの接続の `current_setting('TimeZone')` を読む。Asia/Tokyo でなければ、`server` プロファイルでは起動を止め、それ以外では WARN を出す。
- `ServerTimeZoneCheck`（JVM の確認）は残す。古い `java.sql.Timestamp` の変換とログの時刻が JVM のタイムゾーンに従うため。
- `deploy/sql/check-database.sql`：DB の既定のタイムゾーンが Asia/Tokyo かを確かめる行（`default_time_zone`）を足した。
- 手順書：前半 3.1 でパラメーターグループの `timezone` を `Asia/Tokyo` にする。作ったあとの環境向けに、後半に 0.1 を足した。
- 開発の DB：`ALTER DATABASE ecsite SET timezone='Asia/Tokyo'`（psql で入ったときのため。手で 1 回流す）。

## テスト

- `DatabaseSessionTimeZonePostgresTest`：JVM を UTC にして、設定ファイルの init SQL を付けたプールが Asia/Tokyo になること（`localtimestamp`・`current_date`・`timestamp` 列の既定値 `now()` が日本時間）、付けないプールは UTC になること、起動時の確認がそれぞれを通す・止めること。
- 確認スクリプトを使い捨ての PG17 で実行：UTC のとき `NG`、DB の既定を Asia/Tokyo にしたあと `ok`。

## 動きの変化

- 開発・staging とも JVM は Asia/Tokyo なので、アプリの動きは変わらない。一括編集の runtime の照合で文字列にする時刻も、タイムゾーンが同じなので変わらない。
