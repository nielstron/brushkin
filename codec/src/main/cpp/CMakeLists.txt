cmake_minimum_required(VERSION 3.22)
project(BrushkinCodec LANGUAGES C CXX)
include(FetchContent)
include(ExternalProject)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_C_FLAGS_RELEASE "-Os -DNDEBUG -ffunction-sections -fdata-sections")
set(CMAKE_CXX_FLAGS_RELEASE "-Os -DNDEBUG -ffunction-sections -fdata-sections")
FetchContent_Declare(jpeg URL https://github.com/libjpeg-turbo/libjpeg-turbo/releases/download/3.1.2/libjpeg-turbo-3.1.2.tar.gz URL_HASH SHA256=8f0012234b464ce50890c490f18194f913a7b1f4e6a03d6644179fa0f867d0cf)
FetchContent_Populate(jpeg)
ExternalProject_Add(jpeg_build SOURCE_DIR ${jpeg_SOURCE_DIR} BINARY_DIR ${jpeg_BINARY_DIR}
 CMAKE_ARGS -DCMAKE_MAKE_PROGRAM=${CMAKE_MAKE_PROGRAM} -DCMAKE_TOOLCHAIN_FILE=${CMAKE_TOOLCHAIN_FILE} -DANDROID_ABI=${ANDROID_ABI} -DANDROID_PLATFORM=android-29 -DCMAKE_BUILD_TYPE=Release -DENABLE_SHARED=OFF -DWITH_TURBOJPEG=OFF -DWITH_SIMD=OFF -DCMAKE_POSITION_INDEPENDENT_CODE=ON "-DCMAKE_C_FLAGS_RELEASE=-Os -DNDEBUG -ffunction-sections -fdata-sections"
 BUILD_COMMAND ${CMAKE_COMMAND} --build <BINARY_DIR> --target jpeg-static --parallel 4
 INSTALL_COMMAND "" BUILD_BYPRODUCTS ${jpeg_BINARY_DIR}/libjpeg.a)
add_library(jpeg_codec STATIC IMPORTED)
set_target_properties(jpeg_codec PROPERTIES IMPORTED_LOCATION ${jpeg_BINARY_DIR}/libjpeg.a)
set(PNG_SHARED OFF CACHE BOOL "" FORCE)
set(PNG_STATIC ON CACHE BOOL "" FORCE)
set(PNG_TESTS OFF CACHE BOOL "" FORCE)
set(PNG_TOOLS OFF CACHE BOOL "" FORCE)
set(PNG_EXECUTABLES OFF CACHE BOOL "" FORCE)
FetchContent_Declare(png URL https://download.sourceforge.net/libpng/libpng-1.6.50.tar.gz URL_HASH SHA256=708f4398f996325819936d447f982e0db90b6b8212b7507e7672ea232210949a)
FetchContent_MakeAvailable(png)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
foreach(tool ANIM_UTILS CWEBP DWEBP GIF2WEBP IMG2WEBP VWEBP WEBPINFO WEBPMUX EXTRAS)
 set(WEBP_BUILD_${tool} OFF CACHE BOOL "" FORCE)
endforeach()
set(WEBP_BUILD_LIBWEBPMUX ON CACHE BOOL "" FORCE)
FetchContent_Declare(webp URL https://storage.googleapis.com/downloads.webmproject.org/releases/webp/libwebp-1.6.0.tar.gz URL_HASH SHA256=e4ab7009bf0629fd11982d4c2aa83964cf244cffba7347ecd39019a9e38c4564)
FetchContent_MakeAvailable(webp)
FetchContent_Declare(gif URL https://downloads.sourceforge.net/project/giflib/giflib-6.x/giflib-6.1.3.tar.gz URL_HASH SHA256=b65b66b99f0424b93525f987386f22fc5efb9da2bfc92ad4a532249aaffbab0e)
FetchContent_Populate(gif)
# giflib 6.1.3 mishandles empty comments and camera GIFs with an 11-bit initial code size.
find_program(PATCH_EXECUTABLE patch REQUIRED)
set(GIF_READER "${CMAKE_CURRENT_BINARY_DIR}/brushkin_dgif.c")
add_custom_command(OUTPUT "${GIF_READER}"
 COMMAND "${PATCH_EXECUTABLE}" -s -o "${GIF_READER}" "${gif_SOURCE_DIR}/dgif_lib.c" -i "${CMAKE_CURRENT_SOURCE_DIR}/giflib-reader.patch"
 DEPENDS "${gif_SOURCE_DIR}/dgif_lib.c" "${CMAKE_CURRENT_SOURCE_DIR}/giflib-reader.patch"
 VERBATIM)
add_library(gif_codec STATIC "${GIF_READER}" ${gif_SOURCE_DIR}/egif_lib.c ${gif_SOURCE_DIR}/gifalloc.c ${gif_SOURCE_DIR}/gif_err.c ${gif_SOURCE_DIR}/gif_hash.c ${gif_SOURCE_DIR}/openbsd-reallocarray.c ${gif_SOURCE_DIR}/quantize.c)
target_include_directories(gif_codec PUBLIC ${gif_SOURCE_DIR})
# LZMA2-compressed TIFF strips use liblzma. Only build the static library.
FetchContent_Declare(xz URL https://github.com/tukaani-project/xz/releases/download/v5.8.4/xz-5.8.4.tar.gz URL_HASH SHA256=0014c7886930454fe8bd4228665b51af55eeae560ea135c9c4cd33f55b2591d9)
FetchContent_Populate(xz)
ExternalProject_Add(xz_build SOURCE_DIR ${xz_SOURCE_DIR} BINARY_DIR ${xz_BINARY_DIR}
 CMAKE_ARGS -DCMAKE_MAKE_PROGRAM=${CMAKE_MAKE_PROGRAM} -DCMAKE_TOOLCHAIN_FILE=${CMAKE_TOOLCHAIN_FILE} -DANDROID_ABI=${ANDROID_ABI} -DANDROID_PLATFORM=android-29 -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF -DBUILD_TESTING=OFF -DXZ_THREADS=no -DXZ_NLS=OFF -DCMAKE_POSITION_INDEPENDENT_CODE=ON "-DCMAKE_C_FLAGS_RELEASE=-Os -DNDEBUG -ffunction-sections -fdata-sections"
 BUILD_COMMAND ${CMAKE_COMMAND} --build <BINARY_DIR> --target liblzma --parallel 4
 INSTALL_COMMAND "" BUILD_BYPRODUCTS ${xz_BINARY_DIR}/liblzma.a)
add_library(lzma_codec STATIC IMPORTED)
set_target_properties(lzma_codec PROPERTIES IMPORTED_LOCATION ${xz_BINARY_DIR}/liblzma.a)

# TIFF import uses the built-in codecs, NDK zlib and the JPEG, WebP and LZMA libraries above.
FetchContent_Declare(tiff URL https://download.osgeo.org/libtiff/tiff-4.7.1.tar.gz URL_HASH SHA256=f698d94f3103da8ca7438d84e0344e453fe0ba3b7486e04c5bf7a9a3fabe9b69)
FetchContent_Populate(tiff)
ExternalProject_Add(tiff_build SOURCE_DIR ${tiff_SOURCE_DIR} BINARY_DIR ${tiff_BINARY_DIR} DEPENDS jpeg_build webp xz_build LIST_SEPARATOR |
 CMAKE_ARGS -DCMAKE_MAKE_PROGRAM=${CMAKE_MAKE_PROGRAM} -DCMAKE_TOOLCHAIN_FILE=${CMAKE_TOOLCHAIN_FILE} -DANDROID_ABI=${ANDROID_ABI} -DANDROID_PLATFORM=android-29 -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF -DCMAKE_POSITION_INDEPENDENT_CODE=ON "-DCMAKE_C_FLAGS_RELEASE=-Os -DNDEBUG -ffunction-sections -fdata-sections"
  -Dtiff-tools=OFF -Dtiff-tests=OFF -Dtiff-contrib=OFF -Dtiff-docs=OFF -Dtiff-cxx=OFF -Dtiff-opengl=OFF -Dtiff-install=OFF -Dsphinx=OFF
  -Dzlib=ON -Dlibdeflate=OFF -Dpixarlog=OFF -Djpeg=ON -Dold-jpeg=ON -Djpeg12=OFF -Djbig=OFF -Dlerc=OFF -Dlzma=ON -Dzstd=OFF -Dwebp=ON
  -DJPEG_INCLUDE_DIR=${jpeg_SOURCE_DIR}/src|${jpeg_BINARY_DIR} -DJPEG_LIBRARY=${jpeg_BINARY_DIR}/libjpeg.a
  -DWebP_INCLUDE_DIR=${webp_SOURCE_DIR}/src -DWebP_LIBRARY=${webp_BINARY_DIR}/libwebp.a
  -DLIBLZMA_INCLUDE_DIR=${xz_SOURCE_DIR}/src/liblzma/api -DLIBLZMA_LIBRARY=${xz_BINARY_DIR}/liblzma.a
 BUILD_COMMAND ${CMAKE_COMMAND} --build <BINARY_DIR> --target tiff --parallel 4
 INSTALL_COMMAND "" BUILD_BYPRODUCTS ${tiff_BINARY_DIR}/libtiff/libtiff.a)
add_library(tiff_codec STATIC IMPORTED)
set_target_properties(tiff_codec PROPERTIES IMPORTED_LOCATION ${tiff_BINARY_DIR}/libtiff/libtiff.a)
# One library for decoders and encoders: libtiff already links the JPEG and WebP encoders.
add_library(brushkin_codec SHARED decode.cpp png16.cpp tiff.cpp export.cpp)
add_dependencies(brushkin_codec jpeg_build tiff_build)
target_include_directories(brushkin_codec PRIVATE ${jpeg_SOURCE_DIR}/src ${jpeg_BINARY_DIR} ${png_SOURCE_DIR} ${png_BINARY_DIR} ${webp_SOURCE_DIR}/src ${tiff_SOURCE_DIR}/libtiff ${tiff_BINARY_DIR}/libtiff)
target_link_libraries(brushkin_codec PRIVATE tiff_codec jpeg_codec lzma_codec png_static webp webpdemux libwebpmux gif_codec jnigraphics z m)
target_compile_features(brushkin_codec PRIVATE cxx_std_17)
target_link_options(brushkin_codec PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384)
