#![cfg_attr(
    any(target_os = "none", wp2_sim),
    no_main,
    cfg_attr(target_os = "none", no_std)
)]

#[cfg(not(any(target_os = "none", wp2_sim)))]
fn main() {}

#[cfg(any(target_os = "none", wp2_sim))]
mod device {
    use cmf_wp2_app::{Api, BUTTON, CROWN, MESSAGE, MSG_MAX, PAUSE, RESUME, TOUCH_DOWN, TOUCH_UP};

    cmf_wp2_app::entry!(main);
    cmf_wp2_app::app_icon!();

    const BLACK: u16 = 0x0000;
    const WHITE: u16 = 0xFFFF;
    const MUTED: u16 = 0x8C71;
    const PANEL: u16 = 0x18E3;
    const KEY: u16 = 0x2965;
    const USER_BUBBLE: u16 = 0x03D0;
    const AI_BUBBLE: u16 = 0x2124;
    const CYAN: u16 = 0x07FF;
    const RED: u16 = 0xF9C7;
    const TRANSCRIPT_CAP: usize = 6144;
    const DRAFT_CAP: usize = 288;
    const DRAFT_Y: i16 = 76;
    const LETTER_TOP: i16 = 140;
    const LETTER_STEP: i16 = 52;
    const LETTER_HEIGHT: u16 = 48;

    static mut APP: App = App::new();

    struct TextBuf<const N: usize> {
        bytes: [u8; N],
        len: usize,
    }

    impl<const N: usize> TextBuf<N> {
        const fn new() -> Self {
            Self {
                bytes: [0; N],
                len: 0,
            }
        }
        fn clear(&mut self) {
            self.len = 0;
        }
        fn as_str(&self) -> &str {
            core::str::from_utf8(&self.bytes[..self.len]).unwrap_or("")
        }
        fn append(&mut self, s: &str) {
            if s.len() > N {
                return;
            }
            if self.len + s.len() > N {
                self.clear();
                let marker = "[Earlier messages on phone]\n";
                self.bytes[..marker.len()].copy_from_slice(marker.as_bytes());
                self.len = marker.len();
            }
            let take = s.len().min(N - self.len);
            self.bytes[self.len..self.len + take].copy_from_slice(&s.as_bytes()[..take]);
            self.len += take;
        }
        fn push(&mut self, ch: char) {
            let mut b = [0u8; 4];
            let s = ch.encode_utf8(&mut b);
            if self.len + s.len() <= N {
                self.append(s);
            }
        }
        fn pop(&mut self) {
            if self.len == 0 {
                return;
            }
            let mut i = self.len - 1;
            while i > 0 && self.bytes[i] & 0xC0 == 0x80 {
                i -= 1;
            }
            self.len = i;
        }
    }

    #[derive(Clone, Copy, PartialEq)]
    enum Link {
        Offline,
        Ready,
        Sending,
        Streaming,
        Error,
    }

    #[derive(Clone, Copy, PartialEq)]
    enum Page {
        Letters,
        Math,
    }

    #[derive(Clone, Copy, PartialEq)]
    enum View {
        Menu,
        History,
        Keyboard,
    }

    #[derive(Clone, Copy, PartialEq)]
    enum Speaker {
        System,
        User,
        Assistant,
    }

    #[derive(Clone, Copy, PartialEq)]
    enum Voice {
        Idle,
        Starting,
        Listening,
        Recognizing,
    }

    struct Tx {
        active: bool,
        id: u8,
        stage: u8,
        offset: usize,
        seq: u8,
    }

    impl Tx {
        const fn new() -> Self {
            Self {
                active: false,
                id: 0,
                stage: 0,
                offset: 0,
                seq: 0,
            }
        }
    }

    struct App {
        transcript: TextBuf<TRANSCRIPT_CAP>,
        draft: TextBuf<DRAFT_CAP>,
        view: View,
        page: Page,
        shift: bool,
        scroll: i16,
        touch_y: i16,
        link: Link,
        response_id: u8,
        voice: Voice,
        voice_expected: usize,
        voice_received: usize,
        voice_seq: u8,
        tx: Tx,
        dirty: bool,
    }

    impl App {
        const fn new() -> Self {
            Self {
                transcript: TextBuf::new(),
                draft: TextBuf::new(),
                view: View::Menu,
                page: Page::Letters,
                shift: false,
                scroll: 0,
                touch_y: 0,
                link: Link::Offline,
                response_id: 0,
                voice: Voice::Idle,
                voice_expected: 0,
                voice_received: 0,
                voice_seq: 0,
                tx: Tx::new(),
                dirty: true,
            }
        }

