cmake_minimum_required(VERSION 3.22.1)
project(extdesk_native C)

# -----------------------------------------------------------------------------
# 1. Native Root Evdev Exclusive Grabber (packaged as libevdev_grabber.so)
# -----------------------------------------------------------------------------
add_executable(evdev_grabber evdev_grabber.c)
set_target_properties(evdev_grabber PROPERTIES
    PREFIX "lib"
    SUFFIX ".so"
    RUNTIME_OUTPUT_DIRECTORY "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}"
)
target_compile_options(evdev_grabber PRIVATE -O2 -Wall -Wextra)
target_link_libraries(evdev_grabber PRIVATE log)

# -----------------------------------------------------------------------------
# 2. Moonlight Streaming Core (libmoonlight-core.so)
# -----------------------------------------------------------------------------
set(PREBUILT_LIBS_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../../../libs")
set(ML_DIR "${CMAKE_CURRENT_SOURCE_DIR}/moonlight-core")
set(ML_COMMON "${ML_DIR}/moonlight-common-c")

# Prebuilt static libraries (downloaded automatically by Gradle :app:setupMoonlightDeps)
add_library(opus STATIC IMPORTED)
set_target_properties(opus PROPERTIES
    IMPORTED_LOCATION "${PREBUILT_LIBS_DIR}/opus/${ANDROID_ABI}/libopus.a"
    INTERFACE_INCLUDE_DIRECTORIES "${PREBUILT_LIBS_DIR}/opus/include"
)

add_library(ssl STATIC IMPORTED)
set_target_properties(ssl PROPERTIES
    IMPORTED_LOCATION "${PREBUILT_LIBS_DIR}/openssl/${ANDROID_ABI}/libssl.a"
    INTERFACE_INCLUDE_DIRECTORIES "${PREBUILT_LIBS_DIR}/openssl/include"
)

add_library(crypto STATIC IMPORTED)
set_target_properties(crypto PROPERTIES
    IMPORTED_LOCATION "${PREBUILT_LIBS_DIR}/openssl/${ANDROID_ABI}/libcrypto.a"
    INTERFACE_INCLUDE_DIRECTORIES "${PREBUILT_LIBS_DIR}/openssl/include"
)

add_library(expat STATIC IMPORTED)
set_target_properties(expat PROPERTIES
    IMPORTED_LOCATION "${PREBUILT_LIBS_DIR}/libexpat/${ANDROID_ABI}/libexpat.a"
    INTERFACE_INCLUDE_DIRECTORIES "${PREBUILT_LIBS_DIR}/libexpat/include"
)

# NDK cpufeatures static library
add_library(cpufeatures STATIC
    "${ANDROID_NDK}/sources/android/cpufeatures/cpu-features.c"
)
target_include_directories(cpufeatures PUBLIC
    "${ANDROID_NDK}/sources/android/cpufeatures"
)

add_library(moonlight-core SHARED
    ${ML_COMMON}/src/AudioStream.c
    ${ML_COMMON}/src/ByteBuffer.c
    ${ML_COMMON}/src/Connection.c
    ${ML_COMMON}/src/ConnectionTester.c
    ${ML_COMMON}/src/ControlStream.c
    ${ML_COMMON}/src/FakeCallbacks.c
    ${ML_COMMON}/src/InputStream.c
    ${ML_COMMON}/src/LinkedBlockingQueue.c
    ${ML_COMMON}/src/Misc.c
    ${ML_COMMON}/src/Pairing.c
    ${ML_COMMON}/src/Platform.c
    ${ML_COMMON}/src/PlatformCrypto.c
    ${ML_COMMON}/src/PlatformSockets.c
    ${ML_COMMON}/src/RtpAudioQueue.c
    ${ML_COMMON}/src/RtpVideoQueue.c
    ${ML_COMMON}/src/RtspConnection.c
    ${ML_COMMON}/src/RtspParser.c
    ${ML_COMMON}/src/SdpGenerator.c
    ${ML_COMMON}/src/SimpleStun.c
    ${ML_COMMON}/src/VideoDepacketizer.c
    ${ML_COMMON}/src/VideoFormats.c
    ${ML_COMMON}/src/VideoStream.c
    ${ML_COMMON}/nanors/deps/obl/oblas_common.c
    ${ML_COMMON}/nanors/deps/obl/oblas_lite.c
    ${ML_COMMON}/nanors/rs.c
    ${ML_COMMON}/enet/callbacks.c
    ${ML_COMMON}/enet/compress.c
    ${ML_COMMON}/enet/host.c
    ${ML_COMMON}/enet/list.c
    ${ML_COMMON}/enet/packet.c
    ${ML_COMMON}/enet/peer.c
    ${ML_COMMON}/enet/protocol.c
    ${ML_COMMON}/enet/unix.c
    ${ML_COMMON}/enet/win32.c
    ${ML_DIR}/mini-sps-patcher/sps_patcher.c
    ${ML_DIR}/mini-sps-patcher/h264bitstream/h264_nal.c
    ${ML_DIR}/mini-sps-patcher/h264bitstream/h264_stream.c
    ${ML_DIR}/simplejni.c
    ${ML_DIR}/callbacks.c
    ${ML_DIR}/minisdl.c
)

target_include_directories(moonlight-core PRIVATE
    ${ML_COMMON}/enet/include
    ${ML_COMMON}/nanors/deps/obl
    ${ML_COMMON}/nanors
    ${ML_COMMON}/src
    ${ML_DIR}/mini-sps-patcher
    ${PREBUILT_LIBS_DIR}/opus/include
    ${PREBUILT_LIBS_DIR}/openssl/include
    ${PREBUILT_LIBS_DIR}/libexpat/include
)

target_compile_definitions(moonlight-core PRIVATE
    HAS_SOCKLEN_T=1
    LC_ANDROID=1
    HAVE_CLOCK_GETTIME=1
)

target_compile_options(moonlight-core PRIVATE
    -O2
    -Wno-unused-parameter
    -Wno-sign-compare
)

target_link_options(moonlight-core PRIVATE
    -Wl,--exclude-libs,ALL
)

target_link_libraries(moonlight-core PRIVATE
    opus
    ssl
    crypto
    expat
    cpufeatures
    log
)
