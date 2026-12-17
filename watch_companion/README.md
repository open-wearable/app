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

## Debug build 0.1.2: standalone acquisition diagnostics

No change to the Windows SDK, GATT service, packet layout or BLE security policy. On the watch, scroll down to Diagnostics and open Controls, Sensor readings or Capabilities. Select any combination of PPG, HR/IBI, ACC and TEMP before acquisition. Start local runs the chosen Samsung trackers and the existing four Android streams for at most 180 seconds, without a PC connection. Stop local ends the test. PPG GREEN/RED/IR single-channel choices are local tests: missing channels are displayed as null and are not fabricated for the three-channel wire format. Starting PC acquisition ends a local test, uses RGB and preserves the selected Samsung tracker mask. Select All trackers to return to the default configuration. ECG is an explicit 30-second test; follow Samsung electrode instructions. Stop continuous acquisition first for local ECG testing.

For each implemented stream the screen shows raw sample count, queued count, Android notification completion count (not proof of PC receipt), rejection and queue-drop counts, last raw fields/statuses, status histograms, age, numeric minima/maxima and amplitude since Clear. HR displays the entire IBI and IBI_STATUS lists locally; the existing PC protocol still carries at most one valid IBI per packet. Sensor inventory lists all tracker types the Samsung service reports and the Android hardware sensors. Listing a capability does not mean it is licensed or successfully sampled. Local PPG and skin-temperature on-demand probes and SpO2 are available for up to 30 seconds; they are diagnostic-only and do not extend the PC protocol. Stop continuous acquisition and keep the watch application in the foreground during these tests. BIA/MF-BIA need a user profile, EDA and MF-BIA require newer watches, and sweat loss needs a workout context; these remain inventory only. Unsupported and permission errors are visible; no invalid physiological samples are promoted to valid values.

Filter Logcat with tag:WatchDiagnostics for five-second summaries while the diagnostic state changes; tag:SamsungSensorBridge and tag:SensorGattServer for lifecycle events. Debug-only reports are stored in the app-private files/sensor-diagnostics.txt and one rotated .old file (512 KiB each, plus one final summary). Retrieve via an authorized ADB connection:
```
adb shell run-as com.tbiliyor.watchsensors.dces cat files/sensor-diagnostics.txt
```
The report contains personal raw sensor values; use only for controlled personal tests, clear it on the watch when finished and do not share participant recordings. Release builds do not enable diagnostic controls or report logging. Reports are summaries, not a full-rate recording. Actual Android build and hardware acquisition must still be verified with the locally licensed AAR.

The diagnostic counter/range/status core has a standalone JVM regression check, requiring no Samsung or Android SDK:
```
kotlinc watch/src/main/java/tb/sw/DiagnosticCounters.kt tests/DiagnosticCountersCheck.kt -include-runtime -d checks.jar
java -jar checks.jar
```

## Per-sensor control (DCES 0.1.3)

The Windows PC now exposes each available watch sensor through the same
configurable **Live stream to phone** target used by One Ring. There is NO
user-facing **Continuous sensors (group)** switch. Select a sensor target,
then Apply Profiles. The first enabled target starts continuous capture
automatically; the last disabled target stops it. A disabled Samsung
PPG/HR/accelerometer/temperature target stops the physical tracker, and
disabled Android gyroscope/magnetometer/pressure/light outputs are not
registered. ECG remains separately on demand.

The documented fixed *native* Samsung continuous rates are PPG 25 Hz,
HR/IBI 1 Hz, accelerometer 25 Hz. The PC displays a single fixed nominal
rate for these streams, like One Ring; this is NOT a command to set the
Samsung physical sampling frequency. For skin temperature and Android
sensors, the app does not promise a numeric hardware rate and explicitly
labels the rate as device-controlled. Actual rates are audited from CSV.
Sensor availability, permissions and HR validity still depend on Samsung
and on correct watch placement.

Unlike OpenEarable earbuds, the watch has no SD-card recorder integration
in the existing bridge. The Ring also exposes only its BLE Live stream
target. **Record to SD card is intentionally not exposed on the watch**:
the PC Recorder is the supported capture target and must be started
separately. Do not equate opening a stream with saving it.

This companion must be installed with the corresponding PC SDK version;
older 0.1.2 companions need the previous manual group switch and are
rejected by the new SDK. The research GATT UUIDs, packet encodings and
BLE security implementation are unchanged.
