//! Starts the game's Rust client (stalzoner.exe) for a BSCPCRAFT server.
//!
//! The installed game is only read; the launcher runs a private copy:
//!  * packet numbers change with every build, so only BUILD works, and the copy survives a game update;
//!  * the client asks EXBO's web sites for the player's country at every start. The copy skips the one call that opens this
//!    connection (5 bytes); the client then continues as it does without internet.
//!
//! The copy is started only when its checksum is COPY.
use anyhow::{Context, Result, bail};
use bscp_launcher_core::{GameLayout, storage};
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

const BUILD: &str = "96c7a884";
/// SHA-256 of the original stalzoner.exe
const ORIGINAL: &str = "96c7a884da699c0894f21368151b2cfff3caeb1dfcee4d8844f78274811a57a6";
const COPY: &str = "d9ecb69d2c9dc92642de52c94614fb9e8b2fe7db4e9f4cf22003bc32d7a79c1b";
const EXE: &str = "stalzoner.exe";

/// The call that returns the connection of the country lookup, followed by the client's own test for "none".
const LOOKUP_AT: usize = 0x6ac27d3;
const LOOKUP: [u8; 14] = [
    0xe8, 0x98, 0x32, 0x80, 0xfb, 0x48, 0x85, 0xc0, 0x0f, 0x84, 0xcd, 1, 0, 0,
];

fn skip_lookup(program: &mut [u8]) -> Result<()> {
    let call = program.get_mut(LOOKUP_AT..LOOKUP_AT + LOOKUP.len());
    let Some(call) = call.filter(|bytes| **bytes == LOOKUP) else {
        bail!("RUST_CLIENT_BUILD: программа игры устроена иначе, чем ожидалось")
    };
    call[..5].copy_from_slice(&[0x31, 0xc0, 0x90, 0x90, 0x90]); // xor eax, eax
    Ok(())
}

fn ready(data: &Path) -> Option<PathBuf> {
    let folder = data.join("rust-client").join(BUILD);
    (folder.join("ready").is_file() && folder.join(EXE).is_file()).then(|| folder.join(EXE))
}

/// Why this installation cannot play the Rust client, None = it can. Blocking.
pub fn obstacle(game: &GameLayout, data: &Path) -> Option<&'static str> {
    if ready(data).is_some_and(|program| trusted(&program, COPY)) {
        return None;
    }
    obstacle_of_source(game)
}
fn obstacle_of_source(game: &GameLayout) -> Option<&'static str> {
    let program = game.root.join("stalzone_rust").join(EXE);
    if !program.is_file() {
        return Some("Сначала один раз запустите в этом режиме обычную игру.");
    }
    match storage::sha(&program) {
        Ok(sha) if sha.eq_ignore_ascii_case(ORIGINAL) => None,
        Ok(_) => Some("Ваша версия этого клиента пока не поддерживается. Играйте в режиме OpenGL."),
        Err(_) => Some("Не удалось прочитать файл игры."),
    }
}

/// Repeats a step while another program, such as a virus scanner, holds the new file.
fn patient<T>(mut step: impl FnMut() -> Result<T>) -> Result<T> {
    let begin = Instant::now();
    let held = |error: &anyhow::Error| {
        error.chain().any(|e| {
            e.downcast_ref::<std::io::Error>()
                .is_some_and(|e| matches!(e.raw_os_error(), Some(5 | 32)))
        })
    };
    loop {
        match step() {
            Err(error) if begin.elapsed() < Duration::from_secs(15) && held(&error) => {
                std::thread::sleep(Duration::from_millis(250));
            }
            result => return result,
        }
    }
}

