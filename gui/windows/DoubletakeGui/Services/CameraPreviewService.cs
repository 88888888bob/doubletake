using System.Runtime.InteropServices;
using System.Runtime.InteropServices.ComTypes;

namespace DoubletakeGui.Services;

public sealed class CameraFrameEventArgs : EventArgs
{
    public required byte[] Bgr24Data { get; init; }
    public int Width { get; init; }
    public int Height { get; init; }
    public int Stride { get; init; }
}

/// <summary>
/// 基于 Windows 原生 DirectShow COM 的摄像头本地预览服务（零第三方依赖，同时支持物理摄像头与 OBS 虚拟摄像头）。
/// </summary>
public sealed class CameraPreviewService : IDisposable
{
    private static readonly Guid ClsidSystemDeviceEnum = new("62BE5D10-60EB-11D0-BD3B-00A0C911CE86");
    private static readonly Guid ClsidVideoInputDeviceCategory = new("860BB310-5D01-11D0-BD3B-00A0C911CE86");
    private static readonly Guid ClsidFilterGraph = new("E436EBB3-524F-11CE-9F53-0020AF0BA770");
    private static readonly Guid ClsidCaptureGraphBuilder2 = new("BF87B6E1-8C27-11D0-B3F0-00AA003761C5");
    private static readonly Guid ClsidSampleGrabber = new("C1F400A0-3F08-11D3-9F0B-006008039E37");
    private static readonly Guid ClsidNullRenderer = new("C1F400A4-3F08-11D3-9F0B-006008039E37");
    private static readonly Guid IidIBaseFilter = new("56A86895-0AD4-11CE-B03A-0020AF0BA770");
    private static readonly Guid MediaTypeVideo = new("73646976-0000-0010-8000-00AA00389B71");
    private static readonly Guid MediaSubTypeRgb24 = new("E436EB7D-524F-11CE-9F53-0020AF0BA770");
    private static readonly Guid MediaSubTypeRgb32 = new("E436EB7E-524F-11CE-9F53-0020AF0BA770");
    private static readonly Guid MediaSubTypeNv12 = new("3231564E-0000-0010-8000-00AA00389B71");
    private static readonly Guid MediaSubTypeYuy2 = new("32595559-0000-0010-8000-00AA00389B71");
    private static readonly Guid MediaSubTypeI420 = new("30323449-0000-0010-8000-00AA00389B71");
    private static readonly Guid MediaSubTypeIyuv = new("56555949-0000-0010-8000-00AA00389B71");
    private static readonly Guid FormatVideoInfo = new("05589F80-C356-11CE-BF01-00AA0055595A");
    private static readonly Guid FormatVideoInfo2 = new("F72A76A0-EB0A-11D0-ACE4-0000C0CC16BA");
    private static readonly Guid PinCategoryCapture = new("FB6C4281-0353-11D1-905F-0000C0CC16BA");

    private enum PreviewPixelFormat
    {
        Unsupported = 0,
        Rgb24,
        Rgb32,
        Nv12,
        Yuy2,
        I420
    }

    private const int VfwEWrongState = unchecked((int)0x80040227);
    private const int PreviewFrameIntervalMs = 50; // ~20 fps 预览足够流畅且低 CPU 占用

    private readonly AppLogger _logger;
    private readonly SemaphoreSlim _lifecycleLock = new(1, 1);

    private CancellationTokenSource? _cts;
    private Thread? _workerThread;
    private string? _activeCameraId;
    private bool _disposed;

    public event EventHandler<CameraFrameEventArgs>? FrameArrived;
    public event EventHandler<string>? PreviewFailed;

    public CameraPreviewService(AppLogger logger)
    {
        _logger = logger;
    }

    public string? ActiveCameraId => _activeCameraId;
    public bool IsRunning => _workerThread is { IsAlive: true };

    public async Task StartAsync(string cameraId, string cameraName)
    {
        ObjectDisposedException.ThrowIf(_disposed, this);
        await _lifecycleLock.WaitAsync().ConfigureAwait(false);
        try
        {
            await StopInternalAsync().ConfigureAwait(false);

            var cts = new CancellationTokenSource();
            var startedTcs = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
            _cts = cts;
            _activeCameraId = cameraId;

            var thread = new Thread(() => RunCaptureLoop(cameraId, cameraName, startedTcs, cts.Token))
            {
                IsBackground = true,
                Name = "DoubletakeCameraPreview"
            };
            thread.SetApartmentState(ApartmentState.STA);
            _workerThread = thread;
            thread.Start();

            await startedTcs.Task.ConfigureAwait(false);
        }
        finally
        {
            _lifecycleLock.Release();
        }
    }

