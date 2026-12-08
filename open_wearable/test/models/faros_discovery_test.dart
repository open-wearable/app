import 'package:flutter_test/flutter_test.dart';
import 'package:open_earable_flutter/open_earable_flutter.dart';
import 'package:open_wearable/models/faros_discovery.dart';
import 'package:open_wearable/models/wearable_connector.dart';

class _TestConnector extends WearableConnector {
  String? selectedPort;

  @override
  Future<Wearable> connectFaros(String port) async {
    selectedPort = port;
    throw StateError('Synthetic SPP failure');
  }
}

void main() {
  test('Faros discovery normalizes and deduplicates valid COM ports', () {
    final devices = FarosDiscovery.fromPorts([
      'COM12', 'com12', ' COM5 ', 'COM0', 'COM-1', 'ttyUSB0', null, 3,
    ]);
    expect(devices.map((device) => device.id), ['faros:COM12', 'faros:COM5']);
    expect(devices.first.name, 'Faros 360 (COM12)');
    expect(FarosDiscovery.portFromId('faros:COM12'), 'COM12');
    expect(FarosDiscovery.portFromId('faros:COM0'), isNull);
    expect(FarosDiscovery.portFromId('aa:bb:cc:dd:ee:ff'), isNull);
  });

  test('The shared connector routes discovered Faros directly to SPP', () async {
    final connector = _TestConnector();
    final device = FarosDiscovery.fromPorts(['COM12']).single;
    await expectLater(connector.connect(device), throwsStateError);
    expect(connector.selectedPort, 'COM12');
  });
}
