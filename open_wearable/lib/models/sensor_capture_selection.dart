import 'package:open_earable_flutter/open_earable_flutter.dart';
import 'package:open_wearable/view_models/sensor_configuration_provider.dart';

/// True unless an applied hardware report explicitly disables this sensor's
/// PC stream. Never hide data merely because status is pending or unavailable.
/// A sensor may require multiple controls (Watch group AND per-channel route).
bool isSensorStreamSelected({
  required Sensor sensor,
  SensorConfigurationProvider? configurationProvider,
}) {
  if (configurationProvider == null) return true;
  for (final config in sensor.relatedConfigurations) {
    final actual = configurationProvider.getLastReportedConfigurationValue(config);
    if (actual == null) continue;
    if (actual is ConfigurableSensorConfigurationValue) {
      // OE and Ring use an explicit BLE Stream Data target.
      if (!actual.options.any((option) => option is StreamSensorConfigOption)) {
        return false;
      }
    } else if (config.offValue != null &&
        actual.key == config.offValue!.key) {
      return false;
    }
  }
  return true;
}
