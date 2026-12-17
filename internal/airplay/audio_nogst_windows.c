//go:build cgo && no_gstreamer

#define COBJMACROS
#include <windows.h>
#include <initguid.h>
#include <mmdeviceapi.h>
#include <audioclient.h>
#include <propsys.h>
#include <avrt.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <wchar.h>

static const PROPERTYKEY dt_PKEY_Device_FriendlyName = {
    { 0xa45c254e, 0xdf1c, 0x4efd, { 0x80, 0x20, 0x67, 0xd1, 0x46, 0xa8, 0x50, 0xe0 } }, 14
};

typedef struct DTWinAudioDevice {
    char *id;
    char *name;
    int is_default;
} DTWinAudioDevice;

typedef struct DTLoopback {
    IAudioClient *client;
    IAudioCaptureClient *reader;
    HANDLE ready;
    HANDLE audio_task;
    BYTE *samples;
    size_t capacity;
    BOOL co_initialized;
} DTLoopback;

void dt_loopback_close(DTLoopback *capture) {
    if (!capture) return;
    if (capture->client) IAudioClient_Stop(capture->client);
    if (capture->reader) IAudioCaptureClient_Release(capture->reader);
    if (capture->client) IAudioClient_Release(capture->client);
    if (capture->ready) CloseHandle(capture->ready);
    if (capture->audio_task) AvRevertMmThreadCharacteristics(capture->audio_task);
    free(capture->samples);
    BOOL co_init = capture->co_initialized;
    free(capture);
    if (co_init) CoUninitialize();
}

static char *dt_audio_utf16_to_utf8(const WCHAR *ws) {
    if (!ws) return NULL;
    int len = WideCharToMultiByte(CP_UTF8, 0, ws, -1, NULL, 0, NULL, NULL);
    if (len <= 0) return NULL;
    char *out = malloc((size_t)len);
    if (!out) return NULL;
    if (WideCharToMultiByte(CP_UTF8, 0, ws, -1, out, len, NULL, NULL) <= 0) {
        free(out);
        return NULL;
    }
    return out;
}

static WCHAR *dt_audio_utf8_to_utf16(const char *s) {
    if (!s) return NULL;
    int len = MultiByteToWideChar(CP_UTF8, 0, s, -1, NULL, 0);
    if (len <= 0) return NULL;
    WCHAR *out = malloc((size_t)len * sizeof(WCHAR));
    if (!out) return NULL;
    if (MultiByteToWideChar(CP_UTF8, 0, s, -1, out, len) <= 0) {
        free(out);
        return NULL;
    }
    return out;
}

void dt_win_mic_list_free(DTWinAudioDevice *items, int count) {
    if (!items) return;
    for (int i = 0; i < count; i++) {
        free(items[i].id);
        free(items[i].name);
    }
    free(items);
}

