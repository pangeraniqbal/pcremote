using System.Runtime.InteropServices;

namespace PCRemote;

/// <summary>
/// Interop COM langsung &amp; ringan (tanpa dependensi SharpDX/Vortice) untuk:
/// - Direct3D 11 &amp; DXGI Desktop Duplication (tangkapan layar zero-copy 60 FPS langsung dari GPU)
/// - Media Foundation Video Processor MFT (konversi warna BGRA -&gt; NV12 di GPU)
/// - Media Foundation H.264 Hardware Encoder MFT (Intel QuickSync / NVENC / AMF) + Software MFT fallback
/// Seluruh slot vtable, GUID, dan layout struct diverifikasi 1:1 terhadap Windows SDK (dxgi1_2.h, d3d11.h, mfobjects.h, mftransform.h, codecapi.h, strmif.h).
/// </summary>
static class DxMf
{
    // ---- Konstanta D3D11 / DXGI ----
    public const int D3D_DRIVER_TYPE_UNKNOWN = 0;
    public const int D3D_DRIVER_TYPE_HARDWARE = 1;
    public const uint D3D11_SDK_VERSION = 7;
    public const uint D3D11_CREATE_DEVICE_BGRA_SUPPORT = 0x20;
    public const uint D3D11_CREATE_DEVICE_VIDEO_SUPPORT = 0x800;

    public const uint DXGI_FORMAT_B8G8R8A8_UNORM = 87;
    public const uint DXGI_FORMAT_NV12 = 103;

    public const uint D3D11_USAGE_DEFAULT = 0;
    public const uint D3D11_USAGE_STAGING = 3;
    public const uint D3D11_BIND_SHADER_RESOURCE = 0x8;
    public const uint D3D11_BIND_RENDER_TARGET = 0x20;
    public const uint D3D11_CPU_ACCESS_READ = 0x20000;
    public const uint D3D11_RESOURCE_MISC_GDI_COMPATIBLE = 0x200;
    public const uint D3D11_MAP_READ = 1;

    public const int DXGI_ERROR_ACCESS_LOST = unchecked((int)0x887A0026);
    public const int DXGI_ERROR_WAIT_TIMEOUT = unchecked((int)0x887A0027);
    public const int DXGI_ERROR_INVALID_CALL = unchecked((int)0x887A0001);
    public const int E_ACCESSDENIED = unchecked((int)0x80070005);

    // ---- Konstanta Media Foundation ----
    public const uint MF_VERSION = 0x00020070;
    public const uint MFSTARTUP_NOSOCKET = 1;
    public const uint CLSCTX_INPROC_SERVER = 1;

    public const uint MFT_ENUM_FLAG_SYNCMFT = 0x00000001;
    public const uint MFT_ENUM_FLAG_ASYNCMFT = 0x00000002;
    public const uint MFT_ENUM_FLAG_HARDWARE = 0x00000004;
    public const uint MFT_ENUM_FLAG_SORTANDFILTER = 0x00000040;

    public const uint MFT_MESSAGE_COMMAND_FLUSH = 0x00000000;
    public const uint MFT_MESSAGE_SET_D3D_MANAGER = 0x00000002;
    public const uint MFT_MESSAGE_NOTIFY_BEGIN_STREAMING = 0x10000000;
    public const uint MFT_MESSAGE_NOTIFY_END_STREAMING = 0x10000001;
    public const uint MFT_MESSAGE_NOTIFY_END_OF_STREAM = 0x10000002;
    public const uint MFT_MESSAGE_NOTIFY_START_OF_STREAM = 0x10000003;

    public const uint MFT_OUTPUT_STREAM_PROVIDES_SAMPLES = 0x00000100;
    public const uint MFT_OUTPUT_STREAM_CAN_PROVIDE_SAMPLES = 0x00000200;

    public const uint MF_EVENT_FLAG_NO_WAIT = 0x00000001;
    public const uint METransformNeedInput = 601;
    public const uint METransformHaveOutput = 602;
    public const uint METransformDrainComplete = 603;
    public const uint METransformMarker = 604;

    public const int MF_E_NOTACCEPTING = unchecked((int)0xC00D36B5);
    public const int MF_E_NO_EVENTS_AVAILABLE = unchecked((int)0xC00D3E80);
    public const int MF_E_TRANSFORM_NEED_MORE_INPUT = unchecked((int)0xC00D6D72);
    public const int MF_E_TRANSFORM_STREAM_CHANGE = unchecked((int)0xC00D6D61);

    public const uint MFVideoInterlace_Progressive = 2;
    public const uint eAVEncH264VProfile_Base = 66;
    public const uint eAVEncH264VProfile_Main = 77;
    public const uint eAVEncH264VProfile_High = 100;
    public const uint eAVEncCommonRateControlMode_CBR = 0;
    public const uint eAVEncCommonRateControlMode_LowDelayVBR = 4;

    // ---- IID & CLSID ----
    public static readonly Guid IID_IDXGIFactory1 = new("770aae78-f26f-4dba-a829-253c83d1b387");
    public static readonly Guid IID_ID3D11Texture2D = new("6f15aaf2-d208-4e89-9ab4-489535d34f9c");
    public static readonly Guid IID_IMFTransform = new("bf94c121-5b05-4e6f-8000-ba598961414d");
    public static readonly Guid CLSID_VideoProcessorMFT = new("88753b26-5b24-49bd-b2e7-0c445c78c982");
    public static readonly Guid CLSID_CMSH264EncoderMFT = new("6ca50344-051a-4ded-9779-a43305165e35");

    // ---- Media Foundation Category / Format / Attribute GUIDs ----
    public static readonly Guid MFT_CATEGORY_VIDEO_ENCODER = new("f79eac7d-e545-4387-bdee-d647d7bde42a");
    public static readonly Guid MFMediaType_Video = new("73646976-0000-0010-8000-00aa00389b71");
    public static readonly Guid MFVideoFormat_H264 = new("34363248-0000-0010-8000-00aa00389b71");
    public static readonly Guid MFVideoFormat_NV12 = new("3231564e-0000-0010-8000-00aa00389b71");
    public static readonly Guid MFVideoFormat_ARGB32 = new("00000015-0000-0010-8000-00aa00389b71");
    public static readonly Guid MFVideoFormat_RGB32 = new("00000016-0000-0010-8000-00aa00389b71");

