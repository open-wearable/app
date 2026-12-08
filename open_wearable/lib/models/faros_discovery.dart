import 'dart:typed_data';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:open_earable_flutter/open_earable_flutter.dart';

/// Enumerates provisioned outgoing Windows SPP ports without opening them.
/// These entries share the UI inventory, not the BLE transport.
class FarosDiscovery {
  static const channel = MethodChannel('open_wearable/faros_discovery');
  static final _portPattern = RegExp(r'^COM[1-9][0-9]*$');

  static bool get isSupported =>
      !kIsWeb &&
      FarosWearable.isSupported &&
      !const bool.fromEnvironment('APP_STORE_PREVIEW');

  static String? portFromId(String id) {
    if (!id.startsWith('faros:')) return null;
    final port = id.substring('faros:'.length);
    return _portPattern.hasMatch(port) ? port : null;
  }

  static List<DiscoveredDevice> fromPorts(Iterable<Object?> ports) {
    final unique = <String>{};
    for (final value in ports) {
      if (value is! String) continue;
      final port = value.trim().toUpperCase();
      if (_portPattern.hasMatch(port)) unique.add(port);
    }
    return [
      for (final port in unique)
        DiscoveredDevice(
          id: 'faros:$port',
          name: 'Faros 360 ($port)',
          manufacturerData: Uint8List(0),
          rssi: 0,
          serviceUuids: const [],
        ),
    ];
  }

  static Future<List<DiscoveredDevice>> discover() async {
    if (!isSupported) return const [];
    final ports = await channel
        .invokeListMethod<Object?>('listOutgoingFarosPorts')
        .timeout(const Duration(seconds: 5));
    return fromPorts(ports ?? const []);
  }
}
