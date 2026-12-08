# DCES Galaxy Watch companion (research prototype)

This branch integrates the open-source [TbWatchSensors](https://github.com/takyonxxx/TbWatchSensors) GATT protocol, pinned to `6e796a8adbebf0dcecf774c296df8a746935c0dc`. Its MIT license and copyright remain with the source. The preparation script applies checked edits to a separate checkout; it does not redistribute the Samsung SDK or modify upstream.

## Build and installation

1. Install Android Studio / JDK 17 / Android SDK 34 and Python 3. From this repository root run `python watch_companion/prepare.py ../dces-watch-companion`.
2. Obtain Samsung Health Sensor SDK **1.4.1** using [Samsung's official process](https://developer.samsung.com/health/sensor/process.html). Place the authorized AAR at `../dces-watch-companion/watch/libs/samsung-health-sensor-api-1.4.1.aar`. Do not commit the AAR.
3. Review the diff and build from the companion checkout: `./gradlew :watch:assembleDebug` (Windows: `gradlew.bat :watch:assembleDebug`). APK: `watch/build/outputs/apk/debug/watch-debug.apk`.
4. Enable Samsung Health Sensor Service developer mode for research/debugging according to Samsung's docs. Use Android Studio or ADB over Wi-Fi to install the APK on the watch. Grant body-sensor and Bluetooth permissions. Stop Heart for Bluetooth during this test.
5. Launch OpenWearables DCES on the watch. Pair/bond the watch and Windows host before the GATT subscription; the research bridge requests encrypted control/CCCD access and accepts one central. Do not use for participant sessions until security and data continuity have been qualified.
6. Connect through OpenWearables. In Sensors / Configuration choose Continuous sensors (group) On, and enable the desired BLE output rows. The default routing is PPG, HR/IBI, accelerometer and gyro. For ECG, select On in the separate on-demand row and hold the watch electrode as required. The request times out after 35 seconds.

## Protocol details

Existing service 7b1d0001-1234-4567-8900-1a2b3c4d5e6f. Upstream packet layouts with corrected ECG length 28 bytes. DCES status extension uses high 16 bits of reserved word at offset 12 = 0x4443, low byte = routing mask. Commands 0x30+bit / 0x40+bit enable / disable individual BLE outputs: 0 PPG, 1 HR/IBI, 2 ACC, 3 temperature, 4 gyro, 5 magnetometer, 6 barometer, 7 light. Start/stop continuous acquisition remains 0x01/0x02. ECG start/cancel 0x10/0x1f. Status request 0x20. The SDK detects the extension from a real status packet, not device name.

Individual toggles control transmitted channels, **not individual physical tracker power or sampling rate**. Samsung tracker rates are fixed by the API; no arbitrary Hz selectors. Raw ECG requires a negotiated ATT MTU >=31 and on-demand electrode contact. GPS, EDA, BIA, SpO2 and sweat are outside this first DCES profile. HR/IBI packet carries at most one valid IBI, not a complete beat series.

The research patch uses Samsung DataPoint timestamps (milliseconds, native clock origin not assumed) and Android SensorEvent timestamps (elapsed nanoseconds converted to milliseconds), truncated to the low 32 bits by the upstream wire format. The original unmodified bridge uses callback arrival time. Do not compare these timestamps across clock domains or with the Faros until the native origin, rollover, sample spacing, losses, and synchronization are qualified. ECG lead status is retained across each SDK batch instead of discarding samples where only ECG_MV is supplied.

## Verification status

Source anchors checked against pinned upstream; SDK and Android builds not executed here. Compatibility with Watch5 Pro, Samsung Health Sensor Service version, developer mode, simultaneous PPG/HR, screen-off streaming, encrypted GATT connection, ECG throughput and Recorder export are NOT yet proven. Do not use as a medical device.
