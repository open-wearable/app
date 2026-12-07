import 'dart:async';

import 'package:flutter/material.dart';
import 'package:open_earable_flutter/open_earable_flutter.dart';
import 'package:open_wearable/models/wearable_connector.dart';
import 'package:open_wearable/view_models/wearables_provider.dart' show WearablesProvider;
import 'package:provider/provider.dart';

/// Explicitly select a paired Windows outgoing Bluetooth COM port.
/// No BLE scan, automatic serial-port probing, or device configuration writes.
class FarosConnectCard extends StatefulWidget {
  const FarosConnectCard({super.key});

  @override
  State<FarosConnectCard> createState() => _FarosConnectCardState();
}

class _FarosConnectCardState extends State<FarosConnectCard> {
  final _port = TextEditingController(text: 'COM5');
  late final WearableConnector _connector;
  StreamSubscription<WearableEvent>? _events;
  Timer? _statsTimer;
  bool _busy = false;
  String? _message;

  @override
  void initState() {
    super.initState();
    _connector = context.read<WearableConnector>();
    _events = _connector.events.listen((event) {
      if (!mounted || event is! WearableDisconnectedEvent) return;
      final device = event.wearable;
      if (device is FarosWearable) {
        final message = [device.failure, device.stopWarning]
            .whereType<String>()
            .join(' ');
        if (message.isNotEmpty) {
          setState(() => _message = message);
        }
      }
    });
    _statsTimer = Timer.periodic(const Duration(seconds: 1), (_) {
      if (mounted &&
          context.read<WearablesProvider>().wearables.any(
                (device) => device is FarosWearable,
              )) {
        setState(() {});
      }
    });
  }

  Future<void> _run(Future<void> Function() operation) async {
    if (_busy) return;
    setState(() {
      _busy = true;
      _message = null;
    });
    try {
      await operation();
    } catch (error) {
      if (mounted) setState(() => _message = error.toString());
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _connect() => _run(() async {
        await _connector.connectFaros(_port.text);
      });

  Future<void> _disconnect(FarosWearable device) => _run(() async {
        await device.disconnect();
        if (mounted && device.stopWarning != null) {
          setState(() => _message = device.stopWarning);
        }
      });

  @override
  void dispose() {
    _statsTimer?.cancel();
    unawaited(_events?.cancel());
    _port.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final devices = context
        .watch<WearablesProvider>()
        .wearables
        .whereType<FarosWearable>()
        .toList();
    return Card(
      margin: const EdgeInsets.only(bottom: 12),
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Text(
              'Bittium Faros 360',
              style: Theme.of(context).textTheme.titleMedium,
            ),
            const SizedBox(height: 4),
            const Text(
              'Windows Bluetooth Classic SPP • ECG 250 Hz, 1 channel. '
              'Pair in Windows, close other serial viewers, then select '
              'the outgoing COM port. Recording uses the Sensors Recorder.',
            ),
            const SizedBox(height: 12),
            TextField(
              controller: _port,
              enabled: !_busy,
              decoration: const InputDecoration(
                labelText: 'Outgoing COM port',
                border: OutlineInputBorder(),
              ),
              onSubmitted: (_) => unawaited(_connect()),
            ),
            const SizedBox(height: 8),
            FilledButton.icon(
              onPressed: _busy ? null : _connect,
              icon: _busy
                  ? const SizedBox(
                      width: 18,
                      height: 18,
                      child: CircularProgressIndicator(strokeWidth: 2),
                    )
                  : const Icon(Icons.monitor_heart_outlined),
              label: Text(_busy ? 'Working…' : 'Connect Faros'),
            ),
            for (final device in devices)
              ListTile(
                contentPadding: EdgeInsets.zero,
                title: Text(device.name),
                subtitle: Text(
                  'Valid packets: ${device.packets} • '
                  'CRC candidates: ${device.badCrc}\n'
                  'Estimated missing: ${device.lostPackets} • '
                  'Discontinuities: ${device.discontinuities}',
                ),
                trailing: TextButton(
                  onPressed: _busy ? null : () => _disconnect(device),
                  child: const Text('Disconnect'),
                ),
              ),
            if (_message != null)
              Padding(
                padding: const EdgeInsets.only(top: 8),
                child: SelectableText(
                  _message!,
                  style: TextStyle(color: Theme.of(context).colorScheme.error),
                ),
              ),
            const SizedBox(height: 4),
            Text(
              'ECG time is nominal and relative; not synchronized '
              'to the Faros clock or other wearables.',
              style: Theme.of(context).textTheme.bodySmall,
            ),
          ],
        ),
      ),
    );
  }
}
