//! Go's `json.NewDecoder(r).Decode(&v)` into a struct: the first JSON value of
//! the body (anything after it is never read), keys matched to fields without
//! regard to case with the last one winning, `null` leaving a field as it was,
//! and any value of the wrong type failing the whole decode.

use super::goenc::equal_fold;

#[derive(Debug, Clone, PartialEq)]
pub enum J {
    Null,
    Bool(bool),
    /// The number's literal text.
    Num(String),
    Str(String),
    Arr(Vec<J>),
    Obj(Vec<(String, J)>),
}

struct P<'a> {
    b: &'a [u8],
    i: usize,
}

impl P<'_> {
    fn ws(&mut self) {
        while self.i < self.b.len() && matches!(self.b[self.i], b' ' | b'\t' | b'\n' | b'\r') {
            self.i += 1;
        }
    }

    fn lit(&mut self, word: &[u8], v: J) -> Option<J> {
        if self.b[self.i..].starts_with(word) {
            self.i += word.len();
            Some(v)
        } else {
            None
        }
    }

    fn value(&mut self, depth: usize) -> Option<J> {
        if depth > 10000 {
            return None;
        }
        self.ws();
        match *self.b.get(self.i)? {
            b'n' => self.lit(b"null", J::Null),
            b't' => self.lit(b"true", J::Bool(true)),
            b'f' => self.lit(b"false", J::Bool(false)),
            b'"' => self.string().map(J::Str),
            b'[' => {
                self.i += 1;
                let mut items = Vec::new();
                self.ws();
                if self.b.get(self.i) == Some(&b']') {
                    self.i += 1;
                    return Some(J::Arr(items));
                }
                loop {
                    items.push(self.value(depth + 1)?);
                    self.ws();
                    match *self.b.get(self.i)? {
                        b',' => self.i += 1,
                        b']' => {
                            self.i += 1;
                            return Some(J::Arr(items));
                        }
                        _ => return None,
                    }
                }
            }
            b'{' => {
                self.i += 1;
                let mut items = Vec::new();
                self.ws();
                if self.b.get(self.i) == Some(&b'}') {
                    self.i += 1;
                    return Some(J::Obj(items));
                }
                loop {
                    self.ws();
                    if self.b.get(self.i) != Some(&b'"') {
                        return None;
                    }
                    let k = self.string()?;
                    self.ws();
                    if self.b.get(self.i) != Some(&b':') {
                        return None;
                    }
                    self.i += 1;
                    let v = self.value(depth + 1)?;
                    items.push((k, v));
                    self.ws();
                    match *self.b.get(self.i)? {
                        b',' => self.i += 1,
                        b'}' => {
                            self.i += 1;
                            return Some(J::Obj(items));
                        }
                        _ => return None,
                    }
                }
            }
            b'-' | b'0'..=b'9' => self.number(),
            _ => None,
        }
    }

    fn number(&mut self) -> Option<J> {
        let start = self.i;
        let b = self.b;
        if b.get(self.i) == Some(&b'-') {
            self.i += 1;
        }
        match *b.get(self.i)? {
            b'0' => self.i += 1,
            b'1'..=b'9' => {
                while b.get(self.i).is_some_and(u8::is_ascii_digit) {
                    self.i += 1;
                }
            }
            _ => return None,
        }
        if b.get(self.i) == Some(&b'.') {
            self.i += 1;
            if !b.get(self.i).is_some_and(u8::is_ascii_digit) {
                return None;
            }
            while b.get(self.i).is_some_and(u8::is_ascii_digit) {
                self.i += 1;
            }
        }
        if matches!(b.get(self.i), Some(b'e' | b'E')) {
            self.i += 1;
            if matches!(b.get(self.i), Some(b'+' | b'-')) {
                self.i += 1;
            }
            if !b.get(self.i).is_some_and(u8::is_ascii_digit) {
                return None;
            }
            while b.get(self.i).is_some_and(u8::is_ascii_digit) {
                self.i += 1;
            }
        }
        Some(J::Num(
            String::from_utf8_lossy(&b[start..self.i]).into_owned(),
        ))
    }

    fn hex4(&mut self) -> Option<u32> {
        let s = std::str::from_utf8(self.b.get(self.i..self.i + 4)?).ok()?;
        let v = u32::from_str_radix(s, 16).ok()?;
        self.i += 4;
        Some(v)
    }

    fn string(&mut self) -> Option<String> {
        self.i += 1;
        let mut out: Vec<u8> = Vec::new();
        loop {
            let c = *self.b.get(self.i)?;
            match c {
                b'"' => {
                    self.i += 1;
                    // Invalid UTF-8 becomes U+FFFD, as Go's decoder does.
                    return Some(String::from_utf8_lossy(&out).into_owned());
                }
                b'\\' => {
                    self.i += 1;
                    let e = *self.b.get(self.i)?;
                    self.i += 1;
                    let ch = match e {
                        b'"' => '"',
                        b'\\' => '\\',
                        b'/' => '/',
                        b'b' => '\u{8}',
                        b'f' => '\u{c}',
                        b'n' => '\n',
                        b'r' => '\r',
                        b't' => '\t',
                        b'u' => {
                            let hi = self.hex4()?;
                            if (0xD800..0xDC00).contains(&hi) {
                                let save = self.i;
                                if self.b.get(self.i..self.i + 2) == Some(b"\\u") {
                                    self.i += 2;
                                    if let Some(lo) = self.hex4()
                                        && (0xDC00..0xE000).contains(&lo)
                                    {
                                        char::from_u32(
                                            0x10000 + ((hi - 0xD800) << 10) + (lo - 0xDC00),
                                        )
                                        .unwrap_or('\u{FFFD}')
                                    } else {
                                        self.i = save;
                                        '\u{FFFD}'
                                    }
                                } else {
                                    '\u{FFFD}'
                                }
                            } else {
                                char::from_u32(hi).unwrap_or('\u{FFFD}')
                            }
                        }
                        _ => return None,
                    };
                    let mut buf = [0u8; 4];
                    out.extend_from_slice(ch.encode_utf8(&mut buf).as_bytes());
                }
                c if c < 0x20 => return None,
                c => {
                    out.push(c);
                    self.i += 1;
                }
            }
        }
    }
}

