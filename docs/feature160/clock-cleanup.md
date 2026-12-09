# Feature160: 直接の now() 呼び出しの整理

## 目的

アプリの「今」を、日本時間の時計 1 つにそろえる。これまで一部のサービスとエンティティは
`LocalDateTime.now()` などを引数なしで呼んでいて、JVM のタイムゾーンに左右され、テストで時計を差し替えられなかった。

## 変更

- `config/TokyoTime`：`ZONE`（Asia/Tokyo）と `now()` を持つ。`TimeConfig` の `Clock` もこのゾーンを使う。
- エンティティ（Product、Announcement、Favorite、ShippingAddress、UserProfile、Category、Review、TaxCategory、OrderCharge）：
  作成日時・更新日時とお知らせの公開判定を `TokyoTime.now()` に変えた。エンティティは Bean ではないので、時計を注入しない。
- サービス 10 個（UserService、PasswordResetService、EmailVerificationService、AdminAccountService、AdminOrderQueryService、
  AnnouncementService、ProductViewHistoryService、AdminCustomerService、AdminPaymentDiscrepancyService、
  AdminPaymentAuditNotificationHandlingService）：コンストラクタの最後で `Clock` を受け取り、`now(clock)` / `clock.instant()` を使う。
- OrderEditBrowserService：セッタで `Clock` を受け取る（既存のコンストラクタは変えない）。
- PayJpPaymentGateway：再送の時刻に、すでにある abortObservationClock を使う。
- PaymentAuditNotificationManualResendScheduler：開始時刻は、テストで時計を動かしても影響しない実時間が必要なので、
  `Clock.systemUTC()` と明示した。
- `NoDirectClockReadTest`：`src/main/java` に引数なしの `now()` が書かれたら失敗する。パターン自体のテストも持つ。

## 残したもの

- 起動時のタイムゾーンの確認（ServerTimeZoneCheck、158-A）。SQL の localtimestamp / current_date は
  JDBC 接続のタイムゾーン（= JVM のタイムゾーン）に従うため。JDBC の TimeZone 指定で外す案は別の候補とする。

## テスト

- 時計を固定したテストを追加：注文検索の経過日数は日本の日付で数える（UTC では前の日になる 23:30Z）、
  パスワード再設定の再送の待ち（59 秒 / 60 秒）と期限（1 時間）。
- 全体の回帰（391 クラス）：384 PASS、7 FAIL。直したあと 7 クラスを再実行して全 PASS。
  - Mockito の @InjectMocks で時計が渡らない 2 クラス：@Spy の Clock を追加。
  - 一部だけを読み込むテストで Clock の Bean がない 2 クラス：TimeConfig を Import。
  - DB の版数を 122 と決め打ちしていた 3 クラス：123 に更新（158-B2 で V123 を足したときの直し漏れ。160 とは無関係）。
