//! The Java and the Rust client keep separate folders. Mouse, keys, sound, HUD and map marks go along
//! when the player starts the other one; the newer file wins.
use anyhow::{Context, Result};
use bscp_launcher_core::storage;
use std::path::Path;
use std::time::SystemTime;

/// Picture quality, network and devices: the two engines need different values.
const OWN: &[&str] = &[
    "max_used_video_memory_mb",
    "target_free_video_memory_mb",
    "upScaleEnabled",
    "render_scale",
    "antialiasing_mode",
    "fxaa",
    "particles_resolution",
    "shadows_dynamic",
    "shadows_pcf",
    "shadows_map_size",
    "soft_lighting_mode",
    "lights_enabled",
    "grass_flag",
    "grass_exp",
    "tree_models",
    "particle_render_distance",
    "bloom",
    "godrays_enabled",
    "ssao",
    "water",
    "filtering_mode",
    "texture_quality_blocks",
    "texture_quality_objects",
    "objects_render_distance",
    "object_fade_mode",
    "details_amount",
    "equipped_rendering",
    "blur_hud_elements",
    "fps_limit",
    "dynamic_fps_limit",
    "vsyncEnabled",
    "precompile_shaders",
    "protocol",
    "send_rate_hint",
    "chunk_net_caching",
    "tunnel_selection_mode",
    "multithread_loading",
    "memory_mapping",
    "collect_metrics",
    "vx_capture_device",
];
const FILES: &[&str] = &["keybindings", "waypoints.cfg", "prefs"];

/// Before a start: `own` and `other` are the game folders of the client that starts and of the other one.
pub fn carry(own: &Path, other: &Path) -> Result<()> {
    let (own, other) = (own.join("config"), other.join("config"));
    if !other.is_dir() {
        return Ok(());
    }
    storage::no_links(&own)?;
    storage::no_links(&other)?;
    std::fs::create_dir_all(&own)?;
    for name in FILES {
        newer(&own.join(name), &other.join(name))?;
    }
    // One folder per character: hidden HUD parts, marked items, seen pages.
    for entry in std::fs::read_dir(&other)?.flatten() {
        if entry.file_type()?.is_dir() {
            let file = entry.path().join("common");
            if file.is_file() {
                let target = own.join(entry.file_name());
                std::fs::create_dir_all(&target)?;
                newer(&target.join("common"), &file)?;
            }
        }
    }
    options(&own.join("options.json"), &other.join("options.json"))
}

fn changed(path: &Path) -> Option<SystemTime> {
    let data = std::fs::symlink_metadata(path).ok()?;
    data.is_file().then(|| data.modified().ok()).flatten()
}

fn is_newer(own: &Path, other: &Path) -> bool {
    match (changed(own), changed(other)) {
        (_, None) => false,
        (None, _) => true,
        (Some(a), Some(b)) => b > a,
    }
}

fn newer(own: &Path, other: &Path) -> Result<()> {
    if is_newer(own, other) {
        storage::atomic_write(own, &std::fs::read(other)?)?;
    }
    Ok(())
}

fn read(path: &Path) -> Result<serde_json::Map<String, serde_json::Value>> {
    let text = std::fs::read_to_string(path)?;
    serde_json::from_str(text.trim_start_matches('\u{feff}')).context("options.json")
}

fn options(own: &Path, other: &Path) -> Result<()> {
    if !is_newer(own, other) {
        return Ok(());
    }
    let from = read(other)?;
    // A damaged file of the starting client is left to that client.
    let mut to = if own.is_file() {
        read(own)?
    } else {
        Default::default()
    };
    let before = to.clone();
    for (name, value) in from {
        if !OWN.contains(&name.as_str()) {
            to.insert(name, value);
        }
    }
    if to != before {
        storage::atomic_write(own, &serde_json::to_vec_pretty(&to)?)?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Duration;

    fn put(path: &Path, text: &str, age: u64) {
        std::fs::create_dir_all(path.parent().unwrap()).unwrap();
        std::fs::write(path, text).unwrap();
        let time = SystemTime::now() - Duration::from_secs(age);
        std::fs::File::options()
            .write(true)
            .open(path)
            .unwrap()
            .set_modified(time)
            .unwrap();
    }
    fn text(path: &Path) -> String {
        std::fs::read_to_string(path).unwrap()
    }

    #[test]
    fn newer_settings_go_along_and_picture_quality_stays() {
        let dir = tempfile::tempdir().unwrap();
        let (java, rust) = (dir.path().join("game"), dir.path().join("game-rust"));
        put(
            &java.join("config/options.json"),
            r#"{"mouse_sensitivity":15.0,"fps_limit":60.0,"fov":90.0}"#,
            100,
        );
        put(
            &rust.join("config/options.json"),
            r#"{"mouse_sensitivity":7.5,"fps_limit":300.0,"sprint_focusing":true}"#,
            10,
        );
        put(
            &rust.join("config/keybindings"),
            r#"{"key_key.reload":[84]}"#,
            10,
        );
        put(
            &java.join("config/keybindings"),
            r#"{"key_key.reload":[82]}"#,
            100,
        );
        put(&java.join("config/waypoints.cfg"), "java", 5);
        put(&rust.join("config/waypoints.cfg"), "rust", 50);
        put(&rust.join("config/Anna/common"), "hud", 10);
        put(&rust.join("config/cluster"), "ru", 1);
        carry(&java, &rust).unwrap();
        let options = read(&java.join("config/options.json")).unwrap();
        assert_eq!(options["mouse_sensitivity"], 7.5);
        assert_eq!(options["fps_limit"], 60.0);
        assert_eq!(options["fov"], 90.0);
        assert!(text(&java.join("config/keybindings")).contains("84"));
        assert_eq!(text(&java.join("config/waypoints.cfg")), "java");
        assert_eq!(text(&java.join("config/Anna/common")), "hud");
        assert!(!java.join("config/cluster").exists());
        // Back again: the older map marks of the Rust client are replaced, its picture settings are not.
        carry(&rust, &java).unwrap();
        assert_eq!(text(&rust.join("config/waypoints.cfg")), "java");
        assert_eq!(
            read(&rust.join("config/options.json")).unwrap()["fps_limit"],
            300.0
        );
    }

    #[test]
    fn first_start_and_damaged_files() {
        let dir = tempfile::tempdir().unwrap();
        let (java, rust) = (dir.path().join("game"), dir.path().join("game-rust"));
        carry(&rust, &java).unwrap();
        assert!(!rust.exists());
        put(
            &java.join("config/options.json"),
            r#"{"fov":80.0,"protocol":1}"#,
            10,
        );
        carry(&rust, &java).unwrap();
        let options = read(&rust.join("config/options.json")).unwrap();
        assert_eq!(options["fov"], 80.0);
        assert!(!options.contains_key("protocol"));
        put(&java.join("config/options.json"), "broken", 0);
        put(&rust.join("config/options.json"), r#"{"fov":70.0}"#, 60);
        assert!(carry(&rust, &java).is_err());
        assert_eq!(
            read(&rust.join("config/options.json")).unwrap()["fov"],
            70.0
        );
    }
}