/// The first JSON value of `body`, or None when it is not one (an empty
/// body, broken syntax, or a value cut short).
pub fn first_value(body: &[u8]) -> Option<J> {
    first_with_end(body).map(|(v, _)| v)
}

/// The first value and the offset just past it.
fn first_with_end(body: &[u8]) -> Option<(J, usize)> {
    let mut p = P { b: body, i: 0 };
    let v = p.value(0)?;
    Some((v, p.i))
}

/// Go's `decodeOneJSON`: one object (or `null`) and nothing but white space
/// after it.
pub fn decode_one(body: &[u8]) -> Result<Obj, TypeError> {
    let (v, end) = first_with_end(body).ok_or(TypeError)?;
    if !body[end..]
        .iter()
        .all(|b| matches!(b, b' ' | b'\t' | b'\n' | b'\r'))
    {
        return Err(TypeError);
    }
    match v {
        J::Obj(pairs) => Ok(Obj { pairs }),
        J::Null => Ok(Obj { pairs: Vec::new() }),
        _ => Err(TypeError),
    }
}

/// A body that is not JSON, or a value of the wrong type for its field.
#[derive(Debug)]
pub struct TypeError;

/// A decoded JSON object for a Go struct, or a type error.
pub struct Obj {
    pairs: Vec<(String, J)>,
}

/// `Decode(&struct)`: Ok(None) for a top-level `null`, which leaves every
/// field unset.
pub fn decode_object(body: &[u8]) -> Result<Obj, TypeError> {
    match first_value(body) {
        Some(J::Obj(pairs)) => Ok(Obj { pairs }),
        Some(J::Null) => Ok(Obj { pairs: Vec::new() }),
        _ => Err(TypeError),
    }
}