        fn status(&self) -> (&str, u16) {
            match self.voice {
                Voice::Starting => return ("CONNECTING...", CYAN),
                Voice::Listening => return ("SPEAK NOW", CYAN),
                Voice::Recognizing => return ("TRANSCRIBING", CYAN),
                Voice::Idle => {}
            }
            match self.link {
                Link::Offline => ("OFFLINE", MUTED),
                Link::Ready => ("READY", CYAN),
                Link::Sending => ("SENDING", CYAN),
                Link::Streaming => ("REPLYING...", CYAN),
                Link::Error => ("ERROR", RED),
            }
        }

        fn begin_send(&mut self) {
            if self.draft.len == 0 || self.tx.active {
                return;
            }
            self.transcript.append("\nYOU:\n");
            self.transcript.append(self.draft.as_str());
            self.transcript.append("\n\nAI:\n");
            self.response_id = self.response_id.wrapping_add(1);
            self.tx = Tx {
                active: true,
                id: self.response_id,
                stage: 0,
                offset: 0,
                seq: 0,
            };
            self.link = Link::Sending;
            self.view = View::History;
            self.scroll = i16::MAX;
            self.dirty = true;
        }

        fn pump_tx(&mut self, api: &Api) {
            if !self.tx.active {
                return;
            }
            let mut packet = [0u8; MSG_MAX];
            let n = match self.tx.stage {
                0 => {
                    packet[..4].copy_from_slice(&[
                        0x10,
                        self.tx.id,
                        self.draft.len as u8,
                        (self.draft.len >> 8) as u8,
                    ]);
                    4
                }
                1 => {
                    if self.tx.offset >= self.draft.len {
                        self.tx.stage = 2;
                        return;
                    }
                    let end = utf8_end(&self.draft.bytes, self.tx.offset, self.draft.len, 124);
                    packet[0] = 0x11;
                    packet[1] = self.tx.id;
                    packet[2] = self.tx.seq;
                    let count = end - self.tx.offset;
                    packet[3..3 + count].copy_from_slice(&self.draft.bytes[self.tx.offset..end]);
                    3 + count
                }
                _ => {
                    packet[..2].copy_from_slice(&[0x12, self.tx.id]);
                    2
                }
            };
            if api.send(&packet[..n]) == 0 {
                match self.tx.stage {
                    0 => self.tx.stage = 1,
                    1 => {
                        self.tx.offset += n - 3;
                        self.tx.seq = self.tx.seq.wrapping_add(1);
                        if self.tx.offset >= self.draft.len {
                            self.tx.stage = 2;
                        }
                    }
                    _ => {
                        self.tx.active = false;
                        self.draft.clear();
                        self.link = Link::Streaming;
                    }
                }
            }
        }

        fn receive(&mut self, msg: &[u8]) {
            if msg.is_empty() {
                return;
            }
            match msg[0] {
                0x20 => self.link = Link::Ready,
                0x30 if msg.get(1) == Some(&self.response_id) => self.link = Link::Streaming,
                0x31 if msg.get(1) == Some(&self.response_id) && msg.len() > 3 => {
                    if let Ok(s) = core::str::from_utf8(&msg[3..]) {
                        self.transcript.append(s);
                    }
                    self.scroll = i16::MAX;
                }
                0x32 if msg.get(1) == Some(&self.response_id) => {
                    self.link = Link::Ready;
                    self.transcript.append("\n");
                }
                0x3F => {
                    self.link = Link::Error;
                    self.transcript.append("\n[Error: ");
                    if let Ok(s) = core::str::from_utf8(&msg[1..]) {
                        self.transcript.append(s);
                    }
                    self.transcript.append("]\n");
                }
                0x40 => {
                    self.voice = match msg.get(1).copied().unwrap_or(0) {
                        1 => Voice::Starting,
                        2 => Voice::Listening,
                        3 => Voice::Recognizing,
                        _ => Voice::Idle,
                    };
                }
                0x41 if msg.len() >= 3 => {
                    self.draft.clear();
                    self.voice_expected = msg[1] as usize | ((msg[2] as usize) << 8);
                    self.voice_received = 0;
                    self.voice_seq = 0;
                    self.voice = Voice::Recognizing;
                }
                0x42 if msg.len() > 2 && msg[1] == self.voice_seq => {
                    if let Ok(s) = core::str::from_utf8(&msg[2..]) {
                        self.draft.append(s);
                        self.voice_received += msg.len() - 2;
                        self.voice_seq = self.voice_seq.wrapping_add(1);
                    }
                }
                0x43 => {
                    self.voice = Voice::Idle;
                    if self.voice_received == self.voice_expected && self.draft.len > 0 {
                        self.view = View::Keyboard;
                        self.link = Link::Ready;
                    } else {
                        self.link = Link::Error;
                        self.transcript.append("\n[Incomplete voice transcript]\n");
                    }
                }
                0x4F => {
                    self.voice = Voice::Idle;
                    self.transcript.append("\n[Voice: ");
                    if let Ok(s) = core::str::from_utf8(&msg[1..]) {
                        self.transcript.append(s);
                    }
                    self.transcript.append("]\n");
                }
                _ => {}
            }
            self.dirty = true;
        }
    }

