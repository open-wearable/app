#include "faros_discovery.h"

#include <windows.h>
#include <bluetoothapis.h>
#include <setupapi.h>

#include <flutter/method_channel.h>
#include <flutter/standard_method_codec.h>

#include <algorithm>
#include <cwctype>
#include <exception>
#include <regex>
#include <set>
#include <string>

namespace {

// Ports device setup class (Microsoft GUID_DEVCLASS_PORTS).
constexpr GUID kPortsClass = {
    0x4d36e978, 0xe325, 0x11ce, {0xbf, 0xc1, 0x08, 0x00, 0x2b, 0xe1, 0x03, 0x18}};

std::set<ULONGLONG> KnownFarosAddresses() {
  BLUETOOTH_DEVICE_SEARCH_PARAMS search{};
  search.dwSize = sizeof(search);
  search.fReturnAuthenticated = TRUE;
  search.fReturnRemembered = TRUE;
  search.fReturnConnected = TRUE;
  // Cached enumeration only: no blocking radio inquiry.
  search.fIssueInquiry = FALSE;
  BLUETOOTH_DEVICE_INFO info{};
  info.dwSize = sizeof(info);
  std::set<ULONGLONG> addresses;
  const auto find = BluetoothFindFirstDevice(&search, &info);
  if (!find) return addresses;
  do {
    std::wstring name(info.szName);
    std::transform(name.begin(), name.end(), name.begin(),
                   [](wchar_t c) { return static_cast<wchar_t>(std::towlower(c)); });
    if ((info.fAuthenticated || info.fRemembered || info.fConnected) &&
        name.find(L"faros") != std::wstring::npos) {
      addresses.insert(info.Address.ullLong);
    }
    info.dwSize = sizeof(info);
  } while (BluetoothFindNextDevice(find, &info));
  BluetoothFindDeviceClose(find);
  return addresses;
}

flutter::EncodableList ListOutgoingFarosPorts() {
  const auto addresses = KnownFarosAddresses();
  flutter::EncodableList result;
  if (addresses.empty()) return result;

  // Microsoft BTHENUM SPP instance IDs include the remote address in the
  // final component. All-zero remote addresses denote incoming ports.
  static const std::wregex spp_instance(
      LR"(^BTHENUM\\\{00001101-0000-1000-8000-00805F9B34FB\}[^\\]*\\[^\\]*&([0-9A-F]{12})_[0-9A-F]+$)",
      std::regex_constants::icase);
  static const std::wregex port_pattern(L"COM[1-9][0-9]*",
                                       std::regex_constants::icase);
  const auto devices =
      SetupDiGetClassDevsW(&kPortsClass, nullptr, nullptr, DIGCF_PRESENT);
  if (devices == INVALID_HANDLE_VALUE) return result;

  std::set<std::string> ports;
  SP_DEVINFO_DATA info{};
  info.cbSize = sizeof(info);
  for (DWORD i = 0; SetupDiEnumDeviceInfo(devices, i, &info); ++i) {
    wchar_t instance_id[512]{};
    if (!SetupDiGetDeviceInstanceIdW(devices, &info, instance_id,
                                    ARRAYSIZE(instance_id), nullptr)) {
      continue;
    }
    const std::wstring instance(instance_id);
    std::wsmatch match;
    if (!std::regex_match(instance, match, spp_instance)) continue;
    const auto address = std::stoull(match[1].str(), nullptr, 16);
    if (!address || addresses.count(address) == 0) continue;

    const auto key = SetupDiOpenDevRegKey(
        devices, &info, DICS_FLAG_GLOBAL, 0, DIREG_DEV, KEY_QUERY_VALUE);
    if (key == INVALID_HANDLE_VALUE) continue;
    wchar_t buffer[32]{};
    DWORD size = sizeof(buffer);
    DWORD type = 0;
    const auto status = RegQueryValueExW(
        key, L"PortName", nullptr, &type,
        reinterpret_cast<LPBYTE>(buffer), &size);
    RegCloseKey(key);
    if (status != ERROR_SUCCESS || type != REG_SZ ||
        size >= sizeof(buffer)) continue;
    const std::wstring port(buffer);
    if (!std::regex_match(port, port_pattern)) continue;
    std::string ascii;
    for (wchar_t c : port) {
      ascii.push_back(static_cast<char>(std::towupper(c)));
    }
    ports.insert(ascii);
  }
  SetupDiDestroyDeviceInfoList(devices);
  for (const auto& port : ports) result.emplace_back(port);
  return result;
}
}  // namespace

void RegisterFarosDiscovery(flutter::BinaryMessenger* messenger) {
  flutter::MethodChannel<flutter::EncodableValue> channel(
      messenger, "open_wearable/faros_discovery",
      &flutter::StandardMethodCodec::GetInstance());
  channel.SetMethodCallHandler([](const auto& call, auto result) {
    if (call.method_name() != "listOutgoingFarosPorts") {
      result->NotImplemented();
      return;
    }
    try {
      result->Success(flutter::EncodableValue(ListOutgoingFarosPorts()));
    } catch (const std::exception&) {
      result->Error("faros_discovery_failed", "Unable to enumerate SPP ports.");
    }
  });
}
