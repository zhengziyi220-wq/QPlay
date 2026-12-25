/*
 * lwIP options for QPlay wired CarPlay (VPN-free user-space IPv6 stack).
 *
 * Single-threaded NO_SYS raw-API build: one dedicated stack thread owns every
 * lwIP call (see qplay_lwip_core.c). IPv6 only -- the iPhone USB NCM link
 * carries link-local IPv6 exclusively. lwIP is BSD 3-clause; see
 * third_party/lwip/COPYING and VENDOR.md.
 */
#ifndef QPLAY_LWIPOPTS_H
#define QPLAY_LWIPOPTS_H

#define NO_SYS                          1
#define SYS_LIGHTWEIGHT_PROT            0
#define LWIP_TIMERS                     1

/* IPv6 only, no IPv4 at all. */
#define LWIP_IPV4                       0
#define LWIP_IPV6                       1
#define LWIP_IPV6_DHCP6                 0
#define LWIP_IPV6_AUTOCONFIG            0
#define LWIP_IPV6_MLD                   1
#define LWIP_IPV6_FRAG                  1
#define LWIP_IPV6_REASS                 1

#define LWIP_TCP                        1
#define LWIP_UDP                        1
#define LWIP_RAW                        0
#define LWIP_DNS                        0
#define LWIP_DHCP                       0
#define LWIP_AUTOIP                     0
#define LWIP_IGMP                       0
#define LWIP_SNMP                       0
#define LWIP_NETCONN                    0
#define LWIP_SOCKET                     0
#define LWIP_NETIF_API                  0
#define LWIP_NETIF_HOSTNAME             0
#define LWIP_NETIF_STATUS_CALLBACK      0
#define LWIP_NETIF_LINK_CALLBACK        0
#define LWIP_STATS                      0

/* Memory: video stream throughput needs a real window and pbuf pool.
 * 320 pool pbufs x ~1.5KB = ~512KB, fine for a head unit. */
#define MEM_SIZE                        (256 * 1024)
#define MEMP_NUM_PBUF                   64
#define PBUF_POOL_SIZE                  320
#define PBUF_POOL_BUFSIZE               1536
#define MEMP_NUM_TCP_PCB                64
#define MEMP_NUM_TCP_PCB_LISTEN         24
#define MEMP_NUM_UDP_PCB                32
#define MEMP_NUM_TCP_SEG                256
#define MEMP_NUM_REASSDATA              16
#define MEMP_NUM_FRAG_PBUF              64
#define MEMP_NUM_SYS_TIMEOUT            16

/* TCP: MTU 1500 on the NCM link, IPv6+TCP headers = 60 bytes. */
#define TCP_MSS                         1440
#define TCP_WND                         (240 * 1024)
#define TCP_SND_BUF                     (128 * 1024)
#define TCP_SND_QUEUELEN                256
#define TCP_QUEUE_OOSEQ                 1
#define LWIP_TCP_KEEPALIVE              1
#define TCP_LISTEN_BACKLOG              8
/* Short TIME_WAIT: one peer on a local link, fast reconnects must not
 * exhaust the PCB pool waiting out the RFC 120s. */
#define TCP_MSL                         15000
#define LWIP_WND_SCALE                  1
#define TCP_RCV_SCALE                   2
#define TCP_SNDLOWAT                    32768

#define LWIP_ND6_NUM_NEIGHBORS          8
#define LWIP_ND6_NUM_DESTINATIONS       8
#define LWIP_ND6_QUEUEING               1

#define LWIP_DEBUG                      0

#endif /* QPLAY_LWIPOPTS_H */
