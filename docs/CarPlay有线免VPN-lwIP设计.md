# CarPlay 有线真免 VPN（lwIP 用户态 IPv6 栈）设计

分支 `carplay-no-vpn`。目标：有线 CarPlay 不再建 VpnService TUN、不弹 VPN 授权、
不占安卓唯一的 VPN 槽位（不顶掉车机上的 Clash 等代理）。旧 TUN 路径保留为可切换回退。

## 为什么不能复用 HiCar 的用户态栈

HiCar 有线是 IPv4 + ARP（OpenHC 的 `UserSpaceStack`）；CarPlay 有线是 USB NCM 网卡上的
**IPv6 link-local**，邻居发现走 ICMPv6 NDP，协议层完全对不上。且 AirPlay 上层是普通
java.net socket（RTSP / event / screen / iAP tunnel 多条 TCP 监听，音频 / NTP / 保活 /
麦克风多条 UDP），临时端口在会话中途才分配，无法预先逐个注册监听。

## 方案：lwIP 终结连接 + 本地转发到现有 Java socket

```
iPhone ──USB NCM 以太网帧──▶ NcmUsbBridge.recv()
                              │  (Kotlin 收帧线程)
                              ▼
                        native lwIP 栈（单线程，NO_SYS raw API）
                        netif: linkLocal fe80::/64, MTU 1500, hostMac
                        NDP / ICMPv6 / TCP / UDP 全由 lwIP 处理
                              │ 回调（JNI）
              ┌───────────────┼────────────────┐
           TCP accept      TCP/UDP 数据     输出帧队列
              │               │                │
              ▼               ▼                ▼
   connect 127.0.0.1:dstPort  写 loopback   NcmUsbBridge.send()
   到现有 Java ServerSocket   socket        (Kotlin 发帧线程)
```

上层 AirPlay 代码几乎不动：RTSP 监听在 lwIP 模式下改绑 `127.0.0.1`（其余 TCP 监听本就绑
`::` 双栈，UDP 本就绑 `::`），转发进来的连接对端地址统一是 `127.0.0.1`。
`acceptFrom(expected)` 的对端校验因此仍然自洽：控制会话的 peer 是 127.0.0.1，
event / screen / iAP tunnel 校验的 expected 也是它。代价是本机其他应用理论上也能连这些
loopback 端口冒充对端——与无线模式下同局域网设备能连的暴露面同级，且 AirPlay 配对校验
（pair-verify）仍在；这是本地转发方案的已知取舍，写在这里备查。

### 监听按需创建（关键点）

Java 侧临时端口不可预知，所以 native 层在把帧喂给 lwIP **之前**先窥探：
以太网帧 → IPv6（走扩展头链）→ TCP/UDP，目的地址是本机 link-local 时：

- TCP SYN（无 ACK）且该目的端口还没有 listen PCB → 现场 `tcp_bind + tcp_listen`，
  再把原帧喂入，握手正常完成；
- UDP 且该目的端口还没有 PCB → 现场 `udp_bind + udp_recv`，再喂入。

这样任何 Java 侧新绑的端口都自动可达，不需要上层注册。非本机目的地址、非 IPv6、
组播（NDP 的 ff02::1:ffxx 除外，由 lwIP 自己处理）直接丢弃/交给 lwIP 判断。

### UDP 双向与端口映射

- **入站**（音频 data/control、NTP 请求、保活）：lwIP UDP PCB（绑 Java 的本地端口）
  收到数据报 → Kotlin 用一个代理 DatagramSocket 发到 `127.0.0.1:本地端口`。
  Java 侧看到的源地址是代理 socket；它回包给代理，代理再经同一 PCB 发回 iPhone。
  iPhone 视角的四元组始终是 `车机IP:本地端口 ↔ iPhoneIP:对端端口`。
