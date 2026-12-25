# lwIP vendoring 说明

- 版本：lwIP 2.2.1（官方发布包）
- 来源：https://download.savannah.gnu.org/releases/lwip/lwip-2.2.1.zip
- 发布包 SHA-256：`7b622662dba2383d71f874f2e494b54ae948531559c17acbe75797966d646878`
- 许可证：BSD 3-clause，原文见同目录 `COPYING`；各源文件头部的版权声明原样保留。
- 引入日期：2026-12-17，用途：有线 CarPlay 免 VPN 的用户态 IPv6 协议栈
  （见 `docs/CarPlay有线免VPN-lwIP设计.md`）。

## vendoring 范围

只保留实际编译的子集，未做任何源码修改（配置全部走 `lwipopts.h`，位于
`source/app/src/main/cpp/lwip/`）：

- `src/core/`（含 `src/core/ipv6/`）
- `src/include/`
- `src/netif/ethernet.c`

未引入：`src/api`（NO_SYS raw API 不需要）、`src/apps`、其余 netif 驱动、contrib、test。
升级时重新下载官方包、核对 SHA-256 后按上面范围覆盖即可。
