# QPlay lwIP CarPlay stack (VPN-free wired CarPlay).
# lwIP 2.2.1 vendored under third_party/lwip (BSD 3-clause, see COPYING).
cmake_minimum_required(VERSION 3.22.1)
project(qplay_lwip C)

# cpp/ -> main/ -> src/ -> app/ -> source/ -> repo root
get_filename_component(REPO_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../../.." ABSOLUTE)
set(LWIP_SRC "${REPO_ROOT}/third_party/lwip/src")

add_library(qplay_lwip SHARED
    qplay_lwip_core.c
    qplay_lwip_jni.c
    ${LWIP_SRC}/core/init.c
    ${LWIP_SRC}/core/def.c
    ${LWIP_SRC}/core/inet_chksum.c
    ${LWIP_SRC}/core/ip.c
    ${LWIP_SRC}/core/mem.c
    ${LWIP_SRC}/core/memp.c
    ${LWIP_SRC}/core/netif.c
    ${LWIP_SRC}/core/pbuf.c
    ${LWIP_SRC}/core/stats.c
    ${LWIP_SRC}/core/sys.c
    ${LWIP_SRC}/core/tcp.c
    ${LWIP_SRC}/core/tcp_in.c
    ${LWIP_SRC}/core/tcp_out.c
    ${LWIP_SRC}/core/timeouts.c
    ${LWIP_SRC}/core/udp.c
    ${LWIP_SRC}/core/ipv6/dhcp6.c
    ${LWIP_SRC}/core/ipv6/ethip6.c
    ${LWIP_SRC}/core/ipv6/icmp6.c
    ${LWIP_SRC}/core/ipv6/inet6.c
    ${LWIP_SRC}/core/ipv6/ip6.c
    ${LWIP_SRC}/core/ipv6/ip6_addr.c
    ${LWIP_SRC}/core/ipv6/ip6_frag.c
    ${LWIP_SRC}/core/ipv6/mld6.c
    ${LWIP_SRC}/core/ipv6/nd6.c
    ${LWIP_SRC}/netif/ethernet.c
)

target_include_directories(qplay_lwip PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/lwip
    ${LWIP_SRC}/include
    ${CMAKE_CURRENT_SOURCE_DIR}
)

target_compile_options(qplay_lwip PRIVATE -O2 -Wall -Wno-unused-parameter)