    public static readonly Guid MF_MT_MAJOR_TYPE = new("48eba18e-f8c9-4687-bf11-0a74c9f96a8f");
    public static readonly Guid MF_MT_SUBTYPE = new("f7e34c9a-42e8-4714-b74b-cb29d72c35e5");
    public static readonly Guid MF_MT_FRAME_SIZE = new("1652c33d-d6b2-4012-b834-72030849a37d");
    public static readonly Guid MF_MT_FRAME_RATE = new("c459a2e8-3d2c-4e44-b132-fee5156c7bb0");
    public static readonly Guid MF_MT_AVG_BITRATE = new("20332624-fb0d-4d9e-bd0d-cbf6786c102e");
    public static readonly Guid MF_MT_INTERLACE_MODE = new("e2724bb8-e676-4806-b4b2-a8d6efb44ccd");
    public static readonly Guid MF_MT_PIXEL_ASPECT_RATIO = new("c6376a1e-8d0a-4027-be45-6d9a0ad39bb6");
    public static readonly Guid MF_MT_MPEG2_PROFILE = new("ad76a80b-2d5c-4e0b-b375-64e520137036");
    public static readonly Guid MF_MT_MPEG_SEQUENCE_HEADER = new("3c036de7-3ad0-4c9e-9216-ee6d6ac21cb3");
    public static readonly Guid MF_MT_ALL_SAMPLES_INDEPENDENT = new("c9173739-5e56-461c-b713-46fb995cb95f");
    public static readonly Guid MF_MT_DEFAULT_STRIDE = new("644b4e48-1e02-4516-b0eb-c01ca9d49ac6");

    public static readonly Guid MF_TRANSFORM_ASYNC = new("f81a699a-649a-497d-8c73-29f8fed6ad7a");
    public static readonly Guid MF_TRANSFORM_ASYNC_UNLOCK = new("e5666d6b-3422-4eb6-a421-da7db1f8e207");
    public static readonly Guid MF_SA_D3D11_AWARE = new("206b4fc8-fcf9-4c51-afe3-9764369e33a0");
    public static readonly Guid MF_XVP_DISABLE_FRC = new("2c0afa19-7a97-4d5a-9ee8-16d4fc518d8c");
    public static readonly Guid MFSampleExtension_CleanPoint = new("9cdf01d8-a0f0-43ba-b077-eaa06cbd728a");
    public static readonly Guid MFT_FRIENDLY_NAME_Attribute = new("314ffbae-5b41-4c95-9c19-4e7d586face3");

    // ---- CodecAPI GUIDs (codecapi.h) ----
    public static readonly Guid CODECAPI_AVLowLatencyMode = new("9c27891a-ed7a-40e1-88e8-b22727a024ee");
    public static readonly Guid CODECAPI_AVEncCommonRateControlMode = new("1c0608e9-370c-4710-8a58-cb6181c42423");
    public static readonly Guid CODECAPI_AVEncCommonMeanBitRate = new("f7222374-2144-4815-b550-a37f8e12ee52");
    public static readonly Guid CODECAPI_AVEncMPVDefaultBPictureCount = new("8d390aac-dc5c-4200-b57f-814d04babab2");
    public static readonly Guid CODECAPI_AVEncMPVGOPSize = new("95f31b26-95a4-41aa-9303-246a7fc6eef1");
    public static readonly Guid CODECAPI_AVEncVideoForceKeyFrame = new("398c1b98-8353-475a-9ef2-8f265d260345");
    public static readonly Guid CODECAPI_AVEncCommonQualityVsSpeed = new("98332df8-03cd-476b-89fa-3f9e442dec9f");

    public static ulong PackU64(uint high, uint low) => ((ulong)high << 32) | low;

