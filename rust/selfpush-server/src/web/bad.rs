//! Go's sentinel errors, as one enum the handlers match on.

use std::fmt;

#[derive(Debug)]
pub enum Bad {
    NotFound,
    InvalidRecipient,
    IdempotencyReuse,
    CursorExpired,
    UploadNotReady,
    Storage(String),
    Db(rusqlite::Error),
    Other(String),
}

impl From<rusqlite::Error> for Bad {
    fn from(e: rusqlite::Error) -> Self {
        Bad::Db(e)
    }
}

impl fmt::Display for Bad {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Bad::NotFound => f.write_str("not found"),
            Bad::InvalidRecipient => {
                f.write_str("recipient is not an active device of this account")
            }
            Bad::IdempotencyReuse => {
                f.write_str("idempotency key was used for a different request")
            }
            Bad::CursorExpired => f.write_str("event cursor expired"),
            Bad::UploadNotReady => f.write_str("upload is not complete or no longer available"),
            Bad::Storage(e) => write!(f, "upload could not be stored\n{e}"),
            Bad::Db(e) => f.write_str(&super::store::go_sqlite_error(e)),
            Bad::Other(e) => f.write_str(e),
        }
    }
}
