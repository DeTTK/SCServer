//! Starts the game's Rust client (stalzoner.exe) for a BSCPCRAFT server.
//!
//! The installed game is only read; the launcher runs a private copy:
//!  * packet numbers change with every build, so only the builds in SUPPORTED work, and the copy survives a game update;
//!  * the client asks three EXBO addresses for the player's country at every start; in the copy they point to a closed local port.
use anyhow::{Context, Result, bail};
use bscp_launcher_core::{GameLayout, storage};
use std::path::{Path, PathBuf};

/// (build, SHA-256 of the original stalzoner.exe)
const SUPPORTED: &[(&str, &str)] = &[(
    "b8656fe8",
    "aee11673895708d60a230cafa17645efb665b68926838a33c0dfd9f497152329",
)];
const LOOKUPS: [&[u8]; 3] = [
    b"https://stalzone.com/webhook/region",
    b"https://stalzone.net/webhook/region",
    b"https://stalcraftx.ru/webhook/region",
];
const CLOSED: &[u8] = b"http://127.0.0.1:9/webhook/region";
const EXE: &str = "stalzoner.exe";

/// Same length, so no offsets change.
fn silence_lookups(program: &mut [u8]) -> Result<()> {
    for address in LOOKUPS {
        let mut found = program
            .windows(address.len())
            .enumerate()
            .filter_map(|(at, bytes)| (bytes == address).then_some(at));
        let (Some(at), None) = (found.next(), found.next()) else {
            bail!("RUST_CLIENT_BUILD: программа игры устроена иначе, чем ожидалось")
        };
        let target = &mut program[at..at + address.len()];
        target.fill(b'/');
        target[..CLOSED.len()].copy_from_slice(CLOSED);
    }
    Ok(())
}

/// Path of the private copy, created when missing. Blocking.
pub fn prepare(game: &GameLayout, data: &Path) -> Result<PathBuf> {
    let home = data.join("rust-client");
    storage::no_links(&home)?;
    for (build, _) in SUPPORTED {
        let ready = home.join(build);
        if ready.join("ready").is_file() && ready.join(EXE).is_file() {
            return Ok(ready.join(EXE));
        }
    }
    let source = game.root.join("stalzone_rust");
    if !source.join(EXE).is_file() {
        bail!("RUST_CLIENT_MISSING: в установленной игре нет нового клиента (stalzone_rust)")
    }
    let digest = storage::sha(&source.join(EXE))?;
    let Some((build, _)) = SUPPORTED
        .iter()
        .find(|(_, known)| digest.eq_ignore_ascii_case(known))
    else {
        bail!("RUST_CLIENT_VERSION: эта версия нового клиента игры пока не поддерживается")
    };
    let part = home.join(format!(".part-{}", uuid::Uuid::new_v4().simple()));
    let made = (|| -> Result<()> {
        bscp_launcher_core::worlds::copy_tree(&source, &part, |_| true)?;
        let mut program = std::fs::read(part.join(EXE))?;
        silence_lookups(&mut program)?;
        std::fs::write(part.join(EXE), program)?;
        std::fs::write(part.join("ready"), &digest)?;
        let ready = home.join(build);
        if ready.exists() {
            std::fs::remove_dir_all(&ready)?; // unfinished copy without a "ready" file
        }
        std::fs::rename(&part, &ready)?;
        Ok(())
    })();
    if let Err(error) = made {
        let _ = std::fs::remove_dir_all(&part);
        return Err(error).context("RUST_CLIENT_COPY: не удалось подготовить копию нового клиента");
    }
    Ok(home.join(build).join(EXE))
}

pub struct Start<'a> {
    pub program: &'a Path,
    pub game: &'a GameLayout,
    pub session: &'a Path,
    pub profile: &'a Path,
    pub proxy: &'a str,
    /// Account name behind the launcher's signature ("bscp-<id>"); the server compares it with the token's account.
    pub login: &'a str,
    /// Port of the client's control bridge, used by the admin menu window.
    pub bridge: Option<u16>,
}

pub fn game_dir(profile: &Path) -> PathBuf {
    profile.join("game-rust")
}

pub fn command(start: &Start) -> Result<tokio::process::Command> {
    let own = game_dir(start.profile);
    // Empty local news sources; without them the client loads the news from EXBO.
    let (articles, eassets) = (own.join("offline/articles"), own.join("offline/eassets"));
    for folder in [&articles, &eassets, &start.session.join("temp")] {
        std::fs::create_dir_all(folder)?;
    }
    let mut c = tokio::process::Command::new(start.program);
    c.current_dir(start.program.parent().context("RUST_CLIENT_PATH")?)
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::piped())
        .env("TEMP", start.session.join("temp"))
        .env("TMP", start.session.join("temp"));
    #[cfg(windows)]
    c.creation_flags(0x08000000);
    let option = |name: &str, value: &Path| {
        let mut text = std::ffi::OsString::from(format!("-D{name}="));
        text.push(value);
        text
    };
    c.arg(format!(
        "-Dbundle.backend_http_endpoint={}",
        start.proxy.trim_end_matches('/')
    ))
    .args([
        "-Ddisable_service=true",
        "-Dtelemetry=false",
        "-Dreport.crashes=false",
        "-Dread_derived=true",
        "--no-record",
        "--udp",
    ])
    .arg(option("mod_assets_dir", &start.game.mod_assets))
    .arg(option("articles.path", &articles))
    .arg(option("eassets.path", &eassets));
    if let Some(natives) = &start.game.native_bin {
        c.arg("--natives-dir").arg(natives);
    }
    if let Some(port) = start.bridge {
        c.arg("-Dcontrol_bridge=true")
            .arg(format!("-Dcontrol_bridge.port={port}"));
    }
    c.args(["--username", start.login, "--session", "launcher-managed"])
        .args(["--dlogin", start.login])
        .arg("--gameDir")
        .arg(&own)
        .arg("--assetsDir")
        .arg(&start.game.assets)
        .args(["--graphics-api", "dx12"]);
    Ok(c)
}

/// Admin menu window next to the launcher, if installed.
pub fn menu(root: &Path) -> Option<PathBuf> {
    let program = root.join("adminmenu/AdminMenu.exe");
    program.is_file().then_some(program)
}
pub fn start_menu(program: &Path, admin_port: u16, token: &Path, start: &Start) -> Result<()> {
    let mut c = std::process::Command::new(program);
    c.current_dir(program.parent().context("ADMIN_MENU_PATH")?)
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null())
        .args(["--api", &format!("http://127.0.0.1:{admin_port}"), "--token-file"])
        .arg(token)
        .arg("--assets")
        .arg(start.game.mod_assets.join("assets"))
        .arg("--bridge")
        .arg(game_dir(start.profile).join("control-bridge.json"));
    c.spawn().context("ADMIN_MENU_SPAWN")?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn lookups_become_a_closed_local_port_of_the_same_length() {
        let mut program = b"head ".to_vec();
        for address in LOOKUPS {
            program.extend_from_slice(address);
        }
        program.extend_from_slice(b" tail");
        let length = program.len();
        silence_lookups(&mut program).unwrap();
        let text = String::from_utf8(program.clone()).unwrap();
        assert_eq!(program.len(), length);
        assert!(!text.contains("stal") && text.starts_with("head http://127.0.0.1:9/"));
        assert_eq!(text.matches("http://127.0.0.1:9/webhook/region").count(), 3);
        assert!(text.ends_with(" tail"));
        assert!(silence_lookups(&mut program).is_err(), "unknown program: refuse, do not guess");
    }
}
