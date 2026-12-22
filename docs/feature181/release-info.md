# Feature181：管理画面に「動いている版」を出す

## 1. 目的

入れ替えや戻し（`release.sh install` / `rollback`）のあとに、管理画面だけで、どの版が動いているかを確かめられるようにする。158-D の練習（12/22）のときに、利用者から出た案。

## 2. 調べたこと

- jar には、どのコミットから作ったかの情報が入っていなかった。サーバーでは `/opt/ecsite/ec-site.jar`（リンク）で起動するので、jar の名前もアプリからは見えにくい。
- jar は `deploy/bin/build-release.sh` が、オフライン（`-o`）で作る。
- Spring Boot のプラグインの `build-info` は、ビルドのときに `META-INF/build-info.properties` を書く。手元にあるプラグインだけで動く（オフラインのまま）。コミットを読む別のプラグイン（git-commit-id）は手元にないので使わない。
- `build-info` は、追加の項目の値が空だと止まる（`Additional property 'commit' is illegal as its value is null`）。そのため開発では `unrecorded` を入れる。

## 3. 作ったもの

- `pom.xml`：`spring-boot-maven-plugin` に `build-info` を足した。追加の項目 `commit` は `${ecsite.release.commit}`（既定は `unrecorded`）。
- `deploy/bin/build-release.sh`：`-Decsite.release.commit=<コミット>` を渡す。できた jar の `META-INF/build-info.properties`（Spring Boot 4 の jar では `BOOT-INF/classes/` ではなく jar の直下。`spring.factories` と同じ）に同じコミットが入っていなければ、止まる。
- `ReleaseInfoService`：次を読む。どれかが読めなくても画面は止めない。
  - コミット：40 文字の 16 進のときだけ、先頭 12 文字を出す。ほか（`unrecorded` など）は「記録なし（開発環境）」。
  - ビルドした日時：`build.time`（東京の時刻）。
  - DB のマイグレーション：`flyway_schema_history` の、成功した最後の版。読めなければ「読み取れません」。
  - アプリを起動した日時：JVM の起動時刻（東京の時刻）。
- 管理画面「運用の状態」（`/admin/operations`）の「注意」の下に「動いている版」の表を足した。
- お客様の画面と `/health` には出さない（どのコミットかが外から分かると、攻撃の手がかりになりうる）。

## 4. 確かめ

- `ReleaseInfoServiceTest`（3）、`AdminOperationsStatusControllerTest`（4）、`OperationsStatusPostgresTest`、`IsolatedTestSmokeTest`：PASS。
- `deploy/test/release-test.sh`：PASS。
- オフラインで `build-info.properties` が作られること（コミットあり／なし）を手元で確かめた。
- マイグレーションを読む SQL を開発の DB で流し、`126` が返ることを確かめた。
