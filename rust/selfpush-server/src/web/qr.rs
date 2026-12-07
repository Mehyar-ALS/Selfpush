//! rsc.io/qr v0.2.0, the encoder Go's enrollment page uses: one data mode for
//! the whole text (numeric, alphanumeric or bytes), the smallest version that
//! fits, and always mask 0, so the same text gives the same modules.

const ALPHABET: &str = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ $%*+-./:";

/// QR error correction levels; the enrollment page uses M.
#[derive(Clone, Copy)]
#[allow(dead_code)]
pub enum Level {
    L = 0,
    M = 1,
    Q = 2,
    H = 3,
}

struct Field {
    log: [u8; 256],
    exp: [u8; 510],
}

fn field() -> Field {
    let mut f = Field {
        log: [0; 256],
        exp: [0; 510],
    };
    let mut x: u32 = 1;
    for i in 0..255 {
        f.exp[i] = x as u8;
        f.exp[i + 255] = x as u8;
        f.log[x as usize] = i as u8;
        // x *= 2 in GF(256) with polynomial 0x11d.
        x <<= 1;
        if x & 0x100 != 0 {
            x ^= 0x11d;
        }
    }
    f.log[0] = 255;
    f
}

impl Field {
    fn exp(&self, e: usize) -> u8 {
        self.exp[e % 255]
    }

    fn mul(&self, x: u8, y: u8) -> u8 {
        if x == 0 || y == 0 {
            return 0;
        }
        self.exp[self.log[x as usize] as usize + self.log[y as usize] as usize]
    }

    /// The log of the generator polynomial for `e` check bytes, 255 for zero.
    fn lgen(&self, e: usize) -> Vec<u8> {
        let mut p = vec![0u8; e + 1];
        p[e] = 1;
        for i in 0..e {
            let c = self.exp(i);
            for j in 0..e {
                p[j] = self.mul(p[j], c) ^ p[j + 1];
            }
            p[e] = self.mul(p[e], c);
        }
        p.iter()
            .map(|&c| if c == 0 { 255 } else { self.log[c as usize] })
            .collect()
    }

    fn ecc(&self, lgen: &[u8], data: &[u8], check: &mut [u8]) {
        let c = lgen.len() - 1;
        let mut p = data.to_vec();
        p.resize(data.len() + c, 0);
        for i in 0..data.len() {
            let v = p[i];
            if v == 0 {
                continue;
            }
            let base = self.log[v as usize] as usize;
            for (j, &lg) in lgen[1..].iter().enumerate() {
                if lg != 255 {
                    p[i + 1 + j] ^= self.exp[base + lg as usize];
                }
            }
        }
        check.copy_from_slice(&p[data.len()..]);
    }
}

#[derive(Default)]
struct Bits {
    b: Vec<u8>,
    nbit: usize,
}

impl Bits {
    fn write(&mut self, mut v: u32, mut nbit: usize) {
        while nbit > 0 {
            let mut n = nbit.min(8);
            if self.nbit.is_multiple_of(8) {
                self.b.push(0);
            } else {
                let m = (8 - self.nbit % 8) % 8;
                n = n.min(m);
            }
            self.nbit += n;
            let sh = nbit - n;
            let last = self.b.len() - 1;
            self.b[last] |= ((v >> sh) << ((8 - self.nbit % 8) % 8)) as u8;
            v -= (v >> sh) << sh;
            nbit -= n;
        }
    }

    fn pad(&mut self, mut n: usize) {
        if n <= 4 {
            self.write(0, n);
            return;
        }
        self.write(0, 4);
        n -= 4;
        let frac = (8 - self.nbit % 8) % 8;
        n -= frac;
        self.write(0, frac);
        let pad = n / 8;
        let mut i = 0;
        while i < pad {
            self.write(0xec, 8);
            if i + 1 >= pad {
                break;
            }
            self.write(0x11, 8);
            i += 2;
        }
    }
}

struct Lev {
    nblock: usize,
    check: usize,
}

struct Ver {
    apos: usize,
    astride: usize,
    bytes: usize,
    pattern: u32,
    level: [Lev; 4],
}

macro_rules! v {
    ($apos:expr, $astride:expr, $bytes:expr, $pattern:expr, $($n:expr, $c:expr),*) => {
        Ver { apos: $apos, astride: $astride, bytes: $bytes, pattern: $pattern,
              level: [$(Lev { nblock: $n, check: $c }),*] }
    };
}

