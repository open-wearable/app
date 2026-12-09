# DCES Galaxy Watch companion (research prototype)

This directory contains a source distribution adapting the open-source [TbWatchSensors](https://github.com/takyonxxx/TbWatchSensors) GATT protocol, pinned to `6e796a8adbebf0dcecf774c296df8a746935c0dc`. Its MIT license and copyright remain with the source. The initial checked edits from prepare.py are applied to the source files in this directory. The script is historical provenance only; subsequent fixes are maintained directly in the source files. No Samsung SDK binary is distributed here. The Gradle 8.7 wrapper JAR is sourced from the official Gradle v8.7.0 release source tree (Apache-2.0).

## Build and installation

1. Open this `watch_companion` directory as an Android Studio project. Use Android SDK 34 and JDK 17 with the included Gradle 8.7 wrapper.
2. Obtain Samsung Health Sensor SDK **1.4.1** using [Samsung's official process](https://developer.samsung.com/health/sensor/process.html). Copy the authorized AAR to `watch/libs/samsung-health-sensor-api-1.4.1.aar`. Do not commit the AAR.
3. Build the `watch` module from this directory: `./gradlew :watch:assembleDebug` (Windows: `gradlew.bat :watch:assembleDebug`). APK: `watch/build/outputs/apk/debug/watch-debug.apk`.
4. Enable Samsung Health Sensor Service developer mode for research/debugging according to Samsung's docs. Use Android Studio or ADB over Wi-Fi to install the APK on the watch. Grant body-sensor, physical activity and Bluetooth permissions. Stop Heart for Bluetooth during this test.
5. Launch OpenWearables DCES on the watch. The debug build permits an unbonded BLE connection for controlled local tests only; traffic may be unencrypted and a nearby central may access the data. Release builds still require bonding and encrypted control/CCCD access. Both accept one subscribed research client; unrelated system BLE links, including the phone, do not claim the session. Stop the debug service after testing, and do not use it for participant sessions or sensitive recordings. Wi-Fi ADB pairing is unrelated to BLE pairing.
6. Connect through OpenWearables. In Sensors / Configuration choose Continuous sensors (group) On, and enable the desired BLE output rows. The default routing is PPG, HR/IBI, accelerometer and gyro. For ECG, select On in the separate on-demand row and hold the watch electrode as required. The request times out after 30 seconds; Samsung warns that concurrent continuous measurements may be invalid during ECG.

## Protocol details

Existing service 7b1d0001-1234-4567-8900-1a2b3c4d5e6f. Upstream packet layouts with corrected ECG length 28 bytes. DCES status extension uses high 16 bits of reserved word at offset 12 = 0x4443, low byte = routing mask. Commands 0x30+bit / 0x40+bit enable / disable individual BLE outputs: 0 PPG, 1 HR/IBI, 2 ACC, 3 temperature, 4 gyro, 5 magnetometer, 6 barometer, 7 light. Start/stop continuous acquisition remains 0x01/0x02. ECG start/cancel 0x10/0x1f. Status request 0x20. The SDK detects the extension from a real status packet, not device name.

Individual toggles control transmitted channels, **not individual physical tracker power or sampling rate**. Samsung tracker rates are fixed by the API; no arbitrary Hz selectors. Raw ECG requires a negotiated ATT MTU >=31 and on-demand electrode contact. GPS, EDA, BIA, SpO2 and sweat are outside this first DCES profile. HR/IBI packet carries at most one valid IBI, not a complete beat series.

The research patch uses Samsung DataPoint timestamps (milliseconds, native clock origin not assumed) and Android SensorEvent timestamps (elapsed nanoseconds converted to milliseconds), truncated to the low 32 bits by the upstream wire format. The original unmodified bridge uses callback arrival time. Do not compare these timestamps across clock domains or with the Faros until the native origin, rollover, sample spacing, losses, and synchronization are qualified. ECG lead status is retained across each SDK batch instead of discarding samples where only ECG_MV is supplied.

## Verification status

The prior build (0.1.0) was installed and transferred Android gyro, magnetometer, barometer and light on Watch5 Pro, but intermittent CCCD encryption errors and missing Samsung tracker samples remained. Version 0.1.1 corrects the GATT session lifecycle, serializes notifications and counts transport drops, checks Samsung tracker capabilities and requests physical activity permission. It retains the existing wire protocol. Windows CI validates the receiver; the proprietary AAR is not available in CI, so actual Wear OS compilation and repeated reconnection, PPG/HR/ACC/TEMP/ECG acquisition, screen-off delivery, timing and Recorder export still require validation on the watch. Do not use for participant sessions or as a medical device.