    public async Task StopAsync()
    {
        if (_disposed)
        {
            return;
        }

        await _lifecycleLock.WaitAsync().ConfigureAwait(false);
        try
        {
            await StopInternalAsync().ConfigureAwait(false);
        }
        finally
        {
            _lifecycleLock.Release();
        }
    }

    private async Task StopInternalAsync()
    {
        var (cts, thread) = DetachWorkerState();

        if (thread is not null && thread.IsAlive)
        {
            var joined = await Task.Run(() => thread.Join(TimeSpan.FromSeconds(3))).ConfigureAwait(false);
            if (!joined)
            {
                _logger.Warn("等待摄像头预览工作线程退出超时 (3s)。");
            }
        }

        cts?.Dispose();
    }

    private void StopWorkerThreadSync()
    {
        var (cts, thread) = DetachWorkerState();

        if (thread is not null && thread.IsAlive && !thread.Join(TimeSpan.FromSeconds(3)))
        {
            _logger.Warn("同步释放摄像头预览时等待工作线程退出超时 (3s)。");
        }

        cts?.Dispose();
    }

    private (CancellationTokenSource? cts, Thread? thread) DetachWorkerState()
    {
        var cts = _cts;
        var thread = _workerThread;
        _cts = null;
        _workerThread = null;
        _activeCameraId = null;

        if (cts is not null)
        {
            try
            {
                cts.Cancel();
            }
            catch
            {
                // 忽略已取消状态
            }
        }

        return (cts, thread);
    }

