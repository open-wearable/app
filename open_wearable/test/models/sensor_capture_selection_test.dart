import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:open_earable_flutter/open_earable_flutter.dart';
import 'package:open_wearable/models/sensor_capture_selection.dart';
import 'package:open_wearable/view_models/sensor_configuration_provider.dart';

class _Config extends SensorConfiguration<SensorConfigurationValue> {
  _Config(String name)
      : super(name: name,
          values: [SensorConfigurationValue(key: 'Off'),
                   SensorConfigurationValue(key: 'On')],
          offValue: SensorConfigurationValue(key: 'Off'));
  @override
  void setConfiguration(SensorConfigurationValue value) {}
}

class _Manager implements SensorConfigurationManager {
  _Manager(this.sensorConfigurations, this.controller);
  @override
  final List<SensorConfiguration> sensorConfigurations;
  final StreamController<Map<SensorConfiguration, SensorConfigurationValue>> controller;
  @override
  Stream<Map<SensorConfiguration, SensorConfigurationValue>> get sensorConfigurationStream =>
      controller.stream;
}

class _Sensor extends Sensor<SensorIntValue> {
  _Sensor(List<SensorConfiguration> related)
      : super(sensorName: 'PPG', chartTitle: 'PPG', shortChartTitle: 'PPG',
          relatedConfigurations: related);
  @override
  List<String> get axisNames => ['x'];
  @override
  List<String> get axisUnits => ['raw'];
  @override
  Stream<SensorIntValue> get sensorStream => const Stream<SensorIntValue>.empty();
}

void main() {
  test('Faros-like fixed sensor remains recordable without configuration', () {
    expect(isSensorStreamSelected(sensor: _Sensor([])), isTrue);
  });

  test('Watch group and BLE route are both required', () async {
    final group = _Config('Continuous sensors');
    final route = _Config('PPG BLE output');
    final controller = StreamController<Map<SensorConfiguration, SensorConfigurationValue>>.broadcast();
    final provider = SensorConfigurationProvider(
      sensorConfigurationManager: _Manager([group, route], controller));
    final sensor = _Sensor([group, route]);
    await Future<void>.delayed(const Duration(milliseconds: 10));
    expect(isSensorStreamSelected(sensor: sensor, configurationProvider: provider), isTrue);
    controller.add({group: group.values.last, route: route.values.last});
    await Future<void>.delayed(Duration.zero);
    expect(isSensorStreamSelected(sensor: sensor, configurationProvider: provider), isTrue);
    controller.add({group: group.offValue!, route: route.values.last});
    await Future<void>.delayed(Duration.zero);
    expect(isSensorStreamSelected(sensor: sensor, configurationProvider: provider), isFalse);
    controller.add({group: group.values.last, route: route.offValue!});
    await Future<void>.delayed(Duration.zero);
    expect(isSensorStreamSelected(sensor: sensor, configurationProvider: provider), isFalse);
    provider.dispose();
    await controller.close();
  });
}
