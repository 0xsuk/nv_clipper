# スマホの操作

普通のアプリにはできない操作を、ユーザー補助でスマホの設定のボタンを代わりに押して行う（`PhoneSettings`）。設定画面が数秒スマホに出る。ロック中はできない。読むのは設定アプリの画面だけ。

- アプリの終了と再起動。「マップ終了して」「スマホでマップ再起動して」。クリッパーと、モニターで使えるアプリだけ
- Bluetooth のオンオフと、ペア設定済みのスピーカーへの接続。同じ名前が2台あれば順に試す
- YouTube Music の繰り返しといいね。こちらは設定画面を使わず、プレーヤーのボタンを押す（`PlayerButtons`）。ボタンの名前で今の状態が分かる

## PayPay

PayPay は、ボタンを押せるユーザー補助が動いていると使えない。「PayPay を開く」アイコンは、クリッパーと「アプリ音量」のユーザー補助を本当にオフにしてから PayPay を開き、離れて30秒たつとオンに戻す（`PauseService`）。

## 最初に一度だけ PC から

```
adb shell pm grant com.nvclipper.android android.permission.BLUETOOTH_CONNECT
adb shell pm grant com.nvclipper.android android.permission.WRITE_SECURE_SETTINGS
```

インストールは `adb install --user 0 -r -t …`。`--user 0` がないと、プライベートスペースにも入る。
