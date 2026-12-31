use anyhow::{Context, Result, bail};
use bscp_launcher_core::{
    GameLayout, Settings, component_base, component_file, runtime_part, runtime_root,
};
use std::{
    collections::BTreeMap,
    path::{Path, PathBuf},
};
pub(crate) fn qa_control_port() -> Result<u16> {
    let control_port = std::env::var("BSCP_ISOLATED_QA_CONTROL_PORT")
        .ok()
        .map(|v| v.parse::<u16>())
        .transpose()
        .map_err(|_| anyhow::anyhow!("QA_PORT: invalid isolated control port"))?
        .unwrap_or(41780);
    if !(1024..=65000).contains(&control_port) {
        bail!("QA_PORT: invalid isolated control port")
    }
    Ok(control_port)
}
pub fn prop(s: impl AsRef<str>) -> String {
    let mut out = String::new();
    for c in s.as_ref().replace('\\', "/").chars() {
        if c as u32 > 127 {
            for x in c.encode_utf16(&mut [0; 2]) {
                out.push_str(&format!("\\u{x:04x}"))
            }
        } else {
            if ":=#!".contains(c) {
                out.push('\\')
            }
            out.push(c)
        }
    }
    out
}
pub fn path(p: &Path) -> String {
    p.to_string_lossy().into_owned()
}
pub fn need(p: &Path) -> Result<()> {
    if !p.exists() {
        bail!("BUNDLE_INCOMPLETE: {}", p.display())
    }
    Ok(())
}
// The portable JVM uses arguments owned by this launcher. User-wide JVM options
// can hide modules during detection or prevent a client/server from starting.
const INHERITED_JAVA_OPTIONS: [&str; 3] =
    ["JDK_JAVA_OPTIONS", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS"];

pub fn java(root: &Path) -> Result<PathBuf> {
    let executable = std::path::absolute(root.join("bin/java.exe"))?;
    need(&executable).context(
        "JAVA_JFR: встроенная Java не найдена. Запустите «Обновить игру», чтобы проверить установку.",
    )?;
    need(&root.join("jmods/jdk.jfr.jmod")).or_else(|_| {
        let mut c = std::process::Command::new(&executable);
        c.arg("--list-modules").current_dir(root);
        for name in INHERITED_JAVA_OPTIONS {
            c.env_remove(name);
        }
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            c.creation_flags(0x08000000);
        }
        let r = c
            .output()
            .context("JAVA_JFR: inspect the bundled JVM modules")?;
        if !r.status.success() {
            let message = java_probe_message(&r.stderr, &r.stdout);
            bail!(
                "JAVA_JFR: встроенная Java завершилась при проверке модулей ({}). {} Запустите «Обновить игру», чтобы проверить файлы Java.",
                r.status, message
            )
        }
        if !String::from_utf8_lossy(&r.stdout)
            .lines()
            .any(|line| line.starts_with("jdk.jfr@"))
        {
            bail!("JAVA_JFR: jdk.jfr is missing from the bundled JVM")
        }
        Ok(())
    })?;
    Ok(executable)
}
fn java_probe_message(stderr: &[u8], stdout: &[u8]) -> String {
    let detail: String = [stderr, stdout]
        .into_iter()
        .find_map(|bytes| {
            let clean = String::from_utf8_lossy(bytes);
            let detail = clean.split_whitespace().collect::<Vec<_>>().join(" ");
            (!detail.is_empty()).then(|| detail.chars().take(512).collect())
        })
        .unwrap_or_else(|| "Java не вывела причину сбоя.".to_owned());
    bscp_launcher_core::redact(&detail)
}
/// Each JVM sees this computer and its own peer (the joined server or the voice broker). The game code otherwise contacts
/// EXBO web sites and ignores proxy settings. Numeric addresses are not affected.
fn known_names(session: &Path, names: &[(String, std::net::IpAddr)]) -> Result<PathBuf> {
    let file = session.join("known-names.txt");
    let mut text = String::from("127.0.0.1 localhost\n");
    if let Some(own) = std::env::var("COMPUTERNAME").ok().filter(|n| !n.is_empty()) {
        text.push_str(&format!("127.0.0.1 {own}\n"));
        if own != own.to_lowercase() {
            text.push_str(&format!("127.0.0.1 {}\n", own.to_lowercase()));
        }
    }
    for (name, address) in names {
        text.push_str(&format!("{address} {name}\n"));
    }
    if std::fs::read(&file).ok().as_deref() != Some(text.as_bytes()) {
        bscp_launcher_core::storage::atomic_write(&file, text.as_bytes())?;
    }
    Ok(file)
}
/// Adds the joined server when it is given by name.
pub async fn allow_name(session: &Path, remote: &reqwest::Url) -> Result<()> {
    let name = remote.host_str().unwrap_or_default();
    let bare = name.trim_start_matches('[').trim_end_matches(']');
    if name.is_empty() || name == "localhost" || bare.parse::<std::net::IpAddr>().is_ok() {
        return Ok(());
    }
    let port = remote.port_or_known_default().unwrap_or(80);
    let found: Vec<_> = tokio::net::lookup_host((name, port))
        .await
        .with_context(|| format!("SERVER_NAME: {name}"))?
        .map(|a| (name.to_owned(), a.ip()))
        .collect();
    anyhow::ensure!(!found.is_empty(), "SERVER_NAME: no address for {name}");
    known_names(session, &found)?;
    Ok(())
}
/// Server sessions have their own hosts file. Keep the HTTPS hostname in the
/// URL for TLS validation and refresh only the address of the configured broker.
fn voice_peer(config: &str) -> Option<reqwest::Url> {
    let property = |key| config.lines().rev().filter_map(|s| s.trim().split_once('='))
        .find(|(k, _)| k.trim() == key).map(|(_, v)| v.trim());
    if property("voice.signerKeyFile").is_some_and(|s| !s.is_empty()) {
        return None;
    }
    let url = reqwest::Url::parse(property("voice.brokerUrl")?).ok()?;
    (url.scheme() == "https" && url.username().is_empty() && url.password().is_none()
        && url.domain().is_some_and(|s| s != "localhost")).then_some(url)
}

