cmake_minimum_required(VERSION 3.22.1)
project(sparkynet C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(sparkynet SHARED
    sparkynet.cpp      # speed estimate + DNS warm
    lunofx.cpp         # audio engine
    netfilter.cpp      # ad filter engine
    hostindex.cpp      # blocked host list, mmap + binary search
    nativecrash.cpp    # native crash catcher
    fastio.cpp         # downloader file io
    lunoblur.cpp       # bitmap blur for the glass mini player
    lunoambient.cpp    # frame bars + colour adjust for the live ambient glow
    rcverify.cpp       # remote config signature check
    ed25519/fe.c
    ed25519/ge.c
    ed25519/sc.c
    ed25519/sha512.c
    ed25519/verify.c)
find_library(log-lib log)
find_library(jnigraphics-lib jnigraphics)

target_compile_options(sparkynet PRIVATE -O3 -Wall
    $<$<COMPILE_LANGUAGE:CXX>:-fno-exceptions>
    $<$<COMPILE_LANGUAGE:CXX>:-fno-rtti>)
# 16 KB page size, needed for newer devices
target_link_options(sparkynet PRIVATE -Wl,-z,max-page-size=16384)
target_link_libraries(sparkynet ${log-lib} ${jnigraphics-lib})

# LazyLuno, the C++ YouTube extractor (beta). own library because the rest of the app code builds with
# -fno-exceptions and LazyLuno throws
add_library(lazyluno SHARED
    lazyluno/lazyluno_jni.cpp
    lazyluno/extractor.cpp
    lazyluno/innertube.cpp
    lazyluno/stream_parser.cpp
    lazyluno/client_spoof.cpp
    lazyluno/cipher.cpp
    lazyluno/url_utils.cpp
    lazyluno/auth.cpp
    lazyluno/http.cpp
    lazyluno/jsplayer.cpp
    lazyluno/ejs_scripts.cpp
    lazyluno/embedded.cpp
    third_party/quickjs/quickjs.c
    third_party/quickjs/dtoa.c
    third_party/quickjs/libregexp.c
    third_party/quickjs/libunicode.c)
target_include_directories(lazyluno PRIVATE lazyluno/include third_party third_party/quickjs)
target_compile_definitions(lazyluno PRIVATE _GNU_SOURCE)
target_compile_options(lazyluno PRIVATE -O2 -Wall -Wno-c++20-designator)
target_link_options(lazyluno PRIVATE -Wl,-z,max-page-size=16384 -Wl,-Bsymbolic)
target_link_libraries(lazyluno ${log-lib})

# LunoViewer: headless JS (QuickJS + a small browser shim) so the BotGuard po token doesn't need a WebView
set(QJS third_party/quickjs)
add_library(lunoviewer SHARED
    lunoviewer/lunojs.cpp
    lunoviewer/lunojs_shim.cpp
    lunoviewer/lunojs_jni.cpp
    ${QJS}/quickjs.c
    ${QJS}/dtoa.c
    ${QJS}/libregexp.c
    ${QJS}/libunicode.c)
target_include_directories(lunoviewer PRIVATE lunoviewer ${QJS})
target_compile_definitions(lunoviewer PRIVATE _GNU_SOURCE)
set_source_files_properties(${QJS}/quickjs.c ${QJS}/dtoa.c ${QJS}/libregexp.c ${QJS}/libunicode.c
    PROPERTIES COMPILE_FLAGS "-O2 -w")
target_compile_options(lunoviewer PRIVATE $<$<COMPILE_LANGUAGE:CXX>:-O2> $<$<COMPILE_LANGUAGE:CXX>:-Wall>)
target_link_options(lunoviewer PRIVATE -Wl,-z,max-page-size=16384)
target_link_libraries(lunoviewer ${log-lib})

# LunoPlayer: lightweight C++17 A/V master clock, frame pacer & telemetry core (beta)
add_library(lunoplayer SHARED
    lunoplayer/lunoplayer_jni.cpp)
target_include_directories(lunoplayer PRIVATE lunoplayer)
target_compile_options(lunoplayer PRIVATE -O3 -Wall -fno-exceptions -fno-rtti)
target_link_options(lunoplayer PRIVATE -Wl,-z,max-page-size=16384 -Wl,-Bsymbolic)
target_link_libraries(lunoplayer ${log-lib})

