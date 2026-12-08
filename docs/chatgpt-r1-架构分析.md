MacDesk 画面链路：高性能架构分析

你的问题本质上不是普通的 Android 截屏优化，而是一个跨进程、跨虚拟显示、受系统权限约束的实时图形合成问题。

我先给出核心判断：

在你列出的约束下，最有价值的优化不是继续压缩 JPEG，而是尽可能消除「虚拟屏 → CPU 可读图像 → IPC → Bitmap → Canvas」这条路径中的 CPU 参与和冗余帧处理。

你的最终目标应该是：

Guest App 仍然运行在独立的 TRUSTED VirtualDisplay 上。

Guest 的画面进入 MacDesk 自己的合成器。

合成器负责窗口遮挡、圆角、透明度、缩放、动画。

画面传输尽量使用 GPU 可消费的 Buffer，而不是 JPEG。

输入事件直接注入 Guest 所在 Display，避免额外的输入代理层。

这里有一个重要区别：

零拷贝不等于零合成；零拷贝也不等于低延迟。

即使你完全消除了 CPU 图像拷贝，Guest 的画面仍然可能经历一次虚拟显示的 SurfaceFlinger 合成，以及一次 MacDesk 自身的桌面合成。真正要优化的是整个链路的 buffer 生命周期、同步和帧调度。

一、先确定哪些路线在你的权限模型下可行

你的 TRUSTED VirtualDisplay 方案有一个非常关键的前提：shell 是 VirtualDisplay 的创建者，而不是 MacDesk 普通应用进程。

Android Framework 的 DisplayManagerService 对 TRUSTED VirtualDisplay 做权限检查，要求 ADD_TRUSTED_DISPLAY。这不是普通应用通过 Manifest 声明就能获得的权限。AOSP 源码中有明确检查。
Git at Google
+1

因此，以下方案我会按三种状态区分：

可行：普通 Android API / NDK 能实现，shell 身份只负责现有授权操作。

条件可行：技术上可以，但需要验证 API 37 小米系统的具体实现、Binder 生命周期或厂商限制。

不可行：需要 root、平台签名、系统权限，或依赖不存在的公开 API。

技术路线可行性总表

路线

	

非 root + Shizuku shell

	

性能潜力

	

建议




JPEG → Bitmap → Canvas

	

可行，现有方案

	

低

	

仅作兼容 fallback




TCP 传原始 RGBA

	

可行

	

中低

	

临时诊断，不建议最终架构




MemoryFile / ashmem 共享像素

	

条件可行

	

中

	

可减少 IPC 拷贝，但仍有 CPU 读写




Binder 传 HardwareBuffer

	

可行

	

高

	

推荐作为 Buffer 共享机制




App 创建 Surface，shell VD 输出到它

	

可行，需实机验证

	

很高

	

最值得优先实验




App 创建 SurfaceTexture，shell VD 输出到 Surface

	

可行，需实机验证

	

很高

	

推荐主路线




GLES 外部纹理合成整个桌面

	

可行

	

很高

	

最佳长期架构




Vulkan 外部内存 / AHardwareBuffer

	

可行但复杂

	

很高

	

有明确 Vulkan 需求再做




SurfaceControl.Transaction 跨进程重组

	

部分可行，权限/所有权复杂

	

高

	

不作为首选




ActivityView / ActivityEmbedding 承载任意第三方 App

	

通常不可行

	

理论上高

	

不建议投入




SurfaceView 承载 Guest

	

不满足你的遮挡要求

	

很高

	

继续排除

这里我特别强调两点：

HardwareBuffer 是共享图像存储的工具，不是自动完成跨进程显示的魔法对象。

Surface 是一个比共享 Bitmap 更适合你场景的跨进程图形接口。

Android 的 VirtualDisplay API 本身就是将显示内容渲染到调用者提供的 Surface 上。
Android Developers
+1

