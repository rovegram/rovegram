param([ValidateRange(1,6)][int]$Jobs=3)
$ErrorActionPreference='Stop'
. (Join-Path $PSScriptRoot 'toolchain.ps1')
Set-Location "$RoveBase/"
$RoveLibraries="$RoveBase/upstream/Libraries/win64"
$RoveThirdParty="$RoveBase/upstream/ThirdParty"
$env:PATH="$RoveThirdParty/python/Scripts;$RoveThirdParty/jom;$env:PATH;$RoveThirdParty/msys64/ucrt64/bin;$RoveThirdParty/msys64/usr/bin"
$RoveMeson="$RoveThirdParty/python/Scripts/meson.exe"
$RovePerl="$RoveThirdParty/msys64/ucrt64/bin/perl.exe"
$RoveJom="$RoveThirdParty/jom/jom.exe"

function Invoke-DependencyBuild([string]$Step,[string]$Directory,[string]$Command,[string[]]$CommandArguments) {
    Set-Location -LiteralPath $Directory
    & $Command @CommandArguments
    if ($LASTEXITCODE) { throw "Dependency build failed: $Step" }
}

foreach($RoveCodec in @('dav1d','openh264')) {
    $RoveDirectory="$RoveLibraries/$RoveCodec"
    if(-not (Test-Path -LiteralPath "$RoveDirectory/builddir-release/build.ninja")) {
        $RoveArguments=@('setup','--cross-file','cross-file.txt','--prefix',"$RoveLibraries/local",'--default-library=static','--buildtype=release','-Db_vscrt=mt','-Db_lto=false')
        if($RoveCodec -eq 'dav1d'){$RoveArguments+=@('-Denable_tools=false','-Denable_tests=false')}
        $RoveArguments+='builddir-release'
        Invoke-DependencyBuild "$RoveCodec-release-configure" $RoveDirectory $RoveMeson $RoveArguments
    }
    Invoke-DependencyBuild "$RoveCodec-release-build" $RoveDirectory $RoveMeson @('compile','-C','builddir-release','-j',"$Jobs")
}

$RoveOpenSsl="$RoveLibraries/openssl3"
if(-not ((Test-Path -LiteralPath "$RoveOpenSsl/out/libcrypto.lib") -and (Test-Path -LiteralPath "$RoveOpenSsl/out/libssl.lib"))) {
    Invoke-DependencyBuild 'openssl-release-configure' $RoveOpenSsl $RovePerl @('Configure','no-shared','no-tests','VC-WIN64A','/FS')
    Invoke-DependencyBuild 'openssl-release-build' $RoveOpenSsl $RoveJom @("-j$Jobs",'build_libs')
    [IO.Directory]::CreateDirectory("$RoveOpenSsl/out") | Out-Null
    foreach($RoveFile in @('libcrypto.lib','libssl.lib','ossl_static.pdb')) {
        if(Test-Path -LiteralPath "$RoveOpenSsl/$RoveFile") {Copy-Item -LiteralPath "$RoveOpenSsl/$RoveFile" -Destination "$RoveOpenSsl/out/$RoveFile"}
    }
}

$NativeLibraries=@(
    @{Name='minizip';Dir='zlib';Config='Release';Targets=@('zlib_libminizipstatic')},
    @{Name='rnnoise';Dir='rnnoise/out';Config='Release';Targets=@('rnnoise')},
    @{Name='openal';Dir='openal-soft/build';Config='RelWithDebInfo';Targets=@('OpenAL')},
    @{Name='avif';Dir='libavif';Config='Release';Targets=@('avif_static')},
    @{Name='heif';Dir='libheif';Config='Release';Targets=@('heif')},
    @{Name='jxl';Dir='libjxl';Config='Release';Targets=@('jxl','jxl_cms','jxl_threads','brotlienc')}
)
foreach($Library in $NativeLibraries) {
    $RoveArguments=@('--build',"$RoveLibraries/$($Library.Dir)",'--config',$Library.Config,'--parallel',"$Jobs",'--target')+$Library.Targets
    Invoke-DependencyBuild ($Library.Name+'-release-build') "$RoveBase/" 'cmake' $RoveArguments
}

$RoveTd="$RoveLibraries/tde2e"
$RoveTdFlags="/SAFESEH:NO Ws2_32.lib Gdi32.lib Advapi32.lib Crypt32.lib User32.lib $RoveOpenSsl/out/libssl.lib"
Invoke-DependencyBuild 'tde2e-release-configure' "$RoveBase/" 'cmake' @(
    '-S',$RoveTd,'-B',"$RoveTd/out/Release",'-G','Ninja Multi-Config',
    '-DOPENSSL_FOUND=1',"-DOPENSSL_INCLUDE_DIR=$RoveOpenSsl/include", "-DOPENSSL_CRYPTO_LIBRARY=$RoveOpenSsl/out/libcrypto.lib",
    '-DZLIB_FOUND=1',"-DZLIB_INCLUDE_DIR=$RoveLibraries/zlib", "-DZLIB_LIBRARIES=$RoveLibraries/zlib/Release/libzs.lib",
    '-DCMAKE_CONFIGURATION_TYPES=Release','-DCMAKE_MSVC_RUNTIME_LIBRARY=MultiThreaded',
    '-DCMAKE_POLICY_DEFAULT_CMP0091=NEW','-DCMAKE_INTERPROCEDURAL_OPTIMIZATION=OFF',
    '-DCMAKE_C_FLAGS=/DZLIB_WINAPI','-DCMAKE_CXX_FLAGS=/DZLIB_WINAPI',
    "-DCMAKE_EXE_LINKER_FLAGS=$RoveTdFlags", "-DCMAKE_SHARED_LINKER_FLAGS=$RoveTdFlags",
    '-DTD_ENABLE_MULTI_PROCESSOR_COMPILATION=ON','-DTD_E2E_ONLY=ON'
)
Invoke-DependencyBuild 'tde2e-release-build' "$RoveBase/" 'cmake' @('--build',"$RoveTd/out/Release",'--config','Release','--parallel',"$Jobs")