const VTAB: [Ver; 41] = [
    v!(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0),
    v!(100, 100, 26, 0x0, 1, 7, 1, 10, 1, 13, 1, 17),
    v!(16, 100, 44, 0x0, 1, 10, 1, 16, 1, 22, 1, 28),
    v!(20, 100, 70, 0x0, 1, 15, 1, 26, 2, 18, 2, 22),
    v!(24, 100, 100, 0x0, 1, 20, 2, 18, 2, 26, 4, 16),
    v!(28, 100, 134, 0x0, 1, 26, 2, 24, 4, 18, 4, 22),
    v!(32, 100, 172, 0x0, 2, 18, 4, 16, 4, 24, 4, 28),
    v!(20, 16, 196, 0x7c94, 2, 20, 4, 18, 6, 18, 5, 26),
    v!(22, 18, 242, 0x85bc, 2, 24, 4, 22, 6, 22, 6, 26),
    v!(24, 20, 292, 0x9a99, 2, 30, 5, 22, 8, 20, 8, 24),
    v!(26, 22, 346, 0xa4d3, 4, 18, 5, 26, 8, 24, 8, 28),
    v!(28, 24, 404, 0xbbf6, 4, 20, 5, 30, 8, 28, 11, 24),
    v!(30, 26, 466, 0xc762, 4, 24, 8, 22, 10, 26, 11, 28),
    v!(32, 28, 532, 0xd847, 4, 26, 9, 22, 12, 24, 16, 22),
    v!(24, 20, 581, 0xe60d, 4, 30, 9, 24, 16, 20, 16, 24),
    v!(24, 22, 655, 0xf928, 6, 22, 10, 24, 12, 30, 18, 24),
    v!(24, 24, 733, 0x10b78, 6, 24, 10, 28, 17, 24, 16, 30),
    v!(28, 24, 815, 0x1145d, 6, 28, 11, 28, 16, 28, 19, 28),
    v!(28, 26, 901, 0x12a17, 6, 30, 13, 26, 18, 28, 21, 28),
    v!(28, 28, 991, 0x13532, 7, 28, 14, 26, 21, 26, 25, 26),
    v!(32, 28, 1085, 0x149a6, 8, 28, 16, 26, 20, 30, 25, 28),
    v!(26, 22, 1156, 0x15683, 8, 28, 17, 26, 23, 28, 25, 30),
    v!(24, 24, 1258, 0x168c9, 9, 28, 17, 28, 23, 30, 34, 24),
    v!(28, 24, 1364, 0x177ec, 9, 30, 18, 28, 25, 30, 30, 30),
    v!(26, 26, 1474, 0x18ec4, 10, 30, 20, 28, 27, 30, 32, 30),
    v!(30, 26, 1588, 0x191e1, 12, 26, 21, 28, 29, 30, 35, 30),
    v!(28, 28, 1706, 0x1afab, 12, 28, 23, 28, 34, 28, 37, 30),
    v!(32, 28, 1828, 0x1b08e, 12, 30, 25, 28, 34, 30, 40, 30),
    v!(24, 24, 1921, 0x1cc1a, 13, 30, 26, 28, 35, 30, 42, 30),
    v!(28, 24, 2051, 0x1d33f, 14, 30, 28, 28, 38, 30, 45, 30),
    v!(24, 26, 2185, 0x1ed75, 15, 30, 29, 28, 40, 30, 48, 30),
    v!(28, 26, 2323, 0x1f250, 16, 30, 31, 28, 43, 30, 51, 30),
    v!(32, 26, 2465, 0x209d5, 17, 30, 33, 28, 45, 30, 54, 30),
    v!(28, 28, 2611, 0x216f0, 18, 30, 35, 28, 48, 30, 57, 30),
    v!(32, 28, 2761, 0x228ba, 19, 30, 37, 28, 51, 30, 60, 30),
    v!(28, 24, 2876, 0x2379f, 19, 30, 38, 28, 53, 30, 63, 30),
    v!(22, 26, 3034, 0x24b0b, 20, 30, 40, 28, 56, 30, 66, 30),
    v!(26, 26, 3196, 0x2542e, 21, 30, 43, 28, 59, 30, 70, 30),
    v!(30, 26, 3362, 0x26a64, 22, 30, 45, 28, 62, 30, 74, 30),
    v!(24, 28, 3532, 0x27541, 24, 30, 47, 28, 65, 30, 77, 30),
    v!(28, 28, 3706, 0x28c69, 25, 30, 49, 28, 68, 30, 81, 30),
];

fn size_class(v: usize) -> usize {
    if v <= 9 {
        0
    } else if v <= 26 {
        1
    } else {
        2
    }
}

