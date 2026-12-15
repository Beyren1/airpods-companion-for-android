// Windows 11 x64. Request a reconnect on the paired stereo audio filter only.
#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <windows.h>
#include <mmdeviceapi.h>
#include <devicetopology.h>
#include <initguid.h>
#include <functiondiscoverykeys_devpkey.h>
#include <ks.h>
#include <ksmedia.h>
#include <ksproxy.h>
#include <wrl/client.h>
#include <algorithm>
#include <cwctype>
#include <string>
#include <vector>

using Microsoft::WRL::ComPtr;
using std::wstring;

static wstring lower(wstring value) {
    for (auto& ch : value) ch = static_cast<wchar_t>(std::towlower(ch));
    return value;
}

static wstring endpointName(IMMDevice* device) {
    ComPtr<IPropertyStore> store;
    if (FAILED(device->OpenPropertyStore(STGM_READ, &store))) return {};
    for (const auto& key : {PKEY_Device_FriendlyName, PKEY_DeviceInterface_FriendlyName}) {
        PROPVARIANT value{};
        wstring text;
        if (SUCCEEDED(store->GetValue(key, &value)) && value.vt == VT_LPWSTR && value.pwszVal)
            text = value.pwszVal;
        PropVariantClear(&value);
        if (!text.empty()) return text;
    }
    return {};
}

struct Target {
    wstring name;
    ComPtr<IMMDevice> endpoint;
    wstring filterId;
};

static std::vector<Target> findStereoDevices(IMMDeviceEnumerator* enumerator, const wstring& query) {
    std::vector<Target> devices;
    ComPtr<IMMDeviceCollection> endpoints;
    UINT count = 0;
    if (FAILED(enumerator->EnumAudioEndpoints(eRender, DEVICE_STATE_ACTIVE | DEVICE_STATE_UNPLUGGED,
                                              &endpoints)) || FAILED(endpoints->GetCount(&count))) return {};
    const auto needle = lower(query);
    for (UINT i = 0; i < count; ++i) {
        ComPtr<IMMDevice> endpoint;
        if (FAILED(endpoints->Item(i, &endpoint))) continue;
        const auto name = endpointName(endpoint.Get());
        // Only inspect the topology for matching names. Never activate an unrelated device.
        if (name.empty() || (!needle.empty() && lower(name).find(needle) == wstring::npos)) continue;
        ComPtr<IDeviceTopology> topology;
        ComPtr<IConnector> connector;
        LPWSTR rawId = nullptr;
        if (FAILED(endpoint->Activate(__uuidof(IDeviceTopology), CLSCTX_ALL, nullptr,
                                      reinterpret_cast<void**>(topology.GetAddressOf()))) ||
            FAILED(topology->GetConnector(0, &connector)) ||
            FAILED(connector->GetDeviceIdConnectedTo(&rawId)) || !rawId) continue;
        const wstring id(rawId);
        CoTaskMemFree(rawId);
        // Classic Bluetooth playback. Exclude the separate hands-free call path.
        if (lower(id).find(L"bthenum") != wstring::npos) devices.push_back({name, endpoint, id});
    }
    return devices;
}

static int choose(const std::vector<Target>& devices, const wstring& query) {
    if (query.empty()) return -1;
    const auto needle = lower(query);
    int match = -1;
    for (size_t i = 0; i < devices.size(); ++i) {
        if (lower(devices[i].name).find(needle) == wstring::npos) continue;
        if (match >= 0) return -1; // Never guess between pairs.
        match = static_cast<int>(i);
    }
    return match;
}

static bool active(IMMDevice* device) {
    DWORD state = 0;
    return SUCCEEDED(device->GetState(&state)) && state == DEVICE_STATE_ACTIVE;
}

static int message(const wstring& text, int code) {
    MessageBoxW(nullptr, text.c_str(), L"Connect AirPods", MB_OK | (code ? MB_ICONWARNING : MB_ICONINFORMATION));
    return code;
}

