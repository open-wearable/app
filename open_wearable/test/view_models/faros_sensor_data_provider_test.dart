import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:open_earable_flutter/open_earable_flutter.dart';
import 'package:open_wearable/models/sensor_streams.dart';
import 'package:open_wearable/view_models/sensor_data_provider.dart';

class _TestWearable extends Wearable {
  _TestWearable()
      : super(name: 'Synthetic ECG', disconnectNotifier: WearableDisconnectNotifier());

  @override
  String get deviceId => 'synthetic-ecg';

  @override
  Future<void> disconnect() async {}
}

class _TestSensor extends Sensor<FarosEcgValue> {
  const _TestSensor(this.sensorStream)
      : super(
          sensorName: 'ECG',
          chartTitle: 'ECG',
          shortChartTitle: 'ECG',
          timestampExponent: -6,
        );

  @override
  final Stream<FarosEcgValue> sensorStream;

  @override
  List<String> get axisNames => const ['ECG_uV'];

  @override
  List<String> get axisUnits => const ['µV'];
}

FarosEcgValue value(int sample, int segment) => FarosEcgValue(
      rawCount: sample,
      nominalSampleIndex: sample,
      sessionStartUnixUs: 1000000,
      packetCounter: 1 + segment,
      sampleIndexInPacket: sample % 50,
      continuitySegment: segment,
      receivedUnixUs: 1200000,
      receivedMonotonicUs: 200000,
      badCrc: 0,
      lostPackets: segment,
      discontinuities: segment,
    );

void main() {
  testWidgets('ECG graph buffer does not bridge discontinuities',
      (tester) async {
    final stream = StreamController<FarosEcgValue>.broadcast();
    final wearable = _TestWearable();
    final sensor = _TestSensor(stream.stream);
    final provider = SensorDataProvider(wearable: wearable, sensor: sensor);
    try {
      stream.add(value(1, 0));
      stream.add(value(2, 0));
      await tester.pump();
      expect(provider.sensorValues.length, 2);

      stream.add(value(100, 1));
      await tester.pump();
      expect(provider.sensorValues.length, 1);
      expect(
        (provider.sensorValues.single as FarosEcgValue).continuitySegment,
        1,
      );
    } finally {
      provider.dispose();
      SensorStreams.clearForSensor(wearable: wearable, sensor: sensor);
      await stream.close();
    }
  });
}
