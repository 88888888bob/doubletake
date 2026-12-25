using System.Collections.Concurrent;
using System.Diagnostics;
using System.Runtime.CompilerServices;
using System.Runtime.InteropServices;
using System.Runtime.InteropServices.ComTypes;

namespace DoubletakeGui.Services;

/// <summary>
/// 单帧摄像头预览数据（Bgr32 像素格式，顶部起始）。调用方须通过 <see cref="TakeBuffer"/> 转移缓冲并在使用后归还缓冲池。
/// </summary>
public sealed class CameraFrameEventArgs : EventArgs
{
    private byte[]? _pixelData;

    internal CameraFrameEventArgs(byte[] pixelData, int width, int height, int stride)
    {
        _pixelData = pixelData;
        Width = width;
        Height = height;
        Stride = stride;
    }

    public byte[] PixelData => Volatile.Read(ref _pixelData) ?? Array.Empty<byte>();
    public int Width { get; }
    public int Height { get; }
    public int Stride { get; }

    /// <summary>
    /// 转移像素缓冲所有权（仅首次调用返回非空），用完后须调用 <see cref="CameraPreviewService.ReleaseFrameBuffer"/> 归还。
    /// </summary>
    public byte[]? TakeBuffer() => Interlocked.Exchange(ref _pixelData, null);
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
    private const int TargetPreviewFrameIntervalMs = 33; // ~30 fps 目标预览帧率（结合重复帧跳过与截止时间调度）
    private const int EmptyPollIntervalMs = 16;          // 首帧/空缓冲轮询间隔，加快出画
    private const long FirstFrameWarnMs = 2000;
    private const long StatsLogIntervalMs = 5000;
    private const int MaxPooledFrameBuffers = 3;         // 采集 / 待渲染 / UI 渲染三缓冲上限

    private readonly AppLogger _logger;
    private readonly SemaphoreSlim _lifecycleLock = new(1, 1);
    private readonly ConcurrentQueue<byte[]> _framePool = new();

    private CancellationTokenSource? _cts;
    private Thread? _workerThread;
    private volatile string? _activeCameraId;
    private volatile bool _disposed;
    private int _pooledBufferSize;
    private int _pooledBufferCount;

    public event EventHandler<CameraFrameEventArgs>? FrameArrived;
    public event EventHandler<string>? PreviewFailed;

    public CameraPreviewService(AppLogger logger)
    {
        _logger = logger;
    }

    public string? ActiveCameraId => _activeCameraId;
    public bool IsRunning => _workerThread is { IsAlive: true };

    /// <summary>
    /// 将渲染完毕或被丢弃的帧缓冲归还至内部三缓冲池，避免 LOH 重复分配。
    /// </summary>
    public void ReleaseFrameBuffer(byte[]? buffer)
    {
        if (buffer is null || _disposed)
        {
            return;
        }

        if (buffer.Length != Volatile.Read(ref _pooledBufferSize))
        {
            return;
        }

        if (Interlocked.Increment(ref _pooledBufferCount) <= MaxPooledFrameBuffers)
        {
            _framePool.Enqueue(buffer);
            return;
        }

        Interlocked.Decrement(ref _pooledBufferCount);
    }

    private byte[] AcquireFrameBuffer(int requiredSize)
    {
        while (_framePool.TryDequeue(out var pooled))
        {
            Interlocked.Decrement(ref _pooledBufferCount);
            if (pooled.Length == requiredSize)
            {
                return pooled;
            }
        }

        return new byte[requiredSize];
    }

    private void ClearFramePool(int nextBufferSize = 0)
    {
        Volatile.Write(ref _pooledBufferSize, nextBufferSize);
        while (_framePool.TryDequeue(out _))
        {
            Interlocked.Decrement(ref _pooledBufferCount);
        }
    }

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

            int dstStride = width * 4;
            int dstBytes = dstStride * height;
            int minSrcBytes = GetMinSourceBytes(pixelFormat, width, height);
            int initialRawSize = Math.Max(minSrcBytes, dstBytes);
            byte[] rawBuffer = new byte[initialRawSize];
            byte[] prevRawBuffer = new byte[initialRawSize];
            int prevRawLen = 0;
            IntPtr unmanagedRaw = Marshal.AllocHGlobal(rawBuffer.Length);

            ClearFramePool(dstBytes);