因此，最值得尝试的方向不是「shell 抓取一张图再发给 App」，而是「App 提供图形消费端，shell 只负责把 VirtualDisplay 的输出接到这个消费端」。

二、跨进程传帧：从 JPEG 转向 Surface / BufferQueue
2.1 先看你现在的 JPEG 链路到底浪费在哪里

目前每帧大致经过：

Guest VirtualDisplay

SurfaceFlinger 合成输出

ImageReader → CPU 读取 RGBA → 去 stride padding
JPEG 编码 → TCP → JPEG 解码 → Bitmap
Canvas 缩放 / 圆角裁剪 → App SurfaceFlinger 合成

以 720 × 1280、RGBA8888 为例：

单帧原始数据：3.52 MiB

30 FPS 原始吞吐：约 105.5 MiB/s

60 FPS 原始吞吐：约 211 MiB/s

这还没算 CPU 读取、内存写入、Bitmap 解码、GC、网络缓冲和 GPU 上传。

JPEG 的问题不仅是压缩耗时。它把一个原本可以在 GPU / gralloc Buffer 中流转的图像，强制变成了 CPU 可读的压缩字节流。

2.2 首选方案：App 创建 SurfaceTexture，shell VirtualDisplay 直接输出

这是我认为最值得你优先验证的方案。

架构：

纯文本
MacDesk App
 ├─ EGL / OpenGL ES Context
 ├─ SurfaceTexture
 │   └─ GL_TEXTURE_EXTERNAL_OES
 ├─ Surface(surfaceTexture)
 │
 └──── Binder / Shizuku IPC ────► GuestServer(shell)
                                    │
                                    ├─ createVirtualDisplay()
                                    └─ virtualDisplay.setSurface(surface)
                                                │
                                                ▼
                                     VirtualDisplay BufferQueue
                                                │
                                                ▼
                                       SurfaceFlinger
                                                │
                                                ▼
                                       SurfaceTexture
                                                │
                                                ▼
                                     GLES 桌面合成器

关键 API：

SurfaceTexture(int texName)

SurfaceTexture.setDefaultBufferSize(width, height)

SurfaceTexture.setOnFrameAvailableListener(...)

SurfaceTexture.updateTexImage()

SurfaceTexture.getTransformMatrix(float[])

SurfaceTexture.getTimestamp()

new Surface(surfaceTexture)

VirtualDisplay.setSurface(surface)

SurfaceTexture 本身就是一个 BufferQueue 消费者，可以将生产端提交的图像作为 GLES 外部纹理使用。它不需要把图像复制到 Java Bitmap。
Android Open Source Project
+1

VirtualDisplay.setSurface() 是公开 API，支持更换虚拟显示的输出 Surface。
Android Developers
+1

为什么这个方案适合 MacDesk？

因为 Surface 的生产者和消费者可以跨进程：

Surface 由 MacDesk 进程创建。

Surface 对象通过 Binder 传给 GuestServer。

GuestServer 将 Surface 绑定到 VirtualDisplay。

Guest App 的图像由 BufferQueue 交给 MacDesk 的 SurfaceTexture。

MacDesk 在自己的 GL 合成器里采样纹理。

这里的跨进程传递不是传输每一帧的像素，而是传递 BufferQueue 的生产端接口。

帧本身不经过 TCP，也不需要 JPEG。

需要注意的权限边界

这条路线不要求 MacDesk 获得 ADD_TRUSTED_DISPLAY。

shell 仍然负责：

创建 TRUSTED VirtualDisplay；

启动 Guest Activity；

调用 VirtualDisplay.setSurface()。

MacDesk 负责：

创建自己的 SurfaceTexture；

创建 Surface；

通过 Shizuku IPC 将 Surface 交给 shell 服务。

但有一个必须实机验证的点：你当前的 GuestServer 是否能通过 Shizuku 的 Binder 服务接口接收并持有跨进程传来的 Surface，以及小米 Android 17 对该 Surface 的 BufferQueue 连接是否正常。

