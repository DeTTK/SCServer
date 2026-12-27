//! Loading screen of the Rust client, shown until the game's menu is open and the local world is ready.
//! A launcher window placed over the game's window; it takes no focus and stays below the windows that cover the game.
use crate::LoadingWindow;
use bscp_launcher_core::{Layout, Settings};
use bscp_launcher_host::HostClient;
use slint::{ComponentHandle, Image, Rgba8Pixel, SharedPixelBuffer, Timer, TimerMode};
use std::{
    cell::RefCell,
    path::{Path, PathBuf},
    rc::Rc,
    sync::{
        Arc,
        atomic::{AtomicBool, AtomicI32, Ordering},
    },
    time::{Duration, Instant},
};

static PICTURE: &[u8] = include_bytes!("../ui/assets/loading-rust.webp");
const LONGEST: Duration = Duration::from_secs(240);
/// The first start copies the client (about 270 MB) before the game appears.
const NOT_COMING: Duration = Duration::from_secs(150);
/// The game's own loading bar, when the log does not tell that it is over.
const BAR: Duration = Duration::from_secs(4);
type Frame = (SharedPixelBuffer<Rgba8Pixel>, Duration);

fn frames(data: &[u8]) -> anyhow::Result<Vec<Frame>> {
    use image::AnimationDecoder;
    let decoder = image::codecs::webp::WebPDecoder::new(std::io::Cursor::new(data))?;
    let mut out = Vec::new();
    for frame in decoder.into_frames() {
        let frame = frame?;
        let time = Duration::from(frame.delay()).max(Duration::from_millis(20));
        let picture = frame.into_buffer();
        let (w, h) = picture.dimensions();
        out.push((
            SharedPixelBuffer::<Rgba8Pixel>::clone_from_slice(picture.as_raw(), w, h),
            time,
        ));
    }
    anyhow::ensure!(!out.is_empty(), "LOADING_PICTURE");
    Ok(out)
}

fn read(log: &Path) -> Option<String> {
    std::fs::read(log)
        .ok()
        .map(|data| String::from_utf8_lossy(&data).into_owned())
}
/// client.log is rewritten at every start; its first line carries the time.
fn first_line(text: &str) -> Option<String> {
    text.lines().next().map(str::to_owned)
}
/// 1 = started, 2 = loading files, 3 = loading bar, 4 = menu open.
fn step(text: Option<&str>, before: &Option<String>) -> i32 {
    let Some(text) = text else { return 1 };
    if text.is_empty() || first_line(text) == *before {
        return 1;
    }
    let mut result = 2;
    for line in text.lines() {
        // prepared together with the menu
        if line.contains("[Speak] ") {
            return 4;
        }
        if line.contains("textures/gui/startupscreen/") {
            result = 3;
        }
    }
    result
}
fn step_name(step: i32) -> &'static str {
    match step {
        1 => "Запуск игры",
        2 => "Загрузка файлов игры",
        _ => "Запуск мира",
    }
}

#[derive(Default)]
struct Progress {
    done: AtomicBool,
    step: AtomicI32,
}
/// Handle of one start; `stop` closes the screen early.
pub struct Loading(Arc<Progress>);
impl Loading {
    pub fn stop(&self) {
        self.0.done.store(true, Ordering::Relaxed);
    }
}

/// None when the Java client starts. `own_world`: the world is started by this launcher too.
pub fn start(layout: &Layout, settings: &Settings, own_world: bool) -> Option<Loading> {
    if !settings.rust_client() {
        return None;
    }
    let progress = Arc::new(Progress::default());
    let (state, layout) = (progress.clone(), layout.clone());
    let log = layout
        .client_data(settings)
        .join("profiles/default/game-rust/logs/client.log");
    let before = read(&log).as_deref().and_then(first_line);
    state.step.store(1, Ordering::Relaxed);
    std::thread::spawn(move || {
        let Ok(frames) = frames(PICTURE) else {
            return;
        };
        let shown = state.clone();
        let owner = layout.at("state/rust-client-ownership.json");
        if slint::invoke_from_event_loop(move || show(frames, shown, owner)).is_err() {
            return;
        }
        let host = HostClient::new(&layout);
        let (begin, mut checked) = (Instant::now(), Instant::now());
        let (mut seen, mut waiting, mut bar) = (false, own_world, None::<Instant>);
        while !state.done.load(Ordering::Relaxed) && begin.elapsed() < LONGEST {
            std::thread::sleep(Duration::from_millis(200));
            let now = step(read(&log).as_deref(), &before);
            if now >= 3 {
                let loaded = now == 4 || bar.get_or_insert_with(Instant::now).elapsed() >= BAR;
                if loaded && !waiting {
                    break;
                }
            }
            state.step.store(now.min(3), Ordering::Relaxed);
            if checked.elapsed() >= Duration::from_secs(1) {
                checked = Instant::now();
                let view = host.status().unwrap_or_default();
                waiting = own_world && matches!(view.state.as_str(), "Preparing" | "Starting");
                // Closed by the player, or it never appeared.
                if !view.client_running && (seen || begin.elapsed() > NOT_COMING) {
                    break;
                }
                seen |= view.client_running;
            }
        }
        state.done.store(true, Ordering::Relaxed);
    });
    Some(Loading(progress))
}