    private void RunCaptureLoop(string cameraId, string cameraName, TaskCompletionSource<bool> startedTcs, CancellationToken ct)
    {
        IGraphBuilder? graph = null;
        ICaptureGraphBuilder2? builder = null;
        IBaseFilter? sourceFilter = null;
        IBaseFilter? grabberFilter = null;
        IBaseFilter? nullRenderer = null;
        ISampleGrabber? grabber = null;
        IMediaControl? control = null;

        try
        {
            _logger.Info($"启动摄像头预览: name={cameraName}, id={cameraId}");
            int width;
            int height;
            bool bottomUp;
            PreviewPixelFormat pixelFormat;
            Guid connectedSubType;

            // 先尝试直连设备原生未压缩格式（避免系统 NV12->RGB24 转换滤镜卡死无帧输出，如 OBS Virtual Camera）
            BuildCaptureGraph(
                cameraId,
                cameraName,
                Guid.Empty,
                out graph,
                out builder,
                out sourceFilter,
                out grabberFilter,
                out nullRenderer,
                out grabber,
                out width,
                out height,
                out bottomUp,
                out pixelFormat,
                out connectedSubType);

            if (pixelFormat == PreviewPixelFormat.Unsupported)
            {
                _logger.Info($"摄像头原生格式不受直接解码支持 ({connectedSubType})，回退请求 RGB24: name={cameraName}");
                ReleaseComObjectsUnique(grabber, nullRenderer, grabberFilter, sourceFilter, builder, graph);
                grabber = null;
                nullRenderer = null;
                grabberFilter = null;
                sourceFilter = null;
                builder = null;
                graph = null;

                BuildCaptureGraph(
                    cameraId,
                    cameraName,
                    MediaSubTypeRgb24,
                    out graph,
                    out builder,
                    out sourceFilter,
                    out grabberFilter,
                    out nullRenderer,
                    out grabber,
                    out width,
                    out height,
                    out bottomUp,
                    out pixelFormat,
                    out connectedSubType);
                if (pixelFormat == PreviewPixelFormat.Unsupported)
                {
                    throw new NotSupportedException($"不支持的摄像头输出格式: {connectedSubType}");
                }
            }

            control = (IMediaControl)graph!;
            ThrowIfFailed(control.Run(), "IMediaControl.Run");
            _logger.Info($"摄像头预览已就绪: name={cameraName}, format={pixelFormat}, size={width}x{height}, bottomUp={bottomUp}");
            startedTcs.TrySetResult(true);

            int dstStride = (width * 3 + 3) & ~3;
            int dstBytes = dstStride * height;
            int minSrcBytes = GetMinSourceBytes(pixelFormat, width, height);
            byte[] rawBuffer = new byte[Math.Max(minSrcBytes, dstBytes)];
            byte[] topDownBuffer = new byte[dstBytes];
            IntPtr unmanagedRaw = Marshal.AllocHGlobal(rawBuffer.Length);
            bool receivedAnyFrame = false;
            int emptyPollCount = 0;
            try
            {
                while (!ct.IsCancellationRequested)
                {
                    int bufSize = 0;
                    int sizeHr = grabber!.GetCurrentBuffer(ref bufSize, IntPtr.Zero);
                    if (sizeHr == VfwEWrongState || bufSize <= 0 || sizeHr < 0)
                    {
                        if (!receivedAnyFrame && ++emptyPollCount == 40)
                        {
                            _logger.Warn($"摄像头预览等待首帧超时: name={cameraName}, format={pixelFormat}, hr=0x{sizeHr:X8}, bufSize={bufSize}");
                        }
                        WaitInterval(ct);
                        continue;
                    }

                    if (bufSize > rawBuffer.Length)
                    {
                        rawBuffer = new byte[bufSize];
                        Marshal.FreeHGlobal(unmanagedRaw);
                        unmanagedRaw = Marshal.AllocHGlobal(bufSize);
                    }

                    int copied = bufSize;
                    int readHr = grabber.GetCurrentBuffer(ref copied, unmanagedRaw);
                    if (readHr >= 0 && copied >= minSrcBytes)
                    {
                        Marshal.Copy(unmanagedRaw, rawBuffer, 0, copied);
                        ConvertToTopDownBgr24(pixelFormat, rawBuffer, copied, topDownBuffer, width, height, dstStride, bottomUp);

                        var frameCopy = new byte[dstBytes];
                        Buffer.BlockCopy(topDownBuffer, 0, frameCopy, 0, dstBytes);
                        receivedAnyFrame = true;
                        FrameArrived?.Invoke(this, new CameraFrameEventArgs
                        {
                            Bgr24Data = frameCopy,
                            Width = width,
                            Height = height,
                            Stride = dstStride
                        });
                    }

                    WaitInterval(ct);
                }
            }
            finally
            {
                Marshal.FreeHGlobal(unmanagedRaw);
            }
        }
        catch (OperationCanceledException)
        {
            startedTcs.TrySetResult(false);
        }
        catch (Exception ex)
        {
            _logger.Warn($"摄像头预览失败: name={cameraName}, error={ex.Message}");
            _logger.Error("摄像头预览异常详情", ex);
            startedTcs.TrySetResult(false);
            if (!ct.IsCancellationRequested)
            {
                PreviewFailed?.Invoke(this, ex.Message);
            }
        }
        finally
        {
            try
            {
                control?.Stop();
            }
            catch
            {
                // 忽略停止阶段异常
            }

            ReleaseComObjectsUnique(control, grabber, nullRenderer, grabberFilter, sourceFilter, builder, graph);
            _logger.Info($"摄像头预览已停止并释放资源: name={cameraName}");
        }
    }