    fn utf8_end(bytes: &[u8], start: usize, len: usize, max: usize) -> usize {
        let mut end = (start + max).min(len);
        while end > start && end < len && bytes[end] & 0xC0 == 0x80 {
            end -= 1;
        }
        end
    }

    const SHIFT_KEY: char = '\0';
    const QWERTY_ROWS: [&str; 4] = ["qwertyuiop", "asdfghjkl", "\0zxcvbnm", ".,'?!-"];
    const MATH_ROWS: [&str; 4] = ["12345678", "90+-*/=(", ")^%.,:;!", "?_[]{}<>"];

    fn pill(api: &Api, x: i16, y: i16, w: u16, h: u16, colour: u16) {
        api.rect(x + 10, y, w.saturating_sub(20), h, colour);
        api.rect(
            x + 4,
            y + 4,
            w.saturating_sub(8),
            h.saturating_sub(8),
            colour,
        );
        api.rect(x, y + 10, w, h.saturating_sub(20), colour);
    }

    fn soft_rect(api: &Api, x: i16, y: i16, w: u16, h: u16, colour: u16) {
        api.rect(x + 4, y, w.saturating_sub(8), h, colour);
        api.rect(x, y + 4, w, h.saturating_sub(8), colour);
    }

    fn draw(api: &Api, app: &mut App) {
        api.rect(0, 0, 466, 466, BLACK);
        api.text(169, 16, "DeepSeek", WHITE);
        let (status, colour) = app.status();
        let status_bg = if colour == RED || (app.link == Link::Offline && app.voice == Voice::Idle)
        {
            RED
        } else {
            CYAN
        };
        pill(api, 125, 40, 216, 26, status_bg);
        api.text(
            233 - (status.chars().count() as i16 * 8),
            45,
            status,
            if status_bg == CYAN { BLACK } else { WHITE },
        );
        match app.view {
            View::Menu => draw_menu(api, app),
            View::History => {
                pill(api, 62, 76, 92, 42, PANEL);
                api.text(76, 89, "MENU", WHITE);
                draw_transcript(api, app, 128, 398);
            }
            View::Keyboard => draw_keyboard(api, app),
        }
        api.show();
        app.dirty = false;
    }

    fn draw_menu(api: &Api, app: &App) {
        let ys = [150i16, 218, 286];
        let voice_label = match app.voice {
            Voice::Idle => "VOICE INPUT",
            Voice::Starting => "CONNECTING",
            Voice::Listening => "STOP",
            Voice::Recognizing => "TRANSCRIBING",
        };
        let labels = ["KEYBOARD", voice_label, "CHAT HISTORY"];
        for i in 0..3 {
            let colour = if i == 1 && app.voice == Voice::Listening {
                RED
            } else {
                KEY
            };
            pill(api, 88, ys[i], 290, 54, colour);
            let label = labels[i];
            api.text(
                233 - label.chars().count() as i16 * 8,
                ys[i] + 19,
                label,
                WHITE,
            );
        }
    }

