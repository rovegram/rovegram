param([ValidateRange(1,8)][int]$Jobs=4, [switch]$Resume)
$ErrorActionPreference='Stop'
$RovePhysical=Split-Path -Parent $PSScriptRoot
try {
    . (Join-Path $PSScriptRoot 'toolchain.ps1')
    Set-Location "$RoveBase/"
    $env:QT='6.12.0-release'
    $env:CARGO_NET_OFFLINE='true'
    $env:CARGO_BUILD_JOBS='1'
    $RoveLinker="$RoveBase/upstream/ThirdParty/rust/rustup/toolchains/1.96.1-x86_64-pc-windows-msvc/lib/rustlib/x86_64-pc-windows-msvc/bin/gcc-ld/lld-link.exe"
    $env:PATH="$(Split-Path -Parent $RoveLinker);$env:PATH"
    if (-not $Resume) {
        & cmake -S "$RoveBase/upstream/tdesktop-7.5.3" -B "$RoveBase/build/release" -G 'Ninja Multi-Config' `
            -C "$RoveBase/scripts/local-api.cmake" `
            -D "ROVEGRAM_WEBRTC=$RoveBase/upstream/Libraries/win64/rove753/tg_owt" -D "ROVEGRAM_RUST_LIBS=$RoveBase/upstream/Libraries/win64/rove753" -D DESKTOP_APP_SPECIAL_TARGET=win64 -D TDESKTOP_API_TEST=OFF `
            -D DESKTOP_APP_DISABLE_AUTOUPDATE=ON -D DESKTOP_APP_DISABLE_CRASH_REPORTS=ON `
            -D DESKTOP_APP_ENABLE_LTO=OFF -D "NUGET_EXE=$RoveBase/upstream/ThirdParty/NuGet/nuget.exe" `
            -D CMAKE_CONFIGURATION_TYPES=Release -D CMAKE_LINKER_TYPE=LLD -D "CMAKE_LINKER=$RoveLinker" `
            -D 'CMAKE_EXE_LINKER_FLAGS=/PDBPAGESIZE:8192 /threads:2 /PDBALTPATH:%_PDB%'
        if ($LASTEXITCODE) { throw 'Configuration failed' }
    }
    & cmake --build "$RoveBase/build/release" --config Release --target Telegram --parallel $Jobs
    if ($LASTEXITCODE) { throw 'Compilation failed' }
} finally {
    Set-Location -LiteralPath $RovePhysical

}