    private static void BuildCaptureGraph(
        string cameraId,
        string cameraName,
        Guid requestedSubType,
        out IGraphBuilder? graph,
        out ICaptureGraphBuilder2? builder,
        out IBaseFilter? sourceFilter,
        out IBaseFilter? grabberFilter,
        out IBaseFilter? nullRenderer,
        out ISampleGrabber? grabber,
        out int width,
        out int height,
        out bool bottomUp,
        out PreviewPixelFormat pixelFormat,
        out Guid connectedSubType)
    {
        graph = null;
        builder = null;
        sourceFilter = null;
        grabberFilter = null;
        nullRenderer = null;
        grabber = null;

        sourceFilter = ResolveAndBindSourceFilter(cameraId, cameraName);
        if (sourceFilter is null)
        {
            throw new InvalidOperationException($"未找到匹配的摄像头设备: {cameraName}");
        }

        graph = (IGraphBuilder)Activator.CreateInstance(Type.GetTypeFromCLSID(ClsidFilterGraph)!)!;
        builder = (ICaptureGraphBuilder2)Activator.CreateInstance(Type.GetTypeFromCLSID(ClsidCaptureGraphBuilder2)!)!;
        ThrowIfFailed(builder.SetFiltergraph(graph), "SetFiltergraph");

        grabberFilter = (IBaseFilter)Activator.CreateInstance(Type.GetTypeFromCLSID(ClsidSampleGrabber)!)!;
        grabber = (ISampleGrabber)grabberFilter;
        nullRenderer = (IBaseFilter)Activator.CreateInstance(Type.GetTypeFromCLSID(ClsidNullRenderer)!)!;

        ThrowIfFailed(graph.AddFilter(sourceFilter, "PreviewSource"), "AddFilter(Source)");
        ThrowIfFailed(graph.AddFilter(grabberFilter, "PreviewGrabber"), "AddFilter(Grabber)");
        ThrowIfFailed(graph.AddFilter(nullRenderer, "PreviewNullRenderer"), "AddFilter(NullRenderer)");

        var reqMt = new AMMediaType
        {
            majorType = MediaTypeVideo,
            subType = requestedSubType
        };
        ThrowIfFailed(grabber.SetMediaType(reqMt), "SetMediaType");
        ThrowIfFailed(grabber.SetOneShot(false), "SetOneShot");
        ThrowIfFailed(grabber.SetBufferSamples(true), "SetBufferSamples");

        var hr = RenderPreviewStream(builder, sourceFilter, grabberFilter, nullRenderer);
        ThrowIfFailed(hr, "RenderStream");

        var connMt = new AMMediaType();
        try
        {
            ThrowIfFailed(grabber.GetConnectedMediaType(connMt), "GetConnectedMediaType");
            connectedSubType = connMt.subType;
            pixelFormat = MapSubType(connMt.subType);
            (width, height, bottomUp) = ExtractDimensions(connMt);
        }
        finally
        {
            connMt.Free();
        }
    }

    private static PreviewPixelFormat MapSubType(Guid subType)
    {
        if (subType == MediaSubTypeRgb24) return PreviewPixelFormat.Rgb24;
        if (subType == MediaSubTypeRgb32) return PreviewPixelFormat.Rgb32;
        if (subType == MediaSubTypeNv12) return PreviewPixelFormat.Nv12;
        if (subType == MediaSubTypeYuy2) return PreviewPixelFormat.Yuy2;
        if (subType == MediaSubTypeI420 || subType == MediaSubTypeIyuv) return PreviewPixelFormat.I420;
        return PreviewPixelFormat.Unsupported;
    }

    private static int GetMinSourceBytes(PreviewPixelFormat format, int width, int height) => format switch
    {
        PreviewPixelFormat.Rgb24 => ((width * 3 + 3) & ~3) * height,
        PreviewPixelFormat.Rgb32 => width * 4 * height,
        PreviewPixelFormat.Nv12 => width * height * 3 / 2,
        PreviewPixelFormat.Yuy2 => width * 2 * height,
        PreviewPixelFormat.I420 => width * height * 3 / 2,
        _ => 0
    };