fn data_bytes(v: usize, l: Level) -> usize {
    let lev = &VTAB[v].level[l as usize];
    VTAB[v].bytes - lev.nblock * lev.check
}

#[derive(Clone, Copy)]
enum Mode {
    Num,
    Alpha,
    Bytes,
}

fn bits_for(mode: Mode, s: &str, v: usize) -> usize {
    let c = size_class(v);
    match mode {
        Mode::Num => 4 + [10, 12, 14][c] + (10 * s.len()).div_ceil(3),
        Mode::Alpha => 4 + [9, 11, 13][c] + (11 * s.len()).div_ceil(2),
        Mode::Bytes => 4 + [8, 16, 16][c] + 8 * s.len(),
    }
}

fn encode_text(mode: Mode, s: &str, v: usize, b: &mut Bits) {
    let c = size_class(v);
    let d = s.as_bytes();
    let alpha = |ch: u8| ALPHABET.bytes().position(|a| a == ch).unwrap_or(0) as u32;
    match mode {
        Mode::Num => {
            b.write(1, 4);
            b.write(d.len() as u32, [10, 12, 14][c]);
            let mut i = 0;
            while i + 3 <= d.len() {
                let w = (d[i] - b'0') as u32 * 100
                    + (d[i + 1] - b'0') as u32 * 10
                    + (d[i + 2] - b'0') as u32;
                b.write(w, 10);
                i += 3;
            }
            match d.len() - i {
                1 => b.write((d[i] - b'0') as u32, 4),
                2 => b.write((d[i] - b'0') as u32 * 10 + (d[i + 1] - b'0') as u32, 7),
                _ => {}
            }
        }
        Mode::Alpha => {
            b.write(2, 4);
            b.write(d.len() as u32, [9, 11, 13][c]);
            let mut i = 0;
            while i + 2 <= d.len() {
                b.write(alpha(d[i]) * 45 + alpha(d[i + 1]), 11);
                i += 2;
            }
            if i < d.len() {
                b.write(alpha(d[i]), 6);
            }
        }
        Mode::Bytes => {
            b.write(4, 4);
            b.write(d.len() as u32, [8, 16, 16][c]);
            for &ch in d {
                b.write(ch as u32, 8);
            }
        }
    }
}

// Pixel roles, as in rsc.io/qr/coding.
const BLACK: u32 = 1;
const INVERT: u32 = 2;
const POSITION: u32 = 1;
const ALIGNMENT: u32 = 2;
const TIMING: u32 = 3;
const FORMAT: u32 = 4;
const PVERSION: u32 = 5;
const UNUSED: u32 = 6;
const DATA: u32 = 7;
const CHECK: u32 = 8;
const EXTRA: u32 = 9;

fn px(role: u32) -> u32 {
    role << 2
}

fn role(p: u32) -> u32 {
    (p >> 2) & 15
}

fn off(o: usize) -> u32 {
    (o as u32) << 6
}

fn pos_box(m: &mut [Vec<u32>], x: usize, y: usize) {
    let pos = px(POSITION);
    for dy in 0..7 {
        for dx in 0..7 {
            let mut p = pos;
            if dx == 0
                || dx == 6
                || dy == 0
                || dy == 6
                || ((2..=4).contains(&dx) && (2..=4).contains(&dy))
            {
                p |= BLACK;
            }
            m[y + dy][x + dx] = p;
        }
    }
    let n = m.len() as isize;
    let (xi, yi) = (x as isize, y as isize);
    for dy in -1..8isize {
        if 0 <= yi + dy && yi + dy < n {
            let r = (yi + dy) as usize;
            if x > 0 {
                m[r][x - 1] = pos;
            }
            if xi + 7 < n {
                m[r][x + 7] = pos;
            }
        }
    }
    for dx in -1..8isize {
        if 0 <= xi + dx && xi + dx < n {
            let c = (xi + dx) as usize;
            if y > 0 {
                m[y - 1][c] = pos;
            }
            if yi + 7 < n {
                m[y + 7][c] = pos;
            }
        }
    }
}

fn align_box(m: &mut [Vec<u32>], x: usize, y: usize) {
    for dy in 0..5 {
        for dx in 0..5 {
            let mut p = px(ALIGNMENT);
            if dx == 0 || dx == 4 || dy == 0 || dy == 4 || (dx == 2 && dy == 2) {
                p |= BLACK;
            }
            m[y + dy][x + dx] = p;
        }
    }
}