            bool receivedAnyFrame = false;
            bool warnedFirstFrameTimeout = false;
            long startTicks = Stopwatch.GetTimestamp();
            long statsWindowStartTicks = startTicks;
            long intervalTicks = (long)(Stopwatch.Frequency * (TargetPreviewFrameIntervalMs / 1000.0));
            long nextDeadlineTicks = startTicks + intervalTicks;

            long emittedFrames = 0;
            long dupSkippedFrames = 0;
            long pollErrorCount = 0;
            long totalGrabTicks = 0;
            long totalConvertTicks = 0;
            long maxConvertTicks = 0;
            long grabSamples = 0;
            try
            {
                while (!ct.IsCancellationRequested)
                {
                    int bufSize = 0;
                    long grabStartTicks = Stopwatch.GetTimestamp();
                    int sizeHr = grabber!.GetCurrentBuffer(ref bufSize, IntPtr.Zero);
                    if (sizeHr == VfwEWrongState || bufSize <= 0 || sizeHr < 0)
                    {
                        pollErrorCount++;
                        if (!receivedAnyFrame && !warnedFirstFrameTimeout &&
                            ElapsedMs(startTicks, Stopwatch.GetTimestamp()) >= FirstFrameWarnMs)
                        {
                            warnedFirstFrameTimeout = true;
                            _logger.Warn($"摄像头预览等待首帧超时: name={cameraName}, format={pixelFormat}, hr=0x{sizeHr:X8}, bufSize={bufSize}");
                        }
                        WaitForHandle(ct, EmptyPollIntervalMs);
                        nextDeadlineTicks = Stopwatch.GetTimestamp() + intervalTicks;
                        continue;
                    }

                    if (bufSize > rawBuffer.Length)
                    {
                        rawBuffer = new byte[bufSize];
                        Marshal.FreeHGlobal(unmanagedRaw);
                        unmanagedRaw = IntPtr.Zero;
                        unmanagedRaw = Marshal.AllocHGlobal(bufSize);
                        prevRawLen = 0;
                    }

                    int copied = bufSize;
                    int readHr = grabber.GetCurrentBuffer(ref copied, unmanagedRaw);
                    if (readHr >= 0 && copied >= minSrcBytes)
                    {
                        Marshal.Copy(unmanagedRaw, rawBuffer, 0, copied);
                        long afterGrabTicks = Stopwatch.GetTimestamp();
                        totalGrabTicks += afterGrabTicks - grabStartTicks;
                        grabSamples++;

                        // 精确 SIMD 字节对比：摄像头未产出新帧时跳过整帧色彩转换与 UI 上传
                        if (prevRawLen == copied &&
                            rawBuffer.AsSpan(0, copied).SequenceEqual(prevRawBuffer.AsSpan(0, copied)))
                        {
                            dupSkippedFrames++;
                        }
                        else
                        {
                            var handler = FrameArrived;
                            if (handler is not null)
                            {
                                byte[] dstBuffer = AcquireFrameBuffer(dstBytes);
                                long convertStartTicks = Stopwatch.GetTimestamp();
                                ConvertToTopDownBgr32(pixelFormat, rawBuffer, copied, dstBuffer, width, height, dstStride, bottomUp);
                                long convertElapsed = Stopwatch.GetTimestamp() - convertStartTicks;
                                totalConvertTicks += convertElapsed;
                                if (convertElapsed > maxConvertTicks)
                                {
                                    maxConvertTicks = convertElapsed;
                                }

                                receivedAnyFrame = true;
                                emittedFrames++;
                                var args = new CameraFrameEventArgs(dstBuffer, width, height, dstStride);
                                try
                                {
                                    handler.Invoke(this, args);
                                }
                                finally
                                {
                                    var unconsumed = args.TakeBuffer();
                                    if (unconsumed is not null)
                                    {
                                        ReleaseFrameBuffer(unconsumed);
                                    }
                                }
                            }

                            if (prevRawBuffer.Length < rawBuffer.Length)
                            {
                                prevRawBuffer = new byte[rawBuffer.Length];
                            }
                            (rawBuffer, prevRawBuffer) = (prevRawBuffer, rawBuffer);
                            prevRawLen = copied;
                        }
                    }
                    else
                    {
                        pollErrorCount++;
                    }

                    long nowTicks = Stopwatch.GetTimestamp();
                    double statsElapsedMs = ElapsedMs(statsWindowStartTicks, nowTicks);
                    if (statsElapsedMs >= StatsLogIntervalMs)
                    {
                        double fps = emittedFrames * 1000.0 / statsElapsedMs;
                        double avgGrabMs = grabSamples > 0 ? TicksToMs(totalGrabTicks) / grabSamples : 0.0;
                        double avgConvertMs = emittedFrames > 0 ? TicksToMs(totalConvertTicks) / emittedFrames : 0.0;
                        double maxConvertMs = TicksToMs(maxConvertTicks);
                        _logger.Info(
                            $"摄像头预览采集统计: name={cameraName}, format={pixelFormat}, size={width}x{height}, " +
                            $"fps={fps:0.0}, emitted={emittedFrames}, dupSkipped={dupSkippedFrames}, pollErr={pollErrorCount}, " +
                            $"avgGrabMs={avgGrabMs:0.00}, avgConvertMs={avgConvertMs:0.00}, maxConvertMs={maxConvertMs:0.00}, " +
                            $"pool={Volatile.Read(ref _pooledBufferCount)}");

                        statsWindowStartTicks = nowTicks;
                        emittedFrames = 0;
                        dupSkippedFrames = 0;
                        pollErrorCount = 0;
                        totalGrabTicks = 0;
                        totalConvertTicks = 0;
                        maxConvertTicks = 0;
                        grabSamples = 0;
                    }

                    WaitUntilNextFrame(ct, ref nextDeadlineTicks, intervalTicks);
                }
            }
            finally
            {
                if (unmanagedRaw != IntPtr.Zero)
                {
                    Marshal.FreeHGlobal(unmanagedRaw);
                    unmanagedRaw = IntPtr.Zero;
                }
                ClearFramePool();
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

    private static void ConvertToTopDownBgr32(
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
            case PreviewPixelFormat.Rgb32:
            {
                int srcStride = width * 4;
                if (srcLen < srcStride * height)
                {
                    return;
                }
                if (!bottomUp)
                {
                    Buffer.BlockCopy(src, 0, dst, 0, dstStride * height);
                    return;
                }
                for (int y = 0; y < height; y++)
                {
                    int srcY = height - 1 - y;
                    Buffer.BlockCopy(src, srcY * srcStride, dst, y * dstStride, srcStride);
                }
                break;
            }
            case PreviewPixelFormat.Rgb24:
            {
                int srcStride = (width * 3 + 3) & ~3;
                if (srcLen < srcStride * height)
                {
                    return;
                }
                for (int y = 0; y < height; y++)
                {
                    int srcY = bottomUp ? (height - 1 - y) : y;
                    ReadOnlySpan<byte> sRow = src.AsSpan(srcY * srcStride, width * 3);
                    Span<uint> dRow = MemoryMarshal.Cast<byte, uint>(dst.AsSpan(y * dstStride, width * 4));
                    for (int x = 0; x < width; x++)
                    {
                        int s = x * 3;
                        dRow[x] = 0xFF000000u | ((uint)sRow[s + 2] << 16) | ((uint)sRow[s + 1] << 8) | sRow[s];
                    }
                }
                break;
            }
            case PreviewPixelFormat.Nv12:
            {
                int uvOffset = width * height;
                int safeW = width & ~1;
                int safeH = height & ~1;
                if (srcLen < uvOffset + (safeH >> 1) * width)
                {
                    return;
                }
                for (int y = 0; y < safeH; y++)
                {
                    ReadOnlySpan<byte> yRow = src.AsSpan(y * width, safeW);
                    ReadOnlySpan<byte> uvRow = src.AsSpan(uvOffset + (y >> 1) * width, safeW);
                    Span<uint> dRow = MemoryMarshal.Cast<byte, uint>(dst.AsSpan(y * dstStride, safeW * 4));
                    for (int x = 0; x < safeW; x += 2)
                    {
                        int d = uvRow[x] - 128;
                        int e = uvRow[x + 1] - 128;
                        int rOff = 409 * e + 128;
                        int gOff = -100 * d - 208 * e + 128;
                        int bOff = 516 * d + 128;

                        int c0 = 298 * (yRow[x] - 16);
                        dRow[x] = PackBgr32(c0 + bOff, c0 + gOff, c0 + rOff);

                        int c1 = 298 * (yRow[x + 1] - 16);
                        dRow[x + 1] = PackBgr32(c1 + bOff, c1 + gOff, c1 + rOff);
                    }
                }
                break;
            }
            case PreviewPixelFormat.Yuy2:
            {
                int srcStride = width * 2;
                int safeW = width & ~1;
                if (srcLen < srcStride * height)
                {
                    return;
                }
                for (int y = 0; y < height; y++)
                {
                    ReadOnlySpan<byte> sRow = src.AsSpan(y * srcStride, safeW * 2);
                    Span<uint> dRow = MemoryMarshal.Cast<byte, uint>(dst.AsSpan(y * dstStride, safeW * 4));
                    for (int x = 0; x < safeW; x += 2)
                    {
                        int s = x * 2;
                        int c0 = 298 * (sRow[s] - 16);
                        int d = sRow[s + 1] - 128;
                        int c1 = 298 * (sRow[s + 2] - 16);
                        int e = sRow[s + 3] - 128;
                        int rOff = 409 * e + 128;
                        int gOff = -100 * d - 208 * e + 128;
                        int bOff = 516 * d + 128;

                        dRow[x] = PackBgr32(c0 + bOff, c0 + gOff, c0 + rOff);
                        dRow[x + 1] = PackBgr32(c1 + bOff, c1 + gOff, c1 + rOff);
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
                    int uvRowOffset = (y >> 1) * halfW;
                    ReadOnlySpan<byte> yRow = src.AsSpan(y * width, safeW);
                    ReadOnlySpan<byte> uRow = src.AsSpan(uOffset + uvRowOffset, halfW);
                    ReadOnlySpan<byte> vRow = src.AsSpan(vOffset + uvRowOffset, halfW);
                    Span<uint> dRow = MemoryMarshal.Cast<byte, uint>(dst.AsSpan(y * dstStride, safeW * 4));
                    for (int x = 0; x < safeW; x += 2)
                    {
                        int uvIdx = x >> 1;
                        int d = uRow[uvIdx] - 128;
                        int e = vRow[uvIdx] - 128;
                        int rOff = 409 * e + 128;
                        int gOff = -100 * d - 208 * e + 128;
                        int bOff = 516 * d + 128;

                        int c0 = 298 * (yRow[x] - 16);
                        dRow[x] = PackBgr32(c0 + bOff, c0 + gOff, c0 + rOff);

                        int c1 = 298 * (yRow[x + 1] - 16);
                        dRow[x + 1] = PackBgr32(c1 + bOff, c1 + gOff, c1 + rOff);
                    }
                }
                break;
            }
        }
    }

    [MethodImpl(MethodImplOptions.AggressiveInlining)]
    private static uint PackBgr32(int bScaled, int gScaled, int rScaled)
    {
        int b = bScaled >> 8;
        int g = gScaled >> 8;
        int r = rScaled >> 8;
        uint bu = (uint)b <= 255u ? (uint)b : (b < 0 ? 0u : 255u);
        uint gu = (uint)g <= 255u ? (uint)g : (g < 0 ? 0u : 255u);
        uint ru = (uint)r <= 255u ? (uint)r : (r < 0 ? 0u : 255u);
        return 0xFF000000u | (ru << 16) | (gu << 8) | bu;
    }

    private static double ElapsedMs(long startTicks, long endTicks)
        => (endTicks - startTicks) * 1000.0 / Stopwatch.Frequency;

    private static double TicksToMs(long ticks)
        => ticks * 1000.0 / Stopwatch.Frequency;

    private static void WaitUntilNextFrame(CancellationToken ct, ref long nextDeadlineTicks, long intervalTicks)
    {
        long nowTicks = Stopwatch.GetTimestamp();
        long remainingTicks = nextDeadlineTicks - nowTicks;
        if (remainingTicks > 0)
        {
            int waitMs = (int)Math.Ceiling(remainingTicks * 1000.0 / Stopwatch.Frequency);
            WaitForHandle(ct, waitMs);
            nextDeadlineTicks += intervalTicks;
            if (nextDeadlineTicks <= Stopwatch.GetTimestamp())
            {
                nextDeadlineTicks = Stopwatch.GetTimestamp() + intervalTicks;
            }
            return;
        }

        ct.ThrowIfCancellationRequested();
        // 已落后于目标节奏时重置截止时间，避免突发连续补帧占满 CPU
        nextDeadlineTicks = nowTicks + intervalTicks;
    }

    private static void WaitForHandle(CancellationToken ct, int milliseconds)
    {
        if (ct.WaitHandle.WaitOne(milliseconds))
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
            ClearFramePool();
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