    private static void ConvertToTopDownBgr24(
        PreviewPixelFormat format,
        byte[] src,
        int srcLen,
        byte[] dst,
        int width,
        int height,
        int dstStride,
        bool bottomUp)
    {
        switch (format)
        {
            case PreviewPixelFormat.Rgb24:
            {
                int srcStride = (width * 3 + 3) & ~3;
                for (int y = 0; y < height; y++)
                {
                    int srcY = bottomUp ? (height - 1 - y) : y;
                    Buffer.BlockCopy(src, srcY * srcStride, dst, y * dstStride, Math.Min(srcStride, dstStride));
                }
                break;
            }
            case PreviewPixelFormat.Rgb32:
            {
                int srcStride = width * 4;
                for (int y = 0; y < height; y++)
                {
                    int srcY = bottomUp ? (height - 1 - y) : y;
                    int sRow = srcY * srcStride;
                    int dRow = y * dstStride;
                    for (int x = 0; x < width; x++)
                    {
                        int s = sRow + x * 4;
                        int d = dRow + x * 3;
                        dst[d] = src[s];
                        dst[d + 1] = src[s + 1];
                        dst[d + 2] = src[s + 2];
                    }
                }
                break;
            }
            case PreviewPixelFormat.Nv12:
            {
                int uvOffset = width * height;
                int safeW = width & ~1;
                int safeH = height & ~1;
                for (int y = 0; y < safeH; y++)
                {
                    int yRow = y * width;
                    int uvRow = uvOffset + (y >> 1) * width;
                    int dRow = y * dstStride;
                    for (int x = 0; x < safeW; x++)
                    {
                        int uvIdx = uvRow + (x & ~1);
                        WriteYuvPixelToBgr(
                            src[yRow + x],
                            src[uvIdx],
                            src[uvIdx + 1],
                            dst,
                            dRow + x * 3);
                    }
                }
                break;
            }
            case PreviewPixelFormat.Yuy2:
            {
                int srcStride = width * 2;
                for (int y = 0; y < height; y++)
                {
                    int sRow = y * srcStride;
                    int dRow = y * dstStride;
                    for (int x = 0; x + 1 < width; x += 2)
                    {
                        int s = sRow + x * 2;
                        byte y0 = src[s];
                        byte u = src[s + 1];
                        byte y1 = src[s + 2];
                        byte v = src[s + 3];
                        WriteYuvPixelToBgr(y0, u, v, dst, dRow + x * 3);
                        WriteYuvPixelToBgr(y1, u, v, dst, dRow + (x + 1) * 3);
                    }
                }
                break;
            }
            case PreviewPixelFormat.I420:
            {
                int yPlaneSize = width * height;
                int halfW = width >> 1;
                int uvPlaneSize = halfW * (height >> 1);
                int uOffset = yPlaneSize;
                int vOffset = yPlaneSize + uvPlaneSize;
                int safeW = width & ~1;
                int safeH = height & ~1;
                if (srcLen < vOffset + uvPlaneSize)
                {
                    return;
                }
                for (int y = 0; y < safeH; y++)
                {
                    int yRow = y * width;
                    int uvRow = (y >> 1) * halfW;
                    int dRow = y * dstStride;
                    for (int x = 0; x < safeW; x++)
                    {
                        int uvIdx = uvRow + (x >> 1);
                        WriteYuvPixelToBgr(
                            src[yRow + x],
                            src[uOffset + uvIdx],
                            src[vOffset + uvIdx],
                            dst,
                            dRow + x * 3);
                    }
                }
                break;
            }
        }
    }

    private static void WriteYuvPixelToBgr(byte yVal, byte uVal, byte vVal, byte[] dst, int dstOffset)
    {
        int c = yVal - 16;
        int d = uVal - 128;
        int e = vVal - 128;
        int r = (298 * c + 409 * e + 128) >> 8;
        int g = (298 * c - 100 * d - 208 * e + 128) >> 8;
        int b = (298 * c + 516 * d + 128) >> 8;
        dst[dstOffset] = (byte)(b < 0 ? 0 : (b > 255 ? 255 : b));
        dst[dstOffset + 1] = (byte)(g < 0 ? 0 : (g > 255 ? 255 : g));
        dst[dstOffset + 2] = (byte)(r < 0 ? 0 : (r > 255 ? 255 : r));
    }

    private static void WaitInterval(CancellationToken ct)
    {
        if (ct.WaitHandle.WaitOne(PreviewFrameIntervalMs))
        {
            ct.ThrowIfCancellationRequested();
        }
    }

    private static int RenderPreviewStream(
        ICaptureGraphBuilder2 builder,
        IBaseFilter sourceFilter,
        IBaseFilter grabberFilter,
        IBaseFilter nullRenderer)
    {
        IntPtr pCategory = Marshal.AllocHGlobal(Marshal.SizeOf<Guid>());
        IntPtr pMediaType = Marshal.AllocHGlobal(Marshal.SizeOf<Guid>());
        try
        {
            Marshal.StructureToPtr(PinCategoryCapture, pCategory, false);
            Marshal.StructureToPtr(MediaTypeVideo, pMediaType, false);
            int hr = builder.RenderStream(pCategory, pMediaType, sourceFilter, grabberFilter, nullRenderer);
            if (hr < 0)
            {
                // 兼容 OBS Virtual Camera 等未标注 PIN_CATEGORY_CAPTURE 的虚拟摄像头
                hr = builder.RenderStream(IntPtr.Zero, pMediaType, sourceFilter, grabberFilter, nullRenderer);
            }
            return hr;
        }
        finally
        {
            Marshal.FreeHGlobal(pCategory);
            Marshal.FreeHGlobal(pMediaType);
        }
    }

