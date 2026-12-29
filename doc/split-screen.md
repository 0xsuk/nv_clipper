# 画面分割

- 声で並べる。「左にクリッパー、右にマップ」「右を音楽に替えて」「タコメーター広めにして」「地図と音楽だけ出して、クリッパーはスマホに」「クリッパーだけにして」
- 設定で追加したアプリも、アプリの名前で頼める（「左にクリッパー、右に YouTube」「YouTube の音量を50にして」）。中の操作はできない
- 追加していないアプリは、頼んでも画面に出さない。音量だけは声で変えられる（音量の画面には出ない）
- 下のバーのアイコンをタップすると、そのアプリが全画面に戻る
- 開いている窓の大きさは Android のアプリからは変えられないので、ユーザー補助のジェスチャーでタイトルを端へドラッグしている（`WindowMover.java`）
- 窓の位置を読むのに、最初に一度だけ PC から許可が必要。DUMP は [アプリごとの音量](app-volume.md) と共通

```
adb shell pm grant com.nvclipper.android android.permission.DUMP
adb shell pm grant com.nvclipper.android android.permission.PACKAGE_USAGE_STATS
```
- 窓を触る前に、目当ての窓が一番前に来るまで待つ。別の窓が前にあると、そちらを動かしてしまう