int32_t dt_win_mic_list(DTWinAudioDevice **out_items, int *out_count) {
    *out_items = NULL;
    *out_count = 0;
    BOOL co_init = FALSE;
    HRESULT hr = CoInitializeEx(NULL, COINIT_MULTITHREADED);
    if (hr == RPC_E_CHANGED_MODE) {
        hr = S_OK;
    } else if (SUCCEEDED(hr)) {
        co_init = TRUE;
    } else {
        return hr;
    }

    IMMDeviceEnumerator *enumerator = NULL;
    IMMDevice *def_dev = NULL;
    LPWSTR def_id = NULL;
    IMMDeviceCollection *devices = NULL;
    UINT count = 0;
    DTWinAudioDevice *items = NULL;

    hr = CoCreateInstance(&CLSID_MMDeviceEnumerator, NULL, CLSCTX_ALL, &IID_IMMDeviceEnumerator, (void **)&enumerator);
    if (FAILED(hr)) goto done;

    if (FAILED(IMMDeviceEnumerator_GetDefaultAudioEndpoint(enumerator, eCapture, eConsole, &def_dev))) {
        IMMDeviceEnumerator_GetDefaultAudioEndpoint(enumerator, eCapture, eMultimedia, &def_dev);
    }
    if (def_dev) {
        IMMDevice_GetId(def_dev, &def_id);
        IMMDevice_Release(def_dev);
        def_dev = NULL;
    }

    hr = IMMDeviceEnumerator_EnumAudioEndpoints(enumerator, eCapture, DEVICE_STATE_ACTIVE, &devices);
    if (FAILED(hr)) goto done;
    hr = IMMDeviceCollection_GetCount(devices, &count);
    if (FAILED(hr) || count == 0) goto done;

    items = calloc(count, sizeof(*items));
    if (!items) {
        hr = E_OUTOFMEMORY;
        goto done;
    }
    int valid = 0;
    for (UINT i = 0; i < count; i++) {
        IMMDevice *dev = NULL;
        if (FAILED(IMMDeviceCollection_Item(devices, i, &dev)) || !dev) continue;
        LPWSTR dev_id = NULL;
        if (SUCCEEDED(IMMDevice_GetId(dev, &dev_id)) && dev_id) {
            items[valid].id = dt_audio_utf16_to_utf8(dev_id);
            if (def_id && _wcsicmp(def_id, dev_id) == 0) {
                items[valid].is_default = 1;
            }
            CoTaskMemFree(dev_id);
        }
        IPropertyStore *props = NULL;
        if (SUCCEEDED(IMMDevice_OpenPropertyStore(dev, STGM_READ, &props)) && props) {
            PROPVARIANT pv;
            PropVariantInit(&pv);
            if (SUCCEEDED(IPropertyStore_GetValue(props, &dt_PKEY_Device_FriendlyName, &pv)) &&
                    pv.vt == VT_LPWSTR && pv.pwszVal) {
                items[valid].name = dt_audio_utf16_to_utf8(pv.pwszVal);
            }
            PropVariantClear(&pv);
            IPropertyStore_Release(props);
        }
        IMMDevice_Release(dev);
        if (items[valid].id && items[valid].id[0]) {
            valid++;
        } else {
            free(items[valid].id);
            free(items[valid].name);
            items[valid].id = NULL;
            items[valid].name = NULL;
        }
    }
    *out_items = items;
    *out_count = valid;
    items = NULL;

done:
    if (items) dt_win_mic_list_free(items, (int)count);
    if (devices) IMMDeviceCollection_Release(devices);
    if (def_id) CoTaskMemFree(def_id);
    if (enumerator) IMMDeviceEnumerator_Release(enumerator);
    if (co_init) CoUninitialize();
    return hr;
}

static HRESULT dt_audio_default_device(IMMDeviceEnumerator *enumerator, EDataFlow flow, IMMDevice **device, const char **stage) {
    static const ERole roles[] = { eConsole, eMultimedia };
    const HRESULT not_found = HRESULT_FROM_WIN32(ERROR_NOT_FOUND);
    *stage = flow == eCapture ? "look up the default Windows microphone" : "look up the default Windows playback output";
    for (size_t i = 0; i < sizeof(roles) / sizeof(roles[0]); i++) {
        HRESULT hr = IMMDeviceEnumerator_GetDefaultAudioEndpoint(enumerator, flow, roles[i], device);
        if (hr != not_found) return hr;
    }

    // A new or redirected Windows session can have an active endpoint
    // before either default role is populated. Pick it only if unambiguous.
    *stage = flow == eCapture ? "enumerate active Windows microphones" : "enumerate active Windows playback outputs";
    IMMDeviceCollection *endpoints = NULL;
    HRESULT hr = IMMDeviceEnumerator_EnumAudioEndpoints(enumerator, flow, DEVICE_STATE_ACTIVE, &endpoints);
    if (FAILED(hr)) return hr;
    UINT count = 0;
    hr = IMMDeviceCollection_GetCount(endpoints, &count);
    if (SUCCEEDED(hr)) {
        if (count == 1) {
            *stage = flow == eCapture ? "select the active Windows microphone" : "select the active Windows playback output";
            hr = IMMDeviceCollection_Item(endpoints, 0, device);
        } else {
            if (flow == eCapture) {
                *stage = count == 0
                    ? "no active Windows microphone; enable an input in Settings > System > Sound"
                    : "no default Windows microphone; select an input in Settings > System > Sound";
            } else {
                *stage = count == 0
                    ? "no active Windows playback output; enable an output in Settings > System > Sound"
                    : "no default Windows playback output; select an output in Settings > System > Sound";
            }
            hr = not_found;
        }
    }
    IMMDeviceCollection_Release(endpoints);
    return hr;
}