    private static (int width, int height, bool bottomUp) ExtractDimensions(AMMediaType mt)
    {
        BitmapInfoHeader bmi;
        if (mt.formatType == FormatVideoInfo && mt.formatPtr != IntPtr.Zero && mt.formatSize >= Marshal.SizeOf<VideoInfoHeader>())
        {
            var vih = Marshal.PtrToStructure<VideoInfoHeader>(mt.formatPtr);
            bmi = vih.BmiHeader;
        }
        else if (mt.formatType == FormatVideoInfo2 && mt.formatPtr != IntPtr.Zero && mt.formatSize >= Marshal.SizeOf<VideoInfoHeader2>())
        {
            var vih2 = Marshal.PtrToStructure<VideoInfoHeader2>(mt.formatPtr);
            bmi = vih2.BmiHeader;
        }
        else
        {
            throw new NotSupportedException($"不支持的视频格式类型: {mt.formatType}");
        }

        int width = bmi.Width;
        int height = Math.Abs(bmi.Height);
        bool bottomUp = bmi.Height > 0;
        if (width < 2 || height < 2)
        {
            throw new InvalidOperationException($"无效的视频帧尺寸: {width}x{height}");
        }
        return (width, height, bottomUp);
    }

    private static IBaseFilter? ResolveAndBindSourceFilter(string cameraId, string cameraName)
    {
        var rawSelector = cameraId.StartsWith("dshow:", StringComparison.OrdinalIgnoreCase)
            ? cameraId["dshow:".Length..]
            : cameraId;

        var devEnum = (ICreateDevEnum)Activator.CreateInstance(Type.GetTypeFromCLSID(ClsidSystemDeviceEnum)!)!;
        IEnumMoniker? enumMoniker = null;
        IBindCtx? bindCtx = null;
        IMoniker? nameFallback = null;

        try
        {
            var category = ClsidVideoInputDeviceCategory;
            int hr = devEnum.CreateClassEnumerator(ref category, out enumMoniker, 0);
            if (hr != 0 || enumMoniker is null)
            {
                return null;
            }

            int bindHr = CreateBindCtx(0, out bindCtx);
            if (bindHr < 0 || bindCtx is null)
            {
                return null;
            }
            var monikers = new IMoniker[1];
            var bagGuid = typeof(IPropertyBag).GUID;
            var filterGuid = IidIBaseFilter;

            while (enumMoniker.Next(1, monikers, IntPtr.Zero) == 0 && monikers[0] is not null)
            {
                var moniker = monikers[0];
                try
                {
                    string? dispName = null;
                    try
                    {
                        moniker.GetDisplayName(bindCtx, null, out dispName);
                    }
                    catch
                    {
                        dispName = null;
                    }

                    string? friendlyName = null;
                    string? devicePath = null;
                    try
                    {
                        moniker.BindToStorage(bindCtx, null, ref bagGuid, out object bagObj);
                        try
                        {
                            if (bagObj is IPropertyBag bag)
                            {
                                if (bag.Read("FriendlyName", out object fnObj, IntPtr.Zero) == 0 && fnObj is string fn)
                                {
                                    friendlyName = fn;
                                }
                                if (bag.Read("DevicePath", out object dpObj, IntPtr.Zero) == 0 && dpObj is string dp)
                                {
                                    devicePath = dp;
                                }
                            }
                        }
                        finally
                        {
                            // OBS 等软件虚拟摄像头的 IPropertyBag 与 IMoniker 可能共享同一个底层 RCW，禁止误释放 moniker
                            if (bagObj is not null && !ReferenceEquals(bagObj, moniker))
                            {
                                ReleaseComObject(bagObj);
                            }
                        }
                    }
                    catch
                    {
                        // 部分虚拟摄像头可能未实现 DevicePath
                    }

                    bool exactMatch =
                        (!string.IsNullOrEmpty(rawSelector) && string.Equals(dispName, rawSelector, StringComparison.OrdinalIgnoreCase)) ||
                        (!string.IsNullOrEmpty(rawSelector) && string.Equals(devicePath, rawSelector, StringComparison.OrdinalIgnoreCase));

                    if (exactMatch)
                    {
                        moniker.BindToObject(bindCtx, null, ref filterGuid, out object filterObj);
                        return filterObj as IBaseFilter;
                    }

                    if (nameFallback is null &&
                        ((!string.IsNullOrEmpty(cameraName) && string.Equals(friendlyName, cameraName, StringComparison.OrdinalIgnoreCase)) ||
                         (!string.IsNullOrEmpty(rawSelector) && string.Equals(friendlyName, rawSelector, StringComparison.OrdinalIgnoreCase))))
                    {
                        nameFallback = moniker;
                        moniker = null!;
                    }
                }
                finally
                {
                    if (moniker is not null)
                    {
                        ReleaseComObject(moniker);
                    }
                }
            }

            if (nameFallback is not null)
            {
                nameFallback.BindToObject(bindCtx, null, ref filterGuid, out object filterObj);
                return filterObj as IBaseFilter;
            }
            return null;
        }
        finally
        {
            ReleaseComObject(nameFallback);
            ReleaseComObject(bindCtx);
            ReleaseComObject(enumMoniker);
            ReleaseComObject(devEnum);
        }
    }