fn plan(v: usize, l: Level) -> Vec<Vec<u32>> {
    let siz = 17 + v * 4;
    let mut m = vec![vec![0u32; siz]; siz];
    // vplan
    for i in 0..siz {
        let mut p = px(TIMING);
        if i & 1 == 0 {
            p |= BLACK;
        }
        m[i][6] = p;
        m[6][i] = p;
    }
    pos_box(&mut m, 0, 0);
    pos_box(&mut m, siz - 7, 0);
    pos_box(&mut m, 0, siz - 7);
    let info = &VTAB[v];
    let mut x = 4;
    while x + 5 < siz {
        let mut y = 4;
        while y + 5 < siz {
            if !((x < 7 && y < 7) || (x < 7 && y + 5 >= siz - 7) || (x + 5 >= siz - 7 && y < 7)) {
                align_box(&mut m, x, y);
            }
            y = if y == 4 { info.apos } else { y + info.astride };
        }
        x = if x == 4 { info.apos } else { x + info.astride };
    }
    if info.pattern != 0 {
        let mut pv = info.pattern;
        for x in 0..6 {
            for y in 0..3 {
                let mut p = px(PVERSION);
                if pv & 1 != 0 {
                    p |= BLACK;
                }
                m[siz - 11 + y][x] = p;
                m[x][siz - 11 + y] = p;
                pv >>= 1;
            }
        }
    }
    m[siz - 8][8] = px(UNUSED) | BLACK;

    // fplan, mask 0
    let mut fb: u32 = ((l as u32) ^ 1) << 13;
    let mut rem = fb;
    for i in (10..=14).rev() {
        if rem & (1 << i) != 0 {
            rem ^= 0x537 << (i - 10);
        }
    }
    fb |= rem;
    let invert: u32 = 0x5412;
    for i in 0..15usize {
        let mut p = px(FORMAT) + off(i);
        if (fb >> i) & 1 == 1 {
            p |= BLACK;
        }
        if (invert >> i) & 1 == 1 {
            p ^= INVERT | BLACK;
        }
        match i {
            0..6 => m[i][8] = p,
            6..8 => m[i + 1][8] = p,
            8 => m[8][7] = p,
            _ => m[8][14 - i] = p,
        }
        if i < 8 {
            m[8][siz - 1 - i] = p;
        } else {
            m[siz - 1 - (14 - i)][8] = p;
        }
    }

    // lplan
    let lev = &info.level[l as usize];
    let (nblock, ne) = (lev.nblock, lev.check);
    let nde = (info.bytes - ne * nblock) / nblock;
    let extra = (info.bytes - ne * nblock) % nblock;
    let data_bits = (nde * nblock + extra) * 8;
    let check_bits = ne * nblock * 8;
    let data: Vec<u32> = (0..data_bits).map(|i| px(DATA) | off(i)).collect();
    let check: Vec<u32> = (0..check_bits)
        .map(|i| px(CHECK) | off(i + data_bits))
        .collect();
    let mut data_list = Vec::new();
    let mut check_list = Vec::new();
    let (mut d, mut c) = (&data[..], &check[..]);
    for i in 0..nblock {
        let nd = if i >= nblock - extra { nde + 1 } else { nde };
        data_list.push(&d[..nd * 8]);
        d = &d[nd * 8..];
        check_list.push(&c[..ne * 8]);
        c = &c[ne * 8..];
    }
    let mut bits = Vec::with_capacity(data_bits + check_bits + 7);
    for i in 0..nde + 1 {
        for b in &data_list {
            if i * 8 < b.len() {
                bits.extend_from_slice(&b[i * 8..(i + 1) * 8]);
            }
        }
    }
    for i in 0..ne {
        for b in &check_list {
            if i * 8 < b.len() {
                bits.extend_from_slice(&b[i * 8..(i + 1) * 8]);
            }
        }
    }
    bits.extend(std::iter::repeat_n(px(EXTRA), 7));
    let mut src = bits.into_iter();
    let mut x = siz;
    while x > 0 {
        for y in (0..siz).rev() {
            for dx in [1, 2] {
                if role(m[y][x - dx]) == 0 {
                    m[y][x - dx] = src.next().unwrap_or(0);
                }
            }
        }
        x -= 2;
        if x == 7 {
            x -= 1;
        }
        for row in m.iter_mut() {
            for dx in [1, 2] {
                if role(row[x - dx]) == 0 {
                    row[x - dx] = src.next().unwrap_or(0);
                }
            }
        }
        x -= 2;
    }

    // mplan, mask 0
    for (y, row) in m.iter_mut().enumerate() {
        for (x, p) in row.iter_mut().enumerate() {
            let r = role(*p);
            if (r == DATA || r == CHECK || r == EXTRA) && (y + x) % 2 == 0 {
                *p ^= BLACK | INVERT;
            }
        }
    }
    m
}

