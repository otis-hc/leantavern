//! Dice, rolled from the app's one random source ([`crate::random`]) with every face equally likely.

use crate::error::{Error, Result};

pub(crate) const MAX_DICE: usize = 4;
pub(crate) const MAX_SIDES: u32 = 1000;

/// `count` rolls of a die with `sides` faces, each in `1..=sides`.
///
/// A 32-bit draw that lands past the last whole run of `sides` values is thrown away and drawn
/// again (the simple discard method, NIST SP 800-90A Rev. 1, A.5.1), so no face is favoured.
///
/// # Errors
///
/// For more than [`MAX_DICE`] dice or a die outside 2 to [`MAX_SIDES`] sides, or when the
/// generator fails.
pub(crate) fn roll(sides: u32, count: usize) -> Result<Vec<u32>> {
    if !(2..=MAX_SIDES).contains(&sides) || !(1..=MAX_DICE).contains(&count) {
        return Err(Error::Invalid(format!(
            "roll 1 to {MAX_DICE} dice of 2 to {MAX_SIDES} sides"
        )));
    }
    let span = u64::from(sides);
    let draws = 1_u64 << 32;
    let accepted = draws.saturating_sub(draws.checked_rem(span).unwrap_or(0));
    let mut rolls = Vec::with_capacity(count);
    while rolls.len() < count {
        let mut bytes = [0; 4];
        crate::random(&mut bytes)?;
        let draw = u64::from(u32::from_le_bytes(bytes));
        if draw < accepted {
            let face = draw.checked_rem(span).unwrap_or(0).saturating_add(1);
            rolls.push(u32::try_from(face).unwrap_or(sides));
        }
    }
    Ok(rolls)
}

/// The rolls as the model is shown them: `7/20, 13/20`.
pub(crate) fn describe(rolls: &[u32], sides: u32) -> String {
    rolls
        .iter()
        .map(|r| format!("{r}/{sides}"))
        .collect::<Vec<_>>()
        .join(", ")
}

#[cfg(test)]
mod tests {
    use super::*;
    use rand::RngExt;

    #[test]
    fn every_face_comes_up_and_nothing_else() {
        let mut rng = rand::rng();
        let sides = rng.random_range(2..=12);
        let count = rng.random_range(1..=MAX_DICE);
        let mut seen = vec![false; usize::try_from(sides).unwrap()];
        for _ in 0..2000 {
            let rolls = roll(sides, count).unwrap();
            assert_eq!(rolls.len(), count);
            for r in rolls {
                assert!((1..=sides).contains(&r), "{r} on a d{sides}");
                *seen.get_mut(usize::try_from(r - 1).unwrap()).unwrap() = true;
            }
        }
        assert!(
            seen.iter().all(|&s| s),
            "a face never came up on a d{sides}"
        );
        for (sides, count) in [(1, 1), (MAX_SIDES + 1, 1), (6, 0), (6, MAX_DICE + 1)] {
            assert!(roll(sides, count).is_err());
        }
    }
}