这属于普通 Surface / Binder 机制，不是需要 root 的图形注入。

2.3 SurfaceTexture + GL 合成：遮挡、圆角、透明度都能保留

在 GLES 合成器中，每个 Guest 窗口对应一个外部纹理。

绘制时：

取窗口的矩形几何和变换矩阵。

更新 Guest SurfaceTexture 的最新 Buffer。

将外部纹理映射到窗口四边形。

在 Fragment Shader 中执行圆角裁剪。

按窗口 z-order 绘制。

最后绘制标题栏、边框、Dock、鼠标光标等桌面元素。

圆角可以通过 fragment shader 的 signed distance field 实现，透明度通过混合实现，窗口缩放和开合动画通过矩阵实现。

例如圆角裁剪可以使用：

glsl
float roundedBoxSDF(vec2 p, vec2 b, float r) {
    vec2 q = abs(p) - b + r;
    return length(max(q, 0.0))
           + min(max(q.x, q.y), 0.0) - r;
}

对于每个窗口，GPU 可以直接采样 Guest 的 Buffer，而不必先把它变成 Bitmap。

注意：外部纹理采样并不意味着完全没有 GPU 工作。Guest Buffer 仍需被 MacDesk 的最终画面采样、缩放和混合。这是你为了自绘窗口和正确遮挡必须付出的合成成本。

2.4 HardwareBuffer：可行，但我不建议把它作为第一条实现路线

HardwareBuffer / AHardwareBuffer 确实支持跨进程共享图像存储，也能被 EGL / OpenGL ES / Vulkan 使用。Android NDK 文档明确说明，Binder 传递 AHardwareBuffer 是共享同一内存区域，而不是复制图像数据。
Android Developers

但它和 SurfaceTexture 的用途不同。

机制

	

解决的问题




Surface / BufferQueue

	

持续、高频的图像生产与消费




HardwareBuffer

	

共享某个具体图像 Buffer




ImageReader

	

提供图像采集与消费队列




EGLImage

	

将 native Buffer 导入 EGL / GLES




Bitmap

	

CPU 可访问的图像存储

如果你使用 ImageReader：

Java
Image image = reader.acquireLatestImage();
HardwareBuffer buffer = image.getHardwareBuffer();

可以尝试将 HardwareBuffer 导入 EGLImage，再绑定到 GL 纹理。

但要处理：

Image 生命周期；

Buffer 所有权；

acquire / release fence；

Buffer 复用；

EGLImage 创建和销毁；

ImageReader 的队列积压。

对于持续显示的 Guest 画面，SurfaceTexture 已经帮你封装了这些 BufferQueue 细节。

因此我的建议是：

优先使用 SurfaceTexture 做持续视频流式消费；只有在需要显式管理图像 Buffer、离屏渲染或 Vulkan 混合时，再引入 HardwareBuffer。

2.5 ashmem / MemoryFile / SCM_RIGHTS：能做，但不解决根本问题
MemoryFile / ashmem

适合共享 CPU 可访问的像素缓冲。

优点：

可以减少 socket 数据复制；

可以共享一块 RGBA 内存；

不需要 JPEG 编解码。

缺点：

Guest 侧仍然要将图像写入共享内存；

App 侧仍然要读取像素；

Bitmap 或 GPU 上传仍可能产生额外拷贝；

需要自行设计 Buffer 池和同步协议。

这条路线可以作为「JPEG → 原始共享内存」的过渡方案，但不是最优终点。

SCM_RIGHTS

这是 Linux Unix Domain Socket 的文件描述符传递机制。

在 Android 上，Java 层没有一个适合你直接使用的标准 SCM_RIGHTS 高层 API；通常需要 JNI / NDK socket 实现。

它可以传递：

已经打开的共享内存 FD；

某些 native buffer 的 FD；

其他支持 FD 导出的资源。

但它只是传递资源句柄，不会自动解决图像格式、同步和 Buffer 生命周期。

TCP 原始 RGBA