impl Obj {
    fn matches<'a>(&'a self, name: &'a str) -> impl Iterator<Item = &'a J> + 'a {
        self.pairs
            .iter()
            .filter(move |(k, _)| k == name || equal_fold(k, name))
            .map(|(_, v)| v)
    }

    /// A `string` field.
    pub fn str(&self, name: &str) -> Result<String, TypeError> {
        let mut out = String::new();
        for v in self.matches(name) {
            match v {
                J::Str(s) => out = s.clone(),
                J::Null => {}
                _ => return Err(TypeError),
            }
        }
        Ok(out)
    }

    /// A `bool` field.
    pub fn bool(&self, name: &str) -> Result<bool, TypeError> {
        let mut out = false;
        for v in self.matches(name) {
            match v {
                J::Bool(b) => out = *b,
                J::Null => {}
                _ => return Err(TypeError),
            }
        }
        Ok(out)
    }

    /// A `*bool` field: `null` sets it back to nil.
    pub fn opt_bool(&self, name: &str) -> Result<Option<bool>, TypeError> {
        let mut out = None;
        for v in self.matches(name) {
            match v {
                J::Bool(b) => out = Some(*b),
                J::Null => out = None,
                _ => return Err(TypeError),
            }
        }
        Ok(out)
    }

    /// An `int` (or `*int`) field: Some once set by a whole number in range.
    pub fn opt_int(&self, name: &str) -> Result<Option<i64>, TypeError> {
        let mut out = None;
        for v in self.matches(name) {
            match v {
                J::Num(n) => out = Some(n.parse::<i64>().map_err(|_| TypeError)?),
                J::Null => out = None,
                _ => return Err(TypeError),
            }
        }
        Ok(out)
    }

    /// An `int64` field.
    pub fn int(&self, name: &str) -> Result<i64, TypeError> {
        let mut out = 0;
        for v in self.matches(name) {
            match v {
                J::Num(n) => out = n.parse::<i64>().map_err(|_| TypeError)?,
                J::Null => {}
                _ => return Err(TypeError),
            }
        }
        Ok(out)
    }

    /// A `[]string` field.
    pub fn strings(&self, name: &str) -> Result<Vec<String>, TypeError> {
        let mut out = Vec::new();
        for v in self.matches(name) {
            match v {
                J::Arr(items) => {
                    out = items
                        .iter()
                        .map(|i| match i {
                            J::Str(s) => Ok(s.clone()),
                            J::Null => Ok(String::new()),
                            _ => Err(TypeError),
                        })
                        .collect::<Result<_, TypeError>>()?;
                }
                J::Null => out = Vec::new(),
                _ => return Err(TypeError),
            }
        }
        Ok(out)
    }

    /// A `[]struct` field: each element an object, or `null` for a zero one.
    pub fn objects(&self, name: &str) -> Result<Vec<Obj>, TypeError> {
        let mut out = Vec::new();
        for v in self.matches(name) {
            match v {
                J::Arr(items) => {
                    out = items
                        .iter()
                        .map(|i| match i {
                            J::Obj(pairs) => Ok(Obj {
                                pairs: pairs.clone(),
                            }),
                            J::Null => Ok(Obj { pairs: Vec::new() }),
                            _ => Err(TypeError),
                        })
                        .collect::<Result<_, TypeError>>()?;
                }
                J::Null => out = Vec::new(),
                _ => return Err(TypeError),
            }
        }
        Ok(out)
    }

    /// A raw field value, for nested structs.
    pub fn raw<'a>(&'a self, name: &'a str) -> Vec<&'a J> {
        self.matches(name).collect()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn decodes_like_go() {
        let o = decode_object(br#"{"type":"note","TYPE":null,"n":3} trailing"#).unwrap();
        assert_eq!(o.str("type").unwrap(), "note");
        assert_eq!(o.opt_int("n").unwrap(), Some(3));
        assert!(decode_object(b"").is_err());
        assert!(decode_object(b"[1]").is_err());
        assert!(
            decode_object(br#"{"a":1.5}"#)
                .unwrap()
                .opt_int("a")
                .is_err()
        );
        assert!(decode_object(b"null").is_ok());
    }
}
