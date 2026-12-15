$ErrorActionPreference='Stop'
. (Join-Path $PSScriptRoot 'toolchain.ps1')
Set-Location "$RoveBase/upstream/Libraries/win64/rove753/tdesktop_rust"
$env:CARGO_BUILD_JOBS='3'
$env:RUSTC_BOOTSTRAP='1'
$env:RUSTUP_TOOLCHAIN='1.96.1-x86_64-pc-windows-msvc'
$target = 'x86_64-win7-windows-msvc'
& cargo rustc --locked --lib --release --crate-type staticlib --crate-type cdylib -Z build-std=std,panic_abort --target $target `
    --config "profile.release.opt-level='z'" --config "profile.release.lto='thin'" `
    --config "profile.release.codegen-units=1" --config "profile.release.panic='unwind'" `
    --config "profile.release.package.tlottie.opt-level=3" --config "profile.release.package.tinyasr.opt-level=3" `
    --config "profile.release.package.tinylid.opt-level=3" --config "profile.release.package.tmath.opt-level=3" `
    --config "profile.release.package.tmarkdown.opt-level=3" --config "target.$target.rustflags=['-C','target-feature=+crt-static']" `
    -- --print native-static-libs
if($LASTEXITCODE -ne 0){throw 'Rust compilation failed'}
[IO.Directory]::CreateDirectory((Join-Path (Get-Location).Path 'out/lib')) | Out-Null
Copy-Item -LiteralPath "target/$target/release/tdesktop_rust.lib" -Destination out/lib