比 JPEG 更简单，也方便调试，但不建议长期使用。

720 × 1280 × 4 × 60 FPS 的数据量已经超过 200 MiB/s。即使 loopback 网络不经过物理网卡，仍然存在大量 CPU 内存复制和缓存压力。

结论：如果目标是 60 FPS，优先绕过「像素字节流传输」这一整个阶段。

三、API 37：推荐的 GLES 桌面合成器实现路线

如果 MacDesk 准备长期发展，我建议把当前 Canvas 桌面逐步迁移到一个单 Activity、单 EGL Context、单最终 Surface 的 GPU 合成器。

这并不意味着必须把所有 UI 都改成复杂的 3D 引擎。你的桌面本身是规则的 2D 图形场景，GLES 反而比较直接。

3.1 建议的模块划分
纯文本
MacDesk
│
├── DesktopController
│   ├── WindowState
│   ├── ZOrder
│   ├── DockState
│   └── AnimationState
│
├── GuestDisplayManager
│   ├── Shizuku connection
│   ├── GuestServer RPC
│   ├── VirtualDisplay lifecycle
│   └── Surface handoff
│
├── GuestTexture
│   ├── SurfaceTexture
│   ├── External OES texture
│   ├── Frame timestamp
│   └── Transform matrix
│
├── DesktopRenderer
│   ├── EGL / GLES
│   ├── Window compositor
│   ├── Rounded rectangle shader
│   ├── Shadow rendering
│   ├── Dock rendering
│   └── Cursor rendering
│
└── InputRouter
    ├── Window hit testing
    ├── Coordinate transform
    ├── Gesture state
    └── Shell injection
3.2 Guest Surface 创建流程

在 MacDesk 进程中：

Java
SurfaceTexture st = new SurfaceTexture(externalTextureId);

st.setDefaultBufferSize(720, 1280);

Surface guestSurface = new Surface(st);

随后通过 Shizuku 的 Binder 服务，将 guestSurface 传给 GuestServer。

shell 侧：

Java
virtualDisplay.setSurface(guestSurface);

这里的 guestSurface 是跨进程传递的 Surface 接口，不是将 Java 对象引用直接共享给另一个进程。

当 App 侧 EGL Context 准备好后，GuestServer 才绑定 Surface，避免 Guest 开始生产图像时消费者还没有准备好。

建议生命周期：

纯文本
EGL Context ready
    ↓
SurfaceTexture ready
    ↓
Surface created
    ↓
Surface sent to shell
    ↓
VirtualDisplay.setSurface()
    ↓
Guest frames arrive
3.3 GL 帧更新流程

SurfaceTexture.OnFrameAvailableListener 不应该直接在回调中执行完整绘制。

建议只设置一个原子标记：

Java
AtomicBoolean guestFramePending = new AtomicBoolean();

回调：

Java
@Override
public void onFrameAvailable(SurfaceTexture surfaceTexture) {
    guestFramePending.set(true);
}

在 MacDesk 自己的 Choreographer / EGL 渲染循环中：

Java
if (guestFramePending.getAndSet(false)) {
    surfaceTexture.updateTexImage();

    surfaceTexture.getTransformMatrix(textureMatrix);

    long guestTimestamp = surfaceTexture.getTimestamp();
}

然后将这个 Guest Buffer 作为窗口纹理绘制。

这可以避免：

Guest 每来一帧就触发一次桌面完整绘制；

多个 Guest 帧在 App 主线程排队；

因为桌面渲染慢而积压大量旧帧。

SurfaceTexture.updateTexImage() 会获取 BufferQueue 中的新图像，并更新外部纹理。
Android Open Source Project
+1

3.4 EGLImage、GL_TEXTURE_EXTERNAL_OES、Vulkan 怎么选？
推荐

SurfaceTexture + GL_TEXTURE_EXTERNAL_OES

适合持续的 Guest 图像流。BufferQueue 和同步由 SurfaceTexture 封装，GLES 直接采样。

