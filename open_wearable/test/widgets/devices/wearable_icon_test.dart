import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:open_earable_flutter/open_earable_flutter.dart';
import 'package:open_wearable/widgets/devices/wearable_icon.dart';

class _TestWearable extends Fake implements Wearable {
  _TestWearable(this.name, {this.assetPath});

  @override
  final String name;
  final String? assetPath;

  @override
  bool hasCapability<T>() => false;

  @override
  String? getWearableIconPath({
    bool darkmode = false,
    WearableIconVariant variant = WearableIconVariant.single,
  }) => assetPath;
}

void main() {
  testWidgets('Galaxy Watch without an SDK asset renders a watch icon',
      (tester) async {
    final wearable = _TestWearable('Galaxy Watch5 Pro (test)');
    expect(WearableIcon.hasIcon(wearable), isTrue);
    await tester.pumpWidget(MaterialApp(
      home: Center(
        child: SizedBox(
          width: 56,
          height: 56,
          child: WearableIcon(
            wearable: wearable,
            initialVariant: WearableIconVariant.single,
          ),
        ),
      ),
    ));
    expect(find.byIcon(Icons.watch), findsOneWidget);
  });

  test('Unrecognized devices without an asset retain their previous behavior',
      () {
    expect(WearableIcon.hasIcon(_TestWearable('Unknown device')), isFalse);
  });

  test('Devices with an SDK asset still report an icon', () {
    expect(
      WearableIcon.hasIcon(_TestWearable('One ring', assetPath: 'ring.png')),
      isTrue,
    );
  });
}