static DTLoopback *dt_audio_open(int is_mic, const char *device_id, int32_t *status, const char **stage, uint32_t *scheduler_error) {
    *stage = "initialize Windows COM";
    HRESULT hr = CoInitializeEx(NULL, COINIT_MULTITHREADED);
    BOOL co_init = FALSE;
    if (hr == RPC_E_CHANGED_MODE) {
        hr = S_OK;
    } else if (SUCCEEDED(hr)) {
        co_init = TRUE;
    } else {
        *status = hr;
        return NULL;
    }
    *stage = is_mic ? "allocate microphone capture" : "allocate loopback capture";
    DTLoopback *capture = calloc(1, sizeof(*capture));
    if (!capture) {
        if (co_init) CoUninitialize();
        *status = E_OUTOFMEMORY;
        return NULL;
    }
    capture->co_initialized = co_init;
    IMMDeviceEnumerator *enumerator = NULL;
    IMMDevice *device = NULL;
    *stage = "open the Windows audio device enumerator";
    hr = CoCreateInstance(&CLSID_MMDeviceEnumerator, NULL, CLSCTX_ALL, &IID_IMMDeviceEnumerator, (void **)&enumerator);
    if (SUCCEEDED(hr)) {
        if (is_mic && device_id && device_id[0] != '\0') {
            *stage = "open the selected Windows microphone";
            WCHAR *wid = dt_audio_utf8_to_utf16(device_id);
            if (!wid) {
                hr = E_OUTOFMEMORY;
            } else {
                hr = IMMDeviceEnumerator_GetDevice(enumerator, wid, &device);
                free(wid);
            }
        } else {
            hr = dt_audio_default_device(enumerator, is_mic ? eCapture : eRender, &device, stage);
        }
    }
    if (SUCCEEDED(hr)) {
        *stage = is_mic ? "activate the Windows microphone" : "activate the Windows playback output";
        hr = IMMDevice_Activate(device, &IID_IAudioClient, CLSCTX_ALL, NULL, (void **)&capture->client);
    }
    if (device) IMMDevice_Release(device);
    if (enumerator) IMMDeviceEnumerator_Release(enumerator);
    if (FAILED(hr)) goto fail;

    WAVEFORMATEX format = { WAVE_FORMAT_PCM, 2, 44100, 44100 * 4, 4, 16, 0 };
    DWORD flags = AUDCLNT_STREAMFLAGS_EVENTCALLBACK |
        AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM | AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY;
    if (!is_mic) {
        flags |= AUDCLNT_STREAMFLAGS_LOOPBACK;
    }
    *stage = is_mic
        ? "initialize stereo 44.1 kHz capture on the Windows microphone"
        : "initialize stereo 44.1 kHz loopback on the Windows playback output";
    hr = IAudioClient_Initialize(capture->client, AUDCLNT_SHAREMODE_SHARED, flags, 0, 0, &format, NULL);
    if (FAILED(hr)) goto fail;
    *stage = "create the WASAPI capture event";
    capture->ready = CreateEventW(NULL, FALSE, FALSE, NULL);
    if (!capture->ready) {
        hr = HRESULT_FROM_WIN32(GetLastError());
        goto fail;
    }
    *stage = "register the WASAPI capture event";
    hr = IAudioClient_SetEventHandle(capture->client, capture->ready);
    if (FAILED(hr)) goto fail;
    *stage = "get the WASAPI capture service";
    hr = IAudioClient_GetService(capture->client, &IID_IAudioCaptureClient, (void **)&capture->reader);
    if (FAILED(hr)) goto fail;

    // Keep endpoint servicing timely while capture and encoding use
    // the same CPUs. The audio service can be unavailable in some guests.
    DWORD task_index = 0;
    capture->audio_task = AvSetMmThreadCharacteristicsW(L"Audio", &task_index);
    if (!capture->audio_task) *scheduler_error = GetLastError();

    *stage = is_mic
        ? "start WASAPI capture on the Windows microphone"
        : "start WASAPI capture on the Windows playback output";
    hr = IAudioClient_Start(capture->client);
    if (FAILED(hr)) goto fail;
    return capture;

fail:
    *status = hr;
    dt_loopback_close(capture);
    return NULL;
}

