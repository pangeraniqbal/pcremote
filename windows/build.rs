fn main() {
    println!("cargo:rerun-if-changed=alldeck.ico");
    println!("cargo:rerun-if-changed=build.rs");

    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() != Ok("windows") {
        return;
    }

    let manifest = r#"<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<assembly xmlns="urn:schemas-microsoft-com:asm.v1" manifestVersion="1.0">
  <assemblyIdentity version="27.0.0.0" processorArchitecture="amd64" name="AllDeck" type="win32"/>
  <description>AllDeck — Android to Windows Remote Control</description>
  <application xmlns="urn:schemas-microsoft-com:asm.v3">
    <windowsSettings>
      <dpiAware xmlns="http://schemas.microsoft.com/SMI/2005/WindowsSettings">true/pm</dpiAware>
      <dpiAwareness xmlns="http://schemas.microsoft.com/SMI/2016/WindowsSettings">PerMonitorV2</dpiAwareness>
    </windowsSettings>
  </application>
  <dependency>
    <dependentAssembly>
      <assemblyIdentity type="win32" name="Microsoft.Windows.Common-Controls" version="6.0.0.0" processorArchitecture="*" publicKeyToken="6595b64144ccf1df" language="*"/>
    </dependentAssembly>
  </dependency>
</assembly>"#;

    let mut res = winresource::WindowsResource::new();
    res.set_icon("alldeck.ico");
    res.set_manifest(manifest);
    res.set("ProductName", "AllDeck");
    res.set("FileDescription", "AllDeck");
    res.set("CompanyName", "AllDeck");
    res.set("ProductVersion", "27.0.0");
    res.set("FileVersion", "27.0.0");

    if let Err(e) = res.compile() {
        if std::env::var("CI").is_ok() {
            panic!("Failed to compile Windows icon/manifest resource in CI: {e}");
        } else {
            println!("cargo:warning=Skipping winresource compile locally (no rc.exe): {e}");
        }
    }
}
