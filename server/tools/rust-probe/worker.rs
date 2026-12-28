// SPDX-License-Identifier: AGPL-3.0-only
//! A bounded, synthetic differential test worker. No game, networking or plugin APIs.
#![forbid(unsafe_code)]

use std::io::{self, BufReader, BufWriter, Read, Write};

const INCOMPLETE: i16 = -2;
const UNCONFIRMED: i16 = -1;
const LIMIT: usize = 100;

fn invalid() -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, "invalid test frame")
}

fn take<const N: usize>(r: &mut impl Read) -> io::Result<[u8; N]> {
    let mut buf = [0; N];
    r.read_exact(&mut buf)?;
    Ok(buf)
}

fn evaluate(teams: &[u8], rows: &[[u8; 2]], tick: i64, flags: u8) -> i16 {
    if flags & 1 == 0 || tick <= 0 || teams.is_empty() || teams.len() != rows.len() {
        return INCOMPLETE;
    }
    let mut seen = [false; LIMIT];
    let mut surviving = None;
    let mut multiple = false;
    for &[slot, ended] in rows {
        let i = usize::from(slot);
        if i >= teams.len() || seen[i] || ended > 1 {
            return INCOMPLETE;
        }
        seen[i] = true;
        if ended == 0 {
            let team = teams[i];
            if let Some(first) = surviving {
                multiple |= team != first;
            } else {
                surviving = Some(team);
            }
        }
    }
    if flags & 2 != 0 && !multiple {
        surviving.map(i16::from).unwrap_or(UNCONFIRMED)
    } else {
        UNCONFIRMED
    }
}

fn record(r: &mut impl Read) -> io::Result<i16> {
    let [n, m, flags] = take(r)?;
    let tick = i64::from_be_bytes(take(r)?);
    let (n, m) = (usize::from(n), usize::from(m));
    if n > LIMIT || m > LIMIT + 1 || flags > 3 {
        return Err(invalid());
    }
    let mut teams = [0; LIMIT];
    let mut rows = [[0; 2]; LIMIT + 1];
    r.read_exact(&mut teams[..n])?;
    for row in &mut rows[..m] {
        *row = take(r)?;
    }
    Ok(evaluate(&teams[..n], &rows[..m], tick, flags))
}

fn serve(mut input: impl Read, mut output: impl Write) -> io::Result<()> {
    loop {
        let mut version = [0];
        match input.read(&mut version) {
            Ok(0) => return Ok(()),
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(e) => return Err(e),
            _ => {}
        }
        if version != [1] {
            return Err(invalid());
        }
        let request_id = take::<4>(&mut input)?;
        let [count] = take(&mut input)?;
        if !(1..=64).contains(&count) {
            return Err(invalid());
        }
        // No partial replies, even if the final record is truncated.
        let mut answers = [0i16; 64];
        let batch = &mut answers[..usize::from(count)];
        for answer in batch.iter_mut() {
            *answer = record(&mut input)?;
        }
        output.write_all(&request_id)?;
        output.write_all(&[count])?;
        for value in batch {
            output.write_all(&value.to_be_bytes())?;
        }
        output.flush()?;
    }
}

fn main() -> io::Result<()> {
    serve(
        BufReader::new(io::stdin().lock()),
        BufWriter::new(io::stdout().lock()),
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn one_or_multiple_surviving_teams() {
        let rows = [[1, 0], [0, 0]];
        assert_eq!(evaluate(&[3, 3], &rows, 8, 3), 3);
        assert_eq!(evaluate(&[1, 2], &rows, 8, 3), UNCONFIRMED);
        assert_eq!(evaluate(&[3, 3], &rows, 8, 1), UNCONFIRMED);
        assert_eq!(evaluate(&[3, 3], &rows, 8, 2), INCOMPLETE);
        assert_eq!(evaluate(&[3, 3], &rows, 0, 3), INCOMPLETE);
    }

    #[test]
    fn identity_and_status_must_be_complete() {
        for bad in [[0, 1], [255, 1], [1, 2]] {
            assert_eq!(evaluate(&[1, 2], &[[0, 0], bad], 1, 3), INCOMPLETE);
        }
    }

    #[test]
    fn invalid_or_incomplete_batch_has_no_reply() {
        for frame in [
            vec![2],
            vec![1, 0, 0, 0, 0, 0],
            vec![1, 0, 0, 0, 0, 65],
            vec![1, 0, 0, 0, 0, 1, 101, 1, 3, 0, 0, 0, 0, 0, 0, 0, 1],
            vec![1, 0, 0, 0, 0, 2, 1, 1, 3, 0, 0, 0, 0, 0, 0, 0, 1, 3, 0, 0],
        ] {
            let mut output = vec![];
            assert!(serve(frame.as_slice(), &mut output).is_err());
            assert!(output.is_empty());
        }
    }

    #[test]
    fn consecutive_batches_preserve_correlation() {
        let frame = [1, 0, 0, 0, 4, 1, 1, 1, 3, 0, 0, 0, 0, 0, 0, 0, 1, 7, 0, 0];
        let mut both = frame.repeat(2);
        both[frame.len() + 4] = 9;
        let mut output = vec![];
        serve(both.as_slice(), &mut output).unwrap();
        assert_eq!(output, [0, 0, 0, 4, 1, 0, 7, 0, 0, 0, 9, 1, 0, 7]);
    }
}