    // ---- Structs ----
    [StructLayout(LayoutKind.Sequential)]
    public struct DXGI_SAMPLE_DESC
    {
        public uint Count;
        public uint Quality;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct D3D11_TEXTURE2D_DESC
    {
        public uint Width;
        public uint Height;
        public uint MipLevels;
        public uint ArraySize;
        public uint Format;
        public DXGI_SAMPLE_DESC SampleDesc;
        public uint Usage;
        public uint BindFlags;
        public uint CPUAccessFlags;
        public uint MiscFlags;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct D3D11_MAPPED_SUBRESOURCE
    {
        public IntPtr pData;
        public uint RowPitch;
        public uint DepthPitch;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct D3D11_BOX
    {
        public uint left;
        public uint top;
        public uint front;
        public uint right;
        public uint bottom;
        public uint back;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct DXGI_OUTDUPL_POINTER_POSITION
    {
        public int X;
        public int Y;
        public int Visible;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct DXGI_OUTDUPL_FRAME_INFO
    {
        public long LastPresentTime;
        public long LastMouseUpdateTime;
        public uint AccumulatedFrames;
        public int RectsCoalesced;
        public int ProtectedContentMaskedOut;
        public DXGI_OUTDUPL_POINTER_POSITION PointerPosition;
        public uint TotalMetadataBufferSize;
        public uint PointerShapeBufferSize;
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    public struct DXGI_OUTPUT_DESC
    {
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)]
        public string DeviceName;
        public int Left;
        public int Top;
        public int Right;
        public int Bottom;
        public int AttachedToDesktop;
        public int Rotation;
        public IntPtr Monitor;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct MFT_REGISTER_TYPE_INFO
    {
        public Guid guidMajorType;
        public Guid guidSubtype;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct MFT_INPUT_STREAM_INFO
    {
        public long hnsMaxLatency;
        public uint dwFlags;
        public uint cbSize;
        public uint cbMaxLookahead;
        public uint cbAlignment;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct MFT_OUTPUT_STREAM_INFO
    {
        public uint dwFlags;
        public uint cbSize;
        public uint cbAlignment;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct MFT_OUTPUT_DATA_BUFFER
    {
        public uint dwStreamID;
        public IntPtr pSample;
        public uint dwStatus;
        public IntPtr pEvents;
    }

    // ---- P/Invokes ----
    [DllImport("dxgi.dll")]
    public static extern int CreateDXGIFactory1(ref Guid riid, out IDXGIFactory1? ppFactory);

    [DllImport("d3d11.dll")]
    public static extern int D3D11CreateDevice(
        IntPtr pAdapter,
        int DriverType,
        IntPtr Software,
        uint Flags,
        [MarshalAs(UnmanagedType.LPArray)] uint[]? pFeatureLevels,
        uint FeatureLevels,
        uint SDKVersion,
        out ID3D11Device? ppDevice,
        out uint pFeatureLevel,
        out ID3D11DeviceContext? ppImmediateContext);

    [DllImport("ole32.dll")]
    public static extern int CoCreateInstance(
        ref Guid rclsid,
        IntPtr pUnkOuter,
        uint dwClsContext,
        ref Guid riid,
        [MarshalAs(UnmanagedType.IUnknown)] out object? ppv);

    [DllImport("mfplat.dll")]
    public static extern int MFStartup(uint version, uint dwFlags);

    [DllImport("mfplat.dll")]
    public static extern int MFShutdown();

    [DllImport("mfplat.dll")]
    public static extern int MFCreateMediaType(out IMFMediaType? ppMFType);

    [DllImport("mfplat.dll")]
    public static extern int MFCreateSample(out IMFSample? ppIMFSample);

    [DllImport("mfplat.dll")]
    public static extern int MFCreateMemoryBuffer(uint cbMaxLength, out IMFMediaBuffer? ppBuffer);

    [DllImport("mfplat.dll")]
    public static extern int MFCreateDXGIDeviceManager(out uint resetToken, out IMFDXGIDeviceManager? ppDeviceManager);

    [DllImport("mfplat.dll")]
    public static extern int MFCreateDXGISurfaceBuffer(
        ref Guid riid,
        IntPtr punkSurface,
        uint uSubresourceIndex,
        [MarshalAs(UnmanagedType.Bool)] bool fBottomUpWhenLinear,
        out IMFMediaBuffer? ppBuffer);

    [DllImport("mfplat.dll")]
    public static extern int MFTEnumEx(
        Guid guidCategory,
        uint Flags,
        IntPtr pInputType,
        ref MFT_REGISTER_TYPE_INFO pOutputType,
        out IntPtr pppMFTActivate,
        out uint pnumMFTActivate);

    // ---- Direct3D 11 & DXGI COM Interfaces ----
    [ComImport, Guid("9B7E4E00-342C-4106-A19F-4F2704F689F0"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface ID3D10Multithread
    {
        /*3*/ void Enter();
        /*4*/ void Leave();
        /*5*/ [return: MarshalAs(UnmanagedType.Bool)] bool SetMultithreadProtected([MarshalAs(UnmanagedType.Bool)] bool bMTProtect);
        /*6*/ [return: MarshalAs(UnmanagedType.Bool)] bool GetMultithreadProtected();
    }

    [ComImport, Guid("db6f6ddb-ac77-4e88-8253-819df9bbf140"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface ID3D11Device
    {
        /*3*/ [PreserveSig] int _CreateBuffer();
        /*4*/ [PreserveSig] int _CreateTexture1D();
        /*5*/ [PreserveSig] int CreateTexture2D(ref D3D11_TEXTURE2D_DESC pDesc, IntPtr pInitialData, out ID3D11Texture2D? ppTexture2D);
    }

    [ComImport, Guid("6f15aaf2-d208-4e89-9ab4-489535d34f9c"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface ID3D11Texture2D
    {
        /*3*/ void _GetDevice();
        /*4*/ [PreserveSig] int _GetPrivateData();
        /*5*/ [PreserveSig] int _SetPrivateData();
        /*6*/ [PreserveSig] int _SetPrivateDataInterface();
        /*7*/ void _GetType();
        /*8*/ void _SetEvictionPriority();
        /*9*/ uint _GetEvictionPriority();
        /*10*/ void GetDesc(out D3D11_TEXTURE2D_DESC pDesc);
    }

    [ComImport, Guid("c0bfa96c-e089-44fb-8eaf-26f8796190da"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface ID3D11DeviceContext
    {
        /*3*/ void _GetDevice();
        /*4*/ [PreserveSig] int _GetPrivateData();
        /*5*/ [PreserveSig] int _SetPrivateData();
        /*6*/ [PreserveSig] int _SetPrivateDataInterface();
        /*7*/ void _VSSetConstantBuffers();
        /*8*/ void _PSSetShaderResources();
        /*9*/ void _PSSetShader();
        /*10*/ void _PSSetSamplers();
        /*11*/ void _VSSetShader();
        /*12*/ void _DrawIndexed();
        /*13*/ void _Draw();
        /*14*/ [PreserveSig] int Map(IntPtr pResource, uint Subresource, uint MapType, uint MapFlags, out D3D11_MAPPED_SUBRESOURCE pMappedResource);
        /*15*/ void Unmap(IntPtr pResource, uint Subresource);
        /*16*/ void _PSSetConstantBuffers();
        /*17*/ void _IASetInputLayout();
        /*18*/ void _IASetVertexBuffers();
        /*19*/ void _IASetIndexBuffer();
        /*20*/ void _DrawIndexedInstanced();
        /*21*/ void _DrawInstanced();
        /*22*/ void _GSSetConstantBuffers();
        /*23*/ void _GSSetShader();
        /*24*/ void _IASetPrimitiveTopology();
        /*25*/ void _VSSetShaderResources();
        /*26*/ void _VSSetSamplers();
        /*27*/ void _Begin();
        /*28*/ void _End();
        /*29*/ [PreserveSig] int _GetData();
        /*30*/ void _SetPredication();
        /*31*/ void _GSSetShaderResources();
        /*32*/ void _GSSetSamplers();
        /*33*/ void _OMSetRenderTargets();
        /*34*/ void _OMSetRenderTargetsAndUnorderedAccessViews();
        /*35*/ void _OMSetBlendState();
        /*36*/ void _OMSetDepthStencilState();
        /*37*/ void _SOSetTargets();
        /*38*/ void _DrawAuto();
        /*39*/ void _DrawIndexedInstancedIndirect();
        /*40*/ void _DrawInstancedIndirect();
        /*41*/ void _Dispatch();
        /*42*/ void _DispatchIndirect();
        /*43*/ void _RSSetState();
        /*44*/ void _RSSetViewports();
        /*45*/ void _RSSetScissorRects();
        /*46*/ void CopySubresourceRegion(IntPtr pDstResource, uint DstSubresource, uint DstX, uint DstY, uint DstZ, IntPtr pSrcResource, uint SrcSubresource, ref D3D11_BOX pSrcBox);
        /*47*/ void CopyResource(IntPtr pDstResource, IntPtr pSrcResource);
    }

    [ComImport, Guid("54ec77fa-1377-44e6-8c32-88fd5f44c84c"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IDXGIDevice
    {
        /*3*/ [PreserveSig] int _SetPrivateData();
        /*4*/ [PreserveSig] int _SetPrivateDataInterface();
        /*5*/ [PreserveSig] int _GetPrivateData();
        /*6*/ [PreserveSig] int _GetParent();
        /*7*/ [PreserveSig] int GetAdapter(out IDXGIAdapter? pAdapter);
    }

    [ComImport, Guid("770aae78-f26f-4dba-a829-253c83d1b387"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IDXGIFactory1
    {
        // IDXGIObject (3..6)
        /*3*/ [PreserveSig] int _SetPrivateData();
        /*4*/ [PreserveSig] int _SetPrivateDataInterface();
        /*5*/ [PreserveSig] int _GetPrivateData();
        /*6*/ [PreserveSig] int _GetParent();
        // IDXGIFactory (7..11)
        /*7*/ [PreserveSig] int EnumAdapters(uint Adapter, out IntPtr ppAdapter);
        /*8*/ [PreserveSig] int _MakeWindowAssociation();
        /*9*/ [PreserveSig] int _GetWindowAssociation();
        /*10*/ [PreserveSig] int _CreateSwapChain();
        /*11*/ [PreserveSig] int _CreateSoftwareAdapter();
        // IDXGIFactory1 (12..13)
        /*12*/ [PreserveSig] int EnumAdapters1(uint Adapter, out IntPtr ppAdapter);
        /*13*/ [PreserveSig] int _IsCurrent();
    }

    [ComImport, Guid("2411e7e1-12ac-4ccf-bd14-9798e8534dc0"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IDXGIAdapter
    {
        /*3*/ [PreserveSig] int _SetPrivateData();
        /*4*/ [PreserveSig] int _SetPrivateDataInterface();
        /*5*/ [PreserveSig] int _GetPrivateData();
        /*6*/ [PreserveSig] int _GetParent();
        /*7*/ [PreserveSig] int EnumOutputs(uint Output, out IntPtr ppOutput);
    }

    [ComImport, Guid("00cddea8-939b-4b83-a340-a685226666cc"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IDXGIOutput1
    {
        // IDXGIObject (3..6)
        /*3*/ [PreserveSig] int _SetPrivateData();
        /*4*/ [PreserveSig] int _SetPrivateDataInterface();
        /*5*/ [PreserveSig] int _GetPrivateData();
        /*6*/ [PreserveSig] int _GetParent();
        // IDXGIOutput (7..18)
        /*7*/ [PreserveSig] int GetDesc(out DXGI_OUTPUT_DESC pDesc);
        /*8*/ [PreserveSig] int _GetDisplayModeList();
        /*9*/ [PreserveSig] int _FindClosestMatchingMode();
        /*10*/ [PreserveSig] int _WaitForVBlank();
        /*11*/ [PreserveSig] int _TakeOwnership();
        /*12*/ void _ReleaseOwnership();
        /*13*/ [PreserveSig] int _GetGammaControlCapabilities();
        /*14*/ [PreserveSig] int _SetGammaControl();
        /*15*/ [PreserveSig] int _GetGammaControl();
        /*16*/ [PreserveSig] int _SetDisplaySurface();
        /*17*/ [PreserveSig] int _GetDisplaySurfaceData();
        /*18*/ [PreserveSig] int _GetFrameStatistics();
        // IDXGIOutput1 (19..22)
        /*19*/ [PreserveSig] int _GetDisplayModeList1();
        /*20*/ [PreserveSig] int _FindClosestMatchingMode1();
        /*21*/ [PreserveSig] int _GetDisplaySurfaceData1();
        /*22*/ [PreserveSig] int DuplicateOutput(IntPtr pDevice, out IDXGIOutputDuplication? ppOutputDuplication);
    }

    [ComImport, Guid("191cfac3-a341-470d-b26e-a864f428319c"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IDXGIOutputDuplication
    {
        /*3*/ [PreserveSig] int _SetPrivateData();
        /*4*/ [PreserveSig] int _SetPrivateDataInterface();
        /*5*/ [PreserveSig] int _GetPrivateData();
        /*6*/ [PreserveSig] int _GetParent();
        /*7*/ void _GetDesc();
        /*8*/ [PreserveSig] int AcquireNextFrame(uint TimeoutInMilliseconds, out DXGI_OUTDUPL_FRAME_INFO pFrameInfo, out IntPtr ppDesktopResource);
        /*9*/ [PreserveSig] int _GetFrameDirtyRects();
        /*10*/ [PreserveSig] int _GetFrameMoveRects();
        /*11*/ [PreserveSig] int _GetFramePointerShape();
        /*12*/ [PreserveSig] int _MapDesktopSurface();
        /*13*/ [PreserveSig] int _UnMapDesktopSurface();
        /*14*/ [PreserveSig] int ReleaseFrame();
    }

    [ComImport, Guid("4AE63092-6327-4c1b-80AE-BFE12EA32B86"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IDXGISurface1
    {
        /*3*/ [PreserveSig] int _SetPrivateData();
        /*4*/ [PreserveSig] int _SetPrivateDataInterface();
        /*5*/ [PreserveSig] int _GetPrivateData();
        /*6*/ [PreserveSig] int _GetParent();
        /*7*/ [PreserveSig] int _GetDevice();
        /*8*/ [PreserveSig] int _GetDesc();
        /*9*/ [PreserveSig] int _Map();
        /*10*/ [PreserveSig] int _Unmap();
        /*11*/ [PreserveSig] int GetDC([MarshalAs(UnmanagedType.Bool)] bool Discard, out IntPtr phdc);
        /*12*/ [PreserveSig] int ReleaseDC(IntPtr pDirtyRect);
    }

    // ---- Media Foundation COM Interfaces ----
    [ComImport, Guid("2cd2d921-c447-44a7-a13c-4adabfc247e3"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IMFAttributes
    {
        /*3*/ [PreserveSig] int _GetItem();
        /*4*/ [PreserveSig] int _GetItemType();
        /*5*/ [PreserveSig] int _CompareItem();
        /*6*/ [PreserveSig] int _Compare();
        /*7*/ [PreserveSig] int GetUINT32(ref Guid guidKey, out uint punValue);
        /*8*/ [PreserveSig] int GetUINT64(ref Guid guidKey, out ulong punValue);
        /*9*/ [PreserveSig] int _GetDouble();
        /*10*/ [PreserveSig] int GetGUID(ref Guid guidKey, out Guid pguidValue);
        /*11*/ [PreserveSig] int _GetStringLength();
        /*12*/ [PreserveSig] int _GetString();
        /*13*/ [PreserveSig] int _GetAllocatedString();
        /*14*/ [PreserveSig] int GetBlobSize(ref Guid guidKey, out uint pcbBlobSize);
        /*15*/ [PreserveSig] int GetBlob(ref Guid guidKey, [Out, MarshalAs(UnmanagedType.LPArray)] byte[] pBuf, uint cbBufSize, out uint pcbBlobSize);
        /*16*/ [PreserveSig] int _GetAllocatedBlob();
        /*17*/ [PreserveSig] int _GetUnknown();
        /*18*/ [PreserveSig] int _SetItem();
        /*19*/ [PreserveSig] int _DeleteItem();
        /*20*/ [PreserveSig] int _DeleteAllItems();
        /*21*/ [PreserveSig] int SetUINT32(ref Guid guidKey, uint unValue);
        /*22*/ [PreserveSig] int SetUINT64(ref Guid guidKey, ulong unValue);
        /*23*/ [PreserveSig] int _SetDouble();
        /*24*/ [PreserveSig] int SetGUID(ref Guid guidKey, ref Guid guidValue);
        /*25*/ [PreserveSig] int _SetString();
        /*26*/ [PreserveSig] int _SetBlob();
        /*27*/ [PreserveSig] int _SetUnknown();
        /*28*/ [PreserveSig] int _LockStore();
        /*29*/ [PreserveSig] int _UnlockStore();
        /*30*/ [PreserveSig] int _GetCount();
        /*31*/ [PreserveSig] int _GetItemByIndex();
        /*32*/ [PreserveSig] int _CopyAllItems();
    }

    [ComImport, Guid("44ae0fa8-ea31-4109-8d2e-4cae4997c555"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IMFMediaType
    {
        // IMFAttributes (3..32)
        /*3*/ [PreserveSig] int _GetItem();
        /*4*/ [PreserveSig] int _GetItemType();
        /*5*/ [PreserveSig] int _CompareItem();
        /*6*/ [PreserveSig] int _Compare();
        /*7*/ [PreserveSig] int GetUINT32(ref Guid guidKey, out uint punValue);
        /*8*/ [PreserveSig] int GetUINT64(ref Guid guidKey, out ulong punValue);
        /*9*/ [PreserveSig] int _GetDouble();
        /*10*/ [PreserveSig] int GetGUID(ref Guid guidKey, out Guid pguidValue);
        /*11*/ [PreserveSig] int _GetStringLength();
        /*12*/ [PreserveSig] int _GetString();
        /*13*/ [PreserveSig] int _GetAllocatedString();
        /*14*/ [PreserveSig] int GetBlobSize(ref Guid guidKey, out uint pcbBlobSize);
        /*15*/ [PreserveSig] int GetBlob(ref Guid guidKey, [Out, MarshalAs(UnmanagedType.LPArray)] byte[] pBuf, uint cbBufSize, out uint pcbBlobSize);
        /*16*/ [PreserveSig] int _GetAllocatedBlob();
        /*17*/ [PreserveSig] int _GetUnknown();
        /*18*/ [PreserveSig] int _SetItem();
        /*19*/ [PreserveSig] int _DeleteItem();
        /*20*/ [PreserveSig] int _DeleteAllItems();
        /*21*/ [PreserveSig] int SetUINT32(ref Guid guidKey, uint unValue);
        /*22*/ [PreserveSig] int SetUINT64(ref Guid guidKey, ulong unValue);
        /*23*/ [PreserveSig] int _SetDouble();
        /*24*/ [PreserveSig] int SetGUID(ref Guid guidKey, ref Guid guidValue);
        /*25*/ [PreserveSig] int _SetString();
        /*26*/ [PreserveSig] int _SetBlob();
        /*27*/ [PreserveSig] int _SetUnknown();
        /*28*/ [PreserveSig] int _LockStore();
        /*29*/ [PreserveSig] int _UnlockStore();
        /*30*/ [PreserveSig] int _GetCount();
        /*31*/ [PreserveSig] int _GetItemByIndex();
        /*32*/ [PreserveSig] int _CopyAllItems();
        // IMFMediaType (33..37)
        /*33*/ [PreserveSig] int _GetMajorType();
        /*34*/ [PreserveSig] int _IsCompressedFormat();
        /*35*/ [PreserveSig] int _IsEqual();
        /*36*/ [PreserveSig] int _GetRepresentation();
        /*37*/ [PreserveSig] int _FreeRepresentation();
    }

    [ComImport, Guid("7FEE9E9A-4A89-47a6-899C-B6A53A70FB67"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IMFActivate
    {
        // IMFAttributes (3..32)
        /*3*/ [PreserveSig] int _GetItem();
        /*4*/ [PreserveSig] int _GetItemType();
        /*5*/ [PreserveSig] int _CompareItem();
        /*6*/ [PreserveSig] int _Compare();
        /*7*/ [PreserveSig] int GetUINT32(ref Guid guidKey, out uint punValue);
        /*8*/ [PreserveSig] int _GetUINT64();
        /*9*/ [PreserveSig] int _GetDouble();
        /*10*/ [PreserveSig] int _GetGUID();
        /*11*/ [PreserveSig] int GetStringLength(ref Guid guidKey, out uint pcchLength);
        /*12*/ [PreserveSig] int GetString(ref Guid guidKey, [Out, MarshalAs(UnmanagedType.LPWStr)] System.Text.StringBuilder pwszValue, uint cchBufSize, out uint pcchLength);
        /*13*/ [PreserveSig] int _GetAllocatedString();
        /*14*/ [PreserveSig] int _GetBlobSize();
        /*15*/ [PreserveSig] int _GetBlob();
        /*16*/ [PreserveSig] int _GetAllocatedBlob();
        /*17*/ [PreserveSig] int _GetUnknown();
        /*18*/ [PreserveSig] int _SetItem();
        /*19*/ [PreserveSig] int _DeleteItem();
        /*20*/ [PreserveSig] int _DeleteAllItems();
        /*21*/ [PreserveSig] int _SetUINT32();
        /*22*/ [PreserveSig] int _SetUINT64();
        /*23*/ [PreserveSig] int _SetDouble();
        /*24*/ [PreserveSig] int _SetGUID();
        /*25*/ [PreserveSig] int _SetString();
        /*26*/ [PreserveSig] int _SetBlob();
        /*27*/ [PreserveSig] int _SetUnknown();
        /*28*/ [PreserveSig] int _LockStore();
        /*29*/ [PreserveSig] int _UnlockStore();
        /*30*/ [PreserveSig] int _GetCount();
        /*31*/ [PreserveSig] int _GetItemByIndex();
        /*32*/ [PreserveSig] int _CopyAllItems();
        // IMFActivate (33..35)
        /*33*/ [PreserveSig] int ActivateObject(ref Guid riid, [MarshalAs(UnmanagedType.IUnknown)] out object? ppv);
        /*34*/ [PreserveSig] int ShutdownObject();
        /*35*/ [PreserveSig] int DetachObject();
    }

    [ComImport, Guid("045FA593-8799-42b8-BC8D-8968C6453507"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IMFMediaBuffer
    {
        /*3*/ [PreserveSig] int Lock(out IntPtr ppbBuffer, out uint pcbMaxLength, out uint pcbCurrentLength);
        /*4*/ [PreserveSig] int Unlock();
        /*5*/ [PreserveSig] int GetCurrentLength(out uint pcbCurrentLength);
        /*6*/ [PreserveSig] int SetCurrentLength(uint cbCurrentLength);
        /*7*/ [PreserveSig] int GetMaxLength(out uint pcbMaxLength);
    }

    [ComImport, Guid("7DC9D5F9-9ED9-44ec-9BBF-0600BB589FBB"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IMF2DBuffer
    {
        /*3*/ [PreserveSig] int Lock2D(out IntPtr ppbScanline0, out int plPitch);
        /*4*/ [PreserveSig] int Unlock2D();
        /*5*/ [PreserveSig] int GetScanline0AndPitch(out IntPtr pbScanline0, out int plPitch);
        /*6*/ [PreserveSig] int IsContiguousFormat([MarshalAs(UnmanagedType.Bool)] out bool pfIsContiguous);
        /*7*/ [PreserveSig] int GetContiguousLength(out uint pcbLength);
        /*8*/ [PreserveSig] int ContiguousCopyTo(IntPtr pbDestBuffer, uint cbDestBuffer);
        /*9*/ [PreserveSig] int ContiguousCopyFrom(IntPtr pbSrcBuffer, uint cbSrcBuffer);
    }

    [ComImport, Guid("c40a00f2-b93a-4d80-ae8c-5a1c634f58e4"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IMFSample
    {
        // IMFAttributes (3..32)
        /*3*/ [PreserveSig] int _GetItem();
        /*4*/ [PreserveSig] int _GetItemType();
        /*5*/ [PreserveSig] int _CompareItem();
        /*6*/ [PreserveSig] int _Compare();
        /*7*/ [PreserveSig] int GetUINT32(ref Guid guidKey, out uint punValue);
        /*8*/ [PreserveSig] int _GetUINT64();
        /*9*/ [PreserveSig] int _GetDouble();
        /*10*/ [PreserveSig] int _GetGUID();
        /*11*/ [PreserveSig] int _GetStringLength();
        /*12*/ [PreserveSig] int _GetString();
        /*13*/ [PreserveSig] int _GetAllocatedString();
        /*14*/ [PreserveSig] int _GetBlobSize();
        /*15*/ [PreserveSig] int _GetBlob();
        /*16*/ [PreserveSig] int _GetAllocatedBlob();
        /*17*/ [PreserveSig] int _GetUnknown();
        /*18*/ [PreserveSig] int _SetItem();
        /*19*/ [PreserveSig] int _DeleteItem();
        /*20*/ [PreserveSig] int _DeleteAllItems();
        /*21*/ [PreserveSig] int SetUINT32(ref Guid guidKey, uint unValue);
        /*22*/ [PreserveSig] int _SetUINT64();
        /*23*/ [PreserveSig] int _SetDouble();
        /*24*/ [PreserveSig] int _SetGUID();
        /*25*/ [PreserveSig] int _SetString();
        /*26*/ [PreserveSig] int _SetBlob();
        /*27*/ [PreserveSig] int _SetUnknown();
        /*28*/ [PreserveSig] int _LockStore();
        /*29*/ [PreserveSig] int _UnlockStore();
        /*30*/ [PreserveSig] int _GetCount();
        /*31*/ [PreserveSig] int _GetItemByIndex();
        /*32*/ [PreserveSig] int _CopyAllItems();
        // IMFSample (33..46)
        /*33*/ [PreserveSig] int GetSampleFlags(out uint pdwSampleFlags);
        /*34*/ [PreserveSig] int SetSampleFlags(uint dwSampleFlags);
        /*35*/ [PreserveSig] int GetSampleTime(out long phnsSampleTime);
        /*36*/ [PreserveSig] int SetSampleTime(long hnsSampleTime);
        /*37*/ [PreserveSig] int GetSampleDuration(out long phnsSampleDuration);
        /*38*/ [PreserveSig] int SetSampleDuration(long hnsSampleDuration);
        /*39*/ [PreserveSig] int GetBufferCount(out uint pdwBufferCount);
        /*40*/ [PreserveSig] int GetBufferByIndex(uint dwIndex, out IMFMediaBuffer? ppBuffer);
        /*41*/ [PreserveSig] int ConvertToContiguousBuffer(out IMFMediaBuffer? ppBuffer);
        /*42*/ [PreserveSig] int AddBuffer(IMFMediaBuffer pBuffer);
        /*43*/ [PreserveSig] int RemoveBufferByIndex(uint dwIndex);
        /*44*/ [PreserveSig] int RemoveAllBuffers();
        /*45*/ [PreserveSig] int GetTotalLength(out uint pcbTotalLength);
        /*46*/ [PreserveSig] int CopyToBuffer(IMFMediaBuffer pBuffer);
    }

    [ComImport, Guid("bf94c121-5b05-4e6f-8000-ba598961414d"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IMFTransform
    {
        /*3*/ [PreserveSig] int GetStreamLimits(out uint pdwInputMinimum, out uint pdwInputMaximum, out uint pdwOutputMinimum, out uint pdwOutputMaximum);
        /*4*/ [PreserveSig] int GetStreamCount(out uint pcInputStreams, out uint pcOutputStreams);
        /*5*/ [PreserveSig] int GetStreamIDs(uint dwInputIDArraySize, [Out] uint[] pdwInputIDs, uint dwOutputIDArraySize, [Out] uint[] pdwOutputIDs);
        /*6*/ [PreserveSig] int GetInputStreamInfo(uint dwInputStreamID, out MFT_INPUT_STREAM_INFO pStreamInfo);
        /*7*/ [PreserveSig] int GetOutputStreamInfo(uint dwOutputStreamID, out MFT_OUTPUT_STREAM_INFO pStreamInfo);
        /*8*/ [PreserveSig] int GetAttributes(out IMFAttributes? pAttributes);
        /*9*/ [PreserveSig] int GetInputStreamAttributes(uint dwInputStreamID, out IMFAttributes? pAttributes);
        /*10*/ [PreserveSig] int GetOutputStreamAttributes(uint dwOutputStreamID, out IMFAttributes? pAttributes);
        /*11*/ [PreserveSig] int DeleteInputStream(uint dwStreamID);
        /*12*/ [PreserveSig] int AddInputStreams(uint cStreams, [In] uint[] adwStreamIDs);
        /*13*/ [PreserveSig] int GetInputAvailableType(uint dwInputStreamID, uint dwTypeIndex, out IMFMediaType? ppType);
        /*14*/ [PreserveSig] int GetOutputAvailableType(uint dwOutputStreamID, uint dwTypeIndex, out IMFMediaType? ppType);
        /*15*/ [PreserveSig] int SetInputType(uint dwInputStreamID, IMFMediaType pType, uint dwFlags);
        /*16*/ [PreserveSig] int SetOutputType(uint dwOutputStreamID, IMFMediaType pType, uint dwFlags);
        /*17*/ [PreserveSig] int GetInputCurrentType(uint dwInputStreamID, out IMFMediaType? ppType);
        /*18*/ [PreserveSig] int GetOutputCurrentType(uint dwOutputStreamID, out IMFMediaType? ppType);
        /*19*/ [PreserveSig] int GetInputStatus(uint dwInputStreamID, out uint pdwFlags);
        /*20*/ [PreserveSig] int GetOutputStatus(out uint pdwFlags);
        /*21*/ [PreserveSig] int SetOutputBounds(long hnsLowerBound, long hnsUpperBound);
        /*22*/ [PreserveSig] int ProcessEvent(uint dwInputStreamID, IMFMediaEvent pEvent);
        /*23*/ [PreserveSig] int ProcessMessage(uint eMessage, UIntPtr ulParam);
        /*24*/ [PreserveSig] int ProcessInput(uint dwInputStreamID, IMFSample pSample, uint dwFlags);
        /*25*/ [PreserveSig] int ProcessOutput(uint dwFlags, uint cOutputBufferCount, ref MFT_OUTPUT_DATA_BUFFER pOutputSamples, out uint pdwStatus);
    }

    [ComImport, Guid("DF598932-F10C-4E39-BBA2-C308F101DAA3"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IMFMediaEvent
    {
        // IMFAttributes (3..32)
        /*3*/ [PreserveSig] int _GetItem();
        /*4*/ [PreserveSig] int _GetItemType();
        /*5*/ [PreserveSig] int _CompareItem();
        /*6*/ [PreserveSig] int _Compare();
        /*7*/ [PreserveSig] int _GetUINT32();
        /*8*/ [PreserveSig] int _GetUINT64();
        /*9*/ [PreserveSig] int _GetDouble();
        /*10*/ [PreserveSig] int _GetGUID();
        /*11*/ [PreserveSig] int _GetStringLength();
        /*12*/ [PreserveSig] int _GetString();
        /*13*/ [PreserveSig] int _GetAllocatedString();
        /*14*/ [PreserveSig] int _GetBlobSize();
        /*15*/ [PreserveSig] int _GetBlob();
        /*16*/ [PreserveSig] int _GetAllocatedBlob();
        /*17*/ [PreserveSig] int _GetUnknown();
        /*18*/ [PreserveSig] int _SetItem();
        /*19*/ [PreserveSig] int _DeleteItem();
        /*20*/ [PreserveSig] int _DeleteAllItems();
        /*21*/ [PreserveSig] int _SetUINT32();
        /*22*/ [PreserveSig] int _SetUINT64();
        /*23*/ [PreserveSig] int _SetDouble();
        /*24*/ [PreserveSig] int _SetGUID();
        /*25*/ [PreserveSig] int _SetString();
        /*26*/ [PreserveSig] int _SetBlob();
        /*27*/ [PreserveSig] int _SetUnknown();
        /*28*/ [PreserveSig] int _LockStore();
        /*29*/ [PreserveSig] int _UnlockStore();
        /*30*/ [PreserveSig] int _GetCount();
        /*31*/ [PreserveSig] int _GetItemByIndex();
        /*32*/ [PreserveSig] int _CopyAllItems();
        // IMFMediaEvent (33..36)
        /*33*/ [PreserveSig] int GetType(out uint pmet);
        /*34*/ [PreserveSig] int GetExtendedType(out Guid pguidExtendedType);
        /*35*/ [PreserveSig] int GetStatus(out int phrStatus);
        /*36*/ [PreserveSig] int _GetValue();
    }

    [ComImport, Guid("2CD0BD52-BCD5-4B89-B62C-EADC0C031E7D"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IMFMediaEventGenerator
    {
        /*3*/ [PreserveSig] int GetEvent(uint dwFlags, out IMFMediaEvent? ppEvent);
        /*4*/ [PreserveSig] int _BeginGetEvent();
        /*5*/ [PreserveSig] int _EndGetEvent();
        /*6*/ [PreserveSig] int _QueueEvent();
    }

    [ComImport, Guid("eb533d5d-2db6-40f8-97a9-494692014f07"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IMFDXGIDeviceManager
    {
        // Urutan vtable resmi Windows SDK mfobjects.h (alfabetis):
        /*3*/ [PreserveSig] int CloseDeviceHandle(IntPtr hDevice);
        /*4*/ [PreserveSig] int GetVideoService(IntPtr hDevice, ref Guid riid, [MarshalAs(UnmanagedType.IUnknown)] out object ppService);
        /*5*/ [PreserveSig] int LockDevice(IntPtr hDevice, ref Guid riid, [MarshalAs(UnmanagedType.IUnknown)] out object ppUnkDevice, [MarshalAs(UnmanagedType.Bool)] bool fBlock);
        /*6*/ [PreserveSig] int OpenDeviceHandle(out IntPtr phDevice);
        /*7*/ [PreserveSig] int ResetDevice([MarshalAs(UnmanagedType.IUnknown)] object pUnkDevice, uint resetToken);
        /*8*/ [PreserveSig] int TestDeviceHandle(IntPtr hDevice);
        /*9*/ [PreserveSig] int UnlockDevice(IntPtr hDevice, [MarshalAs(UnmanagedType.Bool)] bool fSaveState);
    }

    [ComImport, Guid("901db4c7-31ce-41a2-85dc-8fa0bf41b8da"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface ICodecAPI
    {
        /*3*/ [PreserveSig] int IsSupported(ref Guid Api);
        /*4*/ [PreserveSig] int IsModifiable(ref Guid Api);
        /*5*/ [PreserveSig] int _GetParameterRange();
        /*6*/ [PreserveSig] int _GetParameterValues();
        /*7*/ [PreserveSig] int _GetDefaultValue();
        /*8*/ [PreserveSig] int _GetValue();
        /*9*/ [PreserveSig] int SetValue(ref Guid Api, [MarshalAs(UnmanagedType.Struct)] ref object Value);
    }

    [ComImport, Guid("97ec2ea4-0dc1-4939-b536-210c19d7540b"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IMFShutdown
    {
        /*3*/ [PreserveSig] int Shutdown();
        /*4*/ [PreserveSig] int GetShutdownStatus(out uint pStatus);
    }

    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
    delegate void D3D11ContextVoidFn(IntPtr pContext);

    /// <summary>
    /// Memanggil ID3D11DeviceContext::ClearState (slot 110) lalu Flush (slot 111) agar driver GPU (Intel Iris Xe / NV / AMD)
    /// segera menghancurkan tekstur &amp; resource tertunda (deferred destruction) sebelum perangkat dilepas.
    /// </summary>
    public static void ClearAndFlushContext(ID3D11DeviceContext? ctx)
    {
        if (ctx == null) return;
        IntPtr p = IntPtr.Zero;
        try
        {
            p = Marshal.GetComInterfaceForObject(ctx, typeof(ID3D11DeviceContext));
            if (p == IntPtr.Zero) return;
            IntPtr vtbl = Marshal.ReadIntPtr(p);
            if (vtbl == IntPtr.Zero) return;
            IntPtr fnClear = Marshal.ReadIntPtr(vtbl, 110 * IntPtr.Size);
            IntPtr fnFlush = Marshal.ReadIntPtr(vtbl, 111 * IntPtr.Size);
            if (fnClear != IntPtr.Zero)
                Marshal.GetDelegateForFunctionPointer<D3D11ContextVoidFn>(fnClear)(p);
            if (fnFlush != IntPtr.Zero)
                Marshal.GetDelegateForFunctionPointer<D3D11ContextVoidFn>(fnFlush)(p);
        }
        catch { }
        finally
        {
            if (p != IntPtr.Zero) Marshal.Release(p);
        }
    }

    /// <summary>
    /// Mengembalikan pointer COM ID3D11Texture2D* (== ID3D11Resource*) yang tepat untuk D3D11 DeviceContext.CopyResource/Map/Unmap.
    /// PENTING: Jangan pernah memakai Marshal.GetIUnknownForObject(tex) untuk D3D11 karena ID3D11Texture2D adalah objek teragregasi
    /// di mana IUnknown* berbeda offset (+0x110) dari ID3D11Resource* sehingga CopyResource gagal diam-diam & menghasilkan layar hitam!
    /// Pemanggil wajib memanggil Marshal.Release() pada pointer hasil.
    /// </summary>
    public static IntPtr GetTexPtr(ID3D11Texture2D tex) =>
        Marshal.GetComInterfaceForObject(tex, typeof(ID3D11Texture2D));

    public static void SafeRelease<T>(ref T? comObj) where T : class
    {
        var o = comObj;
        comObj = null;
        if (o != null && Marshal.IsComObject(o))
        {
            try { Marshal.ReleaseComObject(o); } catch { }
        }
    }

    public static void SafeFinalRelease<T>(ref T? comObj) where T : class
    {
        var o = comObj;
        comObj = null;
        if (o != null && Marshal.IsComObject(o))
        {
            try { Marshal.FinalReleaseComObject(o); } catch { }
        }
    }
}