- **出站主动发起**（只有两处：NtpClock 发 timing 请求、MicrophoneUplink 发麦克风 RTP）：
  这两处在 lwIP 模式下（目的地是 loopback 且传输层已激活）改走
  `LwipCarPlayTransport.sendUdp(localPort, peerPort, bytes)`，native 用绑同一本地端口的
  PCB 发出，与入站共用 PCB，四元组一致。无线 / TUN 模式下该入口不激活，走原 socket。
  NTP 的**回复**包目的地是代理 socket，走原路即可，不拦截。

### NDP / ICMPv6

lwIP 内置 ND6：应答 iPhone 的 NS（邻居请求）、处理 NA/RS/RA、发包时做邻居解析
（`ethip6_output`，未解析时排队并发出 NS）。本机 link-local 地址直接置为 PREFERRED，
跳过 DAD——地址由既有配置生成、链路只有两台设备，冲突概率可忽略；TUN 路径下内核做 DAD，
这是两条路径的一个行为差异。iPhone 先发 NS 解析车机 MAC 时，ND 缓存顺带学到 iPhone 的
MAC，后续出站帧直接可达。

### MTU / MSS / 窗口

MTU 1500（与 TUN 路径一致），MSS 由 lwIP 按 MTU 自动协商。TCP_WND 放大到 256KB、
TCP_SND_BUF 128KB、pbuf 池 256×1536B，适配视频流吞吐；USB bulk 本身是瓶颈，
用户态栈的 CPU 开销在车机上需真机观察（已知风险）。

### 线程模型

- native 栈单线程独占所有 lwIP 调用（NO_SYS=1，`sys_check_timeouts` 由该线程周期驱动，
  空闲时条件变量等待，超时上限 50ms 保证 TCP 重传/ND 定时器推进）；
- Kotlin 收帧线程：`NcmUsbBridge.recv()` → JNI 入队（有界队列，满则丢帧并计数，
  投屏丢帧优于堵死 USB）；
- Kotlin 发帧线程：native 输出帧队列 → `NcmUsbBridge.send()`，避免 USB 写阻塞栈线程；
- 每条转发 TCP 连接一对泵线程（lwIP→loopback 写、loopback 读→lwIP），
  两侧都有界队列做背压：入站队列满时 native 暂缓 `tcp_recved`（窗口自然收紧），
  出站队列满时泵线程阻塞读 loopback。

### 回退开关

`CarPlayWiredNetworkPreferences`（仿 HiCar 的 `WiredNetworkPreferences`）：
`USER_STACK`（lwIP，**默认**）/ `TUN`（旧 VpnService 路径）。
默认走新路径的理由：用户明确要求真免 VPN，且旧路径在 QPlay 里从未请求过 VPN 授权
（`CarPlayVpnService.prepare` 无调用方），未授权时 `establish()` 直接失败——
旧路径实际上是半残的，保留仅作对照回退。设置入口在 CarPlay 模式设置页，
下一次连接生效。无线路径完全不涉及本开关。

### lwIP 来源与许可

lwIP 2.2.1 官方发布包（download.savannah.gnu.org/releases/lwip/lwip-2.2.1.zip，
SHA-256 `7b622662dba2383d71f874f2e494b54ae948531559c17acbe75797966d646878`），
BSD 3-clause，`third_party/lwip/COPYING` 保留原文，只 vendoring `src/` 中实际编译的子集
（core / core/ipv6 / netif/ethernet / include），见 `third_party/lwip/VENDOR.md`。
QPlay 本身 AGPL-3.0，BSD 代码可并入，版权声明随源码保留。

### 验证标准（无真机）

1. native 核心可独立于 Android 编译（`qplay_lwip_core.c` + 平台回调），
   主机测试用手工构造的以太网帧模拟 iPhone：NDP NS→NA、TCP 三次握手+数据+FIN、
   UDP 入站与出站，断言回调与输出帧；
2. Kotlin 转发层用假引擎 + 真 loopback ServerSocket 做单元测试；
3. `assembleGithubDebug` 构建通过，APK 内含双 ABI 的 `libqplay_lwip.so`。
真机 iPhone + 车机验证留给用户——有线 CarPlay 本身此前也未真机打通（README 明说）。