/// A square of modules, `true` for black.
pub struct Code {
    pub size: usize,
    modules: Vec<bool>,
}

impl Code {
    pub fn black(&self, x: usize, y: usize) -> bool {
        x < self.size && y < self.size && self.modules[y * self.size + x]
    }
}

/// `qr.Encode(text, level)`.
pub fn encode(text: &str, l: Level) -> Option<Code> {
    let mode = if text.bytes().all(|c| c.is_ascii_digit()) {
        Mode::Num
    } else if text.chars().all(|c| ALPHABET.contains(c)) {
        Mode::Alpha
    } else {
        Mode::Bytes
    };
    let v = (1..=40).find(|&v| bits_for(mode, text, v) <= data_bytes(v, l) * 8)?;
    let mut b = Bits::default();
    encode_text(mode, text, v, &mut b);
    let nd = data_bytes(v, l);
    if b.nbit < nd * 8 {
        let n = nd * 8 - b.nbit;
        b.pad(n);
    }
    let lev = &VTAB[v].level[l as usize];
    let f = field();
    let lgen = f.lgen(lev.check);
    let mut db = nd / lev.nblock;
    let extra = nd % lev.nblock;
    let data = b.b.clone();
    let mut rest = &data[..];
    let mut chk = vec![0u8; lev.check];
    for i in 0..lev.nblock {
        if i == lev.nblock - extra {
            db += 1;
        }
        f.ecc(&lgen, &rest[..db], &mut chk);
        b.b.extend_from_slice(&chk);
        rest = &rest[db..];
    }
    let bytes = b.b;
    let m = plan(v, l);
    let size = m.len();
    let mut modules = Vec::with_capacity(size * size);
    for row in &m {
        for &p in row {
            let mut p = p;
            let r = role(p);
            if r == DATA || r == CHECK {
                let o = (p >> 6) as usize;
                if bytes[o / 8] & (1 << (7 - (o & 7))) != 0 {
                    p ^= BLACK;
                }
            }
            modules.push(p & BLACK != 0);
        }
    }
    Some(Code { size, modules })
}

/// Go's `qrSVG`: dark modules on a light background, one path of runs.
pub fn svg(text: &str) -> Option<String> {
    use std::fmt::Write;
    let code = encode(text, Level::M)?;
    const QUIET: usize = 4;
    let side = code.size + 2 * QUIET;
    let mut b = format!(
        "<svg xmlns=\"http://www.w3.org/2000/svg\" class=\"qr\" viewBox=\"0 0 {side} {side}\" role=\"img\" aria-label=\"QR code containing the server address and enrollment key\" shape-rendering=\"crispEdges\"><rect width=\"{side}\" height=\"{side}\" fill=\"#fff\"/><path fill=\"#000\" d=\""
    );
    for y in 0..code.size {
        let mut x = 0;
        while x < code.size {
            if !code.black(x, y) {
                x += 1;
                continue;
            }
            let mut run = 1;
            while x + run < code.size && code.black(x + run, y) {
                run += 1;
            }
            let _ = write!(b, "M{} {}h{run}v1h-{run}z", x + QUIET, y + QUIET);
            x += run;
        }
    }
    b.push_str("\"/></svg>");
    Some(b)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Compares with codes from rsc.io/qr: set QR_CASES to a file of lines
    /// `"text"<TAB>size<TAB>bits`, as Go's `%q` prints the text.
    #[test]
    fn matches_rsc_qr() {
        let Ok(path) = std::env::var("QR_CASES") else {
            return;
        };
        let cases = std::fs::read_to_string(path).unwrap();
        let mut n = 0;
        for line in cases.lines() {
            let mut parts = line.rsplitn(3, '\t');
            let (bits, size, quoted) = (
                parts.next().unwrap(),
                parts.next().unwrap(),
                parts.next().unwrap(),
            );
            let text = quoted[1..quoted.len() - 1]
                .replace("\\\"", "\"")
                .replace("\\\\", "\\");
            let code = encode(&text, Level::M).unwrap();
            assert_eq!(code.size.to_string(), size, "{text}");
            let got: String = (0..code.size)
                .flat_map(|y| (0..code.size).map(move |x| (x, y)))
                .map(|(x, y)| if code.black(x, y) { '1' } else { '0' })
                .collect();
            assert_eq!(got, bits, "{text}");
            n += 1;
        }
        assert!(n > 300);
    }
}