    fn draw_transcript(api: &Api, app: &mut App, top: i16, bottom: i16) {
        if app.transcript.len == 0 {
            api.text(137, 178, "NO MESSAGES", MUTED);
            return;
        }
        const COLS: usize = 18;
        const ROW_HEIGHT: i16 = 24;

        let mut total = 0i16;
        for_message(app.transcript.as_str(), |speaker, body| {
            let body = body.trim_matches('\n');
            if body.is_empty() {
                return;
            }
            let body_lines = count_lines(body, COLS) as i16;
            total += if speaker == Speaker::System {
                body_lines + 1
            } else {
                body_lines + 2
            };
        });
        let total = total.max(1);
        let visible = ((bottom - top) / ROW_HEIGHT).max(1);
        let max_scroll = (total - visible).max(0);
        if app.scroll == i16::MAX {
            app.scroll = max_scroll;
        }
        app.scroll = app.scroll.clamp(0, max_scroll);
        let mut logical = 0i16;
        for_message(app.transcript.as_str(), |speaker, body| {
            let body = body.trim_matches('\n');
            if body.is_empty() {
                return;
            }
            let body_lines = count_lines(body, COLS) as i16;
            if speaker == Speaker::System {
                let mut line_index = 0i16;
                for_line(body, COLS, |line| {
                    let row = logical + line_index;
                    if row >= app.scroll && row < app.scroll + visible {
                        let y = top + (row - app.scroll) * ROW_HEIGHT;
                        let chars = line.chars().count() as i16;
                        api.text(233 - chars * 8, y + 4, line, MUTED);
                    }
                    line_index += 1;
                });
                logical += body_lines + 1;
                return;
            }

            let label_row = logical;
            if label_row >= app.scroll && label_row < app.scroll + visible {
                let y = top + (label_row - app.scroll) * ROW_HEIGHT;
                if speaker == Speaker::User {
                    api.text(354, y + 4, "YOU", CYAN);
                } else {
                    api.text(64, y + 4, "DEEPSEEK", MUTED);
                }
            }

            let max_chars = max_line_chars(body, COLS) as i16;
            let width = (max_chars * 16 + 24).clamp(96, 320) as u16;
            let (x, colour) = if speaker == Speaker::User {
                (402 - width as i16, USER_BUBBLE)
            } else {
                (64, AI_BUBBLE)
            };
            let first_body_row = logical + 1;
            let last_body_row = first_body_row + body_lines;
            let first_visible = first_body_row.max(app.scroll);
            let last_visible = last_body_row.min(app.scroll + visible);
            if first_visible < last_visible {
                let y = top + (first_visible - app.scroll) * ROW_HEIGHT;
                let height = ((last_visible - first_visible) * ROW_HEIGHT) as u16;
                soft_rect(api, x, y, width, height, colour);
            }

            let mut line_index = 0i16;
            for_line(body, COLS, |line| {
                let row = first_body_row + line_index;
                if row >= app.scroll && row < app.scroll + visible {
                    let y = top + (row - app.scroll) * ROW_HEIGHT;
                    api.text(x + 12, y + 4, line, WHITE);
                }
                line_index += 1;
            });
            logical += body_lines + 2;
        });
        if max_scroll > 0 {
            let track = (bottom - top) as i32;
            let thumb = ((visible as i32 * track) / total as i32).max(18) as u16;
            let pos =
                ((app.scroll as i32 * (track - thumb as i32)) / max_scroll.max(1) as i32) as i16;
            api.rect(392, top + pos, 4, thumb, MUTED);
        }
    }

    fn max_line_chars(s: &str, cols: usize) -> usize {
        let mut max = 0usize;
        for_line(s, cols, |line| max = max.max(line.chars().count()));
        max
    }

    fn for_message(mut s: &str, mut f: impl FnMut(Speaker, &str)) {
        let mut speaker = Speaker::System;
        while !s.is_empty() {
            let user = s.find("\nYOU:\n");
            let assistant = s.find("\nAI:\n");
            let next = match (user, assistant) {
                (Some(a), Some(b)) if a <= b => Some((a, Speaker::User, "\nYOU:\n".len())),
                (Some(_), Some(b)) => Some((b, Speaker::Assistant, "\nAI:\n".len())),
                (Some(a), None) => Some((a, Speaker::User, "\nYOU:\n".len())),
                (None, Some(b)) => Some((b, Speaker::Assistant, "\nAI:\n".len())),
                (None, None) => None,
            };
            if let Some((at, next_speaker, marker_len)) = next {
                f(speaker, &s[..at]);
                s = &s[at + marker_len..];
                speaker = next_speaker;
            } else {
                f(speaker, s);
                break;
            }
        }
    }

    fn count_lines(s: &str, cols: usize) -> usize {
        let mut n = 0;
        for_line(s, cols, |_| n += 1);
        n.max(1)
    }