fn show(frames: Vec<Frame>, state: Arc<Progress>, owner: PathBuf) {
    if state.done.load(Ordering::Relaxed) {
        return;
    }
    let Ok(window) = LoadingWindow::new() else {
        return;
    };
    window
        .window()
        .set_position(slint::PhysicalPosition::new(-30000, -30000));
    window.set_frame(Image::from_rgba8(frames[0].0.clone()));
    let front = desktop::front();
    if window.show().is_err() {
        return;
    }
    // The timer owns the window until `done`.
    let timer = Rc::new(RefCell::new(Some(Timer::default())));
    let holder = timer.clone();
    let begin = Instant::now();
    let (mut index, mut next) = (0, begin + frames[0].1);
    let mut cover = desktop::Cover::new(front, owner);
    timer.borrow().as_ref().unwrap().start(
        TimerMode::Repeated,
        Duration::from_millis(20),
        move || {
            if state.done.load(Ordering::Relaxed) {
                let _ = window.hide();
                // A timer must not be dropped inside its own callback.
                let holder = holder.clone();
                Timer::single_shot(Duration::ZERO, move || drop(holder.borrow_mut().take()));
                return;
            }
            let number = state.step.load(Ordering::Relaxed);
            window.set_number(number);
            window.set_step(step_name(number).into());
            window.set_seconds(begin.elapsed().as_secs() as i32);
            let now = Instant::now();
            if cover.follow() && now >= next {
                index = (index + 1) % frames.len();
                next = now + frames[index].1;
                window.set_frame(Image::from_rgba8(frames[index].0.clone()));
            }
        },
    );
}

#[cfg(windows)]
mod desktop {
    use std::{
        path::PathBuf,
        time::{Duration, Instant},
    };
    type Handle = isize;
    #[repr(C)]
    #[derive(Default, Clone, Copy, PartialEq)]
    struct Rect(i32, i32, i32, i32);
    #[link(name = "user32")]
    unsafe extern "system" {
        fn EnumWindows(call: unsafe extern "system" fn(Handle, isize) -> i32, data: isize) -> i32;
        fn GetWindowThreadProcessId(window: Handle, process: *mut u32) -> u32;
        fn IsWindowVisible(window: Handle) -> i32;
        fn IsIconic(window: Handle) -> i32;
        fn IsWindow(window: Handle) -> i32;
        fn GetClientRect(window: Handle, rect: *mut Rect) -> i32;
        fn ClientToScreen(window: Handle, point: *mut [i32; 2]) -> i32;
        fn GetForegroundWindow() -> Handle;
        fn GetWindow(window: Handle, which: u32) -> Handle;
        fn SetForegroundWindow(window: Handle) -> i32;
        fn FindWindowW(class: *const u16, title: *const u16) -> Handle;
        fn GetWindowLongPtrW(window: Handle, index: i32) -> isize;
        fn SetWindowLongPtrW(window: Handle, index: i32, value: isize) -> isize;
        fn SetWindowPos(w: Handle, after: Handle, x: i32, y: i32, cx: i32, cy: i32, f: u32) -> i32;
    }
    fn process(window: Handle) -> u32 {
        let mut id = 0;
        // SAFETY: writes one number; an invalid window leaves it at 0.
        unsafe { GetWindowThreadProcessId(window, &mut id) };
        id
    }
    /// Inner area on the screen: x, y, width, height.
    fn area(window: Handle) -> Rect {
        let (mut rect, mut origin) = (Rect::default(), [0, 0]);
        // SAFETY: both calls only write to the two locals.
        unsafe {
            GetClientRect(window, &mut rect);
            ClientToScreen(window, &mut origin);
        }
        Rect(origin[0], origin[1], rect.2, rect.3)
    }
    fn window_of(wanted: u32) -> Option<Handle> {
        unsafe extern "system" fn each(window: Handle, data: isize) -> i32 {
            // SAFETY: data points to the pair below, alive for the whole enumeration.
            let found = unsafe { &mut *(data as *mut (u32, Handle)) };
            let size = area(window);
            if process(window) == found.0
                && unsafe { IsWindowVisible(window) } != 0
                && size.2 > 300
                && size.3 > 200
            {
                found.1 = window;
                return 0;
            }
            1
        }
        let mut found = (wanted, 0);
        // SAFETY: `each` runs only during this call.
        unsafe { EnumWindows(each, &mut found as *mut _ as isize) };
        (found.1 != 0).then_some(found.1)
    }
    pub fn front() -> isize {
        // SAFETY: no arguments.
        unsafe { GetForegroundWindow() }
    }

