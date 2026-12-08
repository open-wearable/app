# DCES — Faros 360 on Windows

Scope: fixed verified mode-7 configuration wba14101110, one ECG channel,
250 Hz, 1 µV/count. The SDK is pinned in the app pubspec. No Python subprocess,
proprietary SDK, device settings writes, or clock synchronization.

## Build and run

Use **native Windows**, not WSL. Flutter's Windows desktop tooling requires
Visual Studio with Desktop development with C++ (check flutter doctor -v).
From the checkout's open_wearable directory:

    flutter pub get
    flutter run -d windows

Do not enable APP_STORE_PREVIEW. The lockfile SDK git source was updated
to the pinned commit; dependency resolution still needs verification.

## Acquisition

1. Close faros_live.py or any other serial client. The Faros must already be
   paired, in Online mode, with the verified configuration.
2. Open Devices > Connect Devices and select Scan Again. On Windows the app
   enumerates present SPP ports and matches nonzero remote addresses to cached
   Bluetooth Classic devices whose name contains Faros. Turn off the name filter
   (or set it to Faros) if needed. No port is opened or probed during discovery.
3. Select Connect next to Faros 360 (COMx). The existing SPP transport opens
   the selected outgoing port; connection succeeds only after a CRC-valid ECG frame.
   If absent, pair the Faros in Windows and provision an outgoing SPP COM port.
   This is local inventory discovery, not an over-the-air Classic inquiry or pairing.
   An inventoried port is not proof the device is powered on or reachable.
4. Open Sensors > live data. The ECG sensor is part of the existing live view.
   It streams while connected; no arbitrary configuration choices are exposed.
5. Use the existing Sensors Recorder to start and stop a recording. The ECG
   CSV includes raw count, microvolts, packet counter, sample index, session and
   host reception timestamps, segment and cumulative quality counters.
6. Stop Recorder, then disconnect Faros. Check warnings about missing stop
   ACK or silence. Other BLE devices use their existing connection path.

The generic timestamp column is nominal relative µs since the first valid
packet of a Faros connection, not epoch time or device acquisition time.
Native read completion times are separate. One read may contain several
frames. On loss/reorder the graph clears; the CSV preserves the segment and
counters. Reconnection creates a fresh CSV in an ongoing recording.

See the SDK doc/FAROS_MODE7.md for exact timing semantics and protocol details.
Do not use timestamps alone as evidence of synchronized ECG/PPG.

## Acceptance checks (not executed on physical Windows hardware)

- Baseline Windows build and application startup.
- Connect/disconnect twice; confirm real ECG and counters.
- Record for 60 s and inspect ECG count (~15,000 samples nominal, not a fixed
  pass threshold), raw units, packet indices, timing metadata and gaps.
- Connect OpenEarable while Faros streams; record both with existing Recorder.
- Test intentional interruption, repeated reconnect, and >=10 min acquisition.
- Compare counts and signal to independent EDF where available; do not assume
  simultaneous EDF/streaming or absolute synchronization.

Do not upload physiological data, hardware serial numbers, or private logs.
Native COM driver compatibility, Windows build, coexistence, prolonged
stability, EDF simultaneity and synchronization remain unverified.