可选

AHardwareBuffer + EGLImage

适合显式共享 Buffer、离屏纹理、特殊图像处理。需要 JNI / NDK 扩展接口管理 EGLImage。

后期

Vulkan + AHardwareBuffer

适合已有 Vulkan 渲染架构或复杂 GPU 管线。对纯 2D 桌面来说，初期开发成本通常不值得。

ImageFormat.DEPTH 与这条链路无关。它是深度图像格式，不是通用的零拷贝颜色纹理方案。

GLExternalSurfaceImage 也不是我建议你依赖的标准公开 Android API。这里应该以公开的 SurfaceTexture、Surface、GLES 外部纹理接口为主。

3.5 Canvas 能否直接绘制外部纹理？

这是你现有架构的一个重要限制。

普通 Canvas.drawBitmap() 不能直接将 GL_TEXTURE_EXTERNAL_OES 作为纹理绘制。

因此，如果你要实现真正的 GL 合成器，应该将：

Guest 内容；

窗口边框；

标题栏；

阴影；

Dock；

光标；

动画；

都放进 GLES 渲染流程。

文字可以使用：

Paint / TextLayout 生成字形；

字形 Atlas；

预先光栅化到纹理；

或者单独使用 Android View / Canvas 绘制 UI，再由 GL 合成最终画面。

但不要在每一帧将整个 Guest 纹理重新转成 Bitmap。

四、30 FPS → 60 FPS：真正的延迟预算

你当前的端到端链路可以拆成：

𝑇
𝑡
𝑜
𝑡
𝑎
𝑙
=
𝑇
𝑔
𝑢
𝑒
𝑠
𝑡
+
𝑇
𝑣
𝑖
𝑟
𝑡
𝑢
𝑎
𝑙
𝐷
𝑖
𝑠
𝑝
𝑙
𝑎
𝑦
+
𝑇
𝑐
𝑎
𝑝
𝑡
𝑢
𝑟
𝑒
+
𝑇
𝑡
𝑟
𝑎
𝑛
𝑠
𝑓
𝑒
𝑟
+
𝑇
𝑑
𝑒
𝑐
𝑜
𝑑
𝑒
+
𝑇
𝑐
𝑜
𝑚
𝑝
𝑜
𝑠
𝑒
+
𝑇
𝑝
𝑟
𝑒
𝑠
𝑒
𝑛
𝑡
T
total
	​

=T
guest
	​

+T
virtualDisplay
	​

+T
capture
	​

+T
transfer
	​

+T
decode
	​

+T
compose
	​

+T
present
	​


60 FPS 的帧周期是 16.67 ms；30 FPS 是 33.33 ms。

但这里有一个比单纯提高帧率更重要的目标：

尽量让 MacDesk 显示最新 Guest Buffer，而不是完整消费每一帧 Guest Buffer。

4.1 当前链路的典型延迟来源

阶段

	

可能的延迟




Guest App 自己绘制

	

取决于 App 的 UI / RenderThread




Guest SurfaceFlinger 合成

	

等待虚拟显示的合成周期




ImageReader 获取帧

	

BufferQueue 等待、队列积压




JPEG 编码 / 解码

	

CPU 时间、线程调度




TCP 传输

	

内存复制、协议排队




App Canvas 绘制

	

等待下一次 VSYNC




App SurfaceFlinger 合成

	

最终提交与显示

你目前 30 FPS 限速，可能已经让画面至少每 33 ms 才有一次更新。

如果 Guest 本身是 60 FPS，MacDesk 只拿 30 FPS，就会天然产生「输入已执行，但画面还没更新」的感知延迟。

4.2 ImageReader 方案如何改善

如果短期仍保留 ImageReader：

使用 acquireLatestImage()，而不是 acquireNextImage()；

maxImages 至少为 2；

处理完立即 Image.close()；

不允许编码线程无限排队；

只保留最新帧；

不要为了完整性而消费所有历史帧。

