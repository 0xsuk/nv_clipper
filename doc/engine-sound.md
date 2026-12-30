# エンジン音

車の回転数に合わせて、別のエンジンの音をスマホで計算して鳴らす。音は [engine-sim](https://github.com/ange-yaghi/engine-sim)（MIT）

- 使い方: 車の絵をタップ → 音のオンオフ。車の絵をダブルタップか名前をタップ → エンジンを選ぶ。車の絵をスライド → 隣のエンジン。CAN がないときは針を指で回して試せる
- 声でも選べる。「VTECのエンジンにして」「次のエンジン」「エンジンかけて」「エンジン切って」
- 「上限を車に合わせる」: 車の 6,500 回転が、選んだエンジンのレッドゾーンになる。6,500 は仮に決めた値（DR17V にはタコメーターがなく、ターボなしの最高出力は 6,200 回転）。オフだと同じ回転数のまま
- 音楽と混ざって鳴る。音量はエンジン音だけ別に決められるが、スマホの音量を変えると両方変わる
- エンジン音がオンの間は、マップや YouTube Music を前に出しても CAN の接続を切らない

## 中身

- `cpp/engine_player.cpp`: エンジン 1 台。言われた回転数で回して音を返す。アクセルは回転の上がり方から推測（CAN の 0x122 はまだ読めてない）
- `cpp/engine_sound.cpp`: AAudio で再生。1.5 ミリ秒ずつ、15 ミリ秒先まで計算。途切れたら自動で 100 ミリ秒まで増やす。計算が間に合わないエンジンは計算を粗くする
- `cpp/engine-sim`: [engine-sim-linux-can](https://github.com/0xsuk/engine-sim-linux-can) の計算部分だけをコピー。画面の部分は外した
- `compiler.cpp` に修正あり。変速機のないエンジンを読むと前のエンジンの変速機を使って、切り替え後に落ちる
- エンジンのデータは `assets/engine-sim`

## Pixel 9a での結果（2026-12-30）

- 24 種類とも、高回転まで上げて途切れなし
- 遅延は約 30 ミリ秒（スマホのスピーカー。Bluetooth は未測定）
- 読み込みは 1 秒くらい。星型は 6〜8 秒
- 車の CAN につないだ状態、長時間、熱は未確認

## ビルド

NDK 27.2.12479018 と CMake 3.22.1 以上、ninja が必要

PC だけで音を確かめるとき:

```
cmake -S android/app/src/main/cpp -B /tmp/es -DCMAKE_BUILD_TYPE=Release && cmake --build /tmp/es -j
/tmp/es/engine_player_test android/app/src/main/assets/engine-sim <エンジンの .mr> out.wav
```

## エンジンの向き

ダイノで回す前に、セルモーターと同じ向きへ少し押しておく（`EnginePlayer::render`）。止まったまま回し始めると逆回転になり、回転数の表示は同じなのに音がまったく変わる。ホンダの VTEC だけは、もともと逆向きに回るエンジン