    private static void ThrowIfFailed(int hr, string stage)
    {
        if (hr < 0)
        {
            Marshal.ThrowExceptionForHR(hr, new IntPtr(-1));
            throw new COMException($"{stage} 失败 (0x{hr:X8})", hr);
        }
    }

    private static void ReleaseComObjectsUnique(params object?[] objects)
    {
        var released = new HashSet<object>(ReferenceEqualityComparer.Instance);
        foreach (var obj in objects)
        {
            if (obj is not null && released.Add(obj))
            {
                ReleaseComObject(obj);
            }
        }
    }

    private static void ReleaseComObject(object? obj)
    {
        if (obj is not null && Marshal.IsComObject(obj))
        {
            try
            {
                Marshal.FinalReleaseComObject(obj);
            }
            catch
            {
                // 忽略已分离或跨单元的 RCW 释放异常
            }
        }
    }

    public void Dispose()
    {
        if (_disposed)
        {
            return;
        }
        _disposed = true;

        var acquired = false;
        try
        {
            acquired = _lifecycleLock.Wait(TimeSpan.FromSeconds(3));
        }
        catch (ObjectDisposedException)
        {
            return;
        }

        try
        {
            StopWorkerThreadSync();
        }
        finally
        {
            if (acquired)
            {
                _lifecycleLock.Release();
            }
            _lifecycleLock.Dispose();
        }
    }

    [DllImport("ole32.dll")]
    private static extern int CreateBindCtx(uint reserved, out IBindCtx ppbc);