Android 文档明确指出，acquireLatestImage() 更适合实时处理，并能丢弃较旧的排队图像。
Android Developers
+1

你的桌面窗口不是视频录制器，不需要保证每一帧都被显示。

4.3 有没有办法跳过 VirtualDisplay 的一次合成？

一般来说，不能直接从 Guest Activity 的普通 Surface 拿到其最终 buffer，并跳过虚拟显示的系统合成。

原因是 Guest App 的窗口可能包含：

多个 Window；

系统输入法；

PopupWindow；

Dialog；

系统窗口装饰；

SurfaceView 视频层；

不同的 SurfaceControl 子层。

VirtualDisplay 输出的 Surface 是系统将该 Display 的内容合成后的结果。

如果你只拿 Guest Activity 的某一个 Surface，可能会丢失其他窗口和系统层内容。

因此：

通过 VirtualDisplay → SurfaceTexture：仍保留 Guest Display 的系统合成。

通过 Guest Activity 内部 Surface：理论上可能绕过部分合成，但无法通用地捕获完整 Guest Display，且需要修改 Guest App 或使用非公开接口。

对于承载任意第三方 App 的需求，保留 VirtualDisplay 合成通常是合理代价。

4.4 Fence：不要自行猜测 buffer 已经可读

如果你使用 SurfaceTexture：

BufferQueue 负责生产者和消费者同步；

EGL / GLES 在采样 Buffer 时遵循底层图形同步；

你不需要自己把每个 Guest Buffer 的 acquire fence 通过 TCP 传过去。

如果你使用 HardwareBuffer：

需要正确等待 acquire fence；

释放 Buffer 时需要遵循对应同步协议；

不要在生产者仍写入时直接采样；

不要因为拿到 HardwareBuffer FD 就认为图像已经完成渲染。

如果你使用 ImageReader：

Image.close() 是 Buffer 生命周期的一部分；

不要在 Image 未释放时长期持有 Buffer；

不要在 CPU 线程中等待 GPU fence 后再同步上传。

对你来说，SurfaceTexture 的主要价值之一就是把这些复杂的 BufferQueue 同步细节交给系统图形栈处理。

4.5 静止降帧、滚动升帧

建议使用基于 Guest 更新事件的自适应策略，而不是简单固定 30 / 60 FPS。

例如：

纯文本
Guest 静止：
  没有新 Buffer → 不提交 Guest 内容
  桌面动画停止 → 降低桌面刷新负载

Guest 正在滚动 / 动画：
  连续收到新 Buffer → 每个 VSYNC 采样最新 Buffer
  尽量保持 60 FPS

Guest 停止更新：
  继续保持最后一帧
  不做无意义的图像复制

注意：SurfaceTexture 仍然可以持续接收 Guest Buffer，但 MacDesk 不必在没有变化时重复绘制完整桌面。

建议记录三个时间戳：

Guest Buffer timestamp；

App 调用 updateTexImage() 的时间；

MacDesk 最终提交帧的时间。

这样才能判断延迟究竟发生在 Guest 端、虚拟显示端还是桌面合成器。

五、输入延迟：100 μs 注入时间并不代表 100 μs 交互延迟

你已经测到 injectInputEvent 大约 100 μs，这个数字说明注入调用本身很快。

但用户感知的是：

𝑇
𝑝
𝑒
𝑟
𝑐
𝑒
𝑖
𝑣
𝑒
𝑑
=
𝑇
𝑖
𝑛
𝑝
𝑢
𝑡
+
𝑇
𝑔
𝑢
𝑒
𝑠
𝑡
𝑅
𝑒
𝑠
𝑝
𝑜
𝑛
𝑠
𝑒
+
𝑇
𝑔
𝑢
𝑒
𝑠
𝑡
𝑅
𝑒
𝑛
𝑑
𝑒
𝑟
+
𝑇
𝑐
𝑎
𝑝
𝑡
𝑢
𝑟
𝑒
+
𝑇
𝑑
𝑖
𝑠
𝑝
𝑙
𝑎
𝑦
T
perceived
	​

