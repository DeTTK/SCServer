use std::{env, fs, path::PathBuf};

// Packs the admin menu window (launcher/adminmenu, built with "dotnet build -c Release").
// Without it the launcher still builds; the game then starts without the menu.
fn main() {
    let program = PathBuf::from(env::var_os("CARGO_MANIFEST_DIR").unwrap())
        .join("../../adminmenu/bin/AdminMenu.exe");
    println!("cargo:rerun-if-changed={}", program.display());
    let output = PathBuf::from(env::var_os("OUT_DIR").unwrap()).join("AdminMenu.exe");
    fs::write(output, fs::read(program).unwrap_or_default()).expect("admin menu copy");
}