    [ComImport, Guid("29840822-5B84-11D0-BD3B-00A0C911CE86"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface ICreateDevEnum
    {
        [PreserveSig]
        int CreateClassEnumerator(ref Guid pType, out IEnumMoniker? ppEnumMoniker, int dwFlags);
    }

    [ComImport, Guid("55272A00-42CB-11CE-8135-00AA004BB851"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IPropertyBag
    {
        [PreserveSig]
        int Read([MarshalAs(UnmanagedType.LPWStr)] string pszPropName, [MarshalAs(UnmanagedType.Struct)] out object pVar, IntPtr pErrorLog);

        [PreserveSig]
        int Write([MarshalAs(UnmanagedType.LPWStr)] string pszPropName, [In, MarshalAs(UnmanagedType.Struct)] ref object pVar);
    }

    [ComImport, Guid("56A86895-0AD4-11CE-B03A-0020AF0BA770"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IBaseFilter
    {
    }

    [ComImport, Guid("56A868A9-0AD4-11CE-B03A-0020AF0BA770"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IGraphBuilder
    {
        [PreserveSig]
        int AddFilter([In] IBaseFilter pFilter, [In, MarshalAs(UnmanagedType.LPWStr)] string pName);
        [PreserveSig]
        int RemoveFilter([In] IBaseFilter pFilter);
        [PreserveSig]
        int EnumFilters(out IntPtr ppEnum);
        [PreserveSig]
        int FindFilterByName([In, MarshalAs(UnmanagedType.LPWStr)] string pName, out IBaseFilter? ppFilter);
        [PreserveSig]
        int ConnectDirect(IntPtr ppinOut, IntPtr ppinIn, IntPtr pmt);
        [PreserveSig]
        int Reconnect(IntPtr ppin);
        [PreserveSig]
        int Disconnect(IntPtr ppin);
        [PreserveSig]
        int SetDefaultSyncSource();
    }

    [ComImport, Guid("93E5A4E0-2D50-11D2-ABFA-00A0C9C6E38D"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface ICaptureGraphBuilder2
    {
        [PreserveSig]
        int SetFiltergraph([In] IGraphBuilder pfg);
        [PreserveSig]
        int GetFiltergraph(out IGraphBuilder ppfg);
        [PreserveSig]
        int SetOutputFileName(ref Guid pType, [In, MarshalAs(UnmanagedType.LPWStr)] string lpstrFile, out IBaseFilter ppf, out IntPtr ppSink);
        [PreserveSig]
        int FindInterface(IntPtr pCategory, IntPtr pType, [In] IBaseFilter pf, ref Guid riid, out IntPtr ppint);
        [PreserveSig]
        int RenderStream([In] IntPtr pCategory, [In] IntPtr pType, [In, MarshalAs(UnmanagedType.IUnknown)] object pSource, [In] IBaseFilter? pfCompressor, [In] IBaseFilter? pfRenderer);
    }

    [ComImport, Guid("56A868B1-0AD4-11CE-B03A-0020AF0BA770"), InterfaceType(ComInterfaceType.InterfaceIsDual)]
    private interface IMediaControl
    {
        [PreserveSig]
        int Run();
        [PreserveSig]
        int Pause();
        [PreserveSig]
        int Stop();
    }

    [ComImport, Guid("6B652FFF-11FE-4FCE-92AD-0266B5D7C78F"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface ISampleGrabber
    {
        [PreserveSig]
        int SetOneShot([MarshalAs(UnmanagedType.Bool)] bool oneShot);
        [PreserveSig]
        int SetMediaType([In, MarshalAs(UnmanagedType.LPStruct)] AMMediaType pType);
        [PreserveSig]
        int GetConnectedMediaType([Out, MarshalAs(UnmanagedType.LPStruct)] AMMediaType pType);
        [PreserveSig]
        int SetBufferSamples([MarshalAs(UnmanagedType.Bool)] bool bufferThem);
        [PreserveSig]
        int GetCurrentBuffer(ref int pBufferSize, IntPtr pBuffer);
        [PreserveSig]
        int GetCurrentSample(out IntPtr ppSample);
        [PreserveSig]
        int SetCallback(IntPtr pCallback, int whichMethodToCallback);
    }

    [StructLayout(LayoutKind.Sequential)]
    private sealed class AMMediaType
    {
        public Guid majorType;
        public Guid subType;
        [MarshalAs(UnmanagedType.Bool)]
        public bool fixedSizeSamples;
        [MarshalAs(UnmanagedType.Bool)]
        public bool temporalCompression;
        public int sampleSize;
        public Guid formatType;
        public IntPtr unkPtr;
        public int formatSize;
        public IntPtr formatPtr;

        public void Free()
        {
            if (formatSize != 0 && formatPtr != IntPtr.Zero)
            {
                Marshal.FreeCoTaskMem(formatPtr);
                formatSize = 0;
                formatPtr = IntPtr.Zero;
            }
            if (unkPtr != IntPtr.Zero)
            {
                Marshal.Release(unkPtr);
                unkPtr = IntPtr.Zero;
            }
        }
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct Rect
    {
        public int Left;
        public int Top;
        public int Right;
        public int Bottom;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct BitmapInfoHeader
    {
        public int Size;
        public int Width;
        public int Height;
        public short Planes;
        public short BitCount;
        public int Compression;
        public int SizeImage;
        public int XPelsPerMeter;
        public int YPelsPerMeter;
        public int ClrUsed;
        public int ClrImportant;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct VideoInfoHeader
    {
        public Rect SrcRect;
        public Rect TargetRect;
        public int BitRate;
        public int BitErrorRate;
        public long AvgTimePerFrame;
        public BitmapInfoHeader BmiHeader;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct VideoInfoHeader2
    {
        public Rect SrcRect;
        public Rect TargetRect;
        public int BitRate;
        public int BitErrorRate;
        public long AvgTimePerFrame;
        public int InterlaceFlags;
        public int CopyProtectFlags;
        public int PictAspectRatioX;
        public int PictAspectRatioY;
        public int ControlFlags;
        public int Reserved2;
        public BitmapInfoHeader BmiHeader;
    }
}