=T
input
	​

+T
guestResponse
	​

+T
guestRender
	​

+T
capture
	​

+T
display
	​


例如：

MacDesk 收到触摸；

坐标转换；

shell 注入；

Guest App 收到事件；

Guest UI 更新；

Guest RenderThread 绘制；

VirtualDisplay 合成；

MacDesk 收到新 Buffer；

MacDesk 下一次 VSYNC 合成；

最终显示。

所以即使注入只有 100 μs，整体仍可能超过 30–50 ms。

5.1 我会优先排查的瓶颈

按可能性排序：

画面回传延迟：Guest 已响应，但 MacDesk 还在显示旧帧。

JPEG 编码 / 解码与帧队列积压。

Guest UI 自身的 RenderThread / 动画响应。

WAIT_FOR_FINISH 同步注入阻塞。

坐标换算、事件节流和触摸状态机。

4 秒触摸看门狗本身。

4 秒看门狗通常不会造成持续的高延迟，但如果它参与了每次 MOVE 的同步处理，或者触发频繁的事件重置，就可能影响手感。

5.2 输入路由建议

对触摸：

DOWN / MOVE / UP 必须保持同一 display 和同一 pointer 状态；

不要对 MOVE 事件进行高频同步等待；

坐标转换只做一次，避免窗口矩阵反复计算；

只在窗口状态变化时更新 slot → VirtualDisplay 映射；

对 MOVE 做合并，但不能丢失 DOWN / UP；

不要让输入线程等待 JPEG 解码或桌面渲染完成。

对于鼠标：

Hover 和滚轮使用异步注入通常是合理的；

高频 hover 可以按目标帧率合并；

但点击、按下、释放必须保证顺序；

不要将鼠标事件和触摸事件放进同一个会阻塞的同步队列。

5.3 WAIT_FOR_FINISH 的使用策略

我建议你把输入注入拆成两类：

事件

	

建议




Touch DOWN

	

必须可靠投递，可根据测试保留同步




Touch MOVE

	

尽量异步，避免阻塞 UI




Touch UP / CANCEL

	

保证投递与顺序




Mouse hover

	

ASYNC




Mouse wheel

	

ASYNC 或合并




Mouse click

	

保证 DOWN / UP 顺序

另外，输入注入和画面渲染应该完全解耦。

输入线程只负责事件投递；渲染线程只负责采样最新 Guest Buffer。不要让输入线程等待「Guest 画面已经回传」。

六、其他架构选择：ActivityView、TextureView、scrcpy
6.1 ActivityView / ActivityEmbedding

ActivityView 的方向看起来很诱人：直接将 Guest Activity 嵌入 MacDesk 的 View 层，不需要截图。

但你需要的是任意第三方 App 的跨包 Activity 承载，而不是同一个 App 内部的 Activity 嵌入。

Android Framework 中的 ACTIVITY_EMBEDDING 是 signature|privileged 权限。
Git at Google

这与你的权限约束冲突。

AndroidX ActivityEmbedding 主要面向同一应用的 Activity 分屏 / 嵌入，不是任意第三方 App 的桌面窗口托管。

因此，在「无平台签名、无 priv-app、只有 shell」的约束下，我不建议把 ActivityView 作为主路线。

6.2 TextureView：可以作为过渡方案，但不是你的最佳终点

TextureView 的确比 SurfaceView 更适合窗口化内容：

是普通 View；

支持 alpha；

支持变换；

支持裁剪；

不创建独立的 SurfaceView 窗口层。

Android 官方文档也明确指出 TextureView 可以进行透明度、旋转和复杂裁剪。
Android Developers
+1

但它有两个问题。

第一，TextureView 的内容仍然需要被 View 系统合成。

Android 图形架构说明，TextureView 的内容会被 GPU 合成到 View 层中，可能产生额外合成成本。
Android Open Source Project

