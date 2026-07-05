# CAN RPM Decode Notes

## Confirmed RPM Candidates

The RPM signal is present on both `0x124` and `0x13F`.

Both use the same decode formula:

```text
rpm = ((data[1] << 8) | data[2]) / 4
```

This matches the common OBD-II PID 0C style scale: big-endian 16-bit raw value with `0.25 rpm/bit` resolution.

## CAN ID 0x124

Payload length is 8 bytes.

Use bytes 1 and 2 as a big-endian 16-bit raw value:

```text
data: 00 0C 93 00 00 00 26 00
raw:  0x0C93 = 3219
rpm:  3219 / 4 = 804.75 rpm
```

Observed examples:

```text
idle:     00 0D AC 00 00 00 26 00 -> 0x0DAC / 4 = 875 rpm
~3000rpm: 00 32 6A 00 00 00 24 00 -> 0x326A / 4 = 3226.5 rpm
```

## CAN ID 0x13F

Payload length is 4 bytes.

Use bytes 1 and 2 as a big-endian 16-bit raw value:

```text
data: 00 0C A5 00
raw:  0x0CA5 = 3237
rpm:  3237 / 4 = 809.25 rpm
```

Observed examples:

```text
idle:     00 0D BA 00 -> 0x0DBA / 4 = 878.5 rpm
~3000rpm: 00 32 4A 00 -> 0x324A / 4 = 3218.5 rpm
```

## Relationship Between 0x124 And 0x13F

Both IDs track RPM closely and naturally.

`0x124` and `0x13F` differ by a small amount, likely due to update timing, filtering, rounding, or separate ECU-originated representations.

Current idle sample:

```text
0x124: 00 0C 93 00 00 00 26 00 -> 804.75 rpm
0x13F: 00 0C A5 00             -> 809.25 rpm
```

## 0x120 Notes

`0x120` was the initial target, but its direct 16-bit interpretations do not track RPM cleanly.

Observed idle-like sample:

```text
00 03 22 03 2B 02 00 00
```

Observed higher-rpm sample:

```text
00 03 20 03 14 03 00 00
```

`data[5]` on `0x120` is a rolling counter cycling `00 -> 01 -> 02 -> 03`.

`data[4]` changes inversely with RPM-like behavior, but the calibrated relationship is less clean than `0x124` / `0x13F`. Treat `0x120` as non-primary unless later evidence requires it.

## Recommended Implementation

Prefer `0x124` as the primary RPM source:

```python
def rpm_from_0x124(data):
    return ((data[1] << 8) | data[2]) / 4
```

Use `0x13F` as a cross-check or fallback:

```python
def rpm_from_0x13f(data):
    return ((data[1] << 8) | data[2]) / 4
```

## 起動手順

USB-CANアダプタを挿し直した後は、この手順で `can0` を作ってからWeb UIを起動する。

1. `lsusb` で MCS CANable2 を見つける:

```bash
lsusb
```

2. `can0` がまだ存在しないことを確認する:

```bash
ip link show can0
```

期待する出力:

```text
Device "can0" does not exist.
```

3. CANable2 のシリアルデバイスパスを確認する:

```bash
readlink -f /dev/serial/by-id/*CANable2* 2>/dev/null
```

`/dev/ttyACM*` のどれかが表示される。例:

```text
/dev/ttyACM0
```

4. `slcand` で `can0` を作る。前のコマンドで出た `/dev/ttyACM*` を使う:

```bash
sudo slcand -o -c -s6 /dev/ttyACM0 can0
```

5. `can0` を up する:

```bash
sudo ip link set up can0
```

6. `can0` が作られたことを確認する:

```bash
ip link show can0
```

7. RPMフレームが見えていることを確認する:

```bash
candump can0,124:7ff can0,13F:7ff
```

期待する例:

```text
can0  124  [8]  00 0C 93 00 00 00 26 00
can0  13F  [4]  00 0C A5 00
```

8. Web UIサーバを起動する:

```bash
python3 /home/null/opencode/rpm_tach_server.py
```

9. UIを開く:

```text
http://127.0.0.1:8080/
```

同じネットワーク上の別端末から見る場合は、このマシンのLAN IPを使う:

```text
http://<machine-ip>:8080/
```

10. `8080` ポートが既に使われている場合は、古いサーバを止めてから再起動する:

```bash
fuser -k 8080/tcp
python3 /home/null/opencode/rpm_tach_server.py
```

11. デコード済みデータをAPIで確認する:

```text
http://127.0.0.1:8080/api/rpm
```
