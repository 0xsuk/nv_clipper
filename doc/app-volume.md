# アプリごとの音量

- 下のバーのスピーカー、またはエンジン一覧の「音量」から変える。声でも可（「マップの音量を30にして」）
- Android には機能がないので、相手のアプリの音声セッションに DynamicsProcessing を付けて音量を下げている
- セッション番号は `dumpsys audio` から取る。最初に一度だけ PC から許可が必要（再起動しても残る。アンインストールで消える）

```
adb shell pm grant com.nvclipper.android android.permission.DUMP
```

- ナビを呼んでから返事を読み終わるまで、ほかのアプリの音を全部消す
- マップの案内の声で効くかは未確認