第二，它不能直接解决你目前的 Canvas 架构问题。

如果你在 DesktopView 的 Canvas 中绘制窗口，而 Guest 内容是一个独立 TextureView 子 View：

Canvas 绘制的窗口边框可能位于 TextureView 下方；

Canvas 无法直接采样 TextureView 的外部纹理；

窗口之间复杂的 z-order 需要重新设计 View 层级；

你仍然需要额外的布局和渲染管理。

所以我的建议是：

如果你希望快速验证「Surface 直连」：TextureView 是很好的实验载体。

如果你希望实现真正的自绘桌面合成器：直接用 SurfaceTexture + GLES 更干净。

6.3 scrcpy：能借鉴，但不能直接解决 Activity 承载问题

scrcpy 的核心是：

获取 Android 屏幕或指定显示的图像；

编码视频；

通过网络传输；

在客户端解码显示；

反向注入输入。

它适合远程镜像，不是任意 Activity 的系统级嵌入。

你可以借鉴它的：

输入事件时序；

帧队列控制；

低延迟传输；

编码参数；

帧时间戳；

画面和输入的独立线程。

但如果你的目标是减少 Guest 图像传输成本，scrcpy 的编码链路并不是最终最优方案。

MacDesk 应该从「远程桌面镜像」向「本地 GPU 合成的虚拟显示桌面」演进。

七、最值得做的下一步：按收益 / 风险排序

我建议不要一次性重写整个 MacDesk。按以下顺序做，能够最快获得确定性收益。

P0

先验证 VirtualDisplay → App SurfaceTexture 直连

预期收益：极高；实现风险：中等。

不改窗口系统、不改输入系统。先让一个 Guest VirtualDisplay 输出到 App 创建的 SurfaceTexture，GL 画一个矩形显示。

成功后，JPEG、TCP、Bitmap 解码、CPU stride 拷贝整条链路都可以移除。

P1

增加端到端帧时间戳和延迟统计

预期收益：高；实现风险：低。

记录 Guest Buffer timestamp、MacDesk 采样时间、最终提交时间。先确认 30 FPS 的真正瓶颈在哪里。

P2

改成 latest-frame 渲染策略

预期收益：高；实现风险：低。

不追求消费所有 Guest 帧。每次桌面 VSYNC 只采样最新可用 Buffer，避免输入已经执行但显示仍落后。

P3

把 DesktopView 的 Guest 内容渲染迁移到 GLES

预期收益：高；实现风险：中高。

先迁移 Guest 窗口内容，再逐步迁移窗口装饰和 Dock。不要一开始就重写全部 UI。

P4

最后优化输入和自适应帧率

预期收益：中；实现风险：低。

当画面链路已经低延迟后，再优化 MOVE 合并、异步注入、静止降帧和滚动升帧。

八、我的最终建议

如果只能做一件事，我会选：

让 shell 侧 VirtualDisplay 直接输出到 MacDesk 进程创建的 SurfaceTexture，并在 GLES 中采样合成。

原因很明确：

不需要 root；

不需要平台签名；

不需要 ADD_TRUSTED_DISPLAY 由 MacDesk 自己持有；

不需要 JPEG；

不需要 TCP 传帧；

不需要 Bitmap 解码；

不需要 CPU 读取 RGBA；

可以保留窗口遮挡、圆角、透明度、缩放和动画；

适合后续升级到 60 FPS；

仍然保留 Guest App 的真实 Activity 和 VirtualDisplay 运行环境。

你现在的架构已经解决了最困难的部分：让任意 Guest App 稳定运行在独立 TRUSTED VirtualDisplay 上。

下一阶段不应该再围绕「如何更快地把截图传回来」优化，而应该围绕「如何让系统图形 Buffer 直接进入 MacDesk 的 GPU 合成器」设计。

这才是 MacDesk 从低帧率镜像桌面变成高性能自绘桌面的关键转折点。