/// Path of the private copy, created when missing or damaged. Blocking.
pub fn prepare(game: &GameLayout, data: &Path) -> Result<PathBuf> {
    let home = data.join("rust-client");
    storage::no_links(&home)?;
    let is = |program: &Path, sha: &str| -> Result<bool> {
        Ok(patient(|| storage::sha(program))?.eq_ignore_ascii_case(sha))
    };
    if let Some(program) = ready(data)
        && storage::no_links(&program).is_ok()
        && is(&program, COPY)?
    {
        return Ok(program);
    }
    if let Some(why) = obstacle_of_source(game) {
        bail!("RUST_CLIENT_VERSION: {why}")
    }
    let source = game.root.join("stalzone_rust");
    let part = home.join(format!(".part-{}", uuid::Uuid::new_v4().simple()));
    let made = (|| -> Result<()> {
        bscp_launcher_core::worlds::copy_tree(&source, &part, |_| true)?;
        let mut program = patient(|| Ok(std::fs::read(part.join(EXE))?))?;
        skip_lookup(&mut program)?;
        patient(|| Ok(std::fs::write(part.join(EXE), &program)?))?;
        if !is(&part.join(EXE), COPY)? {
            bail!("RUST_CLIENT_BUILD: копия получилась не такой, как ожидалось")
        }
        std::fs::write(part.join("ready"), ORIGINAL)?;
        let ready = home.join(BUILD);
        if ready.exists() {
            storage::no_links(&ready)?;
            let backup = home.join(format!(".previous-{}", uuid::Uuid::new_v4().simple()));
            patient(|| Ok(std::fs::rename(&ready, &backup)?))?;
        }
        patient(|| Ok(std::fs::rename(&part, &ready)?))
    })();
    if let Err(error) = made {
        let _ = std::fs::remove_dir_all(&part);
        return Err(error).context("RUST_CLIENT_COPY: не удалось подготовить копию нового клиента");
    }
    Ok(home.join(BUILD).join(EXE))
}

pub struct Start<'a> {
    pub program: &'a Path,
    pub game: &'a GameLayout,
    pub session: &'a Path,
    pub profile: &'a Path,
    pub proxy: &'a str,
    /// Account name behind the launcher's signature ("bscp-<id>"); the server compares it with the token's account.
    pub login: &'a str,
    /// "dx12" or "vulkan"
    pub graphics: &'a str,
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
    c.args(["--username", start.login, "--session", "launcher-managed"])
        .args(["--dlogin", start.login])
        .arg("--gameDir")
        .arg(&own)
        .arg("--assetsDir")
        .arg(&start.game.assets)
        .args(["--graphics-api", start.graphics]);
    Ok(c)
}

fn trusted(program: &Path, digest: &str) -> bool {
    digest.len() == 64
        && storage::no_links(program).is_ok()
        && program.is_file()
        && storage::sha(program).is_ok_and(|sha| sha.eq_ignore_ascii_case(digest))
}

/// The admin menu window (launcher/adminmenu); empty when the launcher was built without it.
static ADMIN_MENU: &[u8] = include_bytes!(concat!(env!("OUT_DIR"), "/AdminMenu.exe"));

