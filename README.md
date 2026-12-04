# TouchShare

Send any file between Android devices by touching them together - no NFC chip needed.

**Custom NFC** = BLE proximity (RSSI) + accelerometer tap sync + 19 kHz ultrasound.

## How a transfer works (Xender-style, Bluetooth replaces the QR code)
1. Touch -> receiver opens a Bluetooth LE (L2CAP) control link to the sender.
2. Sender shows its offer; receiver accepts.
3. Sender builds a Wi-Fi network and sends its REAL name/password over the Bluetooth link:
   - 0: already on the same Wi-Fi / hotspot -> connects with no prompt
   - 1: Android local-only hotspot (receiver gets one "Connect" prompt)
   - 2: Wi-Fi Direct group (own 2.4 GHz group, retries, peer discovery)
   - 3: guided step: both phones on one Wi-Fi, or one phone's hotspot joined from the other (app shows the steps)
4. Receiver joins and connects to the sender's local TCP server (one-time token).
5. Files stream over TCP (64 KB chunks, CRC32 + ack per file). If both Wi-Fi methods fail, files go over Bluetooth.

Technical details are only in the in-app "Troubleshooting log" (copy button).

## Build
Push to GitHub -> Actions -> "Build TouchShare APK" -> artifact `touchshare-apk`. Requires Android 10+.

## Known limits
- No resume after an interrupted transfer. Keep both screens on (the app keeps them on during a transfer).
