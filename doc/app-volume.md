# アプリごとの音量

- 下のバーのスピーカー、またはエンジン一覧の「音量」から変える。声でも可（「マップの音量を30にして」）
- Android には機能がないので、相手のアプリの音声セッションに DynamicsProcessing を付けて音量を下げている
- セッション番号は `dumpsys audio` から取る。最初に一度だけ PC から許可が必要（再起動しても残る。アンインストールで消える）

```
adb shell pm grant com.nvclipper.android android.permission.DUMP
```

- ナビを呼んでから返事を読み終わるまで、ほかのアプリの音を全部消す（マップの案内だけは小さく残す）
- マップの案内の声で効くかは未確認

イヤホン端子や USB の音声アダプタにスピーカーをつなぐと、全体の音量が 30% より大きければ 30% まで一度だけ下げる（`SpeakerGuard.java`）。そのあと上げるのは自由。Bluetooth は対象外

# 音の出口

USB の音声アダプタは、何も刺さっていなくても Android が音の出口とマイクにしてしまう。刺さっているかは判別できないので、つないでも音はスマホ（Bluetooth があればそちら）に戻し、「スピーカーから出して」と言われたときだけ使う。音量の画面の「音の出口」でも選べる（`Output.java`、Android 15 以降）。マイクは常にスマホ本体（`Mic.java`）。最初に一度だけ PC から許可が必要

```
adb shell appops set --uid com.nvclipper.android MEDIA_ROUTING_CONTROL allow
```
- ほかのアプリの音量は、スマホを再起動すると 100% に戻る（起動回数 `BOOT_COUNT` で見分ける）。ナビの声とエンジン音の音量は残る