DTLoopback *dt_loopback_open(int32_t *status, const char **stage, uint32_t *scheduler_error) {
    return dt_audio_open(0, NULL, status, stage, scheduler_error);
}

DTLoopback *dt_mic_open(const char *device_id, int32_t *status, const char **stage, uint32_t *scheduler_error) {
    return dt_audio_open(1, device_id, status, stage, scheduler_error);
}

// GetBuffer returns an absolute performance-counter timestamp in units of
// 100 ns for the first frame. Return its age only if the timestamp is valid.
int32_t dt_loopback_pull(DTLoopback *capture, const void **bytes, int *size,
        int64_t *age, int *timestamp_valid, int *discontinuity) {
    UINT32 frames = 0;
    HRESULT hr = IAudioCaptureClient_GetNextPacketSize(capture->reader, &frames);
    if (FAILED(hr)) return hr;
    if (!frames) {
        WaitForSingleObject(capture->ready, 10);
        hr = IAudioCaptureClient_GetNextPacketSize(capture->reader, &frames);
        if (FAILED(hr) || !frames) return hr;
    }
    DWORD flags = 0;
    UINT64 qpc = 0;
    BYTE *data = NULL;
    hr = IAudioCaptureClient_GetBuffer(capture->reader, &data, &frames, &flags, NULL, &qpc);
    if (hr == AUDCLNT_E_BUFFER_ERROR) {
        // The buffer was unavailable this pass. Continue on the next event.
        WaitForSingleObject(capture->ready, 10);
        return S_FALSE;
    }
    if (FAILED(hr) || !frames) return hr;
    size_t length = (size_t)frames * 4;
    if (length > capture->capacity) {
        BYTE *new_samples = realloc(capture->samples, length);
        if (!new_samples) {
            IAudioCaptureClient_ReleaseBuffer(capture->reader, frames);
            return E_OUTOFMEMORY;
        }
        capture->samples = new_samples;
        capture->capacity = length;
    }
    if (flags & AUDCLNT_BUFFERFLAGS_SILENT) memset(capture->samples, 0, length);
    else memcpy(capture->samples, data, length);
    *bytes = capture->samples;
    *size = (int)length;
    *discontinuity = (flags & AUDCLNT_BUFFERFLAGS_DATA_DISCONTINUITY) != 0;
    LARGE_INTEGER now, frequency;
    if (!(flags & AUDCLNT_BUFFERFLAGS_TIMESTAMP_ERROR) && qpc &&
        QueryPerformanceCounter(&now) && QueryPerformanceFrequency(&frequency)) {
        int64_t ticks = (now.QuadPart / frequency.QuadPart) * 10000000LL +
            (now.QuadPart % frequency.QuadPart) * 10000000LL / frequency.QuadPart;
        *age = ticks - (int64_t)qpc;
        *timestamp_valid = 1;
    }
    return IAudioCaptureClient_ReleaseBuffer(capture->reader, frames);
}