    pub struct Cover {
        front: Handle,
        owner: PathBuf,
        own: Handle,
        game: Handle,
        last: Option<Rect>,
        look: Instant,
    }
    impl Cover {
        pub fn new(front: Handle, owner: PathBuf) -> Self {
            Self {
                front,
                owner,
                own: 0,
                game: 0,
                last: None,
                look: Instant::now(),
            }
        }
        /// No focus, no taskbar button.
        fn prepare(&mut self) -> bool {
            if self.own != 0 {
                return true;
            }
            let title: Vec<u16> = "BSCPCRAFT: загрузка игры\0".encode_utf16().collect();
            // SAFETY: the title ends with 0; only our own window is changed.
            unsafe {
                let window = FindWindowW(std::ptr::null(), title.as_ptr());
                if window == 0 || process(window) != std::process::id() {
                    return false;
                }
                let style = GetWindowLongPtrW(window, -20);
                // not WS_EX_APPWINDOW, but WS_EX_NOACTIVATE | WS_EX_TOOLWINDOW
                SetWindowLongPtrW(window, -20, style & !0x40000 | 0x0800_0000 | 0x80);
                if GetForegroundWindow() == window && self.front != 0 {
                    SetForegroundWindow(self.front);
                }
                self.own = window;
            }
            true
        }
        /// Keeps our window on the game's window. False = hidden.
        pub fn follow(&mut self) -> bool {
            if !self.prepare() {
                return false;
            }
            // SAFETY: queries only, the window may be gone.
            if self.game == 0 || unsafe { IsWindow(self.game) } == 0 {
                self.game = 0;
                if self.look <= Instant::now() {
                    self.look = Instant::now() + Duration::from_millis(100);
                    self.game = std::fs::read(&self.owner)
                        .ok()
                        .and_then(|data| serde_json::from_slice::<serde_json::Value>(&data).ok())
                        .and_then(|v| v.get("Pid").or(v.get("pid")).and_then(|p| p.as_u64()))
                        .and_then(|pid| window_of(pid as u32))
                        .unwrap_or(0);
                }
            }
            // SAFETY: as above.
            let visible = self.game != 0 && unsafe { IsIconic(self.game) } == 0;
            let place = visible.then(|| area(self.game));
            // SAFETY: a query; 3 = the next window above the game.
            let above = if visible { unsafe { GetWindow(self.game, 3) } } else { self.own };
            if place != self.last || above != self.own {
                self.last = place;
                let Rect(x, y, w, h) = place.unwrap_or(Rect(-30000, -30000, 640, 360));
                // SAFETY: moves our own window; -1 = above all, -2 = normal, 0x10 = without focus.
                unsafe {
                    let front = GetForegroundWindow() == self.game;
                    let after = match above {
                        _ if visible && front => -1,
                        0 => -2,
                        above if above == self.own => -2,
                        above if GetWindowLongPtrW(above, -20) & 8 != 0 => -2,
                        above => above,
                    };
                    SetWindowPos(self.own, after, x, y, w, h, 0x10);
                }
            }
            visible
        }
    }
}
#[cfg(not(windows))]
mod desktop {
    pub fn front() -> isize {
        0
    }
    pub struct Cover;
    impl Cover {
        pub fn new(_: isize, _: std::path::PathBuf) -> Self {
            Self
        }
        pub fn follow(&mut self) -> bool {
            false
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn the_picture_moves() {
        let all = frames(PICTURE).unwrap();
        assert!(all.len() > 10);
        assert!(
            all.iter()
                .all(|(p, t)| p.width() == all[0].0.width() && !t.is_zero())
        );
    }
    #[test]
    fn steps_follow_the_log_of_this_start() {
        let old = "[01:00] Build\n[01:02] svg stalker:textures/gui/startupscreen/ping.svg\n[01:04] [Speak] Init\n";
        let before = first_line(old);
        assert_eq!(step(None, &None), 1);
        assert_eq!(step(Some(old), &before), 1); // log of the previous start
        assert_eq!(step(Some("[02:00] Build\n"), &before), 2);
        let bar = "[02:00] Build\n[02:02] svg stalker:textures/gui/startupscreen/ping.svg\n";
        assert_eq!(step(Some(bar), &before), 3);
        assert_eq!(step(Some(&old.replace("01:", "02:")), &before), 4);
    }
}