static int connectAudio(const wstring& query) {
    ComPtr<IMMDeviceEnumerator> enumerator;
    if (FAILED(CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL,
                                IID_PPV_ARGS(&enumerator))))
        return message(L"Служба звука Windows недоступна.", 1);
    auto devices = findStereoDevices(enumerator.Get(), query == L"--list" ? L"" : query);
    if (devices.empty() && !query.empty() && query != L"--list") devices = findStereoDevices(enumerator.Get(), L"");
    const int index = choose(devices, query);
    if (query == L"--list" || index < 0) {
        wstring names;
        for (const auto& device : devices) names += L"\n• " + device.name;
        if (names.empty()) names = L"\nПроверьте Bluetooth и сопряжение в параметрах Windows.";
        return message(L"Устройства Bluetooth для музыки:" + names +
                       L"\n\nУкажите уникальную часть имени в ярлыке, например ConnectAirPods.exe \"AirPods Max\".",
                       query == L"--list" ? 0 : 2);
    }
    auto& target = devices[index];
    if (active(target.endpoint.Get())) return 0;
    ComPtr<IMMDevice> filter;
    ComPtr<IKsControl> control;
    KSPROPERTY request{};
    request.Set = KSPROPSETID_BtAudio;
    request.Id = KSPROPERTY_ONESHOT_RECONNECT;
    request.Flags = KSPROPERTY_TYPE_GET;
    ULONG returned = 0;
    if (FAILED(enumerator->GetDevice(target.filterId.c_str(), &filter)) ||
        FAILED(filter->Activate(__uuidof(IKsControl), CLSCTX_ALL, nullptr,
                                       reinterpret_cast<void**>(control.GetAddressOf()))) ||
        FAILED(control->KsProperty(&request, sizeof(request), nullptr, 0, &returned)))
        return message(L"Драйвер отклонил запрос. Выберите наушники в параметрах Bluetooth Windows.", 3);
    // An accepted request is not proof of a connection. Stop polling as soon as it is ready.
    const auto start = GetTickCount64();
    do {
        if (active(target.endpoint.Get())) return 0;
        Sleep(100);
    } while (GetTickCount64() - start < 8000);
    if (active(target.endpoint.Get())) return 0;
    return message(L"Windows пока не подтвердила подключение. Освободите наушники на телефоне и повторите.", 4);
}

#ifdef AIRPODS_MAX_ONLY
static constexpr wchar_t defaultQuery[] = L"AirPods Max";
#else
static constexpr wchar_t defaultQuery[] = L"AirPods";
#endif

int wmain(int argc, wchar_t** argv) {
    if (argc == 2 && wstring(argv[1]) == L"--self-test") {
        std::vector<Target> pairs{{L"Headphones (AirPods Max)", {}, {}}, {L"AirPods Pro", {}, {}}};
        std::vector<Target> mixed{{L"Наушники (AirPods)", {}, {}},
                                  {L"Наушники (AirPods Pro - Find My)", {}, {}}};
        if (choose(mixed, defaultQuery) != -1) return 6;
        mixed.push_back({L"Наушники (AirPods Max (Owner))", {}, {}});
#ifdef AIRPODS_MAX_ONLY
        if (choose(mixed, defaultQuery) != 2) return 7;
#else
        if (choose(mixed, defaultQuery) != -1) return 7;
#endif
        mixed.push_back({L"Other AirPods Max", {}, {}});
        if (choose(mixed, defaultQuery) != -1) return 8;
        return choose(pairs, L"AirPods") == -1 && choose(pairs, L"MAX") == 0 &&
               choose(pairs, L"pro") == 1 && choose(pairs, L"") == -1 && choose(pairs, L"other") == -1 ? 0 : 5;
    }
    if (argc > 2) return message(L"Заключите имя устройства в кавычки.", 2);
    if (FAILED(CoInitializeEx(nullptr, COINIT_MULTITHREADED))) return 1;
    const int result = connectAudio(argc == 2 ? argv[1] : defaultQuery);
    CoUninitialize();
    return result;
}