    fn for_line(s: &str, cols: usize, mut f: impl FnMut(&str)) {
        'lines: for mut line in s.split_terminator('\n') {
            while let Some((limit, next)) = line.char_indices().nth(cols) {
                let end = if next == ' ' {
                    limit
                } else {
                    line[..limit].rfind(' ').filter(|&i| i > 0).unwrap_or(limit)
                };
                f(&line[..end]);
                line = line[end..].trim_start_matches(' ');
                if line.is_empty() {
                    continue 'lines;
                }
            }
            f(line);
        }
    }

    fn draw_keyboard(api: &Api, app: &App) {
        pill(api, 66, DRAFT_Y, 334, 56, PANEL);
        soft_rect(api, 70, DRAFT_Y + 4, 46, 48, KEY);
        api.text(85, DRAFT_Y + 20, "X", WHITE);
        pill(api, 342, DRAFT_Y + 4, 54, 48, CYAN);
        api.text(361, DRAFT_Y + 20, ">", BLACK);
        let draft = tail_chars(app.draft.as_str(), 14);
        if draft.is_empty() {
            api.text(121, DRAFT_Y + 20, "TYPE A PROMPT", MUTED);
        } else {
            api.text(
                229 - draft.chars().count() as i16 * 8,
                DRAFT_Y + 20,
                draft,
                WHITE,
            );
        }
        let rows = if app.page == Page::Letters {
            &QWERTY_ROWS
        } else {
            &MATH_ROWS
        };
        for (r, row) in rows.iter().enumerate() {
            let count = row.chars().count() as i16;
            let (x0, pitch, key_width) = row_geometry(count);
            let y = LETTER_TOP + r as i16 * LETTER_STEP;
            for (i, ch) in row.chars().enumerate() {
                let x = x0 + i as i16 * pitch;
                soft_rect(api, x, y, key_width, LETTER_HEIGHT, KEY);
                let mut b = [0u8; 4];
                let label = if ch == SHIFT_KEY {
                    "^"
                } else {
                    (if app.shift {
                        ch.to_ascii_uppercase()
                    } else {
                        ch
                    })
                    .encode_utf8(&mut b)
                };
                api.text(
                    x + (key_width as i16 - 16) / 2,
                    y + (LETTER_HEIGHT as i16 - 16) / 2,
                    label,
                    if ch == SHIFT_KEY && app.shift {
                        CYAN
                    } else {
                        WHITE
                    },
                );
            }
        }
        let labels = if app.page == Page::Letters {
            ["123", "SPACE", "<"]
        } else {
            ["ABC", "SPACE", "<"]
        };
        let xs = [72i16, 136, 338];
        let ws = [56u16, 194, 56];
        for i in 0..3 {
            if i == 1 {
                pill(api, xs[i], 354, ws[i], 52, PANEL);
            } else {
                soft_rect(api, xs[i], 350, ws[i], 48, PANEL);
            }
            let label = labels[i];
            api.text(
                xs[i] + ws[i] as i16 / 2 - label.chars().count() as i16 * 8,
                if i == 1 { 372 } else { 366 },
                label,
                WHITE,
            );
        }
    }

    fn row_geometry(count: i16) -> (i16, i16, u16) {
        let (pitch, key_width) = match count {
            10 => (42, 39),
            9 => (44, 41),
            _ => (50, 47),
        };
        let span = (count - 1) * pitch + key_width as i16;
        (233 - span / 2, pitch, key_width)
    }

    fn tail_chars(s: &str, max: usize) -> &str {
        let count = s.chars().count();
        if count <= max {
            return s;
        }
        let skip = count - max;
        let byte = s.char_indices().nth(skip).map(|x| x.0).unwrap_or(0);
        &s[byte..]
    }

    fn tap(app: &mut App, x: i16, y: i16) {
        if app.view == View::Menu {
            if (88..378).contains(&x) && (150..204).contains(&y) {
                app.view = View::Keyboard;
                app.dirty = true;
            } else if (88..378).contains(&x) && (218..272).contains(&y) {
                if app.voice == Voice::Listening {
                    app.voice = Voice::Recognizing;
                    app.dirty = true;
                } else if app.voice == Voice::Idle {
                    app.voice = Voice::Starting;
                    app.dirty = true;
                }
            } else if (88..378).contains(&x) && (286..340).contains(&y) {
                app.view = View::History;
                app.dirty = true;
            }
            return;
        }
        if app.view == View::History {
            if (62..154).contains(&x) && (76..120).contains(&y) {
                app.view = View::Menu;
                app.dirty = true;
            }
            return;
        }
        if (66..120).contains(&x) && (DRAFT_Y..DRAFT_Y + 56).contains(&y) {
            app.view = View::Menu;
            app.dirty = true;
            return;
        }
        if (338..402).contains(&x) && (DRAFT_Y..DRAFT_Y + 56).contains(&y) {
            app.begin_send();
            app.dirty = true;
            return;
        }
        if (LETTER_TOP..LETTER_TOP + LETTER_STEP * 4).contains(&y) {
            let r = ((y - LETTER_TOP) / LETTER_STEP) as usize;
            if r < 4 {
                let rows = if app.page == Page::Letters {
                    &QWERTY_ROWS
                } else {
                    &MATH_ROWS
                };
                let count = rows[r].chars().count() as i16;
                let (x0, pitch, _) = row_geometry(count);
                if x < x0 || x >= x0 + count * pitch {
                    return;
                }
                let i = (x - x0) / pitch;
                if i >= 0 && i < count {
                    if let Some(ch) = rows[r].chars().nth(i as usize) {
                        if ch == SHIFT_KEY {
                            app.shift = !app.shift;
                        } else if app.shift && ch.is_ascii_alphabetic() {
                            app.draft.push(ch.to_ascii_uppercase());
                            app.shift = false;
                        } else {
                            app.draft.push(ch);
                        }
                        app.dirty = true;
                    }
                }
            }
        } else if (68..132).contains(&x) && (346..404).contains(&y) {
            app.page = if app.page == Page::Letters {
                Page::Math
            } else {
                Page::Letters
            };
            app.shift = false;
            app.dirty = true;
        } else if (132..334).contains(&x) && (350..410).contains(&y) {
            app.draft.push(' ');
            app.dirty = true;
        } else if (334..398).contains(&x) && (346..404).contains(&y) {
            app.draft.pop();
            app.dirty = true;
        }
    }

    fn pause(api: &Api) -> bool {
        loop {
            match api.event(u32::MAX).map(|e| e.kind) {
                Some(RESUME) => return true,
                Some(BUTTON) => return false,
                _ => {}
            }
        }
    }

    fn main(api: &'static Api) -> i32 {
        let app = unsafe { &mut *&raw mut APP };
        app.transcript.append("Ask a question.\n");
        api.keep_screen_on(true);
        let _ = api.send(&[0x01, 2]);
        loop {
            if app.dirty {
                draw(api, app);
            }
            app.pump_tx(api);
            let mut msg = [0u8; MSG_MAX];
            while let Some(m) = api.recv(&mut msg) {
                app.receive(m);
            }
            match api.event(80) {
                Some(e) if e.kind == BUTTON => {
                    if app.voice != Voice::Idle {
                        let _ = api.send(&[0x41]);
                    }
                    break;
                }
                Some(e) if e.kind == PAUSE => {
                    if app.voice != Voice::Idle {
                        let _ = api.send(&[0x41]);
                        app.voice = Voice::Idle;
                    }
                    if !pause(api) {
                        break;
                    }
                    app.dirty = true;
                }
                Some(e) if e.kind == CROWN => {
                    if app.view == View::History {
                        if e.delta > 0 {
                            app.scroll = app.scroll.saturating_add(1);
                        } else {
                            app.scroll = app.scroll.saturating_sub(1);
                        }
                        app.dirty = true;
                    }
                }
                Some(e) if e.kind == TOUCH_DOWN => {
                    app.touch_y = e.y;
                    let voice_before = app.voice;
                    tap(app, e.x, e.y);
                    if voice_before == Voice::Idle && app.voice == Voice::Starting {
                        if api.send(&[0x40]) != 0 {
                            app.voice = Voice::Idle;
                            app.link = Link::Error;
                            app.transcript
                                .append("\n[Voice: Phone did not accept the command]\n");
                            app.dirty = true;
                        }
                    } else if voice_before == Voice::Listening && app.voice == Voice::Recognizing {
                        if api.send(&[0x41]) != 0 {
                            app.voice = Voice::Idle;
                            app.link = Link::Error;
                            app.transcript
                                .append("\n[Voice: Could not stop recording]\n");
                            app.dirty = true;
                        }
                    }
                }
                Some(e) if e.kind == TOUCH_UP => {
                    let dy = e.y - app.touch_y;
                    if app.view == View::History && dy.abs() > 24 {
                        if dy < 0 {
                            app.scroll = app.scroll.saturating_add(3);
                        } else {
                            app.scroll = app.scroll.saturating_sub(3);
                        }
                        app.dirty = true;
                    }
                }
                Some(e) if e.kind == MESSAGE => {}
                _ => {}
            }
        }
        api.keep_screen_on(false);
        0
    }
}