pub(crate) async fn refresh_voice_names(session: PathBuf) -> Result<()> {
    let config = tokio::fs::read_to_string(session.join("server.properties")).await?;
    if let Some(broker) = voice_peer(&config) {
        tokio::time::timeout(std::time::Duration::from_secs(5), allow_name(&session, &broker))
            .await.context("VOICE_DNS_TIMEOUT")??;
    }
    Ok(())
}

pub fn base(java: &Path, session: &Path) -> Result<tokio::process::Command> {
    std::fs::create_dir_all(session.join("temp"))?;
    let names = session.join("known-names.txt");
    if !names.is_file() {
        known_names(session, &[])?;
    }
    let mut c = tokio::process::Command::new(java);
    for name in INHERITED_JAVA_OPTIONS {
        c.env_remove(name);
    }
    c.current_dir(session)
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::piped())
        .env("TEMP", session.join("temp"))
        .env("TMP", session.join("temp"));
    #[cfg(windows)]
    {
        c.creation_flags(0x08000000);
    }
    c.arg(format!("-Djava.io.tmpdir={}", path(&session.join("temp"))))
        .arg(format!(
            "-XX:ErrorFile={}",
            path(&session.join("hs_err_pid%p.log"))
        ))
        .arg(format!("-Djdk.net.hosts.file={}", path(&names)))
        .arg("-Dfile.encoding=UTF-8");
    Ok(c)
}
pub fn server_config(source: &Path, map: &Path, data: &Path, s: &Settings) -> Result<String> {
    let template = std::fs::read_to_string(component_file(source, "server.template.properties")?)?;
    let mut text = template;
    for (k, v) in [
        ("@ROOT@", prop(path(&component_base(source)?))),
        ("@MAP@", prop(path(map))),
        ("@HOST@", "127.0.0.1".into()),
        ("@HTTP@", s.base_port.to_string()),
        ("@GAME@", (s.base_port + 1).to_string()),
        ("@WORLD@", (s.base_port + 2).to_string()),
        ("@ADMIN@", (s.base_port + 100).to_string()),
        ("@DEV@", (s.base_port + 104).to_string()),
    ] {
        text = text.replace(k, &v)
    }
    let mut values = BTreeMap::<String, String>::new();
    for l in text.lines() {
        let t = l.trim();
        if !t.starts_with('#') {
            if let Some((k, v)) = t.split_once('=') {
                values.insert(k.into(), v.into());
            }
        }
    }
    for (k, v) in [
        ("data.directory", prop(path(data))),
        ("client.runtime", prop(path(&runtime_root(source)?))),
        ("world.regions", prop(path(map))),
        ("http.host", "127.0.0.1".into()),
        ("game.bindAddress", "0.0.0.0".into()),
        ("game.advertisedHosts", "127.0.0.1".into()),
        ("development.enabled", "false".into()),
        ("launcher.enabled", "false".into()),
        ("game.playerPermission", "stalker".into()),
        ("game.administratorCharacters", "".into()),
    ] {
        values.insert(k.into(), v);
    }
    let resources = component_base(source)?.join("resources");
    if let Some(world) = data
        .parent()
        .filter(|p| p.join("world.properties").is_file())
    {
        values.insert("world.directory".into(), prop(path(world)));
        values.insert("world.resident.saveSeconds".into(), "300".into());
        values.insert("world.checkpoint.intervalSeconds".into(), "300".into());
        values.remove("world.objectTemplateMap");
    }
    if resources.join("configs.xeon").is_file() {
        for (key, relative) in [
            ("assets.configs", "configs.xeon"),
            ("assets.boxes", "boxes.xeon"),
            ("assets.overrides", "overrides"),
        ] {
            values.insert(key.into(), prop(path(&resources.join(relative))));
        }
    }
    // Optional per-world `server-overrides.properties`, applied last so that it survives launcher restarts.
    if let Some(world) = data.parent() {
        let overrides = world.join("server-overrides.properties");
        if overrides.is_file() {
            for line in std::fs::read_to_string(&overrides)?.lines() {
                let t = line.trim();
                if t.is_empty() || t.starts_with('#') {
                    continue;
                }
                if let Some((k, v)) = t.split_once('=') {
                    values.insert(k.trim().into(), v.trim().into());
                }
            }
        }
    }
    Ok(values
        .into_iter()
        .map(|(k, v)| format!("{k}={v}\n"))
        .collect())
}
pub fn server(
    source: &Path,
    map: &Path,
    data: &Path,
    session: &Path,
    s: &Settings,
    agent: &Path,
    java: &Path,
    mods: &bscp_launcher_core::ServerModSet,
    installed_game: Option<&GameLayout>,
) -> Result<tokio::process::Command> {
    if data
        .parent()
        .is_some_and(|p| p.join("world.properties").is_file())
    {
        bscp_launcher_core::require_portable_server(&component_file(source, "server.jar")?)?;
    }
    for p in [
        component_file(source, "server.jar")?,
        component_file(source, "lib/gson-2.13.2.jar")?,
        runtime_root(source)?.join("dependencies/zstd-jni-1.5.0-5.jar"),
        agent.to_owned(),
    ] {
        need(&p)?
    }
    std::fs::create_dir_all(data)?;
    let mut config = server_config(source, map, data, s)?;
    if let Some(game) = installed_game {
        // A per-world override wins over the installed game.
        let overridden = |key: &str| config.lines().any(|l| l.starts_with(&format!("{key}=")));
        let (pinned_configs, pinned_boxes) = (overridden("assets.itemConfigs"), overridden("assets.itemBoxes"));
        if !pinned_configs {
            let archive = game.config_archive();
            need(&archive)?;
            config.push_str(&format!("assets.itemConfigs={}\n", prop(path(&archive))));
        }
        let boxes = game.boxes_archive();
        if !pinned_boxes && boxes.is_file() {
            config.push_str(&format!("assets.itemBoxes={}\n", prop(path(&boxes))));
        }
    }
    std::fs::write(
        session.join("server.properties"),
        format!(
            "{}game.mods.manifest={}\n",
            config,
            prop(&serde_json::to_string(mods)?)
        ),
    )?;
    let mut c = base(java, session)?;
    let cp = [
        "server.jar",
        "lib/gson-2.13.2.jar",
        "runtime/dependencies/zstd-jni-1.5.0-5.jar",
    ]
    .into_iter()
    .map(|p| {
        if let Some(relative) = p.strip_prefix("runtime/") {
            runtime_root(source).map(|r| path(&r.join(relative)))
        } else {
            component_file(source, p).map(|p| path(&p))
        }
    })
    .collect::<Result<Vec<_>>>()?
    .join(";");
    c.args(["-Djava.awt.headless=true", "-Xms256m"])
        .arg(format!("-Xmx{}m", s.server_memory_mb))
        .arg("--add-exports=java.base/jdk.internal.org.objectweb.asm=ALL-UNNAMED")
        .arg(format!(
            "-javaagent:{}={}",
            path(agent),
            path(&session.join("agent.properties"))
        ))
        .args(["-cp", &cp, "szserver.ServerMain"])
        .arg(session.join("server.properties"));
    Ok(c)
}
pub fn client(
    source: &Path,
    g: &GameLayout,
    session: &Path,
    profile: &Path,
    mods: &Path,
    proxy: &str,
    nickname: &str,
    login: &str,
    s: &Settings,
    agent: &Path,
    java: &Path,
    qa: Option<&Path>,
) -> Result<tokio::process::Command> {
    let runtime = runtime_root(source)?;
    for name in [
        "classes",
        "bootstrap",
        "libs",
        "imgui-compat",
        "dependencies",
        "natives",
    ] {
        need(&runtime_part(&runtime, name))?;
    }
    for name in [
        "compat/game-resource-compat.jar",
        "compat/startup-guard.jar",
        "compat/weapon-events.jar",
    ] {
        need(&component_file(source, name)?)?;
    }
    std::fs::create_dir_all(profile.join("game"))?;
    let _ = crate::shared_settings::carry(
        &profile.join("game"),
        &crate::rust_client::game_dir(profile),
    );
    let game_exe = component_file(source, "compat/bscp-game.exe")?;
    let jli = java.with_file_name("jli.dll");
    let use_game_exe = game_exe.is_file() && jli.is_file();
    let mut c = base(if use_game_exe { &game_exe } else { java }, session)?;
    if use_game_exe {
        c.env("BSCP_GAME_JLI", &jli);
    }
    c.current_dir(profile.join("game"));
    if let Some(guard) = qa {
        need(guard)?;
        std::fs::write(
            session.join("launcher-next-qa.marker"),
            "isolated launcher integration",
        )?;
        let control_port = qa_control_port()?;
        c.args([
            "-Dstandard.jvm.headless.control=true",
            "-Dstandard.jvm.headless.hideWindow=true",
            "-Dbscp.qa.passiveObserver=true",
        ])
        .arg(format!("-Dstandard.jvm.headless.port={control_port}"))
        .arg(format!("-Dbscp.qa.guard.port={}", control_port + 1))
        .arg(format!("-javaagent:{}={}", path(guard), path(session)));
    }
    let natives = runtime.join("natives");
    let native_search = [
        natives.clone(),
        g.native_bin.clone().unwrap_or(natives.clone()),
        java.parent().unwrap().to_owned(),
        java.parent().unwrap().join("server"),
    ]
    .iter()
    .map(|p| path(p))
    .collect::<Vec<_>>()
    .join(";");
    // Empty local news sources; without them the client looks for the news of the live game.
    let offline = profile.join("game/offline");
    let (articles, eassets) = (offline.join("articles"), offline.join("eassets"));
    for folder in [&articles, &eassets] {
        std::fs::create_dir_all(folder)?;
    }
    c.arg(format!("-Xmx{}m", s.client_memory_mb))
        .arg("-XX:+UseG1GC")
        .args([
            "--add-opens=java.base/java.lang=ALL-UNNAMED",
            "--add-opens=java.base/java.net=ALL-UNNAMED",
            "--add-opens=java.base/java.time=ALL-UNNAMED",
            "--add-exports=java.base/jdk.internal.org.objectweb.asm=ALL-UNNAMED",
        ]);
    for (k, v) in [
        ("sz.mods.dir", path(mods)),
        ("sz.mods.configDir", path(&profile.join("mods/config"))),
        ("java.library.path", native_search.clone()),
        ("org.lwjgl.librarypath", path(&natives)),
        ("stalcraft.native.dir", path(&natives)),
        (
            "stalcraft.effekseer.path",
            path(&natives.join("stalcraft-effekseer-jni64.dll")),
        ),
        ("imgui.library.path", path(&natives)),
        (
            "ZstdNativePath",
            path(&natives.join("libzstd-jni-1.5.0-5.dll")),
        ),
        (
            "bundle.backend_http_endpoint",
            proxy.trim_end_matches('/').into(),
        ),
        ("mod_assets_dir", path(&g.mod_assets)),
        ("articles.path", path(&articles)),
        ("eassets.path", path(&eassets)),
    ] {
        c.arg(format!("-D{k}={v}"));
    }
    if let Some(p) = &g.patch_assets {
        c.arg(format!("-Dpatch_assets_dir={}", path(p)));
    }
    for flag in [
        "show_globally_enabled=false",
        "read_derived=true",
        "CustomNpcsSoundCache=true",
        "load_dumped_event_classes=true",
        "usePrestitchedAtlas=true",
        "disable_item_atlas=true",
        "disable_mod_parsing=false",
        "use_system_class_loader=true",
    ] {
        c.arg(format!("-D{flag}"));
    }
    for p in [
        "game-resource-compat.jar",
        "weapon-events.jar",
        "startup-guard.jar",
        "character-scale.jar",
    ] {
        let p = component_file(source, &format!("compat/{p}"))?;
        if p.exists() {
            c.arg(format!("-javaagent:{}", path(&p)));
        }
    }
    c.arg(format!(
        "-javaagent:{}={}",
        path(agent),
        path(&session.join("agent.properties"))
    ));
    let mut cp = vec![
        runtime_part(&runtime, "bootstrap"),
        runtime_part(&runtime, "classes"),
        runtime_part(&runtime, "imgui-compat"),
    ];
    for e in std::fs::read_dir(runtime.join("dependencies"))? {
        let p = e?.path();
        if p.extension().is_some_and(|x| x == "jar")
            && !p
                .file_name()
                .unwrap()
                .to_string_lossy()
                .starts_with("imgui-java-binding-")
        {
            cp.push(p)
        }
    }
    cp.push(runtime_part(&runtime, "libs"));
    cp.push(g.mod_assets.clone());
    if let Some(p) = &g.patch_assets {
        cp.push(p.clone())
    }
    c.args([
        "-cp",
        &cp.iter().map(|p| path(p)).collect::<Vec<_>>().join(";"),
        "StandardJvmBootstrap",
        "--username",
        login,
        "--session",
        "launcher-managed",
        "--gameDir",
        &path(&profile.join("game")),
        "--assetsDir",
        &path(&g.assets),
        "--dlogin",
        &shown_name(nickname),
    ]);
    c.env(
        "PATH",
        format!(
            "{native_search};{}",
            std::env::var("PATH").unwrap_or_default()
        ),
    );
    Ok(c)
}
/// The Java client reads the name for its menu as Base64 of UTF-16.
fn shown_name(nickname: &str) -> String {
    use base64::{Engine, engine::general_purpose::STANDARD};
    let bytes: Vec<u8> = nickname.encode_utf16().flat_map(u16::to_be_bytes).collect();
    STANDARD.encode(bytes)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn the_menu_gets_the_name_in_the_form_it_reads() {
        assert_eq!(super::shown_name("4ort"), "ADQAbwByAHQ=");
        assert_eq!(super::shown_name("Аня"), "BBAEPQRP");
    }

    #[test]
    fn only_the_server_broker_can_be_resolved() {
        let config = "other=https://unrelated.example\nvoice.brokerUrl=https://first.example/v1\nvoice.brokerUrl=https://broker.example:29732/v1/host-token\n";
        let peer = voice_peer(config).unwrap();
        assert_eq!(peer.domain(), Some("broker.example"));
        assert_eq!(peer.port(), Some(29732));
        assert!(voice_peer(&format!("{config}voice.signerKeyFile=local")).is_none());
        for v in ["", "http://broker.example", "https://127.0.0.1/token",
                  "https://user@broker.example", "https://localhost/token"] {
            assert!(voice_peer(&format!("voice.brokerUrl={v}")).is_none());
        }
        let dir = tempfile::tempdir().unwrap();
        let file = known_names(dir.path(), &[("broker.example".into(), "192.0.2.1".parse().unwrap())]).unwrap();
        known_names(dir.path(), &[("broker.example".into(), "192.0.2.2".parse().unwrap())]).unwrap();
        let text = std::fs::read_to_string(file).unwrap();
        assert!(text.contains("192.0.2.2 broker.example"));
        assert!(!text.contains("192.0.2.1"));
    }

    #[tokio::test]
    async fn java_programs_know_only_this_computer_and_the_joined_server() {
        let dir = tempfile::tempdir().unwrap();
        let c = base(Path::new("java"), dir.path()).unwrap();
        let file = dir.path().join("known-names.txt");
        let flag = format!("-Djdk.net.hosts.file={}", path(&file));
        assert!(c.as_std().get_args().any(|a| a == flag.as_str()));
        let before = std::fs::read_to_string(&file).unwrap();
        assert!(before.starts_with("127.0.0.1 localhost\n"));
        let number = reqwest::Url::parse("http://10.0.0.5:29545/").unwrap();
        allow_name(dir.path(), &number).await.unwrap();
        assert_eq!(std::fs::read_to_string(&file).unwrap(), before);
        known_names(dir.path(), &[("friend.example".into(), "10.0.0.5".parse().unwrap())]).unwrap();
        base(Path::new("java"), dir.path()).unwrap(); // keeps existing entries
        assert!(std::fs::read_to_string(&file).unwrap().ends_with("10.0.0.5 friend.example\n"));
    }
    #[test]
    fn java_probe_keeps_the_diagnostic_when_module_listing_fails() {
        assert_eq!(
            java_probe_message(b"\r\n Error: could not open jvm.cfg\r\n", b"unused"),
            "Error: could not open jvm.cfg"
        );
        assert_eq!(java_probe_message(b"", b"broken image\n"), "broken image");
        assert!(!java_probe_message(b"", b"").is_empty());
        assert_eq!(java_probe_message(&[b'a'; 800], b"").len(), 512);
    }
    #[test]
    fn properties_escape_utf16_and_windows_paths() {
        assert_eq!(prop("X:\\Тест=a"), "X\\:/\\u0422\\u0435\\u0441\\u0442\\=a");
    }
    #[test]
    fn config_forces_managed_data_and_restricted_http() {
        let root = std::env::temp_dir().join(format!("bscp-config-test-{}", uuid::Uuid::new_v4()));
        std::fs::create_dir_all(&root).unwrap();
        std::fs::write(root.join("server.template.properties"),"http.host=0.0.0.0\ngame.playerPermission=admin\nhttp.port=@HTTP@\ndata.directory=relative\n").unwrap();
        std::fs::create_dir_all(root.join("resources")).unwrap();
        std::fs::write(root.join("resources/configs.xeon"), b"archive").unwrap();
        let config = server_config(
            &root,
            &root.join("map"),
            &root.join("managed"),
            &Settings::default(),
        )
        .unwrap();
        assert!(config.contains("assets.configs="));
        assert!(config.contains("assets.boxes="));
        assert!(config.contains("assets.overrides="));
        assert!(config.contains("http.host=127.0.0.1\n"));
        assert!(config.contains("game.bindAddress=0.0.0.0\n"));
        assert!(config.contains("game.advertisedHosts=127.0.0.1\n"));
        assert!(!config.contains("@HOST@"));
        assert!(config.contains("game.playerPermission=stalker\n"));
        assert!(config.contains("http.port=29545\n"));
        assert!(config.contains("development.enabled=false\n"));
        assert!(config.contains(&format!(
            "data.directory={}\n",
            prop(path(&root.join("managed")))
        )));
        std::fs::remove_dir_all(root).unwrap();
    }
}
