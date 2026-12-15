param([int]$Jobs=4)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'toolchain.ps1')
$libs = "$RoveBase/upstream/Libraries/win64"
Set-Location "$libs/rove753/tg_owt"
& cmake -B out -G "Ninja Multi-Config" '-DCMAKE_MSVC_RUNTIME_LIBRARY=MultiThreaded' `
    -DTG_OWT_BUILD_AUDIO_BACKENDS=OFF -DTG_OWT_SPECIAL_TARGET=win64 `
    "-DTG_OWT_LIBJPEG_INCLUDE_PATH=$libs/mozjpeg" "-DTG_OWT_OPENSSL_INCLUDE_PATH=$libs/openssl3/include" `
    "-DTG_OWT_OPUS_INCLUDE_PATH=$libs/local/include/opus" "-DTG_OWT_LIBVPX_INCLUDE_PATH=$libs/local/include" `
    "-DTG_OWT_OPENH264_INCLUDE_PATH=$libs/local/include" "-DTG_OWT_FFMPEG_INCLUDE_PATH=$libs/ffmpeg" `
    "-DTG_OWT_DAV1D_INCLUDE_PATH=$libs/local/include"
if ($LASTEXITCODE) { throw 'WebRTC configuration failed' }
& cmake --build out --config Release --parallel $Jobs
if ($LASTEXITCODE) { throw 'WebRTC build failed' }
