import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:open_earable_flutter/open_earable_flutter.dart';
import 'package:open_wearable/models/wearable_connector.dart';
import 'package:open_wearable/view_models/wearables_provider.dart';
import 'package:open_wearable/widgets/devices/faros_connect_card.dart';
import 'package:provider/provider.dart';

class _TestConnector extends WearableConnector {
  String? selectedPort;

  @override
  Future<Wearable> connectFaros(String port) async {
    selectedPort = port;
    throw StateError('Synthetic transport failure');
  }
}

void main() {
  testWidgets('Faros card routes a selected COM port and surfaces errors',
      (tester) async {
    final connector = _TestConnector();
    final provider = WearablesProvider();
    await tester.pumpWidget(
      MultiProvider(
        providers: [
          Provider<WearableConnector>.value(value: connector),
          ChangeNotifierProvider<WearablesProvider>.value(value: provider),
        ],
        child: const MaterialApp(home: Scaffold(body: FarosConnectCard())),
      ),
    );

    await tester.enterText(find.byType(TextField), 'COM12');
    await tester.tap(find.text('Connect Faros'));
    await tester.pump();
    expect(connector.selectedPort, 'COM12');
    expect(find.textContaining('Synthetic transport failure'), findsOneWidget);

    await tester.pumpWidget(const SizedBox.shrink());
    provider.dispose();
  });
}