// The window receives the local server's admin token, so only the packed program starts, or an own
// one whose checksum the player has set.
fn menu_allowed(program: &Path) -> bool {
    std::env::var("BSCP_ADMIN_MENU_SHA256").is_ok_and(|sha| trusted(program, sha.trim()))
        || !ADMIN_MENU.is_empty()
            && trusted(
                program,
                &hex::encode(<sha2::Sha256 as sha2::Digest>::digest(ADMIN_MENU)),
            )
}
/// Puts the packed menu into the launcher's folder when it is missing or another version.
pub fn menu(root: &Path) -> Option<PathBuf> {
    let program = root.join("adminmenu/AdminMenu.exe");
    if !menu_allowed(&program) && !ADMIN_MENU.is_empty() {
        std::fs::create_dir_all(program.parent()?).ok()?;
        storage::no_links(program.parent()?).ok()?;
        storage::atomic_write(&program, ADMIN_MENU).ok()?;
    }
    menu_allowed(&program).then_some(program)
}
/// Opens the menu window for one running game. It shows nothing until the player types /mode admin.
pub fn start_menu(
    program: &Path,
    admin_port: u16,
    token: &Path,
    start: &Start,
    game: u32,
) -> Result<()> {
    if !menu_allowed(program) {
        bail!("ADMIN_MENU_UNTRUSTED")
    }
    let mut c = std::process::Command::new(program);
    c.current_dir(program.parent().context("ADMIN_MENU_PATH")?)
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null())
        .args(["--api", &format!("http://127.0.0.1:{admin_port}")])
        .args(["--login", start.login, "--pid", &game.to_string()])
        .arg("--token-file")
        .arg(token)
        .arg("--assets")
        .arg(start.game.mod_assets.join("assets"));
    c.spawn().context("ADMIN_MENU_SPAWN")?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    fn game(root: &Path) -> GameLayout {
        std::fs::create_dir_all(root.join("game/stalzone_rust")).unwrap();
        GameLayout {
            root: root.join("game"),
            assets: PathBuf::new(),
            mod_assets: PathBuf::new(),
            patch_assets: None,
            native_bin: None,
            variant: String::new(),
        }
    }
    fn folder() -> PathBuf {
        std::env::temp_dir().join(format!("bscp-rust-{}", uuid::Uuid::new_v4().simple()))
    }
    #[test]
    fn only_the_call_of_the_lookup_changes() {
        let mut program = vec![7u8; LOOKUP_AT + 40];
        assert!(
            skip_lookup(&mut program).is_err(),
            "unknown program: refuse, do not guess"
        );
        program[LOOKUP_AT..LOOKUP_AT + LOOKUP.len()].copy_from_slice(&LOOKUP);
        let before = program.clone();
        skip_lookup(&mut program).unwrap();
        let changed: Vec<_> = (0..before.len())
            .filter(|&i| before[i] != program[i])
            .collect();
        assert_eq!(changed, (LOOKUP_AT..LOOKUP_AT + 5).collect::<Vec<_>>());
        assert!(skip_lookup(&mut program).is_err());
        assert!(skip_lookup(&mut program[..LOOKUP_AT + 3]).is_err());
    }
    #[test]
    fn a_ready_marker_does_not_make_a_damaged_copy_playable() {
        let root = folder();
        let game = game(&root);
        assert!(obstacle(&game, &root).unwrap().contains("обычную игру"));
        std::fs::write(game.root.join("stalzone_rust").join(EXE), b"a newer build").unwrap();
        assert!(
            obstacle(&game, &root)
                .unwrap()
                .contains("не поддерживается")
        );
        assert!(prepare(&game, &root).is_err());
        let copy = root.join("rust-client").join(BUILD);
        std::fs::create_dir_all(&copy).unwrap();
        std::fs::write(copy.join(EXE), b"").unwrap();
        assert!(obstacle(&game, &root).is_some());
        std::fs::write(copy.join("ready"), b"").unwrap();
        assert!(obstacle(&game, &root).is_some());
        let hash = storage::sha(&copy.join(EXE)).unwrap();
        assert!(trusted(&copy.join(EXE), &hash.to_uppercase()));
        std::fs::write(copy.join(EXE), b"changed").unwrap();
        assert!(!trusted(&copy.join(EXE), &hash));
        assert!(prepare(&game, &root).is_err(), "wrong checksum");
        std::fs::remove_dir_all(&root).unwrap();
    }
    #[cfg(windows)]
    #[test]
    fn a_file_held_for_a_moment_is_waited_for() {
        let root = folder();
        let (part, ready) = (root.join("part"), root.join("ready"));
        std::fs::create_dir_all(&part).unwrap();
        std::fs::write(part.join(EXE), b"x").unwrap();
        let held = std::fs::File::open(part.join(EXE)).unwrap();
        std::thread::spawn(move || {
            std::thread::sleep(Duration::from_millis(600));
            drop(held);
        });
        patient(|| Ok(std::fs::rename(&part, &ready)?)).unwrap();
        assert!(ready.join(EXE).is_file());
        assert!(patient::<()>(|| bail!("another reason")).is_err());
        std::fs::remove_dir_all(&root).unwrap();
    }
    /// RUST_CLIENT_ORIGINAL = folder of the original program
    #[test]
    #[ignore = "needs the installed game"]
    fn only_the_known_copy_is_handed_out() {
        let source = PathBuf::from(std::env::var_os("RUST_CLIENT_ORIGINAL").unwrap());
        let root = folder();
        let game = game(&root);
        let installed = game.root.join("stalzone_rust").join(EXE);
        let copy = root.join("rust-client").join(BUILD);
        std::fs::create_dir_all(&copy).unwrap();
        std::fs::copy(source.join(EXE), &installed).unwrap();
        std::fs::copy(source.join(EXE), copy.join(EXE)).unwrap();
        std::fs::write(copy.join("ready"), ORIGINAL).unwrap();
        let program = prepare(&game, &root).unwrap();
        assert_eq!(storage::sha(&program).unwrap(), COPY);
        assert_eq!(storage::sha(&installed).unwrap(), ORIGINAL);
        std::fs::write(&installed, b"a newer build").unwrap();
        assert_eq!(prepare(&game, &root).unwrap(), program);
        std::fs::write(&program, b"damaged").unwrap();
        assert!(prepare(&game, &root).is_err());
        std::fs::remove_dir_all(&root).unwrap();
    }
}
