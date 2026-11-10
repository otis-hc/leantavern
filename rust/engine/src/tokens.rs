//! Token counts estimated without a tokenizer's vocabulary. The text is cut where `o200k_base`'s
//! pre-tokenizer cuts it (words split at case changes, digits in threes, runs of punctuation, line
//! breaks), and each piece costs what pieces of its kind and length average in `o200k_base`.

use std::iter::Peekable;
use std::str::Chars;

/// Costs are in hundredths of a token.
const PIECE: usize = 100;
/// A Latin word's letters past [`SHORT_WORD`] cost extra: English ones less than others (the
/// vocabulary is mostly English), and past [`LONG_WORD`] all as much as others.
const SHORT_WORD: usize = 4;
const LONG_WORD: usize = 12;
const ENGLISH_LETTER: usize = 5;
const OTHER_LETTER: usize = 30;
/// Text whose Latin words carry accents this often (in percent) is taken as not English.
const ACCENTED: usize = 5;
/// A punctuation character joined to the front of a word.
const PREFIX: usize = 20;
const CONTRACTIONS: [&str; 7] = ["s", "t", "re", "ve", "m", "ll", "d"];

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Script {
    Latin,
    /// Other alphabets: Cyrillic, Greek, Arabic, Hebrew and the like.
    Alphabet,
    Han,
    Kana,
    Hangul,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Class {
    Letter(Script),
    Digit,
    Newline,
    Space,
    Punct,
}

fn class(c: char) -> Class {
    match c {
        '\n' | '\r' => Class::Newline,
        c if c.is_whitespace() => Class::Space,
        c if c.is_numeric() => Class::Digit,
        c if c.is_alphabetic() => Class::Letter(match u32::from(c) {
            0..=0x024F | 0x1E00..=0x1EFF => Script::Latin,
            0x3040..=0x30FF | 0x31F0..=0x31FF | 0xFF66..=0xFF9F => Script::Kana,
            0x1100..=0x11FF | 0x3130..=0x318F | 0xAC00..=0xD7AF => Script::Hangul,
            0x2E80..=0x2FFF | 0x3400..=0x4DBF | 0x4E00..=0x9FFF | 0xF900..=0xFAFF | 0x20000.. => {
                Script::Han
            }
            _ => Script::Alphabet,
        }),
        _ => Class::Punct,
    }
}

/// About as many tokens as `o200k_base` makes of `text`: within a few percent on prose and code.
/// Other models' tokenizers differ from it by more than that.
pub(crate) fn count(text: &str) -> usize {
    let mut tally = Tally::default();
    let mut chars = text.chars().peekable();
    while let Some(c) = chars.next() {
        let piece = match class(c) {
            Class::Newline => {
                skip(&mut chars, |c| c == Class::Newline);
                PIECE
            }
            Class::Space => {
                let run = 1_usize.saturating_add(skip(&mut chars, |c| c == Class::Space));
                match chars.peek().map(|&c| class(c)) {
                    Some(Class::Newline) => {
                        skip(&mut chars, |c| c == Class::Newline);
                        PIECE
                    }
                    // A single space joins the word or punctuation after it.
                    Some(Class::Letter(_) | Class::Punct) if run == 1 => 0,
                    _ => PIECE,
                }
            }
            Class::Digit => {
                // Up to three digits a piece.
                for _ in 0..2 {
                    if chars.next_if(|&c| class(c) == Class::Digit).is_none() {
                        break;
                    }
                }
                PIECE
            }
            Class::Letter(script) => tally.word(&mut chars, c, script),
            Class::Punct => punctuation(&mut chars, c, &mut tally),
        };
        tally.cost = tally.cost.saturating_add(piece);
    }
    tally.total()
}

#[derive(Default)]
struct Tally {
    cost: usize,
    latin_words: usize,
    accented_words: usize,
    /// Letters of Latin words past [`SHORT_WORD`], and of those, past [`LONG_WORD`].
    extra_letters: usize,
    long_letters: usize,
}

impl Tally {
    /// Takes one word starting with `first`, by `o200k_base`'s rule (capitals, then small letters,
    /// in one script), and returns what it costs; a Latin word's extra letters are costed in
    /// [`Self::total`].
    fn word(&mut self, chars: &mut Peekable<Chars<'_>>, first: char, script: Script) -> usize {
        let mut letters: usize = 1;
        let mut accented = !first.is_ascii();
        let mut lower = !first.is_uppercase();
        while let Some(&c) = chars.peek() {
            if class(c) != Class::Letter(script) || (lower && c.is_uppercase()) {
                break;
            }
            lower |= !c.is_uppercase();
            accented |= !c.is_ascii();
            letters = letters.saturating_add(1);
            chars.next();
        }
        match script {
            Script::Latin => {
                self.latin_words = self.latin_words.saturating_add(1);
                self.accented_words = self.accented_words.saturating_add(usize::from(accented));
                let extra = letters.saturating_sub(SHORT_WORD);
                self.extra_letters = self.extra_letters.saturating_add(extra);
                let long = letters.saturating_sub(LONG_WORD);
                self.long_letters = self.long_letters.saturating_add(long);
                PIECE
            }
            Script::Alphabet => letters.saturating_mul(35).max(PIECE),
            Script::Han => letters.saturating_mul(100),
            Script::Kana => letters.saturating_mul(80),
            Script::Hangul => letters.saturating_mul(95),
        }
    }

    /// The tokens, with the Latin words' extra letters costed between English and other languages
    /// by how often the words carry accents.
    fn total(&self) -> usize {
        let foreign = self
            .accented_words
            .saturating_mul(100 * (OTHER_LETTER - ENGLISH_LETTER))
            .checked_div(self.latin_words.saturating_mul(ACCENTED))
            .unwrap_or(0)
            .min(OTHER_LETTER - ENGLISH_LETTER);
        let short = self.extra_letters.saturating_sub(self.long_letters);
        self.cost
            .saturating_add(short.saturating_mul(ENGLISH_LETTER.saturating_add(foreign)))
            .saturating_add(self.long_letters.saturating_mul(OTHER_LETTER))
            .div_ceil(PIECE)
    }
}

/// Punctuation starting with `first`: a contraction (`'s`), a word it's joined to the front of,
/// or a run of it (taking the line breaks and slashes after).
fn punctuation(chars: &mut Peekable<Chars<'_>>, first: char, tally: &mut Tally) -> usize {
    if first == '\'' {
        for ending in CONTRACTIONS {
            let mut ahead = chars.clone();
            let matches = ending
                .chars()
                .all(|e| ahead.next().is_some_and(|c| c.eq_ignore_ascii_case(&e)));
            if matches
                && !ahead
                    .peek()
                    .is_some_and(|&c| matches!(class(c), Class::Letter(_)))
            {
                *chars = ahead;
                return PIECE;
            }
        }
    }
    if let Some(&next) = chars.peek()
        && let Class::Letter(script) = class(next)
    {
        chars.next();
        return tally.word(chars, next, script).saturating_add(PREFIX);
    }
    let (mut ascii, mut other) = (0_usize, 0_usize);
    let mut tally = |c: char| {
        if c.is_ascii() {
            ascii = ascii.saturating_add(1);
        } else {
            other = other.saturating_add(1);
        }
    };
    tally(first);
    while let Some(c) = chars.next_if(|&c| class(c) == Class::Punct) {
        tally(c);
    }
    skip(chars, |c| c == Class::Newline);
    while chars.next_if_eq(&'/').is_some() {}
    let ascii_cost = match ascii {
        0 => 0,
        1 | 2 => PIECE,
        3 => 120,
        4 => 140,
        n => n.saturating_mul(40).saturating_sub(10),
    };
    ascii_cost
        .saturating_add(other.saturating_mul(80))
        .max(PIECE)
}

fn skip(chars: &mut Peekable<Chars<'_>>, keep: impl Fn(Class) -> bool) -> usize {
    let mut n: usize = 0;
    while chars.next_if(|&c| keep(class(c))).is_some() {
        n = n.saturating_add(1);
    }
    n
}

#[cfg(test)]
mod tests {
    use super::*;
    use rand::RngExt;

    #[test]
    fn pieces_cost_what_o200k_gives_them() {
        let mut rng = rand::rng();
        let digits: String = (0..rng.random_range(1..60))
            .map(|_| rng.random_range('0'..='9'))
            .collect();
        assert_eq!(count(&digits), digits.len().div_ceil(3));

        let words: Vec<String> = (0..rng.random_range(1..50))
            .map(|_| {
                (0..rng.random_range(1..=SHORT_WORD))
                    .map(|_| rng.random_range('a'..='z'))
                    .collect()
            })
            .collect();
        assert_eq!(count(&words.join(" ")), words.len());
        assert_eq!(count(&words.join(" \n")), words.len() * 2 - 1);
        // Split before a capital that follows small letters: "abXcd" is "ab" and "Xcd".
        let short: Vec<&str> = words
            .iter()
            .map(|w| w.get(..SHORT_WORD - 1).unwrap_or(w))
            .collect();
        assert_eq!(count(&short.join("X")), words.len());

        let han: String = (0..rng.random_range(1..100))
            .map(|_| rng.random_range('\u{4e00}'..='\u{9fff}'))
            .collect();
        assert_eq!(count(&han), han.chars().count());
        assert_eq!(count(""), 0);
    }
}
