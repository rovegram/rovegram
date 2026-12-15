param([ValidateRange(1,8)][int]$Jobs=3)
$ErrorActionPreference='Stop'
. (Join-Path $PSScriptRoot 'toolchain.ps1')
$libs="$RoveBase/upstream/Libraries/win64"
$build="$RoveBase/build/qt-release"
$webp="$libs/libwebp/out/release-static/x64/lib"
$configure="$libs/qt_6.12.0/configure.bat"
$qtArgs=@(
    '-prefix', "$libs/Qt-6.12.0-release", '-release', '-opensource', '-confirm-license',
    '-static', '-static-runtime', '-feature-c++20', '-no-openssl',
    '-system-webp', '-system-zlib', '-system-libjpeg', '-trace', 'no',
    '-feature-egl', '-platform', 'win32-msvc', '-D', 'ZLIB_WINAPI', '--',
    '-DCMAKE_INTERPROCEDURAL_OPTIMIZATION=OFF',
    "-DCMAKE_PROJECT_QtBase_INCLUDE:FILEPATH=$RoveBase/upstream/tdesktop-7.5.3/cmake/external/angle/qt.cmake",
    "-DDESKTOP_APP_ANGLE_DIR:PATH=$libs/tg_angle",
    '-DJPEG_FOUND=1', "-DJPEG_INCLUDE_DIR=$libs/mozjpeg", "-DJPEG_LIBRARY_RELEASE=$libs/mozjpeg/Release/jpeg-static.lib",
    '-DZLIB_FOUND=1', "-DZLIB_INCLUDE_DIR=$libs/zlib", "-DZLIB_LIBRARY_RELEASE=$libs/zlib/Release/libzs.lib",
    "-DWebP_INCLUDE_DIR=$libs/libwebp/src", "-DWebP_demux_INCLUDE_DIR=$libs/libwebp/src", "-DWebP_mux_INCLUDE_DIR=$libs/libwebp/src",
    "-DWebP_LIBRARY=$webp/webp.lib", "-DWebP_demux_LIBRARY=$webp/webpdemux.lib", "-DWebP_mux_LIBRARY=$webp/webpmux.lib",
    '-DLCMS2_FOUND=1', "-DLCMS2_INCLUDE_DIR=$libs/liblcms2/include", "-DLCMS2_LIBRARIES=$libs/liblcms2/out/Release/src/liblcms2.a"
)
[IO.Directory]::CreateDirectory($build) | Out-Null
Push-Location -LiteralPath $build
try {
    & $configure @qtArgs
    if($LASTEXITCODE){throw 'Qt configuration failed'}
    & cmake --build . --parallel $Jobs
    if($LASTEXITCODE){throw 'Qt build failed'}
    & cmake --install .
    if($LASTEXITCODE){throw 'Qt install failed'}
} finally {
    Pop-Location
}
