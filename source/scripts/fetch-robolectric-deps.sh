#!/bin/sh
# 预置 Robolectric 的 android-all-instrumented jar 到 app/robolectric-deps/（已 gitignore，不入库）。
#
# 为什么：Robolectric 运行时要用 Java 自己下载 android-all，本机 Java 直连外网 SSL 不通
# （curl 走代理可以），所以先用 curl 把 jar 拉到本地目录，build.gradle.kts 检测到该目录
# 有 jar 就自动给单测加 robolectric.offline + robolectric.dependency.dir，不再需要手动
# 设 QPLAY_ROBOLECTRIC_DEPS（该环境变量仍可覆盖目录位置）。
#
# 版本与 robolectric 4.17 的 DefaultSdkProvider 一一对应，升级 robolectric 时同步改这里：
#   SDK 29 (LocaleHelperTest 的 @Config(sdk=[29]))      -> 10-robolectric-5803371-i7
#   SDK 33 (布局/入口/偏好类测试的 @Config(sdk=[33]))   -> 13-robolectric-9030017-i7
#   SDK 36 (GiteeApiSourceTest 无 @Config，取 targetSdk) -> 16-robolectric-13921718-i7
# 注意 SDK 36 的 android-all 要求单测 JVM 为 Java 21+；Java 17 跑它会直接报错，
# 那是环境限制不是缺 jar。
set -eu

cd "$(dirname "$0")/.."
DEST="app/robolectric-deps"
mkdir -p "$DEST"

VERSIONS="10-robolectric-5803371-i7 13-robolectric-9030017-i7 16-robolectric-13921718-i7"
BASES="https://maven.aliyun.com/repository/public https://repo.maven.apache.org/maven2"

for v in $VERSIONS; do
    jar="android-all-instrumented-$v.jar"
    if [ -s "$DEST/$jar" ]; then
        echo "skip (exists): $jar"
        continue
    fi
    path="org/robolectric/android-all-instrumented/$v/$jar"
    ok=""
    for base in $BASES; do
        echo "fetch: $base/$path"
        if curl -fSL --retry 3 -o "$DEST/$jar.tmp" "$base/$path"; then
            # 镜像提供 .sha1 时校验，防代理/镜像截断出半个 jar 还被当成预置成功。
            if curl -fsSL --max-time 30 -o "$DEST/$jar.sha1" "$base/$path.sha1" \
               && command -v sha1sum >/dev/null 2>&1; then
                expected=$(cut -d' ' -f1 < "$DEST/$jar.sha1")
                actual=$(sha1sum "$DEST/$jar.tmp" | cut -d' ' -f1)
                if [ "$expected" != "$actual" ]; then
                    echo "sha1 mismatch for $jar (expected $expected, got $actual), retry next mirror" >&2
                    rm -f "$DEST/$jar.tmp" "$DEST/$jar.sha1"
                    continue
                fi
                echo "sha1 ok: $jar"
            fi
            mv "$DEST/$jar.tmp" "$DEST/$jar"
            rm -f "$DEST/$jar.sha1"
            ok=1
            break
        fi
        rm -f "$DEST/$jar.tmp"
    done
    if [ -z "$ok" ]; then
        echo "FAILED: $jar (all mirrors)" >&2
        exit 1
    fi
done

ls -lh "$DEST"
